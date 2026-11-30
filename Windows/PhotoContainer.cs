using System.Buffers.Binary;
using System.IO;

namespace PcCamera;

// Change the metadata segment without running image samples through a codec.
internal sealed record PhotoContainer(bool Png, int Position, int SegmentLength, byte[] Tiff, bool HasCredentials, bool Animated)
{
    public static PhotoContainer Read(byte[] bytes)
    {
        ReadOnlySpan<byte> data = bytes;
        if (data.StartsWith(new byte[] {137, 80, 78, 71, 13, 10, 26, 10})) return ReadPng(data);
        if (!data.StartsWith(new byte[] {255, 216})) throw new InvalidDataException("请选择 JPEG 或 PNG 照片。");
        int position = 2, length = 0;
        byte[] tiff = [];
        bool credentials = false;
        int index = 2;
        while (index + 1 < data.Length)
        {
            int start = index;
            if (data[index++] != 255) break;
            while (index < data.Length && data[index] == 255) index++;
            if (index >= data.Length) break;
            int code = data[index++];
            if (code == 218) return new(false, position, length, tiff, credentials, false);
            if (code == 217 || index > data.Length - 2) break;
            if (code is 1 or >= 208 and <= 215) continue;
            int size = BinaryPrimitives.ReadUInt16BigEndian(data[index..]);
            if (size < 2 || size > data.Length - index) break;
            var body = data.Slice(index + 2, size - 2);
            if (start == 2 && code == 224) position = index + size;
            if (code == 225 && body.StartsWith("Exif\0\0"u8))
            {
                if (length != 0) throw new InvalidDataException("此照片含有多个 EXIF 区段。");
                tiff = body[6..].ToArray();
                position = start;
                length = index + size - start;
            }
            if (code == 235 && body.StartsWith("JP"u8) && body.IndexOf("c2pa"u8) >= 0)
                credentials = true;
            index += size;
        }
        throw new InvalidDataException("JPEG 文件结构不完整。");
    }

    private static PhotoContainer ReadPng(ReadOnlySpan<byte> data)
    {
        int position = -1, length = 0;
        bool credentials = false, animated = false;
        byte[] tiff = [];
        for (int i = 8; i <= data.Length - 12;)
        {
            uint n = BinaryPrimitives.ReadUInt32BigEndian(data[i..]);
            if (n > data.Length - i - 12) break;
            var type = data.Slice(i + 4, 4);
            if (type.SequenceEqual("IDAT"u8) && position < 0) position = i;
            if (type.SequenceEqual("caBX"u8)) credentials = true;
            if (type.SequenceEqual("acTL"u8)) animated = true;
            if (type.SequenceEqual("eXIf"u8))
            {
                if (length != 0) throw new InvalidDataException("此照片含有多个 EXIF 区段。");
                position = i;
                length = (int)n + 12;
                tiff = data.Slice(i + 8, (int)n).ToArray();
            }
            if (type.SequenceEqual("IEND"u8) && position >= 0)
                return new(true, position, length, tiff, credentials, animated);
            i += (int)n + 12;
        }
        throw new InvalidDataException("PNG 文件结构不完整。");
    }

    public void Write(Stream output, byte[] original, byte[] metadata)
    {
        output.Write(original.AsSpan(0, Position));
        if (Png)
        {
            Span<byte> word = stackalloc byte[4];
            BinaryPrimitives.WriteInt32BigEndian(word, metadata.Length);
            output.Write(word);
            output.Write("eXIf"u8);
            output.Write(metadata);
            uint crc = UpdateCrc(uint.MaxValue, "eXIf"u8);
            BinaryPrimitives.WriteUInt32BigEndian(word, ~UpdateCrc(crc, metadata));
            output.Write(word);
        }
        else
        {
            if (metadata.Length > 65527) throw new InvalidDataException("此照片的 EXIF 已超过 JPEG 单段容量。");
            Span<byte> header = stackalloc byte[] {255, 225, 0, 0};
            BinaryPrimitives.WriteUInt16BigEndian(header[2..], (ushort)(metadata.Length + 8));
            output.Write(header);
            output.Write("Exif\0\0"u8);
            output.Write(metadata);
        }
        output.Write(original.AsSpan(Position + SegmentLength));
    }

    private static uint UpdateCrc(uint crc, ReadOnlySpan<byte> data)
    {
        foreach (byte b in data)
        {
            crc ^= b;
            for (int bit = 0; bit < 8; bit++) crc = (crc >> 1) ^ ((crc & 1) == 0 ? 0u : 0xedb88320u);
        }
        return crc;
    }
}
