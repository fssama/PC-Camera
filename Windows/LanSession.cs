using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;

namespace PcCamera;

internal sealed record LanAddress(IPAddress Address, int Prefix, string Description)
{
    public bool Contains(IPAddress remote)
    {
        if (remote.AddressFamily != AddressFamily.InterNetwork) return false;
        uint mask = uint.MaxValue << (32 - Prefix);
        return (BinaryPrimitives.ReadUInt32BigEndian(remote.GetAddressBytes()) & mask) ==
               (BinaryPrimitives.ReadUInt32BigEndian(Address.GetAddressBytes()) & mask);
    }

    public static LanAddress[] Find() => NetworkInterface.GetAllNetworkInterfaces()
        .Where(adapter => adapter.OperationalStatus == OperationalStatus.Up &&
            adapter.NetworkInterfaceType is NetworkInterfaceType.Wireless80211 or NetworkInterfaceType.Ethernet)
        .OrderByDescending(adapter => adapter.GetIPProperties().GatewayAddresses.Any(
            gateway => gateway.Address.AddressFamily == AddressFamily.InterNetwork))
        .SelectMany(adapter => adapter.GetIPProperties().UnicastAddresses
            .Where(info => info.Address.AddressFamily == AddressFamily.InterNetwork &&
                info.PrefixLength is > 0 and < 32 && !IPAddress.IsLoopback(info.Address))
            .Select(info => new LanAddress(info.Address, info.PrefixLength, $"{info.Address} · {adapter.Name}")))
        .ToArray();
}

internal sealed record CameraFrame(byte[] Jpeg, int QuarterTurns);
internal sealed class LanSession : IDisposable
{
    public const int Port = 49213;
    private readonly LanAddress address;
    private readonly TcpListener listener;
    private readonly CancellationTokenSource stop = new();
    private readonly CancellationToken cancellation;
    private readonly X509Certificate2 certificate;
    private readonly byte[] secret = Encoding.ASCII.GetBytes(Convert.ToHexString(RandomNumberGenerator.GetBytes(4)));
    private SslStream? channel;
    private (int Id, TaskCompletionSource<CameraFrame> Result)? pending;
    private readonly object captureGate = new();
    private int request;
    public string Code { get; }
    public event Action? Paired;
    public event Action<CameraFrame>? Preview;
    public event Action<string>? Ended;

    public LanSession(LanAddress address, int port = Port)
    {
        this.address = address;
        cancellation = stop.Token;
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var identity = new CertificateRequest("CN=PC Camera", key, HashAlgorithmName.SHA256);
        identity.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        using var generated = identity.CreateSelfSigned(DateTimeOffset.UtcNow.AddMinutes(-2), DateTimeOffset.UtcNow.AddDays(1));
        // Schannel requires a non-ephemeral key handle. UserKeySet without PersistKeySet
        // lets Windows release the imported key when this certificate is disposed.
        string password = Convert.ToHexString(RandomNumberGenerator.GetBytes(24));
        byte[] pfx = generated.Export(X509ContentType.Pfx, password);
        try { certificate = new X509Certificate2(pfx, password, X509KeyStorageFlags.UserKeySet); }
        finally { CryptographicOperations.ZeroMemory(pfx); }
        string code = Convert.ToHexString(SHA256.HashData(certificate.RawData).AsSpan(0, 8)) + Encoding.ASCII.GetString(secret);
        Code = string.Join("-", Enumerable.Range(0, 6).Select(index => code.Substring(index * 4, 4)));
        listener = new TcpListener(address.Address, port);
        try { listener.Start(6); }
        catch { certificate.Dispose(); stop.Dispose(); throw; }
    }

    public void Start() => _ = Task.Run(RunAsync);

