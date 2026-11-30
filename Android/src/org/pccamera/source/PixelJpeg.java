package org.pccamera.source;

import java.io.ByteArrayOutputStream;

/** Copies the encoded image while removing ancillary JPEG segments before transmission. */
final class PixelJpeg {
    private PixelJpeg() { }

    static byte[] withoutMetadata(byte[] jpeg) {
        if (jpeg.length < 4 || (jpeg[0] & 255) != 255 || (jpeg[1] & 255) != 216) return null;
        ByteArrayOutputStream pixels = new ByteArrayOutputStream(jpeg.length);
        pixels.write(jpeg, 0, 2);
        int cursor = 2;
        boolean hasScan = false;
        while (cursor + 1 < jpeg.length) {
            int start = cursor;
            if ((jpeg[cursor++] & 255) != 255) return null;
            while (cursor < jpeg.length && (jpeg[cursor] & 255) == 255) cursor++;
            if (cursor == jpeg.length) return null;
            int marker = jpeg[cursor++] & 255;
            if (marker == 217) {
                if (!hasScan) return null;
                pixels.write(jpeg, start, cursor - start);
                return pixels.toByteArray();
            }
            if (marker < 192 || marker == 216 || (marker >= 208 && marker <= 215) || cursor + 1 >= jpeg.length)
                return null;
            int blockLength = (jpeg[cursor] & 255) * 256 + (jpeg[cursor + 1] & 255);
            if (blockLength < 2 || blockLength > jpeg.length - cursor) return null;
            int next = cursor + blockLength;
            boolean applicationSegment = marker >= 224 && marker <= 239;
            boolean adobeColorTransform = marker == 238 && blockLength == 14 &&
                jpeg[cursor + 2] == 'A' && jpeg[cursor + 3] == 'd' && jpeg[cursor + 4] == 'o' &&
                jpeg[cursor + 5] == 'b' && jpeg[cursor + 6] == 'e';
            if ((!applicationSegment && marker != 254) || adobeColorTransform)
                pixels.write(jpeg, start, next - start);
            cursor = next;
            if (marker == 218) {
                hasScan = true;
                int end = scanEnd(jpeg, cursor);
                if (end < 0) return null;
                pixels.write(jpeg, cursor, end - cursor);
                cursor = end;
            }
        }
        return null;
    }

    private static int scanEnd(byte[] jpeg, int start) {
        int cursor = start;
        while (cursor + 1 < jpeg.length) {
            if ((jpeg[cursor++] & 255) != 255) continue;
            int markerStart = cursor - 1;
            while (cursor < jpeg.length && (jpeg[cursor] & 255) == 255) cursor++;
            if (cursor >= jpeg.length) return -1;
            int marker = jpeg[cursor++] & 255;
            if (marker != 0 && (marker < 208 || marker > 215)) return markerStart;
        }
        return -1;
    }
}
