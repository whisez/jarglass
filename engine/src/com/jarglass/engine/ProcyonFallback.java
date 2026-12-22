package com.jarglass.engine;

import com.strobel.assembler.metadata.ClasspathTypeLoader;
import com.strobel.assembler.metadata.CompositeTypeLoader;
import com.strobel.assembler.metadata.ITypeLoader;
import com.strobel.assembler.metadata.JarTypeLoader;
import com.strobel.decompiler.Decompiler;
import com.strobel.decompiler.DecompilerSettings;
import com.strobel.decompiler.PlainTextOutput;

import java.io.StringWriter;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarFile;

/**
 * Third-opinion decompiler (Procyon) used as a last-resort donor for failed methods. Classes are decompiled
 * in parallel; a class that takes longer than {@link #PER_CLASS_SECONDS} is abandoned so one pathological
 * method can never stall the whole job.
 */
public final class ProcyonFallback {
    private ProcyonFallback() {}

    static final int PER_CLASS_SECONDS = 30;

    /** @return entry path (com/foo/Bar.java) -> source */
    public static Map<String, String> decompile(Path jar, Collection<String> internalNames, List<Path> libs,
                                                int threads, long deadline) {
        Map<String, String> out = new ConcurrentHashMap<>();
        stream(jar, internalNames, libs, threads, deadline, n -> true, out::put);
        return out;
    }

    /** @param wanted asked right before a class is started. @param sink gets each source as soon as it is there */
    static void stream(Path jar, Collection<String> internalNames, List<Path> libs, int threads, long deadline,
                       java.util.function.Predicate<String> wanted, java.util.function.BiConsumer<String, String> sink) {
        if (internalNames.isEmpty()) return;
        // Procyon names locals after their type/field with leading underscores dropped: "_36 x" becomes "36", which is
        // not Java. Decompile a copy where such names carry a marker prefix and undo it in the text afterwards.
        Path marked = jar.resolveSibling(jar.getFileName() + "."
                + Long.toHexString(System.nanoTime()) + "-" + Integer.toHexString(System.identityHashCode(internalNames))
                + ".procyon.jar");
        try {
            if (markDigitNames(jar, marked)) {
                List<String> names = new ArrayList<>();
                for (String n : internalNames) names.add(markClass(n));
                decompile0(marked, names, libs, threads, deadline, n -> wanted.test(unmarkClass(n)),
                        (file, src) -> sink.accept(unmarkClass(file.substring(0, file.length() - 5)) + ".java", unmarkText(src)));
                return;
            }
        } catch (Exception ignored) {
            // fall back to the plain jar
        } finally {
            try { java.nio.file.Files.deleteIfExists(marked); } catch (Exception ignored) {}
        }
        decompile0(jar, internalNames, libs, threads, deadline, wanted, sink);
    }

    private static final String CLS = "Jgc", MEM = "jgm";
    private static final java.util.regex.Pattern DIGIT_NAME = java.util.regex.Pattern.compile("_\\d[\\w$]*");

