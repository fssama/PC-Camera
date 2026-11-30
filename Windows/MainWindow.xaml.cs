using System.Diagnostics;
using System.IO;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace PcCamera;

public partial class MainWindow : Window
{
    private LanSession? session;
    private ConnectionRequest? connectionRequest;
    private VirtualFeed? virtualFeed;
    private readonly SystemCamera system = new();
    private bool previewActive;
    private int displayedFrames;
    private long frameIntervalStart;
    private bool updatingLens;
    private bool waitingForLens;
    private int activeLensRevision;
    private bool takingPhoto;

    public MainWindow()
    {
        InitializeComponent();
        RefreshAddresses();
        UpdateSystemButton();
    }

    private void RefreshAddresses()
    {
        var previous = (AddressBox.SelectedItem as LanAddress)?.Address;
        var addresses = LanAddress.Find();
        AddressBox.ItemsSource = addresses;
        AddressBox.SelectedItem = addresses.FirstOrDefault(item => item.Address.Equals(previous)) ?? addresses.FirstOrDefault();
        ConnectButton.IsEnabled = addresses.Length > 0;
        if (addresses.Length == 0) Message.Text = "未找到局域网 IPv4 地址，连接网络后点击刷新。";
    }

    private void RefreshAddressesClick(object sender, RoutedEventArgs e) => RefreshAddresses();

    private void ToggleConnection(object sender, RoutedEventArgs e)
    {
        if (session is not null) { EndSession("已停止局域网连接。"); return; }
        if (AddressBox.SelectedItem is not LanAddress address) return;
        try
        {
            var next = new LanSession(address);
            next.ApprovalChanged += request => Dispatcher.InvokeAsync(() =>
            {
                if (session != next) return;
                connectionRequest = request;
                ApprovalButtons.Visibility = request is null ? Visibility.Collapsed : Visibility.Visible;
                ConnectionHint.Text = request is null ? "等待手机发起连接。" : $"连接请求来自 {request.Address}，请确认是你的设备。";
                SetStatus(request is null ? "等待连接" : "等待确认", "#F2C881");
            });
            next.Connected += () => Dispatcher.InvokeAsync(() =>
            {
                if (session != next) return;
                SetStatus("已连接", "#6CE4C3");
                ConnectionHint.Text = "已允许连接。";
                EmptyHint.Text = "等待实时画面…";
            });
            next.Lenses += labels => Dispatcher.InvokeAsync(() =>
            {
                if (session != next) return;
                LensBox.ItemsSource = labels;
                LensPanel.Visibility = Visibility.Visible;
            });
            next.ActiveLens += (index, revision) => Dispatcher.InvokeAsync(() =>
            {
                if (session != next || index >= LensBox.Items.Count) return;
                activeLensRevision = revision;
                waitingForLens = false;
                ClearPreview("等待所选镜头的画面…");
                updatingLens = true;
                LensBox.SelectedIndex = index;
                updatingLens = false;
            });
            next.Preview += frame =>
            {
                try
                {
                    var image = ImagePipeline.Decode(frame, 2_000_000);
                    Dispatcher.Invoke(() =>
                    {
                        if (session != next || waitingForLens || frame.LensRevision != activeLensRevision) return;
                        Preview.Source = image;
                        EmptyPreview.Visibility = Visibility.Collapsed;
                        if (!previewActive && !takingPhoto) Shutter.IsEnabled = true;
                        previewActive = true;
                        UpdateFrameRate();
                        if (virtualFeed is not null) virtualFeed.Publish(ImagePipeline.VirtualFrame(image));
                    }, System.Windows.Threading.DispatcherPriority.Background);
                }
                catch (Exception error) when (error is IOException or NotSupportedException or
                    ArgumentException or InvalidOperationException or COMException) { }
            };
            next.Ended += reason => Dispatcher.InvokeAsync(() =>
            {
                if (session == next) EndSession(reason);
            });
            session = next;
            ConnectionHint.Text = "在手机端输入本机地址并发起连接。";
            AddressBox.IsEnabled = RefreshButton.IsEnabled = false;
            ConnectButton.Content = "停止连接";
            EmptyHint.Text = "等待局域网连接";
            Message.Text = "请确保两端接入同一局域网。";
            SetStatus("等待连接", "#F2C881");
            next.Start();
        }
        catch (SocketException)
        {
            Message.Text = "无法监听端口 49213。请关闭其他实例，或刷新本机地址后重试。";
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or System.Security.Cryptography.CryptographicException)
        {
            Message.Text = "无法启动加密连接，请重试。";
        }
    }

    private void EndSession(string reason)
    {
        var previous = session;
        session = null;
        previous?.Dispose();
        waitingForLens = false;
        activeLensRevision = 0;
        takingPhoto = false;
        ClearPreview("启动局域网连接后即可接收画面");
        connectionRequest = null;
        ApprovalButtons.Visibility = Visibility.Collapsed;
        LensPanel.Visibility = Visibility.Collapsed;
        LensBox.ItemsSource = null;
        ConnectionHint.Text = "两端接入同一局域网，在手机端输入本机地址。";
        AddressBox.IsEnabled = RefreshButton.IsEnabled = true;
        ConnectButton.Content = "启动连接";
        Message.Text = reason;
        SetStatus("未连接", "#A7B8C1");
    }

    private void AllowConnection(object sender, RoutedEventArgs e) => connectionRequest?.Decision.TrySetResult(true);

    private void DeclineConnection(object sender, RoutedEventArgs e) => connectionRequest?.Decision.TrySetResult(false);

