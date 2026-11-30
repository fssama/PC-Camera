using System.IO;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;

namespace PcCamera;

internal sealed class VirtualFeed : IDisposable
{
    private const string PipeName = "PcCamera.Frame.2cbecf3b";
    private readonly CancellationTokenSource stop = new();
    private readonly byte[] black = new byte[ImagePipeline.VirtualWidth * ImagePipeline.VirtualHeight * 4];
    private byte[]? frame;
    private long frameAt;

    public void Start()
    {
        var security = new PipeSecurity();
        using var identity = WindowsIdentity.GetCurrent();
        security.AddAccessRule(new PipeAccessRule(identity.User!, PipeAccessRights.FullControl, AccessControlType.Allow));
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.LocalServiceSid, null),
            PipeAccessRights.ReadWrite | PipeAccessRights.Synchronize, AccessControlType.Allow));
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null),
            PipeAccessRights.ReadWrite | PipeAccessRights.Synchronize, AccessControlType.Allow));
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.NetworkSid, null),
            PipeAccessRights.FullControl, AccessControlType.Deny));
        for (int i = 0; i < 4; i++) _ = ServeAsync(security, stop.Token);
    }

    public void Publish(byte[]? pixels)
    {
        Volatile.Write(ref frameAt, Environment.TickCount64);
        Volatile.Write(ref frame, pixels);
    }

    private async Task ServeAsync(PipeSecurity security, CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                using var pipe = NamedPipeServerStreamAcl.Create(PipeName, PipeDirection.InOut, 4,
                    PipeTransmissionMode.Byte, PipeOptions.Asynchronous, 64, black.Length, security);
                await pipe.WaitForConnectionAsync(token).ConfigureAwait(false);
                var request = new byte[1];
                while (await pipe.ReadAsync(request, token).ConfigureAwait(false) == 1 && request[0] == 1)
                {
                    byte[] data = Volatile.Read(ref frame) is { } pixels && Environment.TickCount64 - Volatile.Read(ref frameAt) < 2000
                        ? pixels : black;
                    await pipe.WriteAsync(data, token).ConfigureAwait(false);
                }
            }
            catch (Exception error) when (error is IOException or OperationCanceledException or UnauthorizedAccessException)
            {
                if (token.IsCancellationRequested) break;
                try { await Task.Delay(120, token).ConfigureAwait(false); }
                catch (OperationCanceledException) { break; }
            }
        }
    }

    public void Dispose()
    {
        Publish(null);
        stop.Cancel();
        stop.Dispose();
    }
}
