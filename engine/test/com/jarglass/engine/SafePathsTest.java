package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Arşivdeki her ad Windows'ta yazılabilir, klasörün içinde kalır ve başka bir girdinin üstüne yazmaz. */
class SafePathsTest {
    @TempDir Path dir;

    @Test
    void everyNameGetsItsOwnWritableFile() throws Exception {
        List<String> names = new ArrayList<>(List.of("a.txt", "A.txt", "A.TXT", "CON", "con.txt", "aux.foo.java", "NUL .txt", "COM1/x", "lpt9.log", "com\u00b9.txt", "CONIN$",
                "son.", "bosluk ", "a<b>:c|d?.txt", "x/../../../kacis.txt", "/kok.txt", "C:\\disk.txt", "\u03c3.txt", "\u03c2.txt", "ğüşıöçİ/Türkçe ad.txt",
                "dosya", "dosya/icinde.txt", "Klasor/x", "klasor", "klasor/y", "u".repeat(300) + ".java", "u".repeat(301) + ".java", "\ud83d\ude00".repeat(90) + ".txt"));
        names.add("derin/".repeat(60) + "x.txt");
        SafePaths p = new SafePaths(dir);
        Map<Path, String> written = new LinkedHashMap<>();
        for (String n : names) {
            Path f = p.resolve(n);
            assertTrue(f.startsWith(dir), n);
            Files.createDirectories(f.getParent());
            Files.writeString(f, n, java.nio.file.StandardOpenOption.CREATE_NEW); // var olanın üstüne yazmak hata verir
            written.put(f, n);
        }
        for (Map.Entry<Path, String> e : written.entrySet()) assertEquals(e.getValue(), Files.readString(e.getKey()));
        assertEquals(p.resolve("a.txt"), p.resolve("a.txt"), "aynı ad aynı dosya");
        assertNotEquals(p.resolve("ı/x").toString(), p.resolve("i/x").toString()); // Path.equals ikisini bir sayar, NTFS saymaz
    }

    @Test
    void classesThatNeedAnotherFile_areRenamedInTheSourceToo() {
        Mappings m = new Mappings("Yok", "intermediary");
        String longName = "p/" + "Uzun".repeat(60);
        DecompileJob.fixFileNames(m, new TreeSet<>(List.of("p/a", "p/A", "p/CON", "p/Normal", "p/q", longName)), Set.of("p", "p/q"));
        assertEquals("p/CON_", m.mapClass("p/CON"));
        assertEquals("p/Normal", m.mapClass("p/Normal"));
        assertNotEquals(m.mapClass("p/a").toLowerCase(Locale.ROOT), m.mapClass("p/A").toLowerCase(Locale.ROOT));
        assertEquals("p/q_", m.mapClass("p/q"), "paketle aynı adlı sınıf");
        assertEquals(m.mapClass("p/CON") + "$Ic", m.mapClass("p/CON$Ic"));
        assertTrue(m.mapClass(longName).length() < 110);
    }
}
