using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading.Channels;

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

internal sealed record CameraFrame(byte[] Jpeg, int QuarterTurns, int LensRevision = 0);
internal sealed record ConnectionRequest(IPAddress Address, TaskCompletionSource<bool> Decision);

internal sealed class LanSession : IDisposable
{
    public const int Port = 49213;
    private readonly LanAddress address;
    private readonly TcpListener listener;
    private readonly CancellationTokenSource stop = new();
    private readonly CancellationToken cancellation;
    private readonly X509Certificate2 certificate;
    private readonly SemaphoreSlim commandGate = new(1);
    private readonly Channel<CameraFrame> previews = Channel.CreateBounded<CameraFrame>(
        new BoundedChannelOptions(1) { SingleReader = true, SingleWriter = true, FullMode = BoundedChannelFullMode.DropOldest });
    private SslStream? channel;
    private (int Id, TaskCompletionSource<CameraFrame> Result)? pending;
    private readonly object captureGate = new();
    private int request;
    private int lensRevision;
    public event Action<ConnectionRequest?>? ApprovalChanged;
    public event Action? Connected;
    public event Action<string[]>? Lenses;
    public event Action<int, int>? ActiveLens;
    public event Action<CameraFrame>? Preview;
    public event Action<string>? Ended;

    public LanSession(LanAddress address, int port = Port)
    {
        this.address = address;
        cancellation = stop.Token;
        certificate = LanIdentity.Open();
        listener = new TcpListener(address.Address, port);
        try { listener.Start(6); }
        catch { certificate.Dispose(); stop.Dispose(); throw; }
    }

    public void Start()
    {
        _ = Task.Run(DispatchPreviewsAsync);
        _ = Task.Run(RunAsync);
    }

    private async Task DispatchPreviewsAsync()
    {
        await foreach (CameraFrame frame in previews.Reader.ReadAllAsync())
        {
            if (cancellation.IsCancellationRequested) break;
            Preview?.Invoke(frame);
        }
    }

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
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            deadline.CancelAfter(TimeSpan.FromSeconds(8));
            await WriteCommand(live, id, deadline.Token).ConfigureAwait(false);
            return await result.Task.WaitAsync(deadline.Token).ConfigureAwait(false);
        }
        finally
        {
            lock (captureGate)
                if (pending?.Id == id) pending = null;
        }
    }

    public async Task SelectLensAsync(int index)
    {
        if (index is < 0 or >= 64) throw new ArgumentOutOfRangeException(nameof(index));
        var live = Volatile.Read(ref channel) ?? throw new IOException("连接已断开。");
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
        deadline.CancelAfter(TimeSpan.FromSeconds(3));
        await WriteCommand(live, -index - 1, deadline.Token).ConfigureAwait(false);
    }

    private async Task WriteCommand(SslStream live, int value, CancellationToken token)
    {
        byte[] command = new byte[4];
        BinaryPrimitives.WriteInt32BigEndian(command, value);
        await commandGate.WaitAsync(token).ConfigureAwait(false);
        try
        {
            await live.WriteAsync(command, token).ConfigureAwait(false);
            await live.FlushAsync(token).ConfigureAwait(false);
        }
        finally { commandGate.Release(); }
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
                        byte[] hello = new byte[4];
                        await tls.ReadExactlyAsync(hello, timeout.Token);
                        if (!hello.AsSpan().SequenceEqual("PCC2"u8)) continue;
                    }
                    catch (Exception error) when (!cancellation.IsCancellationRequested &&
                        error is IOException or AuthenticationException or OperationCanceledException)
                    {
                        continue;
                    }
                }
                try
                {
                    using var approvalDeadline = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
                    approvalDeadline.CancelAfter(TimeSpan.FromSeconds(27));
                    bool allowed = await ApproveAsync(tls, client.Client, remote.Address, approvalDeadline.Token);
                    await tls.WriteAsync(new byte[] { allowed ? (byte)1 : (byte)2 }, approvalDeadline.Token);
                    await tls.FlushAsync(approvalDeadline.Token);
                    if (!allowed) continue;
                }
                catch (Exception error) when (!cancellation.IsCancellationRequested &&
                    error is IOException or SocketException or OperationCanceledException)
                {
                    continue;
                }
                listener.Stop();
                if (cancellation.IsCancellationRequested) break;
                Volatile.Write(ref channel, tls);
                Connected?.Invoke();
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
            previews.Writer.TryComplete();
            lock (captureGate) pending?.Result.TrySetException(new IOException("连接已断开。"));
            listener.Stop();
            certificate.Dispose();
            if (!cancellation.IsCancellationRequested) Ended?.Invoke(reason);
        }
    }

    private async Task<bool> ApproveAsync(SslStream tls, Socket socket, IPAddress remote, CancellationToken token)
    {
        var approval = new ConnectionRequest(remote, new(TaskCreationOptions.RunContinuationsAsynchronously));
        var handler = ApprovalChanged;
        if (handler is null) return false;
        await tls.WriteAsync(new byte[] { 0 }, token);
        await tls.FlushAsync(token);
        handler(approval);
        try
        {
            long deadline = Environment.TickCount64 + 25_000;
            while (true)
            {
                if (socket.Poll(0, SelectMode.SelectRead) && socket.Available == 0)
                    throw new EndOfStreamException();
                if (approval.Decision.Task.IsCompleted) return await approval.Decision.Task;
                long remaining = deadline - Environment.TickCount64;
                if (remaining <= 0) return false;
                var pulse = Task.Delay((int)Math.Min(remaining, 200), token);
                await Task.WhenAny(approval.Decision.Task, pulse);
                token.ThrowIfCancellationRequested();
            }
        }
        finally { handler(null); }
    }

    private async Task ReceiveAsync(SslStream tls)
    {
        byte[] header = new byte[10];
        while (true)
        {
            using var idle = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            idle.CancelAfter(TimeSpan.FromSeconds(25));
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
                4 => rotation == 0 && id is > 0 and <= 64 && size is > 0 and <= 8192,
                5 => rotation == 0 && id is > 0 and <= 64 && size == 0,
                _ => false
            });
            if (!valid) throw new IOException("无效的图像数据。");
            byte[] bytes = new byte[size];
            await tls.ReadExactlyAsync(bytes, idle.Token);
            if (type == 1)
                previews.Writer.TryWrite(new CameraFrame(bytes, rotation, lensRevision));
            else if (type == 4)
            {
                string[] choices = Encoding.UTF8.GetString(bytes).Split('\n');
                if (choices.Length != id || choices.Any(name => name.Length is < 1 or > 70 || name.Any(char.IsControl)))
                    throw new IOException("镜头列表格式无效。");
                Lenses?.Invoke(choices);
            }
            else if (type == 5)
                ActiveLens?.Invoke(id - 1, ++lensRevision);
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