    private async void SelectLens(object sender, SelectionChangedEventArgs e)
    {
        if (updatingLens || LensBox.SelectedIndex < 0 || session is not LanSession active) return;
        waitingForLens = true;
        ClearPreview("正在切换镜头…");
        StatusLabel.Text = "正在切换镜头";
        try { await active.SelectLensAsync(LensBox.SelectedIndex); }
        catch (Exception error) when (error is IOException or OperationCanceledException or ObjectDisposedException)
        {
            if (session == active)
            {
                waitingForLens = false;
                Message.Text = "未能切换镜头，请重试。";
            }
        }
    }

    private void ClearPreview(string hint)
    {
        previewActive = false;
        displayedFrames = 0;
        frameIntervalStart = 0;
        Shutter.IsEnabled = false;
        Preview.Source = null;
        EmptyPreview.Visibility = Visibility.Visible;
        EmptyHint.Text = hint;
        virtualFeed?.Publish(null);
    }

    private void UpdateFrameRate()
    {
        long now = Environment.TickCount64;
        if (frameIntervalStart == 0) frameIntervalStart = now;
        displayedFrames++;
        long elapsed = now - frameIntervalStart;
        if (elapsed < 1000) return;
        StatusLabel.Text = $"实时预览 · {displayedFrames * 1000.0 / elapsed:0} fps";
        frameIntervalStart = now;
        displayedFrames = 0;
    }

    private void SetStatus(string label, string color)
    {
        StatusLabel.Text = label;
        StatusDot.Fill = (Brush)new BrushConverter().ConvertFromString(color)!;
    }

    private async void TakePhoto(object sender, RoutedEventArgs e)
    {
        var selected = session;
        if (selected is null || takingPhoto) return;
        takingPhoto = true;
        Shutter.IsEnabled = false;
        Message.Text = "正在拍照…";
        try
        {
            var frame = await selected.CaptureAsync();
            var file = await Task.Run(() => ImagePipeline.SavePhoto(frame));
            Message.Text = $"已保存  {Path.GetFileName(file)}";
        }
        catch (OperationCanceledException) { Message.Text = "拍照超时，请重试。"; }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or InvalidOperationException or
            NotSupportedException or ArgumentException or COMException)
        {
            Message.Text = error.Message;
        }
        finally
        {
            if (session == selected)
            {
                takingPhoto = false;
                Shutter.IsEnabled = previewActive;
            }
        }
    }

    private void OpenFolder(object sender, RoutedEventArgs e)
    {
        try
        {
            Directory.CreateDirectory(ImagePipeline.PhotoFolder);
            Process.Start(new ProcessStartInfo(ImagePipeline.PhotoFolder) { UseShellExecute = true });
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or System.ComponentModel.Win32Exception)
        {
            Message.Text = "无法打开照片文件夹。";
        }
    }

    private void OpenPhotoTools(object sender, RoutedEventArgs e)
    {
        var window = new PhotoToolsWindow { Owner = this };
        window.Resources = Resources;
        window.ShowDialog();
    }

    private void UpdateSystemButton()
    {
        VirtualStatus.Text = system.Active ? "已启用 · 640 × 480" : system.Installed
            ? "点击启用后可在其他应用中选择" : "首次设置需要 Windows 管理员确认";
        VirtualButton.Content = system.Active ? "停用系统摄像头" : system.Installed ? "启用系统摄像头" : "设置系统接入";
    }

    private async void ConfigureVirtual(object sender, RoutedEventArgs e)
    {
        VirtualButton.IsEnabled = false;
        try
        {
            if (system.Active) { StopSystem(); return; }
            if (!system.Installed)
            {
                var script = Path.Combine(AppContext.BaseDirectory, "Setup-SystemCamera.ps1");
                if (!File.Exists(script)) { Message.Text = "请完整解压电脑端压缩包后再设置。"; return; }
                var start = new ProcessStartInfo("powershell.exe")
                {
                    UseShellExecute = true, Verb = "runas", WindowStyle = ProcessWindowStyle.Hidden
                };
                foreach (string arg in new[] { "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script })
                    start.ArgumentList.Add(arg);
                using var setup = Process.Start(start);
                if (setup is null) return;
                await setup.WaitForExitAsync();
                if (setup.ExitCode != 0 || !system.Installed)
                {
                    Message.Text = "系统摄像头设置失败，安装目录中有手动设置脚本。";
                    return;
                }
            }
            virtualFeed = new VirtualFeed();
            virtualFeed.Start();
            system.Start();
            if (Preview.Source is System.Windows.Media.Imaging.BitmapSource image)
                virtualFeed.Publish(ImagePipeline.VirtualFrame(image));
            Message.Text = "在应用的摄像头列表中选择「电脑摄像头」。";
        }
        catch (System.ComponentModel.Win32Exception error) when (error.NativeErrorCode == 1223)
        {
            Message.Text = "已取消系统接入设置。";
        }
        catch (Exception error) when (error is IOException or System.ComponentModel.Win32Exception or COMException or
            UnauthorizedAccessException or BadImageFormatException or DllNotFoundException or EntryPointNotFoundException)
        {
            StopSystem();
            Message.Text = $"系统接入失败（0x{error.HResult:X8}）。";
        }
        finally { VirtualButton.IsEnabled = true; UpdateSystemButton(); }
    }

    private void StopSystem()
    {
        system.Stop();
        virtualFeed?.Dispose();
        virtualFeed = null;
    }

    protected override void OnClosed(EventArgs e)
    {
        session?.Dispose();
        StopSystem();
        base.OnClosed(e);
    }
}
