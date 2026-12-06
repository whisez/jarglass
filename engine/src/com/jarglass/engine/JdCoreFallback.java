package com.jarglass.engine;

import org.jd.core.v1.ClassFileToJavaSourceDecompiler;
import org.jd.core.v1.api.loader.Loader;
import org.jd.core.v1.api.printer.Printer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Last decompiler of the repair chain: JD-Core (a different code base from Vineflower/CFR/Procyon, so it sometimes
 * structures what all three give up on). Each class runs with its own time limit.
 */
final class JdCoreFallback {
    private JdCoreFallback() {}

    private static final long PER_CLASS_MS = 20_000;

    /** @return "internal/Name.java" -> source for the given top-level classes */
    static Map<String, String> decompile(Path jar, Collection<String> names, List<Path> libs, int threads, long deadline) {
        Map<String, String> out = new ConcurrentHashMap<>();
        List<ZipFile> zips = new ArrayList<>();
        try {
            zips.add(new ZipFile(jar.toFile()));
            for (Path l : libs) try { zips.add(new ZipFile(l.toFile())); } catch (IOException ignored) {}
            Loader loader = new Loader() {
                @Override public boolean canLoad(String internalName) {
                    for (ZipFile z : zips) if (z.getEntry(internalName + ".class") != null) return true;
                    return false;
                }

                @Override public byte[] load(String internalName) {
                    for (ZipFile z : zips) {
                        ZipEntry e = z.getEntry(internalName + ".class");
                        if (e == null) continue;
                        try (InputStream in = z.getInputStream(e)) {
                            return in.readAllBytes();
                        } catch (IOException ignored) {}
                    }
                    return null;
                }
            };
            ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(threads, 8)), r -> {
                Thread t = new Thread(r, "jd-core");
                t.setDaemon(true);
                return t;
            });
            try {
                Map<String, Future<String>> jobs = new LinkedHashMap<>();
                for (String n : names) {
                    if (System.currentTimeMillis() >= deadline) break;
                    jobs.put(n, pool.submit(() -> {
                        TextPrinter p = new TextPrinter();
                        new ClassFileToJavaSourceDecompiler().decompile(loader, p, n);
                        return p.toString();
                    }));
                }
                for (Map.Entry<String, Future<String>> j : jobs.entrySet()) {
                    long left = Math.min(PER_CLASS_MS, deadline - System.currentTimeMillis());
                    if (left <= 0) { j.getValue().cancel(true); continue; }
                    try {
                        String src = j.getValue().get(left, TimeUnit.MILLISECONDS);
                        if (src != null && !src.isBlank()) out.put(j.getKey() + ".java", src);
                    } catch (Exception e) {
                        j.getValue().cancel(true);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        } catch (IOException ignored) {
        } finally {
            for (ZipFile z : zips) try { z.close(); } catch (IOException ignored) {}
        }
        return out;
    }

    /** Plain text output with 4-space indentation. */
    private static final class TextPrinter implements Printer {
        private final StringBuilder sb = new StringBuilder();
        private int indent;

        @Override public void start(int maxLineNumber, int majorVersion, int minorVersion) {}
        @Override public void end() {}
        @Override public void printText(String text) { sb.append(text); }
        @Override public void printNumericConstant(String constant) { sb.append(constant); }
        @Override public void printStringConstant(String constant, String ownerInternalName) { sb.append(constant); }
        @Override public void printKeyword(String keyword) { sb.append(keyword); }
        @Override public void printDeclaration(int type, String internalTypeName, String name, String descriptor) { sb.append(name); }
        @Override public void printReference(int type, String internalTypeName, String name, String descriptor, String ownerInternalName) { sb.append(name); }
        @Override public void indent() { indent++; }
        @Override public void unindent() { indent = Math.max(0, indent - 1); }
        @Override public void startLine(int lineNumber) { sb.append("    ".repeat(indent)); }
        @Override public void endLine() { sb.append('\n'); }
        @Override public void extraLine(int count) { sb.append("\n".repeat(Math.max(0, count))); }
        @Override public void startMarker(int type) {}
        @Override public void endMarker(int type) {}

        @Override public String toString() { return sb.toString(); }
    }
}
