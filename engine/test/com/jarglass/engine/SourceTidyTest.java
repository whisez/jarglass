package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Import düzeni ve biçim: anlam değişmez, satır numaraları doğru taşınır. */
class SourceTidyTest {
    @Test
    void sortsAndDropsImports() {
        String s = SourceTidy.tidy("package p;\n\nimport java.util.Map;\nimport static java.lang.Math.max;\nimport java.util.List;\nimport java.util.Map;\nimport java.io.File;\nimport q.*;\n\nclass A {\n    Map<String, List<String>> m;\n    int x = max(1, 2);\n}\n").text();
        assertEquals("package p;\n\nimport java.util.List;\nimport java.util.Map;\nimport q.*;\n\nimport static java.lang.Math.max;\n\nclass A {\n    Map<String, List<String>> m;\n    int x = max(1, 2);\n}\n", s);
    }

    @Test
    void anImportNamedOnlyInACommentStays() {
        String s = "import java.util.List;\n\n/** {@link List} */\nclass A {\n}\n";
        assertEquals(s, SourceTidy.tidy(s).text());
    }

    @Test
    void textBlocksAndCommentsKeepTheirContent() {
        String block = "class A {\n    String s = \"\"\"\n        a  \n\n\n\t\tb \\\"\"\" c\t\n        \"\"\";\n    /* x\n  \n\n\n\ty */\n}\n";
        assertEquals(block, SourceTidy.tidy(block).text());
    }

    @Test
    void tabsBlanksAndLineEnds() {
        assertEquals("class A {\n    int a;\n\n    String t = \"\ta\"; // \"\"\"\n    char c = '\"';\n}\n",
                SourceTidy.tidy("\r\n\r\nclass A {\r\n\tint a;   \r\n\r\n\r\n\tString t = \"\ta\"; // \"\"\"\r\n    char c = '\"';\t\r\n}\r\n\r\n").text());
    }

    @Test
    void theCompilersLineNumbersMove(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("A.java");
        Files.writeString(f, "import java.util.Map;\nimport java.util.List;\n\n\nclass A {\n    List l = 1;\n}\n");
        CompileRepair.Report r = new CompileRepair.Report();
        r.firstError.put("A", "satır 6: incompatible types");
        assertArrayEquals(new int[]{1, 1}, SourceTidy.all(Map.of("A", f), r, 17));
        assertEquals("satır 4: incompatible types", r.firstError.get("A"));
        assertEquals("    List l = 1;", Files.readAllLines(f).get(3));
    }

    @Test
    void noVarBeforeJava10() {
        String s = "        var r = (Runnable & java.io.Serializable)(() -> {});\n        var n = 1;\n";
        assertEquals("        Runnable r = (Runnable & java.io.Serializable)(() -> {});\n        var n = 1;\n", SourceTidy.withoutVar(s));
    }
}
