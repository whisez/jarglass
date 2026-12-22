package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.*;
import java.io.*;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** {@link Twin} (does the recompiled method do what the original does?) and {@link CompileRepair}, which relies on it. */
class CompileRepairTest {
    @TempDir Path dir;

    private static Map<String, byte[]> compile(String name, String text, String... options) {
        Map<String, byte[]> out = new TreeMap<>();
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        JavaFileManager fm = new ForwardingJavaFileManager<JavaFileManager>(jc.getStandardFileManager(null, null, null)) {
            @Override public JavaFileObject getJavaFileForOutput(Location l, String n, JavaFileObject.Kind k, FileObject s) {
                return new SimpleJavaFileObject(URI.create("out:///x.class"), k) {
                    @Override public OutputStream openOutputStream() {
                        return new ByteArrayOutputStream() { @Override public void close() { out.put(n.replace('.', '/'), toByteArray()); } };
                    }
                };
            }
        };
        JavaFileObject src = new SimpleJavaFileObject(URI.create("mem:///" + name + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean b) { return text; }
        };
        StringWriter log = new StringWriter();
        assertTrue(jc.getTask(log, fm, null, List.of(options), null, List.of(src)).call(), log::toString);
        return out;
    }

    private static Twin.Result twin(String original, String recompiled) {
        Map<String, byte[]> o = compile("T", "class T { " + original + " }", "--release", "8", "-Xlint:-options");
        return Twin.compare(compile("T", "class T { " + recompiled + " }"), o::get);
    }

    private static void same(String a, String b) { assertEquals(List.of(), twin(a, b).differences()); }
    private static void differs(String a, String b) { assertEquals(1, twin(a, b).differences().size(), b); }

    @Test
    void anotherWayToWriteTheSameThing_isNoDifference() {
        same("int f(String s) { if (s.length() > 3) return 7; else return s.hashCode(); }", "int f(String s) { if (s.length() <= 3) { return s.hashCode(); } return 7; }");
        same("void f(Runnable r, int n) { for (int i = 0; i < n; i++) r.run(); }", "void f(Runnable r, int n) { int i = 0; while (i < n) { r.run(); ++i; } }");
        same("String f(int a, Object b) { return \"x=\" + a + ',' + b; }", "String f(int a, Object b) { return \"x=\" + a + \",\" + b; }"); // StringBuilder against invokedynamic
        same("java.util.function.Supplier<String> f(Object o) { return o::toString; }", "java.util.function.Supplier<String> f(Object o) { return () -> o.toString(); }");
        same("int f(int a) { return a - 5; }", "int f(int a) { return a + -5; }");
        same("int f(int a) { if (a > 3) return 1; return 0; }", "int f(int a) { return a > 3 ? 1 : 0; }");
        same("class I { int g() { return h; } } int h;", "class I { int g() { return T.this.h; } } int h;");
    }

    @Test
    void lostOrChangedBehaviour_isFound() {
        differs("void f(Runnable r) { r.run(); System.gc(); }", "void f(Runnable r) { r.run(); }");
        differs("int f(int a) { if (a > 5) return a.class == null ? 0 : 10; return 20; }".replace("a.class == null ? 0 : ", ""), "int f(int a) { if (a <= 5) return 10; return 20; }");
        differs("static void g(Object o) {} static void g(String s) {} void f() { g((Object) \"a\"); }", "static void g(Object o) {} static void g(String s) {} void f() { g(\"a\"); }");
        differs("String f(Object a, Object b) { return a.toString() + b.toString().trim() + a.hashCode(); }", "String f(Object a, Object b) { return a.toString() + b.toString().trim() + b.toString().trim() + a.hashCode(); }");
        differs("Object f(Object o) { return o; }", "Object f(Object o) { return (String) o; }");
        differs("int f() { return 1000; }", "int f() { return 1001; }");
        differs("int f() { return 5; }", "int f() { return -5; }");
        differs("int f(int a) { return a > 3 ? 1 : 0; }", "int f(int a) { return a > 3 ? 1 : -1; }");
    }

    private static final String LOOP = "int p; int f(String s) { %s while (p < s.length()) { switch (s.charAt(p)) { case 'a': case 'b': p++; continue%s; %s } } return p * 10; }";

    @Test
    void aSwitchThatNoLongerLeavesTheLoop_isFound() {
        differs(LOOP.formatted("l:", " l", "default: break l;"), LOOP.formatted("l:", " l", ""));
    }

