package com.jarglass.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.CallableDeclaration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    @SuppressWarnings("rawtypes")
    private static int countDuplicates(List<CallableDeclaration> methods) {
        Map<String, Integer> seen = new HashMap<>();
        for (CallableDeclaration<?> m : methods) {
            String sig;
            try {
                sig = m.getSignature().asString();
            } catch (Exception ex) {
                continue;
            }
            seen.merge(sig, 1, Integer::sum);
        }
        int dup = 0;
        for (int c : seen.values()) if (c > 1) dup += c - 1;
        return dup;
    }
}
