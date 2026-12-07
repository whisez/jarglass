package com.jarglass.engine;

import org.jetbrains.java.decompiler.api.Decompiler;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.file.*;
import java.util.*;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Real, measured decompiler comparison on a fixed set of small Java-construct fixtures (lambdas, an
 * anonymous class, nested/inner classes, generics, a record, an enum with a switch expression,
 * try-with-resources with multi-catch, and a synthetic bridge method) that are compiled as part of the
 * normal engine build and shipped inside {@code engine.jar} itself — never invented or hand-typed as
 * "expected" numbers. Each run actually invokes Vineflower, CFR, Procyon and JD-Core on the same bytecode
 * and reports what each one really produced.
 * <p>Deliberately NOT measured: per-fixture memory use. For classes this small the JVM's own warm-up and GC
 * noise would dwarf any real signal, so reporting a number there would be more misleading than useful.
 */
public final class BenchmarkLab {
    private BenchmarkLab() {}

    private static final String PKG = "com/jarglass/engine/benchmark/fixtures/";
    private static final String[] FIXTURES = {
            "LambdaFixture", "AnonymousFixture", "NestedFixture", "GenericsFixture",
            "RecordFixture", "EnumSwitchFixture", "TryResourcesFixture", "BridgeFixture",
    };
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("LambdaFixture", "Lambda / metot referansı (invokedynamic)"),
            Map.entry("AnonymousFixture", "Anonim sınıf"),
            Map.entry("NestedFixture", "İç içe / inner sınıf"),
            Map.entry("GenericsFixture", "Generics (sınırlı tip + wildcard)"),
            Map.entry("RecordFixture", "Record"),
            Map.entry("EnumSwitchFixture", "Enum + switch expression"),
            Map.entry("TryResourcesFixture", "try-with-resources + multi-catch"),
            Map.entry("BridgeFixture", "Sentetik bridge metot"));

    public static final class EngineRun {
        public String engine;
        public long elapsedMs;
        public int ok, partial, failed, missing;
    }

    public static final class FixtureClassResult {
        public String engine, status; // ok | partial | failed | missing
        public List<String> problems = new ArrayList<>();
    }

    public static final class FixtureResult {
        public String className, label;
        public List<FixtureClassResult> engines = new ArrayList<>();
    }

    public static final class Report {
        public List<EngineRun> engineRuns = new ArrayList<>();
        public List<FixtureResult> fixtures = new ArrayList<>();
        public long totalMs;
        public final String note = "Gerçek ölçüm: her motor bu JarGlass sürümünde paketlenmiş, önceden derlenmiş "
                + "gerçek sınıflar üzerinde doğrudan çalıştırıldı. Bellek rakamı verilmiyor — bu kadar küçük "
                + "sınıflar için JVM ısınma/GC gürültüsü gerçek sinyali boğar, yanıltıcı bir sayı göstermek yerine hiç gösterilmiyor.";
    }

    private interface Call {
        Map<String, String> run() throws Exception;
    }

    public static Report run() throws Exception {
        long t0 = System.currentTimeMillis();
        Path tmp = Files.createTempDirectory("jarglass-bench");
        try {
            Path jar = buildFixturesJar(tmp);
            List<String> names = new ArrayList<>();
            for (String f : FIXTURES) names.add(PKG + f);

            Report report = new Report();
            Map<String, String> vf = timed(report, "Vineflower (güncel)", () -> runVineflower(jar));
            Map<String, String> cfr = timed(report, "CFR", () -> CfrFallback.decompile(jar, names, List.of()));
            Map<String, String> procyon = timed(report, "Procyon",
                    () -> ProcyonFallback.decompile(jar, names, List.of(), 2, System.currentTimeMillis() + 60_000));
            Map<String, String> jd = timed(report, "JD-Core",
                    () -> JdCoreFallback.decompile(jar, names, List.of(), 2, System.currentTimeMillis() + 60_000));
            List<Map<String, String>> outputs = List.of(vf, cfr, procyon, jd);

            for (String f : FIXTURES) {
                FixtureResult fr = new FixtureResult();
                fr.className = f;
                fr.label = LABELS.getOrDefault(f, f);
                for (int i = 0; i < outputs.size(); i++) {
                    FixtureClassResult cr = new FixtureClassResult();
                    cr.engine = report.engineRuns.get(i).engine;
                    classify(cr, outputs.get(i).get(PKG + f + ".java"));
                    fr.engines.add(cr);
                    EngineRun er = report.engineRuns.get(i);
                    switch (cr.status) {
                        case "ok" -> er.ok++;
                        case "partial" -> er.partial++;
                        case "failed" -> er.failed++;
                        default -> er.missing++;
                    }
                }
                report.fixtures.add(fr);
            }
            report.totalMs = System.currentTimeMillis() - t0;
            return report;
        } finally {
            deleteRecursive(tmp);
        }
    }

    private static Map<String, String> timed(Report report, String engine, Call call) {
        long t0 = System.currentTimeMillis();
        Map<String, String> out;
        try {
            out = call.run();
        } catch (Throwable t) {
            out = Map.of();
            Out.warn("Benchmark: " + engine + " çalıştırılamadı: " + t);
        }
        EngineRun er = new EngineRun();
        er.engine = engine;
        er.elapsedMs = System.currentTimeMillis() - t0;
        report.engineRuns.add(er);
        return out;
    }

    private static void classify(FixtureClassResult cr, String src) {
        if (src == null || src.isBlank()) {
            cr.status = "missing";
            cr.problems.add("bu motor bir çıktı üretmedi");
            return;
        }
        if (!SourceValidationEngine.parsesCleanly(src)) {
            cr.status = "failed";
            cr.problems.add("sözdizimi geçersiz (gerçek bir Java ayrıştırıcısı reddetti)");
            return;
        }
        if (MethodSplicer.hardFailed(src)) {
            cr.status = "partial";
            cr.problems.add("bazı metotlar çözülemedi (bytecode yorum olarak kaldı)");
            return;
        }
        cr.status = "ok";
    }

    /** Copies the compiled fixture classes (this JVM's own classpath) into a small standalone jar. */
    private static Path buildFixturesJar(Path tmp) throws IOException, URISyntaxException {
        Path out = tmp.resolve("fixtures.jar");
        java.net.URL loc = BenchmarkLab.class.getProtectionDomain().getCodeSource().getLocation();
        Path source = Paths.get(loc.toURI());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            if (Files.isDirectory(source)) {
                Path base = source.resolve(PKG.substring(0, PKG.length() - 1));
                if (Files.isDirectory(base)) {
                    try (var walk = Files.walk(base)) {
                        for (Path p : walk.filter(Files::isRegularFile).toList()) {
                            String rel = PKG + base.relativize(p).toString().replace('\\', '/');
                            addEntry(zos, rel, Files.readAllBytes(p));
                        }
                    }
                }
            } else {
                JarContents jc = JarContents.read(source);
                for (Map.Entry<String, byte[]> e : jc.entries.entrySet())
                    if (e.getKey().startsWith(PKG)) addEntry(zos, e.getKey(), e.getValue());
            }
        }
        return out;
    }

    private static void addEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static Map<String, String> runVineflower(Path jar) {
        Map<String, String> out = new LinkedHashMap<>();
        IResultSaver saver = new IResultSaver() {
            @Override public void saveFolder(String path) {}
            @Override public void copyFile(String source, String path, String entryName) {}
            @Override public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {
                if (content != null) out.put(qualifiedName + ".java", content);
            }
            @Override public void createArchive(String path, String archiveName, Manifest manifest) {}
            @Override public void saveDirEntry(String path, String archiveName, String entryName) {}
            @Override public void copyEntry(String source, String path, String archiveName, String entry) {}
            @Override public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {
                if (content != null) out.put(qualifiedName + ".java", content);
            }
            @Override public void closeArchive(String path, String archiveName) {}
        };
        IFernflowerLogger logger = new IFernflowerLogger() {
            @Override public void writeMessage(String message, Severity severity) {}
            @Override public void writeMessage(String message, Severity severity, Throwable t) {}
        };
        Decompiler.Builder b = new Decompiler.Builder().inputs(jar.toFile()).output(saver).logger(logger);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("decompile-generics", "1");
        o.put("decompile-inner", "1");
        o.put("decompile-enums", "1");
        o.put("decompile-switch-expressions", "1");
        o.put("remove-synthetic", "1");
        o.put("remove-bridge", "1");
        o.put("ignore-invalid-bytecode", "1");
        o.put("include-runtime", "current");
        o.put("max-time-per-method", "30");
        o.put("thread-count", "1");
        o.forEach(b::option);
        b.build().decompile();
        return out;
    }

    private static void deleteRecursive(Path dir) {
        try {
            if (!Files.exists(dir)) return;
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        } catch (IOException ignored) {}
    }
}
