using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media.Imaging;
using Microsoft.Win32;

namespace PcCamera;

public partial class PhotoToolsWindow : Window
{
    private LocalPhoto? photo;
    private Int32Rect keep;
    private Point? dragStart;
    private bool changing, busy;

    public PhotoToolsWindow()
    {
        InitializeComponent();
        var (make, model) = ImagePipeline.ComputerIdentity();
        DeviceLabel.Text = $"{make} / {model}";
    }

    private async void PickPhoto(object sender, RoutedEventArgs e)
    {
        var picker = new OpenFileDialog { Filter = "照片 (*.jpg;*.jpeg;*.png)|*.jpg;*.jpeg;*.png", Title = "选择照片" };
        if (picker.ShowDialog(this) != true) return;
        LockControls(true);
        Status.Text = "正在打开照片…";
        try
        {
            var opened = await Task.Run(() => LocalPhoto.Open(picker.FileName));
            photo = opened;
            DeviceLabel.Text = opened.Computer;
            HostHint.Text = opened.Credentials ? "随照片另存设备记录" : "写入 HostComputer 字段";
            SourceName.Text = opened.FileName;
            Empty.Visibility = Visibility.Collapsed;
            Viewer.Visibility = Visibility.Visible;
            SetCrop(opened.Entire);
            SaveButton.Content = opened.Credentials ? "另存设备记录…" : "另存副本…";
            Status.Text = opened.Credentials ? "检测到嵌入的内容凭据，电脑信息将另存为文本记录。"
                : !opened.CanCrop ? "动图可添加电脑信息，导出保留全部帧。" : "拖动框选后，左侧会显示裁剪结果。";
        }
        catch (Exception error) when (IsFileError(error)) { Status.Text = $"打开失败。{error.Message}"; }
        finally { LockControls(false); }
    }

    private static bool IsFileError(Exception error) => error is IOException or UnauthorizedAccessException or
        ArgumentException or FormatException or NotSupportedException or InvalidOperationException or COMException or OverflowException;

    private void LockControls(bool value)
    {
        busy = value;
        Choose.IsEnabled = !value;
        MarginsPanel.IsEnabled = Reset.IsEnabled = !value && photo?.CanCrop == true;
        Surface.IsHitTestVisible = !value && photo?.CanCrop == true;
        SaveButton.IsEnabled = !value && photo != null && ValidMargins(out _);
    }

    private bool ValidMargins(out Int32Rect area)
    {
        area = default;
        if (photo == null) return false;
        static bool Read(TextBox box, out int value) =>
            int.TryParse(box.Text.Trim(), NumberStyles.None, CultureInfo.InvariantCulture, out value);
        if (!Read(LeftEdge, out int left) || !Read(RightEdge, out int right) ||
            !Read(TopEdge, out int top) || !Read(BottomEdge, out int bottom)) return false;
        int w = photo.Image.PixelWidth, h = photo.Image.PixelHeight;
        if ((long)left + right >= w || (long)top + bottom >= h) return false;
        area = new Int32Rect(left, top, w - left - right, h - top - bottom);
        return true;
    }

    private void SetCrop(Int32Rect area)
    {
        if (photo == null) return;
        changing = true;
        LeftEdge.Text = area.X.ToString();
        RightEdge.Text = (photo.Image.PixelWidth - area.X - area.Width).ToString();
        TopEdge.Text = area.Y.ToString();
        BottomEdge.Text = (photo.Image.PixelHeight - area.Y - area.Height).ToString();
        changing = false;
        ShowCrop(area);
    }

    private void MarginsChanged(object sender, TextChangedEventArgs e)
    {
        if (photo == null || changing || busy) return;
        bool valid = ValidMargins(out var area);
        SaveButton.IsEnabled = valid;
        if (valid) ShowCrop(area);
        else Dimensions.Text = "请输入非负整数，并至少保留一个像素。";
    }

    private void ShowCrop(Int32Rect area)
    {
        if (photo == null) return;
        keep = area;
        Surface.Width = area.Width;
        Surface.Height = area.Height;
        Picture.Source = area == photo.Entire ? photo.Image : new CroppedBitmap(photo.Image, area);
        Dimensions.Text = $"输出尺寸  {area.Width} × {area.Height}";
        SaveButton.IsEnabled = !busy;
    }

    private void ResetCrop(object sender, RoutedEventArgs e) { if (photo != null) SetCrop(photo.Entire); }

    private Point Position(MouseEventArgs e)
    {
        var p = e.GetPosition(Surface);
        return new Point(Math.Clamp(p.X, 0, keep.Width), Math.Clamp(p.Y, 0, keep.Height));
    }

    private void StartDrag(object sender, MouseButtonEventArgs e)
    {
        if (busy || photo?.CanCrop != true || !ValidMargins(out _)) return;
        if (!Surface.CaptureMouse()) return;
        dragStart = Position(e);
        Selection.StrokeThickness = Math.Max(1, keep.Width / Math.Max(1, Viewer.ActualWidth) * 2);
        Selection.Width = Selection.Height = 0;
        Selection.Visibility = Visibility.Collapsed;
    }

    private void DragSelection(object sender, MouseEventArgs e)
    {
        if (dragStart is not Point from) return;
        var to = Position(e);
        var rect = new Rect(from, to);
        Canvas.SetLeft(Selection, rect.Left);
        Canvas.SetTop(Selection, rect.Top);
        Selection.Width = rect.Width;
        Selection.Height = rect.Height;
        Selection.Visibility = Visibility.Visible;
    }

    private void FinishDrag(object sender, MouseButtonEventArgs e)
    {
        if (dragStart is not Point from) return;
        var to = Position(e);
        Surface.ReleaseMouseCapture();
        var rect = new Rect(from, to);
        var transform = Surface.TransformToVisual(Viewer);
        double scale = (transform.Transform(new Point(1, 0)) - transform.Transform(new Point(0, 0))).Length;
        if (rect.Width * scale < 3 || rect.Height * scale < 3) return;
        int x = (int)Math.Floor(rect.Left), y = (int)Math.Floor(rect.Top);
        SetCrop(new(keep.X + x, keep.Y + y, (int)Math.Ceiling(rect.Right) - x, (int)Math.Ceiling(rect.Bottom) - y));
    }

    private void CancelDrag(object sender, MouseEventArgs e)
    {
        dragStart = null;
        Selection.Visibility = Visibility.Collapsed;
    }

    private async void Export(object sender, RoutedEventArgs e)
    {
        var selected = photo;
        if (selected == null || !ValidMargins(out var area)) return;
        string suffix = selected.Extension;
        var save = new SaveFileDialog {
            Title = "另存处理结果", FileName = Path.GetFileNameWithoutExtension(selected.FileName) +
                (selected.Credentials ? "_电脑信息" : "_处理") + suffix,
            DefaultExt = suffix, AddExtension = true, Filter = $"处理结果 (*{suffix})|*{suffix}",
            InitialDirectory = Path.GetDirectoryName(selected.SourcePath), OverwritePrompt = true
        };
        if (save.ShowDialog(this) != true) return;
        LockControls(true);
        Status.Text = "正在保存…";
        try
        {
            await Task.Run(() => selected.Save(save.FileName, area));
            Status.Text = $"已保存  {save.FileName}";
        }
        catch (Exception error) when (IsFileError(error)) { Status.Text = $"保存失败。{error.Message}"; }
        finally { LockControls(false); }
    }
}