    // ------------------------------------------------------------------ repair

    private CompileRepair.Report repair(String original, String shown, Map<String, String> donors) throws IOException {
        Map<String, byte[]> classes = compile("T", original, "--release", "17");
        Path jar = dir.resolve("o.jar"), file = dir.resolve("T.java");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, byte[]> e : classes.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey() + ".class")); z.write(e.getValue()); }
        }
        Files.writeString(file, shown);
        Map<String, CompileRepair.Donor> d = new LinkedHashMap<>();
        donors.forEach((k, v) -> d.put(k, (names, end) -> Map.of("T.java", v)));
        return new CompileRepair(List.of(jar), classes::get, 2, System.currentTimeMillis() + 60_000).run(new TreeMap<>(Map.of("T", file)), d, 100);
    }

    private String shown() throws IOException { return Files.readString(dir.resolve("T.java")); }

    private static String cls(String body) { return "class T {\n    int f(Object o) {\n        " + body + "\n    }\n}\n"; }

    @Test
    void aDroppedCast_isPutBack() throws IOException {
        CompileRepair.Report r = repair(cls("String s = (String) o; return s.length();"), cls("String s = o; return s.length();"), Map.of());
        assertEquals(0, r.cleanBefore);
        assertEquals(1, r.clean);
        assertEquals(0, r.different);
        assertTrue(shown().contains("(java.lang.String)o"), shown());
    }

    @Test
    void aStoreFoldedIntoAnInitializer_isTakenApart() throws IOException {
        CompileRepair.Report r = repair(cls("Object[] a = new String[1];\na[0] = 1;\nreturn a.length;"), cls("\nObject[] a = new String[]{1};\nreturn a.length;"), Map.of());
        assertEquals(1, r.clean, shown());
        assertEquals(0, r.different, shown());
        assertTrue(shown().contains("a[0] = 1;"), shown());
    }

    @Test
    void ofTwoDonors_theOneThatMatchesTheOriginalIsTaken() throws IOException {
        Map<String, String> donors = new LinkedHashMap<>();
        donors.put("yanlış", cls("return o.toString().length();"));
        donors.put("doğru", cls("return o.hashCode() + 5;"));
        CompileRepair.Report r = repair(cls("return o.hashCode() + 5;"), cls("return o.hashcode() + 5;"), donors);
        assertEquals(1, r.clean);
        assertTrue(r.choices.get("T").toString().contains("doğru"), r.choices.toString());
        assertTrue(shown().contains("o.hashCode() + 5"), shown());
    }

    @Test
    void aDonorThatCompilesButDoesSomethingElse_isRefused() throws IOException {
        CompileRepair.Report r = repair(cls("return o.hashCode() + 5;"), cls("return o.hashcode() + 5;"), Map.of("yanlış", cls("return 5;")));
        assertEquals(0, r.clean);
        assertTrue(shown().contains("o.hashcode()"), shown());
        assertTrue(r.firstError.containsKey("T"));
    }

    @Test
    void codeThatCompilesButDiffers_isReplacedOrMarked() throws IOException {
        String good = cls("return o.hashCode() + 5;"), bad = cls("return 5;");
        CompileRepair.Report r = repair(good, bad, Map.of());
        assertEquals(1, r.different);
        assertTrue(shown().contains("dikkat, bu metot asıl bytecode'dan farklı"), shown());
        r = repair(good, bad, Map.of("CFR", good));
        assertEquals(1, r.differentBefore);
        assertEquals(0, r.different);
        assertTrue(shown().contains("o.hashCode() + 5"), shown());
    }

    @Test
    void theLoopExitThatCfrLoses_isPutBack() throws IOException {
        String right = "class T {" + LOOP.formatted("l:", " l", "default: break l;") + "}", endless = "class T {" + LOOP.formatted("l:", " l", "") + "}";
        CompileRepair.Report r = repair(right, endless, Map.of("CFR", endless));
        assertEquals(0, r.different, shown());
        assertTrue(shown().contains("default: break l;"), shown());
    }

    @Test
    void superComesFirstAgain() throws IOException {
        String t = "class T extends Thread {\n    final String a;\n    T(String n) {\n%s    }\n}\n";
        String sup = "        super(n);\n", store = "        this.a = n;\n";
        CompileRepair.Report r = repair(t.formatted(sup + store), t.formatted(store + sup), Map.of());
        assertEquals(1, r.clean, r.firstError.toString());
        assertEquals(0, r.different);
    }
}
