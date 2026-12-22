package com.jarglass.engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Kod gezgininin dayandığı dizin, kullanım arama ve sürüm farkı. */
class OutputIndexTest {
    @TempDir Path dir;
    private Path jar;

    private Map<String, byte[]> compile(String tag, Map<String, String> sources) throws IOException {
        Path out = dir.resolve(tag);
        List<String> args = new ArrayList<>(List.of("-proc:none", "-nowarn", "--release", "17", "-d", out.toString()));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = dir.resolve(tag + "-src").resolve(e.getKey() + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(new String[0])));
        Map<String, byte[]> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(out)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) m.put(out.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
        }
        return m;
    }

    @BeforeEach
    void output() throws IOException {
        Map<String, byte[]> c = compile("c", Map.of(
                "p/Base", "package p; public class Base { int n; void run(int x){ n=x; } void run(String s){} static class In { Base b; } }",
                "p/Sub", "package p; public class Sub extends Base { void go(){ run(1); super.run(\"a\"); } }",
                "p/Use", "package p; public class Use { void a(Sub s){ s.run(5); s.run(6); java.util.function.IntConsumer c=s::run; } int b(Base b){ return b.n; } void none(){} }"));
        jar = dir.resolve("classes.jar");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (var e : c.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); z.write(e.getValue()); }
        }
        Path root = dir.resolve("o");
        Files.createDirectories(root);
        OutputIndex.begin(root, jar);
        assertTrue(Files.readString(root.resolve(".jarglass")).contains("\"complete\":false"));
        Map<String, Path> files = new HashMap<>();
        for (String n : List.of("Base", "Sub", "Use")) files.put("p/" + n, root.resolve("src/main/java/p/" + n + ".java"));
        OutputIndex.finish(root, jar, List.of(new OutputIndex.Archive("Ana JAR", root.resolve("src/main/java"), jar, files)));
        assertTrue(Files.readString(root.resolve(".jarglass")).contains("\"complete\":true"));
    }

    @SuppressWarnings("unchecked")
    private Set<String> uses(String owner, String kind, String name, String desc) throws IOException {
        Set<String> s = new TreeSet<>();
        for (Map<String, Object> m : (List<Map<String, Object>>) OutputIndex.usages(dir.resolve("o"), owner, kind, name, desc).get("usages"))
            s.add(m.get("cls") + "#" + m.get("method") + "x" + m.get("count"));
        return s;
    }

    @Test
    void symbols_pointNestedClassesAtTheirFile() throws IOException {
        List<String> l = Files.readAllLines(dir.resolve("o/.jarglass.d/symbols.jsonl"));
        assertEquals(4, l.size());
        assertTrue(l.stream().anyMatch(x -> x.contains("p/Base$In") && x.contains("src/main/java/p/Base.java")));
    }

    @Test
    void usages_followInheritanceOverloadsAndMethodReferences() throws IOException {
        assertEquals(Set.of("p/Sub#gox1", "p/Use#ax3"), uses("p/Base", "method", "run", "(I)V"));
        assertEquals(Set.of("p/Sub#gox2", "p/Use#ax3"), uses("p/Base", "method", "run", ""));
        assertEquals(Set.of("p/Base#runx1", "p/Use#bx1"), uses("p/Base", "field", "n", ""));
        assertTrue(uses("p/Sub", "class", "", "").stream().allMatch(x -> x.startsWith("p/Use#a")));
    }

    @Test
    void everyComparisonEngine_decompilesTheClass() throws IOException {
        for (String e : List.of("cfr", "procyon", "jdcore")) assertTrue(OutputIndex.decompileWith(jar, "p/Sub", e).contains("class Sub"), e);
    }

    @Test
    void diff_namesWhatChangedAndIgnoresDebugData() throws IOException {
        Map<String, byte[]> a = compile("a", Map.of("q/A", "package q; class A { int f; void same(){} void m(){ f=1; } void old(){} }", "q/G", "package q; class G{}", "q/L", "package q; class L{ void x(){} }"));
        Map<String, byte[]> b = compile("b", Map.of("q/A", "package q; class A { int f; void same(){} void m(){ f=2; } void fresh(){} }", "q/N", "package q; class N{}", "q/L", "package q;\n\n\n class L{ void x(){} }"));
        JarDiff.Report r = JarDiff.compare(a, b);
        assertEquals(List.of("q/N"), r.added);
        assertEquals(List.of("q/G"), r.removed);
        assertEquals(1, r.debugOnly);
        assertEquals(1, r.changed.size());
        assertEquals(List.of("m()V"), r.changed.get(0).methodsChanged);
        assertEquals(List.of("fresh()V"), r.changed.get(0).methodsAdded);
        assertEquals(List.of("old()V"), r.changed.get(0).methodsRemoved);
    }
}
