package com.jarglass.engine;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * A forgiving ZIP reader for archives that protectors deliberately corrupt so that java.util.zip refuses them
 * while the JVM still runs them: wrong header sizes in the central directory, zeroed sizes/CRCs in local
 * headers, files disguised as directories ("Foo.class/"), extra data in the wrong places.
 * Sizes and offsets are taken from the central directory, names from the local header when they differ.
 */
final class LenientZip {
    private static final int LOCAL = 0x04034b50, CENTRAL = 0x02014b50, END = 0x06054b50, DESCRIPTOR = 0x08074b50;

    private final byte[] b;
    private final ByteBuffer buf;
    private final JarContents into;
    private final Set<String> only;
    /** Entries the table of contents names but that could not be read from where it points. */
    private final Set<String> failed = new HashSet<>();

    private LenientZip(byte[] b, JarContents into, Set<String> only) {
        this.b = b;
        this.buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        this.into = into;
        this.only = only;
    }

    /**
     * @param only entry names to read, or null for all of them
     * @return true when the end of the file, where the table of contents belongs, is missing
     */
    static boolean read(byte[] b, JarContents into, Set<String> only) {
        return new LenientZip(b, into, only).run();
    }

    private boolean run() {
        int eocd = -1;
        for (int i = b.length - 22; i >= Math.max(0, b.length - 65_557); i--) {
            if (buf.getInt(i) == END) { eocd = i; break; }
        }
        if (eocd >= 0 && at(0, LOCAL) && at(startOf(buf, eocd, 0), LOCAL) && nested(buf, eocd, 0, b.length)) eocd = -1;
        boolean table = eocd >= 0 && readTable(eocd);
        if (!table) scanLocalHeaders(only);
        else if (!failed.isEmpty()) {
            Set<String> wanted = new HashSet<>(failed);
            scanLocalHeaders(wanted);
        }
        for (String n : failed) into.note("Okunamayan girdi atlandı: " + JarContents.shortName(n));
        return eocd < 0;
    }

    /**
     * A file cut off behind a jar stored inside it ends with the table of contents of that inner jar, and every reader
     * takes the inner one for the whole. It shows in something following the end record and in an archive in front.
     * @param base position in the file of the first byte of the buffer
     */
    private static boolean nested(ByteBuffer tail, int eocd, long base, long fileSize) {
        return startOf(tail, eocd, base) > 0 && base + eocd + 22 + (tail.getShort(eocd + 20) & 0xffff) != fileSize;
    }

    /** Where the archive that this end record belongs to begins, if the record tells the truth. */
    private static long startOf(ByteBuffer tail, int eocd, long base) {
        return base + eocd - (tail.getInt(eocd + 12) & 0xffffffffL) - (tail.getInt(eocd + 16) & 0xffffffffL);
    }

