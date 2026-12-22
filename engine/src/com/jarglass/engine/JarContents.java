package com.jarglass.engine;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** Whole archive read into memory (entry name -> bytes). Directories are skipped. */
public final class JarContents {
    public final String name;
    public final long size;
    public final LinkedHashMap<String, byte[]> entries = new LinkedHashMap<>();

    /** What had to be left out or put right while reading; shown to the user and written to the report. */
    public final List<String> notes = new ArrayList<>();

    // A few kilobytes can unpack to gigabytes. Real jars stay far below both limits.
    static final long MAX_ENTRY = 256L << 20;
    static final long MAX_TOTAL = Math.max(512L << 20, Runtime.getRuntime().maxMemory() / 2);

    /** How much may still be unpacked. A jar and everything nested inside it share one, or bombs could hide in the nesting. */
    static final class Room {
        private long keep = MAX_TOTAL;
        /** Also counts what was unpacked and thrown away: thousands of oversized entries must not cost hours. */
        private long work = MAX_TOTAL + 4 * MAX_ENTRY;

        long limit() { return Math.min(keep, work > 0 ? MAX_ENTRY : 1L << 20); }
        /** The contents are not needed any longer; what it took to unpack them still counts. */
        void release(JarContents jc) { for (byte[] b : jc.entries.values()) keep += b.length; }
        boolean exhausted() { return work < -(4L << 30); }
    }

    static final class TooBig extends IOException {
        TooBig(Room r) { super(r.keep < MAX_ENTRY ? "açılmış toplam boyut sınırı (" + (MAX_TOTAL >> 20) + " MB) doldu" : "açılınca sınırı aşıyor (zip bombası olabilir)"); }
    }

    private final Room room;

    boolean full() { return room.exhausted(); }

