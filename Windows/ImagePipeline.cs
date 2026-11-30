using System.Buffers.Binary;
using System.Globalization;
using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Microsoft.Win32;

namespace PcCamera;

internal static class ImagePipeline
{
    public const int VirtualWidth = 640;
    public const int VirtualHeight = 480;
    public static string PhotoFolder => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PC Camera", "Photos");

    public static BitmapSource Decode(CameraFrame frame, int maxPixels)
    {
        CheckJpegDimensions(frame.Jpeg, maxPixels);
        using var data = new MemoryStream(frame.Jpeg, false);
        var decoded = new JpegBitmapDecoder(data, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
        BitmapSource image = decoded.Frames[0];
        if (frame.QuarterTurns != 0)
            image = new TransformedBitmap(image, new RotateTransform(frame.QuarterTurns * 90));
        image.Freeze();
        return image;
    }

    private static void CheckJpegDimensions(ReadOnlySpan<byte> data, int maxPixels)
    {
        if (data.Length < 4 || data[0] != 0xff || data[1] != 0xd8)
            throw new InvalidDataException("图像格式无效。");

        int index = 2;
        while (index + 3 < data.Length && data[index++] == 0xff)
        {
            byte marker = data[index++];
            while (marker == 0xff && index < data.Length) marker = data[index++];
            if (marker is 0xda or 0xd9 || index + 2 > data.Length) break;
            int size = BinaryPrimitives.ReadUInt16BigEndian(data[index..]);
            if (size < 2 || size > data.Length - index) break;
            if (marker is 0xc0 or 0xc1 or 0xc2 && size >= 8)
            {
                int height = BinaryPrimitives.ReadUInt16BigEndian(data[(index + 3)..]);
                int width = BinaryPrimitives.ReadUInt16BigEndian(data[(index + 5)..]);
                if (width > 0 && height > 0 && (long)width * height <= maxPixels) return;
                throw new InvalidDataException("图像尺寸超出范围。");
            }
            index += size;
        }
        throw new InvalidDataException("无法读取图像尺寸。");
    }

    public static string SavePhoto(CameraFrame frame, string? folder = null)
    {
        DateTime captured = DateTime.Now;
        var image = Decode(frame, 24_000_000);
        var converted = new FormatConvertedBitmap(image, PixelFormats.Bgr24, null, 0);
        int stride = checked(converted.PixelWidth * 3);
        byte[] pixels = new byte[checked(stride * converted.PixelHeight)];
        converted.CopyPixels(pixels, stride, 0);
        var clean = BitmapSource.Create(converted.PixelWidth, converted.PixelHeight,
            96, 96, PixelFormats.Bgr24, null, pixels, stride);
        var (manufacturer, model) = ComputerIdentity();
        var metadata = new BitmapMetadata("jpg")
        {
            CameraManufacturer = manufacturer,
            CameraModel = model,
            ApplicationName = "PC Camera",
            DateTaken = captured.ToString("G", CultureInfo.InvariantCulture)
        };
        var encoder = new JpegBitmapEncoder { QualityLevel = 95 };
        encoder.Frames.Add(BitmapFrame.Create(clean, null, metadata, null));

        folder ??= PhotoFolder;
        Directory.CreateDirectory(folder);
        string basename = captured.ToString("'PC_'yyyyMMdd_HHmmss_fff", CultureInfo.InvariantCulture);
        string output = Path.Combine(folder, basename + ".jpg");
        string temporary = Path.Combine(folder, $".{Guid.NewGuid():N}.tmp");
        try
        {
            using (var file = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                encoder.Save(file);
            File.Move(temporary, output);
        }
        finally { File.Delete(temporary); }
        return output;
    }

    internal static (string Manufacturer, string Model) ComputerIdentity()
    {
        using var bios = Registry.LocalMachine.OpenSubKey(@"HARDWARE\DESCRIPTION\System\BIOS");
        string? Read(string key)
        {
            var value = (bios?.GetValue(key) as string)?.Trim();
            return string.IsNullOrEmpty(value) || new[] { "System Product Name", "System Manufacturer", "Default string",
                "To Be Filled By O.E.M.", "All Series", "Not Specified" }.Contains(value, StringComparer.OrdinalIgnoreCase)
                ? null : value;
        }
        return (Read("SystemManufacturer") ?? Read("BaseBoardManufacturer") ?? "Windows PC",
            Read("SystemProductName") ?? Read("BaseBoardProduct") ?? "PC Camera");
    }

    public static byte[] VirtualFrame(BitmapSource image)
    {
        double scale = Math.Min((double)VirtualWidth / image.PixelWidth, (double)VirtualHeight / image.PixelHeight);
        double width = image.PixelWidth * scale;
        double height = image.PixelHeight * scale;
        var visual = new DrawingVisual();
        using (var context = visual.RenderOpen())
        {
            context.DrawRectangle(Brushes.Black, null, new Rect(0, 0, VirtualWidth, VirtualHeight));
            context.DrawImage(image, new Rect((VirtualWidth - width) / 2, (VirtualHeight - height) / 2, width, height));
        }
        var canvas = new RenderTargetBitmap(VirtualWidth, VirtualHeight, 96, 96, PixelFormats.Pbgra32);
        canvas.Render(visual);
        var buffer = new byte[VirtualWidth * VirtualHeight * 4];
        canvas.CopyPixels(buffer, VirtualWidth * 4, 0);
        return buffer;
    }
}
