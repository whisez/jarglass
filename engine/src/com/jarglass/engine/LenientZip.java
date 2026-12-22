package com.jarglass.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.Inflater;

/**
 * A forgiving ZIP reader for archives that protectors deliberately corrupt so that java.util.zip refuses them
 * while the JVM still runs them: wrong header sizes in the central directory, zeroed sizes/CRCs in local
 * headers, files disguised as directories ("Foo.class/"), extra data in the wrong places.
 * Sizes and offsets are taken from the central directory, names from the local header when they differ.
 */
final class LenientZip {
    private LenientZip() {}

    /** @param truncated the end of the file, where the table of contents belongs, is missing */
    record Result(Map<String, byte[]> entries, boolean truncated) {}

    static Result read(byte[] b) throws IOException {
        long[] room = {JarContents.MAX_TOTAL};
        ByteBuffer buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        int eocd = -1;
        for (int i = b.length - 22; i >= Math.max(0, b.length - 65_557); i--) {
            if (buf.getInt(i) == 0x06054b50) { eocd = i; break; }
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (eocd >= 0) {
            int count = buf.getShort(eocd + 10) & 0xffff;
            long cdOff = buf.getInt(eocd + 16) & 0xffffffffL;
            int p = (int) cdOff;
            for (int n = 0; n < count && p + 46 <= b.length && buf.getInt(p) == 0x02014b50; n++) {
                int method = buf.getShort(p + 10) & 0xffff;
                long csize = buf.getInt(p + 20) & 0xffffffffL;
                long usize = buf.getInt(p + 24) & 0xffffffffL;
                int nameLen = buf.getShort(p + 28) & 0xffff;
                int extraLen = buf.getShort(p + 30) & 0xffff;
                int commentLen = buf.getShort(p + 32) & 0xffff;
                long local = buf.getInt(p + 42) & 0xffffffffL;
                String name = new String(b, p + 46, Math.min(nameLen, b.length - p - 46), StandardCharsets.UTF_8);
                // tolerate lying header sizes: the next record must start with a central directory signature
                int next = p + 46 + nameLen + extraLen + commentLen;
                if (next + 4 <= b.length && buf.getInt(next) != 0x02014b50 && n + 1 < count) {
                    int scan = b.length - 4;
                    for (int s = p + 46 + nameLen; s < Math.min(b.length - 4, p + 46 + nameLen + 70_000); s++)
                        if (buf.getInt(s) == 0x02014b50 || buf.getInt(s) == 0x06054b50) { scan = s; break; }
                    next = scan;
                }
                p = next;
                byte[] data = entry(b, buf, (int) local, method, csize, usize, room);
                put(out, name, data);
            }
        }
        if (out.isEmpty()) scanLocalHeaders(b, buf, out, room);
        if (out.isEmpty()) throw new IOException("ZIP yapısı okunamadı");
        return new Result(out, eocd < 0);
    }

    private static byte[] entry(byte[] b, ByteBuffer buf, int local, int method, long csize, long usize, long[] room) {
        if (local < 0 || local + 30 > b.length || buf.getInt(local) != 0x04034b50) return null;
        int start = local + 30 + (buf.getShort(local + 26) & 0xffff) + (buf.getShort(local + 28) & 0xffff);
        if (start > b.length) return null;
        int len = (int) Math.min(csize, b.length - start);
        try {
            if (method == 0) return java.util.Arrays.copyOfRange(b, start, start + len);
            return inflate(b, start, csize > 0 ? len : b.length - start, usize, room);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] inflate(byte[] b, int off, int len, long expected, long[] room) throws Exception {
        Inflater inf = new Inflater(true);
        inf.setInput(b, off, len);
        ByteArrayOutputStream out = new ByteArrayOutputStream(expected > 0 && expected < 64_000_000 ? (int) expected : 8192);
        byte[] tmp = new byte[16384];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(tmp);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                out.write(tmp, 0, n);
                if ((room[0] -= n) < 0 || out.size() > JarContents.MAX_ENTRY) throw new IOException("açılınca sınırı aşıyor");
            }
        } finally {
            inf.end();
        }
        return out.toByteArray();
    }

    /** Last resort: walk local headers and inflate each stream until it ends (sizes may be zero). */
    private static void scanLocalHeaders(byte[] b, ByteBuffer buf, Map<String, byte[]> out, long[] room) {
        for (int i = 0; i + 30 <= b.length; i++) {
            if (buf.getInt(i) != 0x04034b50) continue;
            int method = buf.getShort(i + 8) & 0xffff;
            int nameLen = buf.getShort(i + 26) & 0xffff, extraLen = buf.getShort(i + 28) & 0xffff;
            if (i + 30 + nameLen > b.length) break;
            String name = new String(b, i + 30, nameLen, StandardCharsets.UTF_8);
            int start = i + 30 + nameLen + extraLen;
            try {
                byte[] data = method == 8 ? inflate(b, start, b.length - start, 0, room)
                        : java.util.Arrays.copyOfRange(b, start, Math.min(b.length, start + (int) (buf.getInt(i + 18) & 0xffffffffL)));
                put(out, name, data);
            } catch (Exception ignored) {}
        }
    }

    private static void put(Map<String, byte[]> out, String name, byte[] data) {
        if (data == null) return;
        String n = name;
        // "Foo.class/" — a file dressed up as a directory
        if (n.endsWith("/") && data.length > 0) {
            String stripped = n.replaceAll("/+$", "");
            String last = stripped.substring(stripped.lastIndexOf('/') + 1);
            if (!last.contains(".")) return; // a real directory with junk data ("META-INF/")
            n = stripped;
        }
        if (n.endsWith("/") || n.isEmpty()) return;
        String norm = JarContents.usableName(n, data);
        if (norm != null) out.putIfAbsent(norm, data);
    }
}
