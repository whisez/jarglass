package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Küçültücünün bozduğu, Java'da başka türlü yazılamayan adlar: paket gölgelenmesi, enum sabitleri, adsız sınıflar. Seçenekten bağımsız. */
class ShrunkNamesTest {
    @TempDir Path dir;

    private static final Map<String, String> SOURCES = Map.of(
            "p/Op", """
                    package p;
                    public enum Op {
                        ADD("+") { public int calc(int x, int y) { return x + y; } },
                        MUL("*", 5) { public int calc(int x, int y) { return x * y; } public int rank() { return super.rank() * 2; } };
                        public final String sign; private final int rank;
                        Op(String s) { this(s, 1); }
                        Op(String s, int r) { sign = s; rank = r; }
                        public abstract int calc(int x, int y);
                        public int rank() { return rank; }
                    }""",
            "p/Level", "package p; public enum Level { LOW, MID, HIGH; public int up() { return ordinal() + 1; } }",
            "p/Host", """
                    package p;
                    public class Host {
                        public static int count = 3;
                        public static class Part { public static int twice(int v) { return v * 2; } }
                        public static String of(Level l) { switch (l) { case LOW: return "low"; case HIGH: return "high"; default: return "?"; } }
                    }""",
            "p/Main", """
                    package p;
                    public class Main {
                        public static String text() {
                            StringBuilder b = new StringBuilder();
                            for (Op o : Op.values()) b.append(o.sign).append(o.calc(3, 4)).append(o.rank()).append(o.name());
                            for (Level l : Level.values()) b.append(l).append(Host.of(l)).append(l.up());
                            return b.append(Level.valueOf("MID")).append(Host.Part.twice(Host.count)).toString();
                        }
                    }""");

    /** Kök paket "a"; içinde a.a sınıfı, a.a.a sınıfı, a adlı alanlar ve a adlı iç sınıf var. */
    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("p/Op", "a/a/c"), Map.entry("p/Op$1", "a/d"), Map.entry("p/Op$2", "a/a/e"),
            Map.entry("p/Level", "a/a/a"), Map.entry("p/Host", "a/a"), Map.entry("p/Host$Part", "a/a$a"), Map.entry("p/Host$1", "a/a/f"),
            Map.entry("p/Op.sign", "a"), Map.entry("p/Op.rankI", "a"), Map.entry("p/Op.ADD", "aDD"), Map.entry("p/Op.MUL", "b"),
            Map.entry("*.calc", "a"), Map.entry("*.rank", "b"), Map.entry("p/Level.LOW", "lOW"), Map.entry("p/Level.MID", "a"), Map.entry("p/Level.HIGH", "hIGH"),
            Map.entry("p/Host.count", "a"), Map.entry("*.of", "a"), Map.entry("*.twice", "a"), Map.entry("*.up", "c"),
            Map.entry("p/Main", "q/Main"));

    private Path shrunk() throws Exception {
        Map<String, byte[]> c = Samples.compile(dir, "c", 8, SOURCES);
        Map<String, byte[]> s = Samples.shrink(c, NAMES, false);
        assertTrue(s.containsKey("a/a$a.class") && s.containsKey("a/d.class"), s.keySet().toString());
        return Samples.jar(dir.resolve("k.jar"), s);
    }

    @Test
    void shrunkJar_becomesSourceThatCompilesAndBehavesTheSame() throws Exception {
        Path jar = shrunk();
        String expected = Samples.text(dir.resolve("c"), "p/Main");
        for (boolean rename : new boolean[]{false, true}) {
            DecompileJob.Config cfg = Samples.config(dir, jar);
            cfg.renameObfuscated = rename;
            Path out = Samples.run(cfg);
            assertEquals(expected, Samples.recompiledText(dir, out, "q/Main"), "adlandırma: " + rename);
        }
    }

    @Test
    void enumBodies_returnIntoTheirConstants_andConstantsAreCalledLikeTheirName() throws Exception {
        Path out = Samples.run(Samples.config(dir, shrunk()));
        String op = Samples.source(out, "a/a/c");
        assertTrue(op.contains("ADD(\"+\") {") && op.contains("MUL(\"*\", 5) {"), op);
        assertFalse(Files.exists(out.resolve("src/main/java/a/d.java")), "gövde ayrı dosya olmamalı");
        assertTrue(Samples.source(out, "a/a/a_").contains("LOW,"), "a.a.a kök paketi gölgelemesin diye a_ olmalı");
    }

    @Test
    void fileNames_classNamedLikeARootPackage_isRenamed_nestedToo() {
        Mappings m = new Mappings("t", "intermediary");
        DecompileJob.fixFileNames(m, new TreeSet<>(Set.of("a/a/a", "a/o", "q/net", "q/ok")), Set.of("a", "a/a", "q", "net/x"), new TreeSet<>(Set.of("a/o$a", "a/o$a$b", "a/o$o", "a/a/a$c")));
        assertEquals("a/a/a_", m.mapClass("a/a/a"));
        assertEquals("a/a/a_$c", m.mapClass("a/a/a$c"));
        assertEquals("a/o$a_", m.mapClass("a/o$a"));
        assertEquals("a/o$a_$b", m.mapClass("a/o$a$b"));
        assertEquals("a/o$o_", m.mapClass("a/o$o"));
        assertEquals("q/net_", m.mapClass("q/net"));
        assertEquals("q/ok", m.mapClass("q/ok"));
    }

    @Test
    void enumNames_onlyValidAndFreeNamesAreUsed() throws Exception {
        Map<String, byte[]> c = Samples.compile(dir, "e", 8, Map.of("p/E", "package p; public enum E { ONE, TWO, THREE; public static E last; static final Object BOX = new Object(); static { last = THREE; } }"));
        Map<String, byte[]> s = Samples.shrink(c, Map.of("p/E.ONE", "a", "p/E.TWO", "b", "p/E.THREE", "c", "p/E.last", "TWO"), false);
        Mappings m = new Mappings("t", "intermediary");
        assertEquals(2, EnumNames.apply(s, m));
        assertEquals("ONE", m.resolveField("p/E", "a", "Lp/E;"));
        assertEquals("b", m.resolveField("p/E", "b", "Lp/E;"), "TWO adı başka bir alanda");
        assertEquals("THREE", m.resolveField("p/E", "c", "Lp/E;"));
        assertEquals("TWO", m.resolveField("p/E", "TWO", "Lp/E;"), "last = THREE bir sabit değil");
        assertEquals(0, EnumNames.apply(c, new Mappings("t", "intermediary")), "adları zaten doğru olan enum'a dokunulmaz");
    }

    @Test
    void nameless_leavesRealClassesAlone() throws Exception {
        Map<String, byte[]> c = Samples.compile(dir, "n", 17, Map.of("p/A", "package p; public class A { interface I {} static class B extends A {} Object o = new Object() {}; enum E { X { } } }"));
        Mappings m = new Mappings("t", "intermediary");
        m.pool = new HashMap<>();
        assertEquals(0, Nameless.apply(c, m));
        assertTrue(m.classes.isEmpty() && m.nameless.isEmpty(), m.nameless.toString());
    }
}
