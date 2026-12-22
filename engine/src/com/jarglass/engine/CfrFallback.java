package com.jarglass.engine;

import org.benf.cfr.reader.api.CfrDriver;
import org.benf.cfr.reader.api.OutputSinkFactory;
import org.benf.cfr.reader.api.SinkReturns;

import java.io.File;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Second-opinion decompiler for classes Vineflower could not fully handle. */
public final class CfrFallback {
    private CfrFallback() {}

    /** A class that keeps CFR busy for longer than this is given up. */
    static final int PER_CLASS_SECONDS = 45;

    /** Classes one CFR driver works through one after the other, and when it last finished one. */
    private static final class Chunk {
        final List<String> names;
        volatile long beat;
        volatile boolean cancelled;
        java.util.concurrent.Future<?> future;
        final Map<String, String> out = Collections.synchronizedMap(new LinkedHashMap<>());
        Chunk(List<String> names) { this.names = names; }
    }

    /**
     * Runs CFR on many classes using several independent drivers in parallel (chunks of classes), reporting
     * progress as donor #1 and stopping after the deadline. A chunk that hangs is cancelled and its unfinished
     * classes are tried one by one, so only the class that really hangs is lost.
     */
    public static Map<String, String> decompileParallel(Path jar, Collection<String> internalNames, List<Path> libs,
                                                        int threads, long deadline) {
        return decompileParallel(internalNames, threads, deadline, PER_CLASS_SECONDS * 1000L, (names, sink) -> decompile(jar, names, libs, sink));
    }

    static void stream(Path jar, Collection<String> internalNames, List<Path> libs, int threads, long deadline, java.util.function.BiConsumer<String, String> sink) {
        decompileParallel(internalNames, threads, deadline, PER_CLASS_SECONDS * 1000L, (names, out) -> decompile(jar, names, libs, (n, src) -> { out.accept(n, src); sink.accept(n, src); }));
    }

    interface Driver { void run(Collection<String> names, java.util.function.BiConsumer<String, String> sink); }

