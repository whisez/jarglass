package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Karartılmış adlara okunur ad: ipuçları, sıra adları, ezme ilişkileri ve tablo. */
class ObfNamesTest {
    @TempDir Path dir;

    private static final Map<String, String> SOURCES = Map.ofEntries(
            Map.entry("p/Shape", "package p; interface Shape { double area(); }"),
            Map.entry("p/Named", "package p; interface Named { String label(); }"),
            Map.entry("p/Base", "package p; abstract class Base implements Shape { public String label() { return \"base\" + area(); } }"),
            Map.entry("p/Square", "package p; class Square extends Base implements Named, Comparable<Square>, Runnable { private double side; Square(double s) { side = s; } public double getSide() { return side; } void setSide(double v) { side = v; } public double area() { return side * side; } public int compareTo(Square o) { return Double.compare(side, o.side); } public void run() { side++; } public String toString() { return \"Square{edge=\" + side + '}'; } }"),
            Map.entry("p/Point", "package p; record Point(int col, java.util.List<String> tags) { int sum() { return col + tags.size(); } }"),
            Map.entry("p/BadState", "package p; class BadState extends IllegalStateException { BadState(String m) { super(m); } }"),
            Map.entry("p/Keep", "package p; class Keep { private static final Keep ONE = new Keep(); static Keep one() { return ONE; } private final java.util.Random random = new java.util.Random(1); int next() { return random.nextInt(5); } int number; void add(int by) { number += by; } }"),
            Map.entry("p/Main", """
                    package p;
                    public class Main {
                        public static String text() {
                            Square s = new Square(2), t = new Square(3);
                            Shape h = s; Named n = t; Base b = s;
                            t.run(); s.setSide(5);
                            java.util.function.DoubleSupplier d = h::area;
                            Keep.one().add(4);
                            String r = "";
                            try { throw new BadState("x"); } catch (IllegalStateException e) { r = e.getClass().getSuperclass().getSimpleName(); }
                            return h.area() + n.label() + b.label() + s.compareTo(t) + java.util.Collections.max(java.util.List.of(s, t)).getSide() + s + d.getAsDouble()
                                + new Point(4, java.util.List.of("a")).sum() + Keep.one().next() + Keep.one().number + r;
                        }
                    }"""));

    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("p/Shape", "x/a"), Map.entry("p/Named", "x/b"), Map.entry("p/Base", "x/c"), Map.entry("p/Square", "x/d"), Map.entry("p/Point", "x/e"), Map.entry("p/BadState", "x/f"), Map.entry("p/Keep", "x/g"),
            Map.entry("p/Main", "x/Main"), Map.entry("*.area", "a"), Map.entry("*.label", "b"), Map.entry("*.side", "a"), Map.entry("*.setSide", "a"), Map.entry("*.getSide", "c"),
            Map.entry("*.col", "a"), Map.entry("*.tags", "b"), Map.entry("*.sum", "a"), Map.entry("*.ONE", "a"), Map.entry("*.one", "a"), Map.entry("*.random", "b"), Map.entry("*.next", "b"), Map.entry("*.number", "c"), Map.entry("*.add", "a"));

    private Map<String, byte[]> shrunk(boolean sourceFile) throws Exception { return Samples.shrink(Samples.compile(dir, "c" + sourceFile, 17, SOURCES), NAMES, sourceFile); }

    @Test
    void namesComeFromWhatTheShrinkerLeft() throws Exception {
        Map<String, byte[]> s = shrunk(false);
        Mappings m = new Mappings("t", "intermediary");
        ObfNames.Result r = ObfNames.apply(List.of(s), m);
        assertEquals("x/Square", m.mapClass("x/d"), "toString metni");
        assertEquals("edge", m.resolveField("x/d", "a", "D"), "toString metni");
        assertTrue(m.mapClass("x/f").startsWith("x/IllegalStateException_"), "üst sınıf: " + m.mapClass("x/f"));
        assertTrue(m.mapClass("x/a").matches("x/Interface_\\d{3}"));
        assertEquals("col", m.resolveField("x/e", "a", "I"), "record başlığı");
        assertEquals("tags", m.resolveField("x/e", "b", "Ljava/util/List;"));
        assertEquals("getEdge", m.resolveMethod("x/d", "c", "()D"));
        assertEquals("setEdge", m.resolveMethod("x/d", "a", "(D)V"));
        assertEquals("random", m.resolveField("x/g", "b", "Ljava/util/Random;"), "alanın türü");
        assertEquals("getInstance", m.resolveMethod("x/g", "a", "()Lx/g;"));
        assertEquals("nextInt", m.resolveMethod("x/g", "b", "()I"));
        assertEquals("field_int_1", m.resolveField("x/g", "c", "I"));
        assertTrue(m.resolveMethod("x/g", "a", "(I)V").matches("method_void_\\d+"));
        assertEquals("x/Main", m.mapClass("x/Main"));
        assertEquals(6 + 1, r.classes);
        assertTrue(r.hinted > 8);
        String table = ObfNames.table(r.rows, m);
        assertTrue(table.contains("sınıf\t\tx.d\t\t\tx.Square\ttoString metni"), table);
        assertTrue(table.contains("metot\tx.d\tc\t()D\tx.Square\tgetEdge\t"), table);
    }

    @Test
    void sourceFile_isTheClassName_unlessEveryClassHasTheSameOne() throws Exception {
        Mappings m = new Mappings("t", "intermediary");
        ObfNames.apply(List.of(shrunk(true)), m);
        assertEquals("x/Shape", m.mapClass("x/a"));
        assertEquals("x/BadState", m.mapClass("x/f"));
    }

    @Test
    void overridesKeepOneName_andJdkMethodsKeepTheirs() throws Exception {
        Mappings m = new Mappings("t", "intermediary");
        ObfNames.apply(List.of(shrunk(false)), m);
        String area = m.resolveMethod("x/a", "a", "()D"), label = m.resolveMethod("x/b", "b", "()Ljava/lang/String;");
        for (String c : List.of("x/c", "x/d")) assertEquals(area, m.resolveMethod(c, "a", "()D"));
        // Base.label, Named.label'i ancak Square üzerinden uygular
        assertEquals(label, m.resolveMethod("x/c", "b", "()Ljava/lang/String;"));
        assertEquals("compareTo", m.resolveMethod("x/d", "compareTo", "(Lx/d;)I"));
        assertEquals("run", m.resolveMethod("x/d", "run", "()V"));
        assertNotEquals("a", area);
    }

    @Test
    void wholeJob_compilesBehavesTheSame_andWritesTheTable() throws Exception {
        Path jar = Samples.jar(dir.resolve("k.jar"), shrunk(false));
        DecompileJob.Config cfg = Samples.config(dir, jar);
        cfg.renameObfuscated = true;
        Path out = Samples.run(cfg);
        assertEquals(Samples.text(dir.resolve("cfalse"), "p/Main"), Samples.recompiledText(dir, out, "x/Main"));
        assertTrue(Files.readString(out.resolve(DecompileJob.NAME_TABLE)).contains("x.Square"));
        assertTrue(Samples.source(out, "x/Square").contains("implements"));
        cfg.renameObfuscated = false;
        out = Samples.run(cfg);
        assertFalse(Files.exists(out.resolve(DecompileJob.NAME_TABLE)), "seçenek kapalıyken tablo yok");
        assertTrue(Files.exists(out.resolve("src/main/java/x/d.java")), "seçenek kapalıyken adlar kalır");
    }

    @Test
    void readableJar_isNotTouched() throws Exception {
        Map<String, byte[]> c = Samples.compile(dir, "r", 17, Map.of("p/Vec", "package p; public class Vec { public int x, y; int id; public Object at; void set(int x, int y) { this.x = x; this.y = y; } String s(java.util.Map m) { at = m.get(\"some name\"); return (String) at; } }"));
        Mappings m = new Mappings("t", "intermediary");
        assertTrue(ObfNames.apply(List.of(c), m).rows.isEmpty());
        assertTrue(SmartNames.suggest(c, m).isEmpty(), "x, y, id, at yazarın verdiği adlardır");
    }

    @Test
    void localNames_comeFromTypes() {
        assertEquals("i", LocalNames.ofType("I"));
        assertEquals("flag", LocalNames.ofType("Z"));
        assertEquals("itemStack", LocalNames.ofType("Lnet/minecraft/ItemStack;"));
        assertEquals("ints", LocalNames.ofType("[I"));
        assertEquals("classes", LocalNames.ofType("[Ljava/lang/Class;"));
        assertEquals("classValue", LocalNames.ofType("Ljava/lang/Class;"));
    }

    @Test
    void localNames_replaceNumberedParameters() throws Exception {
        Map<String, byte[]> c = new TreeMap<>(Samples.compile(dir, "l", 17, Map.of("p/L", "package p; public class L { static String m(String p_12_, int p_13_, int keep) { return p_12_ + p_13_ + keep; } }")));
        // --release yerel değişken tablosu yazmaz; adlar parametre tablosundan da gelebilir
        org.objectweb.asm.ClassReader cr = new org.objectweb.asm.ClassReader(c.get("p/L.class"));
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        List<String> seen = new ArrayList<>();
        cr.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, cw) {
            @Override public org.objectweb.asm.MethodVisitor visitMethod(int a, String n, String d, String s, String[] x) {
                org.objectweb.asm.MethodVisitor sink = new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) { @Override public void visitParameter(String name, int access) { seen.add(name); } };
                if (n.equals("m")) { LocalNames l = new LocalNames(sink, false, a, d); for (String p : List.of("p_12_", "p_13_", "keep")) l.visitParameter(p, 0); }
                return null;
            }
        }, 0);
        assertEquals(List.of("string", "i", "keep"), seen);
    }
}