    public async Task<CameraFrame> CaptureAsync()
    {
        var live = Volatile.Read(ref channel) ?? throw new IOException("连接已断开。");
        var result = new TaskCompletionSource<CameraFrame>(TaskCreationOptions.RunContinuationsAsynchronously);
        int id = Interlocked.Increment(ref request);
        lock (captureGate)
        {
            if (pending.HasValue) throw new InvalidOperationException("正在拍照。");
            pending = (id, result);
        }
        try
        {
            byte[] command = new byte[4];
            BinaryPrimitives.WriteInt32BigEndian(command, id);
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            deadline.CancelAfter(TimeSpan.FromSeconds(8));
            await live.WriteAsync(command, deadline.Token).ConfigureAwait(false);
            await live.FlushAsync(deadline.Token).ConfigureAwait(false);
            return await result.Task.WaitAsync(deadline.Token).ConfigureAwait(false);
        }
        finally
        {
            lock (captureGate)
                if (pending?.Id == id) pending = null;
        }
    }

    private async Task RunAsync()
    {
        string reason = "连接已断开，请重新启动连接。";
        try
        {
            while (!cancellation.IsCancellationRequested)
            {
                using TcpClient client = await listener.AcceptTcpClientAsync(cancellation);
                if (client.Client.RemoteEndPoint is not IPEndPoint remote || !address.Contains(remote.Address)) continue;
                client.NoDelay = true;
                using var tls = new SslStream(client.GetStream());
                using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellation))
                {
                    timeout.CancelAfter(TimeSpan.FromSeconds(4));
                    try
                    {
                        await tls.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
                        {
                            ServerCertificate = certificate,
                            EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13
                        }, timeout.Token);
                        byte[] hello = new byte[12];
                        await tls.ReadExactlyAsync(hello, timeout.Token);
                        if (!hello.AsSpan(0, 4).SequenceEqual("PCC1"u8) ||
                            !CryptographicOperations.FixedTimeEquals(hello.AsSpan(4), secret))
                            continue;
                        await tls.WriteAsync(new byte[] { 1 }, timeout.Token);
                        await tls.FlushAsync(timeout.Token);
                    }
                    catch (Exception error) when (!cancellation.IsCancellationRequested &&
                        error is IOException or AuthenticationException or OperationCanceledException)
                    {
                        continue;
                    }
                }
                listener.Stop();
                Volatile.Write(ref channel, tls);
                Paired?.Invoke();
                await ReceiveAsync(tls);
                break;
            }
        }
        catch (Exception error) when (error is IOException or SocketException or OperationCanceledException or
            ObjectDisposedException or InvalidOperationException or AuthenticationException)
        {
            if (!cancellation.IsCancellationRequested && error is OperationCanceledException)
                reason = "预览已超时，请重新启动连接。";
        }
        finally
        {
            Volatile.Write(ref channel, null);
            lock (captureGate) pending?.Result.TrySetException(new IOException("连接已断开。"));
            listener.Stop();
            certificate.Dispose();
            if (!cancellation.IsCancellationRequested) Ended?.Invoke(reason);
        }
    }

    private async Task ReceiveAsync(SslStream tls)
    {
        byte[] header = new byte[10];
        while (true)
        {
            using var idle = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            idle.CancelAfter(TimeSpan.FromSeconds(12));
            await tls.ReadExactlyAsync(header, idle.Token);
            int type = header[0];
            int id = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(1, 4));
            int rotation = header[5];
            int size = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(6, 4));
            bool valid = rotation < 4 && (type switch
            {
                1 => id == 0 && size is > 0 and <= 512 * 1024,
                2 => id > 0 && size is > 0 and <= 16 * 1024 * 1024,
                3 => id > 0 && size == 0,
                _ => false
            });
            if (!valid) throw new IOException("无效的图像数据。");
            byte[] bytes = new byte[size];
            await tls.ReadExactlyAsync(bytes, idle.Token);
            if (type == 1)
                Preview?.Invoke(new CameraFrame(bytes, rotation));
            else
                lock (captureGate)
                    if (pending?.Id == id)
                    {
                        if (type == 2) pending.Value.Result.TrySetResult(new CameraFrame(bytes, rotation));
                        else pending.Value.Result.TrySetException(new IOException("这次拍照失败，请重试。"));
                    }
        }
    }

    public void Dispose()
    {
        stop.Cancel();
        listener.Stop();
        Volatile.Read(ref channel)?.Dispose();
    }
}