    static Map<String, String> decompileParallel(Collection<String> internalNames, int threads, long deadline, long perClassMs, Driver driver) {
        Map<String, String> out = new java.util.concurrent.ConcurrentHashMap<>();
        List<String> names = new ArrayList<>(internalNames);
        if (names.isEmpty()) return out;
        int size = Math.max(8, Math.min(60, names.size() / (threads * 3) + 1));
        // unbounded: a thread that cannot be stopped must not take the place of a working one
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "cfr");
            t.setDaemon(true);
            return t;
        });
        Deque<Chunk> waiting = new ArrayDeque<>();
        for (int i = 0; i < names.size(); i += size) waiting.add(new Chunk(names.subList(i, Math.min(names.size(), i + size))));
        List<Chunk> running = new ArrayList<>();
        List<String> given = new ArrayList<>();
        int done = 0;
        try {
            while (!waiting.isEmpty() || !running.isEmpty()) {
                if (System.currentTimeMillis() > deadline) {
                    Out.warn("CFR süre sınırına ulaştı, kalan sınıflar atlandı");
                    break;
                }
                while (running.size() < Math.max(1, threads) && !waiting.isEmpty()) {
                    Chunk c = waiting.poll();
                    c.beat = System.nanoTime();
                    c.future = pool.submit(() -> driver.run(c.names, (n, src) -> {
                        if (c.cancelled) return; // what a cancelled run still writes is not a result
                        c.out.put(n, src);
                        c.beat = System.nanoTime();
                    }));
                    running.add(c);
                }
                Thread.sleep(20);
                for (Iterator<Chunk> it = running.iterator(); it.hasNext(); ) {
                    Chunk c = it.next();
                    if (!c.future.isDone()) {
                        if ((System.nanoTime() - c.beat) / 1_000_000 < perClassMs) continue;
                        c.cancelled = true;
                        c.future.cancel(true);
                        List<String> left = new ArrayList<>(c.names);
                        synchronized (c.out) { left.removeIf(n -> c.out.containsKey(n + ".java")); }
                        if (left.size() == 1) given.add(left.get(0));
                        else for (String n : left) waiting.addFirst(new Chunk(List.of(n)));
                        done -= left.size() == 1 ? 0 : left.size();
                    }
                    it.remove();
                    synchronized (c.out) { out.putAll(c.out); }
                    Out.repair(1, done += c.names.size(), names.size(), "CFR");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            for (Chunk c : running) { c.cancelled = true; synchronized (c.out) { out.putAll(c.out); } }
            pool.shutdownNow();
        }
        if (!given.isEmpty()) Out.warn("CFR: " + given.size() + " sınıf " + perClassMs / 1000 + " sn içinde bitmedi, atlandı (" + String.join(", ", given.subList(0, Math.min(3, given.size()))) + ")");
        return out;
    }

    /** @return entry path (com/foo/Bar.java) -> source */
    public static Map<String, String> decompile(Path jar, Collection<String> internalNames, List<Path> libs) {
        Map<String, String> out = new LinkedHashMap<>();
        decompile(jar, internalNames, libs, out::put);
        return out;
    }

    private static void decompile(Path jar, Collection<String> internalNames, List<Path> libs, java.util.function.BiConsumer<String, String> out) {
        if (internalNames.isEmpty()) return;
        String filter = internalNames.stream()
                .map(n -> Pattern.quote(n.replace('/', '.')))
                .collect(Collectors.joining("|", "^(", ")$"));
        Map<String, String> opts = new HashMap<>();
        opts.put("jarfilter", filter);
        opts.put("showversion", "false");
        opts.put("silent", "true");
        opts.put("comments", "true");
        opts.put("decodelambdas", "true");
        opts.put("sugarenums", "true");
        opts.put("decodestringswitch", "true");
        opts.put("tryresources", "true");
        opts.put("recover", "true");
        opts.put("hidelongstrings", "false");
        opts.put("removeinnerclasssynthetics", "true");
        opts.put("removebadgenerics", "true");
        opts.put("forcetopsort", "true");
        opts.put("forceexceptionprune", "true");
        if (!libs.isEmpty())
            opts.put("extraclasspath", libs.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator)));

        OutputSinkFactory sinks = new OutputSinkFactory() {
            @Override
            public List<SinkClass> getSupportedSinks(SinkType sinkType, Collection<SinkClass> available) {
                if (sinkType == SinkType.JAVA && available.contains(SinkClass.DECOMPILED))
                    return List.of(SinkClass.DECOMPILED, SinkClass.STRING);
                return List.of(SinkClass.STRING);
            }

            @Override
            public <T> Sink<T> getSink(SinkType sinkType, SinkClass sinkClass) {
                if (sinkType == SinkType.JAVA && sinkClass == SinkClass.DECOMPILED) {
                    return x -> {
                        SinkReturns.Decompiled d = (SinkReturns.Decompiled) x;
                        String pkg = d.getPackageName() == null ? "" : d.getPackageName();
                        String path = (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + d.getClassName() + ".java";
                        out.accept(path, d.getJava());
                    };
                }
                return x -> {};
            }
        };
        try {
            CfrDriver driver = new CfrDriver.Builder().withOptions(opts).withOutputSink(sinks).build();
            driver.analyse(List.of(jar.toString()));
        } catch (Throwable t) {
            if (!Thread.currentThread().isInterrupted()) Out.warn("CFR çalıştırılamadı: " + t);
        }
    }

    private static final String[][] VF_MARKERS = {
            {"$VF: Couldn't be decompiled", "10"},
            {"$VF: Unable to decompile", "10"},
            {"<unrepresentable>", "1"},
    };
    private static final String[][] CFR_MARKERS = {
            {"This method has failed to decompile", "10"},
            {"Exception decompiling", "10"},
            {"Exception performing whole class analysis", "10"},
            {"Unable to fully structure code", "6"},
            {"Could not resolve type clashes", "2"},
            {"Invalid stack depths", "6"},
            {"Inconsistent stack heights", "6"},
            {"Removed try catching itself", "1"},
            {"Loose catch block", "3"},
            {"Illegal identifiers", "1"},
    };

    public static int scoreVineflower(String src) {
        return score(src, VF_MARKERS);
    }

    public static int scoreCfr(String src) {
        return score(src, CFR_MARKERS);
    }

    private static int score(String src, String[][] markers) {
        int s = 0;
        for (String[] m : markers) {
            int idx = 0;
            while ((idx = src.indexOf(m[0], idx)) >= 0) {
                s += Integer.parseInt(m[1]);
                idx += m[0].length();
            }
        }
        return s;
    }

    public static boolean vineflowerFailed(String src) {
        return src.contains("$VF: Couldn't be decompiled") || src.contains("$VF: Unable to decompile");
    }
}
