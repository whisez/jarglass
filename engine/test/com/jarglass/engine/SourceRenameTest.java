package com.jarglass.engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Bitmiş çıktıda elle ad değiştirme: her yerde, denetlenerek, geri alınabilir. */
class SourceRenameTest {
    @TempDir Path dir;
    private Path out, jar;

    @BeforeEach
    void output() throws Exception {
        Map<String, byte[]> c = new TreeMap<>(Samples.compile(dir, "c", 17, Map.of(
                "p/Animal", "package p; public interface Animal<T> { String noise(T loud); }",
                "p/Dog", "package p; public class Dog implements Animal<Integer>, Runnable { public static int count; private int age = 3; public String noise(Integer loud) { return \"noise\" + loud + age; } public String noise(String other) { return other; } public void run() { count++; } int grow(int by) { return by + count; } public static class Tag { public int age = 7; } }",
                "p/Pup", "package p; public class Pup extends Dog { public String noise(Integer loud) { return super.noise(loud) + \"!\"; } }",
                "p/Pair", "package p; public record Pair(int left, String right) { int twice() { return left * 2; } }",
                "q/Main", "package q; import p.*; public class Main { static String call(java.util.function.Function<Integer, String> f, int v) { return f.apply(v); } public static String text() { Dog d = new Pup(); d.run(); Animal<Integer> a = d; int total = Dog.count; return a.noise(1) + call(d::noise, 2) + d.noise(\"x\") + new Dog.Tag().age + total + new Pair(4, \"r\").left() + new Pair(1, \"s\"); } }")));
        c.put("fabric.mod.json", Samples.text("{\"id\":\"p\",\"entrypoints\":{\"main\":[\"p.Dog\"]}}"));
        jar = Samples.jar(dir.resolve("m.jar"), c);
        out = Samples.run(Samples.config(dir, jar));
    }

    private Map<String, Object> rename(String kind, String cls, String name, String desc, String to) throws IOException {
        return SourceRename.apply(out, new SourceRename.Op(kind, cls, name, desc, to), false);
    }

    private Map<String, byte[]> snapshot() throws IOException {
        Map<String, byte[]> m = Samples.tree(out);
        m.keySet().removeIf(k -> k.endsWith(".jar") || k.endsWith(SourceRename.HISTORY));
        return m;
    }

    private void same(Map<String, byte[]> before) throws IOException {
        Map<String, byte[]> now = snapshot();
        assertEquals(before.keySet(), now.keySet());
        for (String k : before.keySet()) assertArrayEquals(before.get(k), now.get(k), k);
    }

    @Test
    void method_changesWithItsWholeFamily_andComesBack() throws Exception {
        Map<String, byte[]> before = snapshot();
        String text = Samples.recompiledText(dir, out, "q/Main");
        Map<String, Object> r = rename("method", "p/Pup", "noise", "(Ljava/lang/Integer;)Ljava/lang/String;", "bark");
        assertEquals(4, r.get("files"));
        assertTrue(Samples.source(out, "p/Animal").contains("String bark("));
        String dog = Samples.source(out, "p/Dog"), main = Samples.source(out, "q/Main");
        assertTrue(dog.contains("bark(Integer") && dog.contains("noise(String") && dog.contains("\"noise\""), dog);
        assertTrue(main.contains("::bark") && main.contains(".noise(\"x\")"), main);
        assertTrue(Samples.source(out, "p/Pup").contains("super.bark("));
        assertEquals(text, Samples.recompiledText(dir, out, "q/Main"));
        assertTrue(Files.readString(out.resolve(".jarglass.d/symbols.jsonl")).contains("\"bark\""));
        assertFalse(((List<?>) OutputIndex.usages(out, "p/Animal", "method", "bark", "").get("usages")).isEmpty());
        assertEquals(0, SourceRename.undo(out).get("left"));
        same(before);
        assertThrows(IOException.class, () -> SourceRename.undo(out));
    }

