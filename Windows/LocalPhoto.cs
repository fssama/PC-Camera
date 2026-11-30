using System.IO;
using System.Text;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace PcCamera;

internal sealed class LocalPhoto
{
    private readonly byte[] bytes;
    private readonly PhotoContainer container;
    private readonly PhotoExif exif;
    private readonly BitmapFrame source;
    public string FileName { get; }
    public string SourcePath { get; }
    public BitmapSource Image { get; }
    public string Computer { get; }
    public bool Credentials => container.HasCredentials;
    public bool CanCrop => !Credentials && !container.Animated;
    public string Extension => Credentials ? ".txt" : container.Png ? ".png" : ".jpg";
    public Int32Rect Entire => new(0, 0, Image.PixelWidth, Image.PixelHeight);

    private LocalPhoto(string path, byte[] data, PhotoContainer layout, BitmapFrame frame)
    {
        SourcePath = Path.GetFullPath(path);
        FileName = Path.GetFileName(path);
        bytes = data;
        container = layout;
        exif = new(layout.Tiff);
        source = frame;
        Image = Orient(frame, exif.Orientation);
        Image.Freeze();
        var (make, model) = ImagePipeline.ComputerIdentity();
        Computer = $"{make} / {model}";
    }

    public static LocalPhoto Open(string path)
    {
        using var input = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        if (input.Length > 192 * 1024 * 1024) throw new InvalidDataException("单张图片最大支持 192 MB。");
        byte[] data = new byte[(int)input.Length];
        input.ReadExactly(data);
        var layout = PhotoContainer.Read(data);
        using var stream = new MemoryStream(data, false);
        var decoder = BitmapDecoder.Create(stream, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnDemand);
        var header = decoder.Frames[0];
        if ((long)header.PixelWidth * header.PixelHeight > 100_000_000)
            throw new InvalidDataException("单张图片最大支持一亿像素。");
        stream.Position = 0;
        var frame = BitmapFrame.Create(stream, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
        frame.Freeze();
        return new LocalPhoto(path, data, layout, frame);
    }

    private static BitmapSource Orient(BitmapSource pixels, int orientation)
    {
        Matrix transform = orientation switch
        {
            2 => new(-1, 0, 0, 1, 0, 0),
            3 => new(-1, 0, 0, -1, 0, 0),
            4 => new(1, 0, 0, -1, 0, 0),
            5 => new(0, 1, 1, 0, 0, 0),
            6 => new(0, 1, -1, 0, 0, 0),
            7 => new(0, -1, -1, 0, 0, 0),
            8 => new(0, -1, 1, 0, 0, 0),
            _ => Matrix.Identity
        };
        return transform.IsIdentity ? pixels : new TransformedBitmap(pixels, new MatrixTransform(transform));
    }

    public void Save(string destination, Int32Rect keep)
    {
        string path = Path.GetFullPath(destination);
        if (string.Equals(path, SourcePath, StringComparison.OrdinalIgnoreCase))
            throw new IOException("请为副本选择另一个文件名。");
        if (keep.X < 0 || keep.Y < 0 || keep.Width < 1 || keep.Height < 1 ||
            (long)keep.X + keep.Width > Image.PixelWidth || (long)keep.Y + keep.Height > Image.PixelHeight)
            throw new ArgumentException("选区超出了图片范围。");
        bool cropped = keep != Entire;
        if (cropped && !CanCrop) throw new InvalidOperationException("此文件只支持保存设备信息。");
        string temp = Path.Combine(Path.GetDirectoryName(path)!, $".{Guid.NewGuid():N}.tmp");
        try
        {
            using (var output = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                if (Credentials)
                {
                    string record = $"照片　{FileName}\r\n处理电脑　{Computer}\r\n记录工具　PC Camera\r\n";
                    output.Write(Encoding.UTF8.GetBytes(record));
                }
                else
                {
                    byte[] pixels = cropped ? EncodeCrop(keep) : bytes;
                    var layout = cropped ? PhotoContainer.Read(pixels) : container;
                    byte[] metadata = exif.WithHost(Computer, keep.Width, keep.Height, cropped);
                    layout.Write(output, pixels, metadata);
                }
            }
            File.Move(temp, path, true);
        }
        finally { File.Delete(temp); }
    }

    private byte[] EncodeCrop(Int32Rect keep)
    {
        var crop = new CroppedBitmap(Image, keep);
        var encoder = container.Png ? (BitmapEncoder)new PngBitmapEncoder() : new JpegBitmapEncoder { QualityLevel = 95 };
        var metadata = source.Metadata as BitmapMetadata;
        encoder.Frames.Add(BitmapFrame.Create(crop, null, metadata?.Clone(), source.ColorContexts));
        using var output = new MemoryStream();
        encoder.Save(output);
        return output.ToArray();
    }
}
