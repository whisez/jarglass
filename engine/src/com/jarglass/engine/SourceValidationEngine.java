package com.jarglass.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.CallableDeclaration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Validates recovered/decompiled {@code .java} source with a real Java grammar (JavaParser), independent of the
 * text-based recovery pipeline ({@link MethodSplicer}). It never rewrites a file — it only reports what it finds,
 * so a bug here cannot damage output. Parsing proves a file is syntactically well-formed Java; it does NOT prove
 * the file compiles (no classpath is assembled here) or that it behaves like the original class — JarGlass never
 * claims behavioural equivalence from this check alone.
 */
public final class SourceValidationEngine {
    private SourceValidationEngine() {}

    // BLEEDING_EDGE accepts every modern Java construct (records, sealed types, pattern matching, ...) so a
    // decompiled file is never misreported as "invalid" merely because this parser's grammar lags the JDK.
    private static final ParserConfiguration CONFIG =
            new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE);

    public enum Status {
        /** Parses cleanly as Java, no leftover bytecode-dump markers. */
        SYNTAX_VALID,
        /** Parses, but MethodSplicer left at least one method's bytecode as a comment — a known, reported gap, not a parser failure. */
        PARTIAL_RECOVERY,
        /** JavaParser rejected the file: either a real recovery bug, or a decompiler fallback whose output was never valid Java to begin with. */
        SYNTAX_INVALID,
        /** Could not be read. */
        UNVERIFIED
    }

    public static final class ClassReport {
        public final String name; // internal name, '/'-separated
        public Status status = Status.UNVERIFIED;
        public int methodCount;
        public int duplicateMethods;
        public final List<String> problems = new ArrayList<>();
        ClassReport(String name) { this.name = name; }
    }

    public static final class UnitReport {
        public final String label;
        public final List<ClassReport> classes = new ArrayList<>();
        public int classesExpected;
        public int classesMissing;
        public int methodsFixed;     // already recovered by a donor decompiler (legacy+cfr+procyon+jd, counted by the caller)
        public int methodsRemaining; // MethodSplicer.VF_FAIL markers still present after every donor ran
        UnitReport(String label) { this.label = label; }

        public double classRecoveryRatio() {
            return classesExpected <= 0 ? 1.0 : Math.max(0, classesExpected - classesMissing) / (double) classesExpected;
        }
        public double methodRecoveryRatio() {
            int total = methodsFixed + methodsRemaining;
            return total <= 0 ? 1.0 : methodsFixed / (double) total;
        }
        public double syntaxValidRatio() {
            if (classes.isEmpty()) return 1.0;
            long ok = classes.stream().filter(c -> c.status == Status.SYNTAX_VALID || c.status == Status.PARTIAL_RECOVERY).count();
            return ok / (double) classes.size();
        }
        public int invalidCount() {
            return (int) classes.stream().filter(c -> c.status == Status.SYNTAX_INVALID).count();
        }
        public int duplicateTotal() {
            return classes.stream().mapToInt(c -> c.duplicateMethods).sum();
        }
        /** Explainable composite score (0-100): 40% class recovery, 40% method recovery, 20% parse validity. Never 100 unless every component genuinely is. */
        public int score() {
            double s = classRecoveryRatio() * 0.4 + methodRecoveryRatio() * 0.4 + syntaxValidRatio() * 0.2;
            return (int) Math.round(Math.max(0, Math.min(1, s)) * 100);
        }
    }

    /**
     * Quick syntax-only check used by the recovery pipeline itself (not just the final report): true if
     * {@code javaSource} parses as well-formed Java. Used to refuse a donor's replacement method when it is,
     * itself, not valid Java (e.g. a decompiler-specific placeholder type with no recognisable text marker) —
     * JarGlass must never silently swap a known-bad method for a different, equally-bad one.
     */
    public static boolean parsesCleanly(String javaSource) {
        try {
            ParseResult<CompilationUnit> pr = new JavaParser(CONFIG).parse(javaSource);
            return pr.isSuccessful();
        } catch (Throwable ex) {
            return false;
        }
    }

    /** Validates every saved source file of one decompile unit. Purely read-only. */
    public static UnitReport validateUnit(String label, Map<String, Path> saved, int classesExpected, int classesMissing,
                                           int methodsFixed) {
        UnitReport report = new UnitReport(label);
        report.classesExpected = classesExpected;
        report.classesMissing = classesMissing;
        report.methodsFixed = methodsFixed;
        JavaParser parser = new JavaParser(CONFIG);
        int remaining = 0;
        for (Map.Entry<String, Path> e : saved.entrySet()) {
            Path p = e.getValue();
            if (p == null || !p.toString().endsWith(".java")) continue;
            ClassReport cr = new ClassReport(e.getKey());
            String text;
            try {
                text = Files.readString(p, StandardCharsets.UTF_8);
            } catch (Exception ex) {
                cr.problems.add("okunamadı: " + ex.getMessage());
                report.classes.add(cr);
                continue;
            }
            int vf = MethodSplicer.countVfFailures(text);
            remaining += vf;
            try {
                ParseResult<CompilationUnit> pr = parser.parse(text);
                if (pr.isSuccessful() && pr.getResult().isPresent()) {
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    List<CallableDeclaration> methods = pr.getResult().get().findAll(CallableDeclaration.class);
                    cr.methodCount = methods.size();
                    cr.duplicateMethods = countDuplicates(methods);
                    cr.status = vf > 0 ? Status.PARTIAL_RECOVERY : Status.SYNTAX_VALID;
                } else {
                    cr.status = Status.SYNTAX_INVALID;
                    pr.getProblems().stream().limit(5).forEach(prob -> cr.problems.add(prob.getMessage()));
                }
            } catch (Throwable ex) {
                cr.status = Status.SYNTAX_INVALID;
                cr.problems.add(ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
            report.classes.add(cr);
        }
        report.methodsRemaining = remaining;
        return report;
    }

    /**
     * Same signature declared twice <em>in the same type</em> — the only case javac rejects. Grouped by the
     * declaring container (named type, anonymous class body, enum constant body): two anonymous
     * {@code TypeAdapter}s that both declare {@code write(JsonWriter, T)} are not duplicates. (The first version
     * of this check counted per file and reported such cases as "suspicious" — a false positive, fixed here.)
     */
    @SuppressWarnings("rawtypes")
    static int countDuplicates(List<CallableDeclaration> methods) {
        Map<String, Integer> seen = new HashMap<>();
        for (CallableDeclaration<?> m : methods) {
            String sig;
            try {
                sig = m.getSignature().asString();
            } catch (Exception ex) {
                continue;
            }
            Object owner = m.getParentNode().orElse(null);
            String kind = m instanceof com.github.javaparser.ast.body.ConstructorDeclaration ? "ctor:" : "method:";
            seen.merge(System.identityHashCode(owner) + "|" + kind + sig, 1, Integer::sum);
        }
        int dup = 0;
        for (int c : seen.values()) if (c > 1) dup += c - 1;
        return dup;
    }

    // ------------------------------------------------------------------ Stage C: real compilation

    public enum CompileStatus {
        /** javac attributed and flow-checked the file with no error. */
        COMPILED,
        /** Every error in the file is a missing package/symbol/class-file: the dependency isn't on the classpath.
         *  This proves nothing either way about the decompilation — it is reported as "unverifiable", not as wrong. */
        DEPENDENCY_MISSING,
        /** At least one error that is not explained by a missing dependency: a genuine source problem. */
        ERRORS
    }

    public static final class CompileReport {
        /** null when compilation ran; otherwise why it didn't (no javac in this runtime, too large, timed out). */
        public String skippedReason;
        public int filesCompiled, filesDependencyMissing, filesWithErrors;
        /** relative file -> its first genuine (non-dependency) error, "line N: message". */
        public final Map<String, String> firstErrorByFile = new LinkedHashMap<>();
        public final Map<String, CompileStatus> statusByFile = new LinkedHashMap<>();
        public long elapsedMs;
    }

    /** javac diagnostic keys that mean "a type/package/class file isn't available", not "this source is wrong". */
    private static final Set<String> DEPENDENCY_CODES = Set.of(
            "compiler.err.doesnt.exist",
            "compiler.err.cant.resolve", "compiler.err.cant.resolve.args",
            "compiler.err.cant.resolve.location", "compiler.err.cant.resolve.location.args",
            "compiler.err.cant.resolve.location.args.params",
            "compiler.err.cant.access");

    /**
     * Compiles all sources of one unit together (so references between them resolve) in an isolated temporary
     * output directory that is deleted afterwards. Nothing is ever executed — javac only parses, attributes and
     * flow-checks ({@code -proc:none}: no annotation processors run either). Read-only for the sources.
     *
     * @param root      directory the sources live under, used to report relative paths
     * @param classpath the original classes and bundled libraries, so a type that was never decompiled still resolves
     */
    public static CompileReport compileUnit(Path root, Collection<Path> sources, List<Path> classpath, int maxFiles, long timeoutMs) {
        CompileReport rep = new CompileReport();
        long t0 = System.currentTimeMillis();
        javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (javac == null) {
            rep.skippedReason = "bu Java çalışma ortamında derleyici (jdk.compiler modülü) yok";
            return rep;
        }
        if (sources.isEmpty()) {
            rep.skippedReason = "derlenecek kaynak yok";
            return rep;
        }
        if (sources.size() > maxFiles) {
            rep.skippedReason = sources.size() + " dosya — tek seferde derleme sınırının (" + maxFiles + ") üzerinde, atlandı";
            return rep;
        }
        Path out = null;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "jarglass-javac");
            t.setDaemon(true);
            return t;
        });
        try {
            out = Files.createTempDirectory("jarglass-compile-");
            javax.tools.DiagnosticCollector<javax.tools.JavaFileObject> diags = new javax.tools.DiagnosticCollector<>();
            try (javax.tools.StandardJavaFileManager fm = javac.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8)) {
                List<java.io.File> files = new ArrayList<>();
                for (Path p : sources) files.add(p.toFile());
                StringBuilder cp = new StringBuilder();
                for (Path p : classpath) {
                    if (p == null || !Files.exists(p)) continue;
                    if (cp.length() > 0) cp.append(java.io.File.pathSeparatorChar);
                    cp.append(p);
                }
                List<String> opts = new ArrayList<>(List.of("-proc:none", "-implicit:none", "-nowarn", "-encoding", "UTF-8",
                        "-Xmaxerrs", "100000", "-XDshould-stop.ifError=FLOW", "-d", out.toString()));
                if (cp.length() > 0) { opts.add("-cp"); opts.add(cp.toString()); }
                javax.tools.JavaCompiler.CompilationTask task = javac.getTask(null, fm, diags, opts, null, fm.getJavaFileObjectsFromFiles(files));
                java.util.concurrent.Future<Boolean> f = pool.submit(task);
                try {
                    f.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    f.cancel(true);
                    rep.skippedReason = "derleme " + (timeoutMs / 1000) + " sn içinde bitmedi, atlandı";
                    return rep;
                }
            }
            Map<String, String> firstGenuine = new HashMap<>();
            Set<String> withDependencyErrors = new HashSet<>();
            for (javax.tools.Diagnostic<? extends javax.tools.JavaFileObject> d : diags.getDiagnostics()) {
                if (d.getKind() != javax.tools.Diagnostic.Kind.ERROR || d.getSource() == null) continue;
                String file = relative(root, d.getSource().toUri());
                if (DEPENDENCY_CODES.contains(d.getCode())) withDependencyErrors.add(file);
                else firstGenuine.putIfAbsent(file, "satır " + d.getLineNumber() + ": " + d.getMessage(Locale.ROOT).lines().findFirst().orElse(""));
            }
            for (Path p : sources) {
                String file = relative(root, p.toUri());
                CompileStatus s;
                if (firstGenuine.containsKey(file)) {
                    s = CompileStatus.ERRORS;
                    rep.filesWithErrors++;
                    rep.firstErrorByFile.put(file, firstGenuine.get(file));
                } else if (withDependencyErrors.contains(file)) {
                    s = CompileStatus.DEPENDENCY_MISSING;
                    rep.filesDependencyMissing++;
                } else {
                    s = CompileStatus.COMPILED;
                    rep.filesCompiled++;
                }
                rep.statusByFile.put(file, s);
            }
        } catch (Throwable t) {
            rep.skippedReason = "derleme çalıştırılamadı: " + t;
        } finally {
            pool.shutdownNow();
            if (out != null) deleteQuietly(out);
            rep.elapsedMs = System.currentTimeMillis() - t0;
        }
        return rep;
    }

    private static String relative(Path root, java.net.URI uri) {
        try {
            Path p = Path.of(uri).toAbsolutePath().normalize();
            Path r = root.toAbsolutePath().normalize();
            return (p.startsWith(r) ? r.relativize(p) : p).toString().replace('\\', '/');
        } catch (Exception e) {
            return uri.toString();
        }
    }

    private static void deleteQuietly(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
        } catch (Exception ignored) {}
    }
}