    @Test
    void class_movesItsFile_andMetadataFollows() throws Exception {
        Map<String, byte[]> before = snapshot();
        Map<String, Object> r = rename("class", "p/Dog", "", "", "Hound");
        assertEquals(Map.of("src/main/java/p/Dog.java", "src/main/java/p/Hound.java"), r.get("moved"));
        assertFalse(Files.exists(out.resolve("src/main/java/p/Dog.java")));
        assertTrue(Samples.source(out, "p/Pup").contains("extends Hound"));
        assertTrue(Files.readString(out.resolve("src/main/resources/fabric.mod.json")).contains("p.Hound"));
        rename("class", "p/Hound$Tag", "", "", "Label");
        assertTrue(Samples.source(out, "q/Main").contains("Hound.Label"));
        assertTrue(Samples.recompiledText(dir, out, "q/Main").startsWith("noise13!"));
        SourceRename.undo(out);
        SourceRename.undo(out);
        same(before);
    }

    @Test
    void field_onlyTheOneMeant_andRecordComponentsStayTogether() throws Exception {
        rename("field", "p/Dog", "age", "I", "years");
        String dog = Samples.source(out, "p/Dog");
        assertTrue(dog.contains("private int years") && dog.contains("public int age"), dog);
        assertTrue(Samples.source(out, "q/Main").contains("Tag().age") || Samples.source(out, "q/Main").contains(".age"));
        rename("field", "p/Pair", "left", "I", "first");
        String pair = Samples.source(out, "p/Pair");
        assertTrue(pair.contains("int first,") && !pair.contains("left"), pair);
        assertTrue(Samples.source(out, "q/Main").contains(".first()"));
        Samples.recompiledText(dir, out, "q/Main");
    }

    @Test
    void refusesWhatWouldBreakTheCode_andChangesNothing() throws Exception {
        Map<String, byte[]> before = snapshot();
        String[][] bad = {
                {"method", "p/Dog", "run", "()V", "go"},                                       // JDK'dan geliyor
                {"field", "p/Dog", "age", "I", "count"},                                       // dolu ad
                {"field", "p/Dog", "age", "I", "class"},                                       // Java sözcüğü
                {"field", "p/Dog", "age", "I", "a b"},
                {"field", "p/Dog", "yok", "I", "x"},
                {"class", "p/Dog", "", "", "Pup"},
                {"class", "p/Dog", "", "", "String"},
                {"method", "p/Dog", "noise", "(Ljava/lang/Integer;)Ljava/lang/String;", "<init>"}};
        for (String[] b : bad) {
            IOException e = assertThrows(IOException.class, () -> rename(b[0], b[1], b[2], b[3], b[4]), String.join(" ", b));
            assertFalse(e instanceof SourceRename.Doubt, String.join(" ", b));
        }
        // yerel değişkenin adı, alanın yerine geçerdi
        rename("field", "p/Dog", "age", "I", "loud2");
        SourceRename.undo(out);
        assertThrows(IOException.class, () -> rename("field", "p/Dog", "count", "I", parameter()));
        same(before);
        assertTrue(SourceRename.remembered(out).isEmpty());
    }

    private String parameter() throws IOException {
        var m = java.util.regex.Pattern.compile("grow\\(int (\\w+)\\)").matcher(Samples.source(out, "p/Dog"));
        assertTrue(m.find());
        return m.group(1);
    }

    @Test
    void namesSurviveExtractingAgain() throws Exception {
        rename("class", "p/Pup", "", "", "Puppy");
        rename("method", "p/Puppy", "noise", "(Ljava/lang/Integer;)Ljava/lang/String;", "bark");
        Samples.run(Samples.config(dir, jar));
        assertTrue(Samples.source(out, "p/Puppy").contains("bark("));
        assertEquals(2, SourceRename.remembered(out).size());
        SourceRename.undo(out);
        SourceRename.undo(out);
        assertTrue(Samples.source(out, "p/Pup").contains("noise("));
    }
}
