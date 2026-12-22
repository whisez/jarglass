package com.jarglass.engine;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** Whole archive read into memory (entry name -> bytes). Directories are skipped. */
public final class JarContents {
    public final String name;
    public final long size;
    public final LinkedHashMap<String, byte[]> entries = new LinkedHashMap<>();

    /** What had to be left out or put right while reading; shown to the user and written to the report. */
    public final java.util.List<String> notes = new java.util.ArrayList<>();

    // A few kilobytes can unpack to gigabytes. Real jars stay far below both limits.
    static final long MAX_ENTRY = 256L << 20;
    static final long MAX_TOTAL = Math.max(512L << 20, Runtime.getRuntime().maxMemory() / 2);
    private long unpacked;

    /** Reads one entry without ever holding more than the limits allow. */
    private byte[] bounded(InputStream in) throws IOException {
        long left = Math.min(MAX_ENTRY, MAX_TOTAL - unpacked);
        byte[] b = in.readNBytes((int) Math.min(left + 1, Integer.MAX_VALUE - 16));
        if (b.length > left) throw new IOException("açılınca sınırı aşıyor (zip bombası olabilir)");
        unpacked += b.length;
        return b;
    }

    /** Entry name to use: a class with a hostile or unusable entry name is filed under the name written inside it. */
    static String usableName(String raw, byte[] data) {
        String n = normalize(raw);
        if (n != null || !ClassGuard.looksLikeClass(data)) return n;
        String real = ClassGuard.nameOf(data);
        return real == null ? null : normalize(real + ".class");
    }

    private void put(String raw, byte[] data) {
        String n = usableName(raw, data);
        if (n == null) { if (!raw.endsWith("/")) notes.add("Geçersiz adlı girdi yazılmadı: " + shortName(raw)); return; }
        if (!n.equals(raw.replace('\\', '/')) && normalize(raw) == null) notes.add("Zararlı girdi adı düzeltildi: " + shortName(raw) + " → " + n);
        entries.putIfAbsent(n, data);
    }

    private static String shortName(String s) {
        String c = s.replaceAll("\\p{Cntrl}", "?");
        return c.length() > 120 ? c.substring(0, 120) + "…" : c;
    }

    private JarContents(String name, long size) {
        this.name = name;
        this.size = size;
    }

    public static JarContents read(Path file) throws IOException {
        JarContents jc = new JarContents(file.getFileName().toString(), Files.size(file));
        try (ZipFile zf = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            int total = zf.size(), i = 0;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if ((++i & 255) == 0) Out.progress("read", i, total, null);
                String raw = e.getName();
                if (e.isDirectory()) {
                    // "Foo.class/": a file disguised as a directory
                    String stripped = raw.replaceAll("/+$", "");
                    if (e.getSize() == 0 || !stripped.substring(stripped.lastIndexOf('/') + 1).contains(".")) continue;
                    raw = stripped;
                }
                String n = normalize(raw);
                if (n != null && jc.entries.containsKey(n)) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    jc.put(raw, jc.bounded(in));
                } catch (Exception ex) {
                    jc.notes.add("Okunamayan girdi atlandı: " + shortName(raw) + " (" + ex.getMessage() + ")");
                }
            }
            return jc;
        } catch (IOException zipFileFailed) {
            // protected jars corrupt the ZIP structure so java.util.zip refuses them
            byte[] all = Files.readAllBytes(file);
            try {
                return lenient(jc.name, all);
            } catch (IOException ignored) {
                return read(jc.name, all);
            }
        }
    }

    private static JarContents lenient(String name, byte[] all) throws IOException {
        JarContents lj = new JarContents(name, all.length);
        LenientZip.Result r = LenientZip.read(all);
        lj.entries.putAll(r.entries());
        lj.notes.add(r.truncated() ? "Dosya yarım: sonu eksik. Okunabilen " + lj.entries.size() + " girdi alındı, gerisi dosyada yok"
                : "ZIP yapısı bozuk ya da koruma için bozulmuş; toleranslı okuyucu ile açıldı");
        return lj;
    }

    public static JarContents read(String name, byte[] data) throws IOException {
        JarContents jc = new JarContents(name, data.length);
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while (true) {
                try {
                    e = zin.getNextEntry();
                } catch (Exception ex) {
                    try {
                        JarContents whole = lenient(name, data);
                        if (whole.entries.size() > jc.entries.size()) return whole;
                    } catch (IOException ignored) {}
                    jc.notes.add(name + ": arşiv beklenmedik şekilde bitti (" + ex.getMessage() + ")");
                    break;
                }
                if (e == null) break;
                if (e.isDirectory()) continue;
                String n = normalize(e.getName());
                if (n != null && jc.entries.containsKey(n)) continue;
                try {
                    jc.put(e.getName(), jc.bounded(zin));
                } catch (Exception ex) {
                    jc.notes.add("Okunamayan girdi atlandı: " + shortName(e.getName()) + " (" + ex.getMessage() + ")");
                    if (jc.unpacked >= MAX_TOTAL - MAX_ENTRY / 4) break;
                }
            }
        }
        if (jc.entries.isEmpty() || jc.entries.size() < 2) {
            try {
                Map<String, byte[]> lenient = LenientZip.read(data).entries();
                if (lenient.size() > jc.entries.size()) {
                    jc.entries.clear();
                    jc.entries.putAll(lenient);
                }
            } catch (IOException ignored) {}
        }
        if (jc.entries.isEmpty()) throw new IOException(name + " geçerli bir JAR/ZIP değil ya da boş");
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
