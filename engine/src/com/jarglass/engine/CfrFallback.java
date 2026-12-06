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

    /**
     * Runs CFR on many classes using several independent drivers in parallel (chunks of classes), reporting
     * progress as donor #1 and stopping to schedule new chunks after the deadline.
     */
    public static Map<String, String> decompileParallel(Path jar, Collection<String> internalNames, List<Path> libs,
                                                        int threads, long deadline) {
        Map<String, String> out = new java.util.concurrent.ConcurrentHashMap<>();
        List<String> names = new ArrayList<>(internalNames);
        if (names.isEmpty()) return out;
        int chunk = Math.max(8, Math.min(60, names.size() / (threads * 3) + 1));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(Math.max(1, threads), r -> {
            Thread t = new Thread(r, "cfr");
            t.setDaemon(true);
            return t;
        });
        java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < names.size(); i += chunk) {
            List<String> part = names.subList(i, Math.min(names.size(), i + chunk));
            futures.add(pool.submit(() -> {
                if (System.currentTimeMillis() > deadline) return;
                out.putAll(decompile(jar, part, libs));
                Out.repair(1, done.addAndGet(part.size()), names.size(), "CFR");
            }));
        }
        for (java.util.concurrent.Future<?> f : futures) {
            long left = deadline - System.currentTimeMillis();
            try {
                f.get(Math.max(1, left), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                Out.warn("CFR süre sınırına ulaştı, kalan sınıflar atlandı");
                break;
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
        return out;
    }

    /** @return entry path (com/foo/Bar.java) -> source */
    public static Map<String, String> decompile(Path jar, Collection<String> internalNames, List<Path> libs) {
        Map<String, String> out = new LinkedHashMap<>();
        if (internalNames.isEmpty()) return out;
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
                        out.put(path, d.getJava());
                    };
                }
                return x -> {};
            }
        };
        try {
            CfrDriver driver = new CfrDriver.Builder().withOptions(opts).withOutputSink(sinks).build();
            driver.analyse(List.of(jar.toString()));
        } catch (Throwable t) {
            Out.warn("CFR çalıştırılamadı: " + t);
        }
        return out;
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
