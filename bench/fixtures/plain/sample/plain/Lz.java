package sample.plain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Tight index arithmetic in long loops. */
final class Lz {
    private Lz() {}

    static byte[] pack(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = 0, lit = 0;
        while (i < in.length) {
            int bestLen = 0, bestOff = 0;
            for (int off = 1; off <= Math.min(i, 255); off++) {
                int n = 0;
                while (n < 127 && i + n < in.length && in[i + n] == in[i + n - off]) n++;
                if (n > bestLen) { bestLen = n; bestOff = off; }
            }
            if (bestLen >= 4) {
                flush(in, i, lit, out);
                lit = 0;
                out.write(0x80 | bestLen);
                out.write(bestOff);
                i += bestLen;
            } else {
                i++;
                if (++lit == 127) { flush(in, i, lit, out); lit = 0; }
            }
        }
        flush(in, i, lit, out);
        return out.toByteArray();
    }

    private static void flush(byte[] in, int end, int n, ByteArrayOutputStream out) {
        if (n == 0) return;
        out.write(n);
        out.write(in, end - n, n);
    }

    static byte[] unpack(byte[] in) {
        byte[] out = new byte[16];
        int o = 0;
        for (int i = 0; i < in.length; ) {
            int c = in[i++];
            int n = c & 0x7F;
            while (o + n > out.length) out = java.util.Arrays.copyOf(out, out.length << 1);
            if (c < 0) {
                int off = in[i++] & 0xFF;
                for (int k = 0; k < n; k++, o++) out[o] = out[o - off];
            } else {
                System.arraycopy(in, i, out, o, n);
                i += n;
                o += n;
            }
        }
        return java.util.Arrays.copyOf(out, o);
    }

    static int crc(byte[] b) {
        int c = -1;
        for (byte x : b) {
            c ^= x & 0xFF;
            for (int k = 0; k < 8; k++) c = (c & 1) != 0 ? c >>> 1 ^ 0xEDB88320 : c >>> 1;
        }
        return ~c;
    }

    static void test() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) sb.append("block_").append(i % 7).append(i % 5 == 0 ? ";stone;" : ";dirt;");
        byte[] raw = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] packed = pack(raw);
        Log.p("lz.size", raw.length + "," + packed.length + "," + crc(packed));
        Log.p("lz.back", new String(unpack(packed), StandardCharsets.UTF_8).contentEquals(sb));
    }
}
