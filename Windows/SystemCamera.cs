using System.IO;
using System.Runtime.InteropServices;
using Microsoft.Win32;

namespace PcCamera;

internal sealed class SystemCamera
{
    public const string SourceId = "{DF8B14D3-47F2-4630-8B9B-2CBCF3B5EE71}";
    private static readonly string DllPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
        "PC Camera", "PcCameraSource-1.2.dll");
    private nint module;
    public bool Active { get; private set; }
    public bool Installed
    {
        get
        {
            using var key = Registry.LocalMachine.OpenSubKey($@"SOFTWARE\Classes\CLSID\{SourceId}\InprocServer32");
            return File.Exists(DllPath) && string.Equals(key?.GetValue(null) as string, DllPath,
                StringComparison.OrdinalIgnoreCase);
        }
    }

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate int CameraOperation();

    private int Call(string export) =>
        Marshal.GetDelegateForFunctionPointer<CameraOperation>(NativeLibrary.GetExport(module, export))();

    public void Start()
    {
        if (Active) return;
        if (!OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000))
            throw new IOException("系统摄像头需要 Windows 11。");
        module = NativeLibrary.Load(DllPath);
        try
        {
            Marshal.ThrowExceptionForHR(Call("StartPcVirtualCamera"));
            Active = true;
        }
        catch
        {
            NativeLibrary.Free(module);
            module = 0;
            throw;
        }
    }

    public void Stop()
    {
        if (!Active) return;
        Call("StopPcVirtualCamera");
        Active = false;
        NativeLibrary.Free(module);
        module = 0;
    }
}