    static String markClass(String internal) {
        int slash = internal.lastIndexOf('/');
        String[] parts = internal.substring(slash + 1).split("\\$", -1);
        StringBuilder b = new StringBuilder(internal.substring(0, slash + 1));
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) b.append('$');
            b.append(DIGIT_NAME.matcher(parts[i]).matches() ? CLS + parts[i] : parts[i]);
        }
        return b.toString();
    }

    static String unmarkClass(String internal) {
        return internal.replace(CLS + "_", "_");
    }

    /** Types/members back to "_36"; locals Procyon derived from them ("jgc_36") become "v_36". */
    static String unmarkText(String src) {
        return src.replaceAll("\\b" + CLS + "_(?=\\d)", "_").replaceAll("\\b" + MEM + "_(?=\\d)", "_").replaceAll("\\b" + CLS.toLowerCase(Locale.ROOT) + "_(?=\\d)", "v_");
    }

    private static boolean markDigitNames(Path jar, Path out) throws java.io.IOException {
        org.objectweb.asm.commons.Remapper r = new org.objectweb.asm.commons.Remapper(org.objectweb.asm.Opcodes.ASM9) {
            @Override public String map(String internalName) {
                return markClass(internalName);
            }

            @Override public String mapFieldName(String owner, String name, String descriptor) {
                return DIGIT_NAME.matcher(name).matches() ? MEM + name : name;
            }
        };
        // most jars have no such class: do not rewrite all of them only to find that out
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
            if (zf.stream().map(java.util.zip.ZipEntry::getName).noneMatch(n -> n.endsWith(".class") && !markClass(n.substring(0, n.length() - 6)).equals(n.substring(0, n.length() - 6)))) return false;
        }
        boolean any = false;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile());
             java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(out))) {
            for (Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) continue;
                byte[] b;
                try (java.io.InputStream in = zf.getInputStream(e)) {
                    b = in.readAllBytes();
                }
                String name = e.getName().substring(0, e.getName().length() - 6);
                String m = markClass(name);
                if (!m.equals(name)) any = true;
                try {
                    org.objectweb.asm.ClassReader cr = new org.objectweb.asm.ClassReader(b);
                    org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
                    cr.accept(new org.objectweb.asm.commons.ClassRemapper(cw, r), 0);
                    b = cw.toByteArray();
                } catch (Throwable t) {
                    // keep the class as is
                }
                zos.putNextEntry(new java.util.zip.ZipEntry(m + ".class"));
                zos.write(b);
                zos.closeEntry();
            }
        }
        return any;
    }

    private static void decompile0(Path jar, Collection<String> internalNames, List<Path> libs,
                                                  int threads, long deadline, java.util.function.Predicate<String> wanted, java.util.function.BiConsumer<String, String> sink) {
        List<JarFile> open = Collections.synchronizedList(new ArrayList<>());
        ThreadLocal<DecompilerSettings> settings = ThreadLocal.withInitial(() -> {
            try {
                List<ITypeLoader> loaders = new ArrayList<>();
                JarFile main = new JarFile(jar.toFile());
                open.add(main);
                loaders.add(new JarTypeLoader(main));
                for (Path l : libs) {
                    JarFile jf = new JarFile(l.toFile());
                    open.add(jf);
                    loaders.add(new JarTypeLoader(jf));
                }
                loaders.add(new ClasspathTypeLoader());
                DecompilerSettings s = DecompilerSettings.javaDefaults();
                s.setTypeLoader(new CompositeTypeLoader(loaders.toArray(new ITypeLoader[0])));
                s.setForceExplicitImports(true);
                s.setShowSyntheticMembers(false);
                s.setSimplifyMemberReferences(true);
                s.setUnicodeOutputEnabled(true);
                return s;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "procyon");
            t.setDaemon(true);
            return t;
        });
        ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "procyon-watchdog");
            t.setDaemon(true);
            return t;
        });
        Semaphore permits = new Semaphore(Math.max(1, threads));
        AtomicInteger done = new AtomicInteger();
        AtomicInteger timeouts = new AtomicInteger();
        int total = internalNames.size();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (String name : internalNames) {
                if (System.currentTimeMillis() > deadline) break;
                permits.acquire();
                AtomicBoolean released = new AtomicBoolean();
                Runnable release = () -> {
                    if (released.compareAndSet(false, true)) permits.release();
                };
                Future<?> f = pool.submit(() -> {
                    try {
                        if (!wanted.test(name)) return;
                        StringWriter sw = new StringWriter();
                        Decompiler.decompile(name, new PlainTextOutput(sw), settings.get());
                        String src = sw.toString().replaceFirst("^//\\s*\\n// Decompiled by Procyon[^\\n]*\\n//\\s*\\n\\n?", "");
                        if (!released.get()) sink.accept(name + ".java", src);
                    } catch (Throwable ignored) {
                        // Procyon could not handle this class at all
                    } finally {
                        release.run();
                        Out.repair(2, done.incrementAndGet(), total, "Procyon");
                    }
                });
                futures.add(f);
                watchdog.schedule(() -> {
                    if (!f.isDone()) {
                        // give the slot to the next class; the stuck worker is a daemon and is abandoned
                        f.cancel(true);
                        timeouts.incrementAndGet();
                        release.run();
                    }
                }, PER_CLASS_SECONDS, TimeUnit.SECONDS);
            }
            for (Future<?> f : futures) {
                try {
                    f.get(Math.max(1, Math.min(PER_CLASS_SECONDS * 1000L + 500, deadline - System.currentTimeMillis() + 1000)), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception ignored) {
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            watchdog.shutdownNow();
            pool.shutdownNow();
            synchronized (open) {
                for (JarFile jf : open) try { jf.close(); } catch (Exception ignored) {}
            }
        }
        if (timeouts.get() > 0) Out.warn("Procyon: " + timeouts.get() + " sınıf " + PER_CLASS_SECONDS + " sn içinde bitmedi, atlandı");
    }
}