    /** Reads one entry without ever holding more than the limits allow. @param declared size the archive claims, or -1 */
    byte[] bounded(InputStream in, long declared) throws IOException {
        long limit = room.limit();
        if (declared > limit) throw new TooBig(room);
        List<byte[]> parts = new ArrayList<>();
        long size = 0;
        while (true) {
            byte[] part = in.readNBytes(1 << 16);
            size += part.length;
            room.work -= part.length;
            if (size > limit) throw new TooBig(room);
            parts.add(part);
            if (part.length < 1 << 16) break;
        }
        room.keep -= size;
        if (parts.size() == 1) return parts.get(0);
        byte[] all = new byte[(int) size];
        int at = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, all, at, p.length); at += p.length; }
        return all;
    }

    /** Entry name to use: a class with a hostile or unusable entry name is filed under the name written inside it. */
    static String usableName(String raw, byte[] data) {
        String n = normalize(raw);
        if (n != null || !ClassGuard.looksLikeClass(data)) return n;
        String real = ClassGuard.nameOf(data);
        return real == null ? null : normalize(real + ".class");
    }

    private static final int MAX_NOTES = 200;
    private int moreNotes;

    void note(String s) {
        if (notes.size() < MAX_NOTES) notes.add(s);
        else moreNotes++;
    }

    void skipped(String raw, Exception why) {
        note("Okunamayan girdi atlandı: " + shortName(raw) + " (" + (why.getMessage() == null ? why.getClass().getSimpleName() : why.getMessage()) + ")");
    }

    private void closeNotes() {
        if (moreNotes > 0) notes.add("… ve " + moreNotes + " benzer not daha");
        moreNotes = 0;
        if (room.exhausted()) notes.add("Kalan girdiler okunmadan bırakıldı: arşiv açılınca sınırları kat kat aşıyor (zip bombası olabilir)");
    }

    /** Names that were read from inside a class because its entry name was unusable: a real entry of that name goes first. */
    private final Set<String> guessed = new HashSet<>();

    /**
     * Of several entries with one name the JVM loads the last one, so that one counts here too, unless it is a decoy
     * that no JVM could load.
     */
    void put(String raw, byte[] data) {
        boolean direct = normalize(raw) != null;
        String n = usableName(raw, data);
        if (n == null) { if (!raw.endsWith("/")) note("Geçersiz adlı girdi yazılmadı: " + shortName(raw)); return; }
        if (!direct) note("Zararlı girdi adı düzeltildi: " + shortName(raw) + " → " + n);
        byte[] old = entries.get(n);
        if (old == null) {
            entries.put(n, data);
            if (!direct) guessed.add(n);
            return;
        }
        boolean same = Arrays.equals(old, data);
        boolean take = !same && direct && (!n.endsWith(".class") || ClassGuard.readable(data) != null);
        room.keep += take ? old.length : data.length;
        if (take) { entries.put(n, data); guessed.remove(n); }
        if (!same) note("Aynı adla birden çok girdi var, " + (take ? "Java'nın kullanacağı sonuncusu" : "okunabilir olan") + " alındı: " + shortName(n));
    }

    static String shortName(String s) {
        String c = s.replaceAll("\\p{Cntrl}", "?");
        return c.length() > 120 ? c.substring(0, 120) + "…" : c;
    }

    private JarContents(String name, long size, Room room) {
        this.name = name;
        this.size = size;
        this.room = room;
    }

    /** "Foo.class/": a file disguised as a directory. @return the real name, or null for an ordinary directory */
    static String disguised(String raw) {
        String stripped = raw.replaceAll("/+$", "");
        return stripped.substring(stripped.lastIndexOf('/') + 1).contains(".") ? stripped : null;
    }

    public static JarContents read(Path file) throws IOException { return read(file, new Room()); }

    static JarContents read(Path file, Room room) throws IOException {
        JarContents jc = new JarContents(file.getFileName().toString(), Files.size(file), room);
        Set<String> doubtful = new HashSet<>();
        if (LenientZip.endsInsideNestedJar(file)) return lenient(jc.name, Files.readAllBytes(file), room, null);
        try (ZipFile zf = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            int total = zf.size(), i = 0;
            Set<String> seen = new HashSet<>();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if ((++i & 255) == 0) Out.progress("read", i, total, null);
                if (room.exhausted()) break;
                String raw = e.getName();
                if (!seen.add(raw)) doubtful.add(raw); // which one ZipFile hands out for a repeated name is not promised
                String use = raw;
                if (e.isDirectory() && (e.getSize() == 0 || (use = disguised(raw)) == null)) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    jc.put(use, jc.bounded(in, e.getSize()));
                } catch (TooBig ex) {
                    jc.skipped(raw, ex);
                } catch (IOException | RuntimeException ex) {
                    doubtful.add(raw);
                }
            }
        } catch (IOException | RuntimeException zipFileFailed) {
            // protected jars corrupt the ZIP structure so java.util.zip refuses them
            if (jc.size > Integer.MAX_VALUE - 16) throw new IOException(jc.name + " okunamadı: yapısı bozuk ve 2 GB'tan büyük (" + zipFileFailed.getMessage() + ")");
            byte[] all = Files.readAllBytes(file);
            room.keep = Math.max(room.keep, MAX_TOTAL);
            try {
                return lenient(jc.name, all, room, null);
            } catch (IOException ignored) {
                return read(jc.name, all, room);
            }
        }
        doubtful.removeIf(raw -> { byte[] b = jc.entries.get(normalize(raw)); return b != null && (!raw.endsWith(".class") || ClassGuard.readable(b) != null); });
        if (!doubtful.isEmpty() && jc.size < Integer.MAX_VALUE - 16) LenientZip.read(Files.readAllBytes(file), jc, doubtful);
        jc.closeNotes();
        return jc;
    }

    private static JarContents lenient(String name, byte[] all, Room room, String why) throws IOException {
        JarContents lj = new JarContents(name, all.length, room);
        boolean truncated = LenientZip.read(all, lj, null);
        if (lj.entries.isEmpty()) throw new IOException("ZIP yapısı okunamadı");
        lj.notes.add(0, truncated ? "Dosya yarım: sonu eksik. Okunabilen " + lj.entries.size() + " girdi alındı, gerisi dosyada yok"
                : why != null ? why : "ZIP yapısı bozuk ya da koruma için bozulmuş; toleranslı okuyucu ile açıldı");
        lj.closeNotes();
        return lj;
    }

    public static JarContents read(String name, byte[] data) throws IOException { return read(name, data, new Room()); }

    static JarContents read(String name, byte[] data, Room room) throws IOException {
        long before = room.keep;
        JarContents jc = new JarContents(name, data.length, room);
        Exception trouble = null;
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(data))) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; ) {
                String raw = e.getName();
                if (e.isDirectory() && (raw = disguised(raw)) == null) continue;
                byte[] b = jc.bounded(zin, e.getSize());
                if (!e.isDirectory() || b.length > 0) jc.put(raw, b);
            }
        } catch (IOException | RuntimeException ex) {
            trouble = ex; // reading on in the stream would mean unpacking all of a bomb: go by the table of contents instead
        }
        if (trouble != null || jc.entries.size() < 2) {
            long used = room.keep;
            room.keep = before;
            try {
                JarContents whole = lenient(name, data, room, trouble instanceof TooBig ? "Bazı girdiler çok büyük, atlandı" : null);
                if (whole.entries.size() > jc.entries.size() || trouble != null && whole.entries.size() == jc.entries.size()) return whole;
            } catch (IOException ignored) {}
            room.keep = used;
            if (trouble != null) jc.note(name + ": arşiv beklenmedik şekilde bitti (" + trouble.getMessage() + ")");
        }
        if (jc.entries.isEmpty()) throw new IOException(name + " geçerli bir JAR/ZIP değil ya da boş");
        jc.closeNotes();
        return jc;
    }

    /** Normalizes an entry name, rejecting path traversal. */
    static String normalize(String n) {
        n = n.replace('\\', '/');
        while (n.startsWith("/")) n = n.substring(1);
        if (n.isEmpty() || n.endsWith("/")) return null;
        // anti-decompiler junk: absurdly long or control-character names that no class loader resolves
        if (n.length() > 512) return null;
        for (int i = 0; i < n.length(); i++) if (n.charAt(i) < 0x20) return null;
        StringBuilder sb = new StringBuilder();
        for (String seg : n.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) return null;
            if (sb.length() > 0) sb.append('/');
            sb.append(seg);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    public int countClasses() {
        int c = 0;
        for (String k : entries.keySet()) if (isClass(k)) c++;
        return c;
    }

    public static boolean isClass(String entry) {
        return entry.endsWith(".class") && !entry.startsWith("META-INF/versions/");
    }

    public static boolean isNestedJar(String entry) {
        String l = entry.toLowerCase(java.util.Locale.ROOT);
        if (!(l.endsWith(".jar") || l.endsWith(".litemod"))) return false;
        return l.startsWith("meta-inf/jars/") || l.startsWith("meta-inf/jarjar/")
                || l.startsWith("meta-inf/libraries/") || l.startsWith("meta-inf/nested/");
    }

    public Map<String, byte[]> map() {
        return entries;
    }
}
