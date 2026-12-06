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
                if (n == null || jc.entries.containsKey(n)) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    jc.entries.put(n, in.readAllBytes());
                } catch (Exception ex) {
                    Out.warn("Okunamayan girdi atlandı: " + n + " (" + ex.getMessage() + ")");
                }
            }
            return jc;
        } catch (IOException zipFileFailed) {
            // protected jars corrupt the ZIP structure so java.util.zip refuses them
            byte[] all = Files.readAllBytes(file);
            try {
                JarContents lj = new JarContents(jc.name, all.length);
                lj.entries.putAll(LenientZip.read(all));
                Out.warn("ZIP yapısı kasıtlı olarak bozulmuş (koruma); toleranslı okuyucu ile açıldı");
                return lj;
            } catch (IOException ignored) {
                return read(jc.name, all);
            }
        }
    }

    public static JarContents read(String name, byte[] data) throws IOException {
        JarContents jc = new JarContents(name, data.length);
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while (true) {
                try {
                    e = zin.getNextEntry();
                } catch (Exception ex) {
                    Out.warn(name + ": arşiv beklenmedik şekilde bitti (" + ex.getMessage() + ")");
                    break;
                }
                if (e == null) break;
                if (e.isDirectory()) continue;
                String n = normalize(e.getName());
                if (n == null || jc.entries.containsKey(n)) continue;
                try {
                    jc.entries.put(n, zin.readAllBytes());
                } catch (Exception ex) {
                    Out.warn("Okunamayan girdi atlandı: " + n);
                }
            }
        }
        if (jc.entries.isEmpty() || jc.entries.size() < 2) {
            try {
                Map<String, byte[]> lenient = LenientZip.read(data);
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
