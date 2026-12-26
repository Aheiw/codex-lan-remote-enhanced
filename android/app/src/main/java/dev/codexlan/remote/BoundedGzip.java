package dev.codexlan.remote;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;

final class BoundedGzip {
    static byte[] inflate(byte[] data, int limit, String tooLarge) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(data), Math.min(8192, Math.max(512, data.length)))) {
            // ISIZE is an untrusted hint for the last member only. Always read through CRC and EOF.
            int hint = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(data.length - 4);
            byte[] plain = new byte[Math.min(limit, Math.min(1024 * 1024, Math.max(256, hint)))];
            int size = 0;
            while (true) {
                if (size == plain.length) {
                    int next = gzip.read();
                    if (next < 0) return plain;
                    if (size == limit) throw new IOException(tooLarge);
                    plain = Arrays.copyOf(plain, Math.min(limit, size * 2));
                    plain[size++] = (byte) next;
                } else {
                    int count = gzip.read(plain, size, plain.length - size);
                    if (count < 0) return Arrays.copyOf(plain, size);
                    size += count;
                }
            }
        }
    }
}
