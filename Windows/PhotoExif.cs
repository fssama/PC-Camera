using System.Buffers.Binary;
using System.IO;
using System.Text;

namespace PcCamera;

// Append replacement directories. Existing values (including maker-note offsets)
// keep their original positions. The original camera Make/Model entries stay intact.
internal sealed class PhotoExif
{
    private readonly byte[] source;
    private readonly bool little;
    private readonly SortedDictionary<ushort, byte[]> root;
    private readonly uint nextDirectory;

    public PhotoExif(byte[] tiff)
    {
        source = tiff.Length == 0 ? [73, 73, 42, 0, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0] : tiff;
        little = source.AsSpan().StartsWith("II"u8);
        if (source.Length < 8 || (!little && !source.AsSpan().StartsWith("MM"u8)) || U16(source.AsSpan(2)) != 42)
            throw new InvalidDataException("EXIF 数据无法读取。");
        root = ReadDirectory(U32(source.AsSpan(4)), out nextDirectory);
    }

    public int Orientation => root.TryGetValue(274, out var entry) &&
        U16(entry.AsSpan(2)) == 3 && U32(entry.AsSpan(4)) == 1 ? U16(entry.AsSpan(8)) : 1;

    private SortedDictionary<ushort, byte[]> ReadDirectory(uint offset, out uint next)
    {
        if (offset < 8 || offset > source.Length - 2) throw new InvalidDataException("EXIF 目录位置无效。");
        int at = (int)offset;
        int count = U16(source.AsSpan(at));
        if (at + 2L + count * 12 + 4 > source.Length) throw new InvalidDataException("EXIF 目录不完整。");
        var entries = new SortedDictionary<ushort, byte[]>();
        for (int i = 0; i < count; i++)
        {
            var entry = source.AsSpan(at + 2 + 12 * i, 12);
            entries.Add(U16(entry), entry.ToArray());
        }
        next = U32(source.AsSpan(at + 2 + 12 * count));
        return entries;
    }

    public byte[] WithHost(string host, int width, int height, bool cropped)
    {
        byte[] name = Encoding.ASCII.GetBytes(host + "\0");
        if (!cropped && root.TryGetValue(316, out var old) && U16(old.AsSpan(2)) == 2 &&
            U32(old.AsSpan(4)) == name.Length && name.Length > 4)
        {
            uint start = U32(old.AsSpan(8));
            if (start <= source.Length - name.Length && source.AsSpan((int)start, name.Length).SequenceEqual(name))
                return source;
        }
        using var stream = new MemoryStream();
        stream.Write(source);
        if ((stream.Position & 1) != 0) stream.WriteByte(0);
        var entries = new SortedDictionary<ushort, byte[]>(root);
        var hostEntry = Entry(316, 2, (uint)name.Length, (uint)stream.Position);
        if (name.Length <= 4) { hostEntry.AsSpan(8).Clear(); name.CopyTo(hostEntry, 8); }
        else stream.Write(name);
        entries[316] = hostEntry;
        if (cropped)
        {
            entries[274] = Entry(274, 3, 1, 1);
            if (entries.ContainsKey(256)) entries[256] = Entry(256, 4, 1, (uint)width);
            if (entries.ContainsKey(257)) entries[257] = Entry(257, 4, 1, (uint)height);
            if (entries.TryGetValue(34665, out var pointer))
            {
                var sub = ReadDirectory(U32(pointer.AsSpan(8)), out uint next);
                sub[40962] = Entry(40962, 4, 1, (uint)width);
                sub[40963] = Entry(40963, 4, 1, (uint)height);
                entries[34665] = Entry(34665, 4, 1, WriteDirectory(stream, sub, next));
            }
        }
        uint first = WriteDirectory(stream, entries, cropped ? 0 : nextDirectory);
        byte[] result = stream.ToArray();
        Put32(result.AsSpan(4), first);
        return result;
    }

    private byte[] Entry(ushort tag, ushort type, uint count, uint value)
    {
        byte[] entry = new byte[12];
        Put16(entry, tag);
        Put16(entry.AsSpan(2), type);
        Put32(entry.AsSpan(4), count);
        if (type == 3) Put16(entry.AsSpan(8), (ushort)value);
        else Put32(entry.AsSpan(8), value);
        return entry;
    }

    private uint WriteDirectory(MemoryStream stream, SortedDictionary<ushort, byte[]> entries, uint next)
    {
        if ((stream.Position & 1) != 0) stream.WriteByte(0);
        uint start = (uint)stream.Position;
        Span<byte> word = stackalloc byte[4];
        Put16(word, checked((ushort)entries.Count));
        stream.Write(word[..2]);
        foreach (var entry in entries.Values) stream.Write(entry);
        Put32(word, next);
        stream.Write(word);
        return start;
    }

    private ushort U16(ReadOnlySpan<byte> v) => little ? BinaryPrimitives.ReadUInt16LittleEndian(v) : BinaryPrimitives.ReadUInt16BigEndian(v);
    private uint U32(ReadOnlySpan<byte> v) => little ? BinaryPrimitives.ReadUInt32LittleEndian(v) : BinaryPrimitives.ReadUInt32BigEndian(v);
    private void Put16(Span<byte> v, ushort n)
    {
        if (little) BinaryPrimitives.WriteUInt16LittleEndian(v, n);
        else BinaryPrimitives.WriteUInt16BigEndian(v, n);
    }
    private void Put32(Span<byte> v, uint n)
    {
        if (little) BinaryPrimitives.WriteUInt32LittleEndian(v, n);
        else BinaryPrimitives.WriteUInt32BigEndian(v, n);
    }
}