    static boolean endsInsideNestedJar(Path file) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            long size = f.length();
            if (size < 30 || size > Integer.MAX_VALUE - 16 || Integer.reverseBytes(f.readInt()) != LOCAL) return false;
            byte[] t = new byte[(int) Math.min(size, 65_557)];
            f.seek(size - t.length);
            f.readFully(t);
            ByteBuffer tail = ByteBuffer.wrap(t).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = t.length - 22; i >= 0; i--) if (tail.getInt(i) == END) {
                if (!nested(tail, i, size - t.length, size)) return false;
                f.seek(startOf(tail, i, size - t.length));
                return Integer.reverseBytes(f.readInt()) == LOCAL; // otherwise the offsets are just wrong
            }
            return false;
        }
    }

    private boolean at(long p, int signature) {
        return p >= 0 && p + 4 <= b.length && buf.getInt((int) p) == signature;
    }

    private boolean readTable(int eocd) {
        long p = buf.getInt(eocd + 16) & 0xffffffffL;
        if (!at(p, CENTRAL)) p = eocd - (buf.getInt(eocd + 12) & 0xffffffffL); // something was put in front of the archive
        boolean any = false;
        // the number of entries in the end record may be a lie, so the signatures decide
        while (at(p, CENTRAL) && p + 46 <= b.length && !into.full()) {
            int c = (int) p;
            int method = buf.getShort(c + 10) & 0xffff;
            long csize = buf.getInt(c + 20) & 0xffffffffL, usize = buf.getInt(c + 24) & 0xffffffffL;
            int nameLen = buf.getShort(c + 28) & 0xffff, extraLen = buf.getShort(c + 30) & 0xffff, commentLen = buf.getShort(c + 32) & 0xffff;
            long local = buf.getInt(c + 42) & 0xffffffffL;
            String name = new String(b, c + 46, Math.min(nameLen, b.length - c - 46), StandardCharsets.UTF_8);
            // tolerate lying header sizes: the next record must start with a signature
            long next = p + 46 + nameLen + extraLen + commentLen;
            if (!at(next, CENTRAL) && next != eocd) {
                long end = Math.min(b.length - 4L, p + 46 + nameLen + 70_000);
                for (long s = p + 46 + nameLen; s <= end; s++) if (at(s, CENTRAL) || at(s, END)) { next = s; break; }
            }
            p = next;
            any = true;
            if (only != null && !only.contains(name)) continue;
            try {
                read(name, (int) Math.min(local, Integer.MAX_VALUE), method, csize, usize);
            } catch (JarContents.TooBig big) {
                into.skipped(name, big);
            } catch (IOException | RuntimeException e) {
                failed.add(name);
            }
        }
        return any;
    }

    private void read(String name, int local, int method, long csize, long usize) throws IOException {
        if (!at(local, LOCAL) || local + 30 > b.length) throw new IOException("yerel başlık yok");
        int start = local + 30 + (buf.getShort(local + 26) & 0xffff) + (buf.getShort(local + 28) & 0xffff);
        if (start > b.length) throw new EOFException();
        int len = (int) Math.min(csize, b.length - start);
        if (method == 0) put(name, into.bounded(new ByteArrayInputStream(b, start, len), len));
        else inflate(name, start, csize > 0 ? len : b.length - start);
    }

    /** @return number of compressed bytes the stream took */
    private long inflate(String name, int off, int len) throws IOException {
        Inflater inf = new Inflater(true);
        InputStream in = new InflaterInputStream(new ByteArrayInputStream(b, off, len), inf, 8192) {
            @Override public int read(byte[] d, int o, int l) throws IOException {
                try {
                    return super.read(d, o, l);
                } catch (EOFException cut) { // the file ends in the middle of this entry: what is there may still help
                    if (inf.getBytesWritten() == 0) throw cut;
                    into.note("Yarım girdi: " + JarContents.shortName(name));
                    return -1;
                }
            }
        };
        try {
            byte[] data = into.bounded(in, -1);
            put(name, data);
            return inf.getBytesRead();
        } finally {
            inf.end();
        }
    }

    /** Last resort: walk local headers and inflate each stream until it ends (sizes may be zero). */
    private void scanLocalHeaders(Set<String> wanted) {
        for (int i = 0; i + 30 <= b.length && !into.full(); i++) {
            if (buf.getInt(i) != LOCAL) continue;
            int method = buf.getShort(i + 8) & 0xffff;
            long csize = buf.getInt(i + 18) & 0xffffffffL;
            int nameLen = buf.getShort(i + 26) & 0xffff, extraLen = buf.getShort(i + 28) & 0xffff;
            long start = i + 30L + nameLen + extraLen;
            if (start > b.length) continue;
            String name = new String(b, i + 30, nameLen, StandardCharsets.UTF_8);
            if (wanted != null && !wanted.contains(name)) continue;
            long end = start;
            try {
                if (method == 0) {
                    end = Math.min(b.length, start + csize);
                    if (csize == 0 && (buf.getShort(i + 6) & 8) != 0) while (end < b.length && !signature(end)) end++; // the size only follows the data
                    put(name, into.bounded(new ByteArrayInputStream(b, (int) start, (int) (end - start)), end - start));
                } else end = start + inflate(name, (int) start, (int) (b.length - start));
                failed.remove(name);
            } catch (JarContents.TooBig big) {
                into.skipped(name, big);
                failed.remove(name);
                continue;
            } catch (IOException | RuntimeException e) {
                continue;
            }
            // Go on behind the data: a stored jar inside this one has headers of its own. A size that does not lead to
            // the next record is a lie that would hide what follows.
            if (end > i && (end == b.length || signature(end))) i = (int) end - 1;
        }
    }

    private boolean signature(long p) {
        return at(p, LOCAL) || at(p, CENTRAL) || at(p, DESCRIPTOR) || at(p, END);
    }

    private void put(String name, byte[] data) {
        String n = name;
        if (n.endsWith("/")) {
            if (data.length == 0 || (n = JarContents.disguised(n)) == null) return; // a real directory, maybe with junk data
        }
        if (!n.isEmpty()) into.put(n, data);
    }
}
