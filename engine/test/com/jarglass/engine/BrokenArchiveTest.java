package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.jar.JarFile;

import static com.jarglass.engine.RawZip.type;
import static org.junit.jupiter.api.Assertions.*;

/** Bozuk, sahte ve tuzaklı arşivler: okunabilen her şey alınır, gerisi söylenir, hiçbir şey sınırsız açılmaz. */
class BrokenArchiveTest {
    @TempDir Path dir;

    private JarContents read(RawZip z) throws IOException { return read(z.build()); }
    private JarContents read(byte[] b) throws IOException { return JarContents.read(Files.write(dir.resolve("x.jar"), b)); }
    private static boolean noted(JarContents j, String part) { return j.notes.stream().anyMatch(n -> n.contains(part)); }

    @Test
    void lyingHeaders_loseNothing() throws Exception {
        RawZip z = new RawZip();
        z.add("p/A.class", type("p/A", "a"));
        z.add("p/B.class", type("p/B", "b"));
        z.add("p/C.class", type("p/C", "c"));
        Set<String> all = Set.of("p/A.class", "p/B.class", "p/C.class");
        z.count = 1;
        assertEquals(all, read(z).entries.keySet(), "sahte girdi sayısı");
        z.count = -1;
        z.tableOffset = 0xFFFFFFFFL;
        assertEquals(all, read(z).entries.keySet(), "sahte tablo adresi");
        z.tableOffset = 7;
        z.prefix = "MZ öne eklenmiş çöp".getBytes(StandardCharsets.UTF_8);
        assertEquals(all, read(z).entries.keySet(), "öne eklenmiş veri");
        z.tableOffset = -1;
        z.entries.get(1).shifted(5);
        JarContents j = read(z);
        assertEquals(all, j.entries.keySet(), "yanlış yerel başlık adresi");
        assertArrayEquals(type("p/B", "b"), j.entries.get("p/B.class"));
    }

    @Test
    void fakeEncryptionFlagAndFakeFolder_areSeenThrough() throws Exception {
        RawZip z = new RawZip();
        z.add("p/A.class", type("p/A", "a")).encrypted();
        z.add("p/B.class/", type("p/B", "b"));
        z.add("p/", "");
        assertEquals(Set.of("p/A.class", "p/B.class"), read(z).entries.keySet());
    }

    @Test
    void hostileNames_neverLeaveTheFolder_andTheirClassesAreKept() throws Exception {
        RawZip z = new RawZip();
        z.add("../../p/Slip.class", type("p/Slip", "s"));
        z.add("../../disari.txt", "x");
        z.add("a/../../b.txt", "x");
        z.add("k\u0001t.txt", "x");
        z.add("u".repeat(4000) + ".txt", "x");
        z.add("/kok.txt", "x");
        JarContents j = read(z);
        assertEquals(Set.of("p/Slip.class", "kok.txt"), j.entries.keySet());
        assertEquals(4, j.notes.stream().filter(n -> n.startsWith("Geçersiz adlı")).count(), j.notes.toString());
        assertTrue(j.notes.stream().allMatch(n -> n.length() < 300));
    }

    @Test
    void hostileName_doesNotReplaceTheRealClass() throws Exception {
        for (boolean first : new boolean[]{true, false}) {
            RawZip z = new RawZip();
            if (first) z.add("../p/A.class", type("p/A", "sahte"));
            z.add("p/A.class", type("p/A", "asil"));
            if (!first) z.add("../p/A.class", type("p/A", "sahte"));
            assertArrayEquals(type("p/A", "asil"), read(z).entries.get("p/A.class"));
        }
    }

    @Test
    void duplicateNames_theOneTheJvmLoads_unlessItIsJunk() throws Exception {
        RawZip z = new RawZip();
        z.add("p/A.class", type("p/A", "ilk"));
        z.add("p/A.class", type("p/A", "son"));
        byte[] b = z.build();
        JarContents j = read(b);
        try (JarFile f = new JarFile(dir.resolve("x.jar").toFile())) {
            assertArrayEquals(f.getInputStream(f.getEntry("p/A.class")).readAllBytes(), j.entries.get("p/A.class"), "JVM ile aynı seçim");
        }
        assertArrayEquals(type("p/A", "son"), JarContents.read("ic.jar", b).entries.get("p/A.class"), "iç içe jar da aynı seçer");
        z.add("p/A.class", "sinif degil");
        assertArrayEquals(type("p/A", "son"), read(z).entries.get("p/A.class"));
        assertArrayEquals(type("p/A", "son"), JarContents.read("ic.jar", z.build()).entries.get("p/A.class"));
    }

    @Test
    void truncatedFile_keepsWhatIsThere_andDoesNotSpillNestedJars() throws Exception {
        RawZip inner = new RawZip();
        inner.add("ic/Gizli.class", type("ic/Gizli", "g"));
        inner.add("ic/Gizli2.class", type("ic/Gizli2", "g"));
        RawZip z = new RawZip();
        z.add("p/A.class", type("p/A", "a"));
        z.add("META-INF/jars/ic.jar", inner.build()).stored();
        z.add("p/B.class", type("p/B", "b"));
        z.add("p/C.class", type("p/C", "c"));
        byte[] b = z.build();
        JarContents j = read(Arrays.copyOf(b, b.length * 62 / 100));
        assertTrue(j.entries.keySet().containsAll(Set.of("p/A.class", "META-INF/jars/ic.jar")), j.entries.keySet().toString());
        assertTrue(j.entries.keySet().stream().noneMatch(n -> n.startsWith("ic/")), "iç jar'ın sınıfları dışarı saçılmamalı");
        assertTrue(noted(j, "Dosya yarım"));
        for (int cut = 0; cut < b.length; cut += 7) { // hiçbir kesim noktası çökertmez
            try { read(Arrays.copyOf(b, cut)); } catch (IOException expected) {}
            try { JarContents.read("ic.jar", Arrays.copyOf(b, cut)); } catch (IOException expected) {}
        }
    }

    @Test
    void randomDamage_neverEscapesAsAnythingButIOException() throws Exception {
        RawZip z = new RawZip();
        for (int i = 0; i < 6; i++) z.add("p/C" + i + ".class", type("p/C" + i, "metin " + i));
        z.entries.get(2).stored();
        byte[] good = z.build();
        java.util.Random r = new java.util.Random(4);
        for (int n = 0; n < 3000; n++) {
            byte[] b = good.clone();
            for (int k = 1 + r.nextInt(6); k > 0; k--) b[r.nextInt(b.length)] = (byte) (r.nextBoolean() ? 0xff : r.nextInt());
            try { read(b); } catch (IOException expected) {}
            try { JarContents.read("ic.jar", b); } catch (IOException expected) {}
        }
    }

    @Test
    void bombs_costNeitherMemoryNorTime_andTheRestIsRead() throws Exception {
        byte[] zeros = new byte[(int) JarContents.MAX_ENTRY + 1_000_000];
        RawZip z = new RawZip();
        z.add("bomba.bin", zeros);
        z.add("yalanci.bin", zeros).claims(10);
        z.add("p/A.class", type("p/A", "a"));
        byte[] b = z.build();
        zeros = null;
        assertTrue(b.length < 2_000_000);
        assertTimeoutPreemptively(Duration.ofSeconds(40), () -> {
            JarContents j = read(b);
            assertTrue(j.entries.containsKey("p/A.class"));
            assertFalse(j.entries.containsKey("bomba.bin"));
            assertTrue(j.entries.values().stream().mapToLong(x -> x.length).sum() < JarContents.MAX_ENTRY);
            assertTrue(noted(j, "sınırı aşıyor"), j.notes.toString());
            JarContents nested = JarContents.read("ic.jar", b);
            assertTrue(nested.entries.containsKey("p/A.class"));
            assertFalse(nested.entries.containsKey("bomba.bin"));
        });
    }

    @Test
    void overlappingBomb_isGivenUpInsteadOfRunningForHours() throws Exception {
        // binlerce girdi aynı sıkıştırılmış veriyi gösterir: 300 KB'lık dosya terabaytlara açılır
        RawZip z = new RawZip();
        z.add("b0", new byte[(int) JarContents.MAX_ENTRY + 1000]).claims(5);
        byte[] one = z.build();
        java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(one).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int table = in.getInt(one.length - 6), copies = 60_000;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(one, 0, table);
        for (int i = 0; i < copies; i++) {
            byte[] name = String.format("b%05d", i).getBytes(StandardCharsets.UTF_8), rec = Arrays.copyOfRange(one, table, table + 46);
            rec[28] = (byte) name.length;
            out.writeBytes(rec);
            out.writeBytes(name);
        }
        int size = out.size() - table;
        java.nio.ByteBuffer end = java.nio.ByteBuffer.allocate(22).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        end.putInt(0x06054b50).putInt(0).putShort((short) copies).putShort((short) copies).putInt(size).putInt(table);
        out.writeBytes(end.array());
        byte[] b = out.toByteArray();
        assertTimeoutPreemptively(Duration.ofSeconds(90), () -> {
            JarContents j = read(b);
            assertTrue(j.notes.size() <= 202, "not sayısı sınırlı");
            assertTrue(j.notes.get(j.notes.size() - 1).contains("okunmadan bırakıldı"), j.notes.get(j.notes.size() - 1));
        });
    }

    @Test
    void nestedJars_shareOneLimit() throws Exception {
        RawZip z = new RawZip();
        z.add("a.bin", new byte[60 << 20]);
        z.add("b.txt", "x");
        byte[] b = z.build();
        JarContents.Room room = new JarContents.Room();
        long kept = 0;
        for (int i = 0; i < JarContents.MAX_TOTAL / (60 << 20) + 3; i++) {
            JarContents j = JarContents.read("n.jar", b, room);
            kept += j.entries.values().stream().mapToLong(x -> x.length).sum();
        }
        assertTrue(kept <= JarContents.MAX_TOTAL, kept + " > " + JarContents.MAX_TOTAL);
    }

    @Test
    void notAnArchive_isSaidPlainly() {
        IOException e = assertThrows(IOException.class, () -> read("merhaba".getBytes(StandardCharsets.UTF_8)));
        assertTrue(e.getMessage().contains("geçerli bir JAR/ZIP değil"), e.getMessage());
        assertThrows(IOException.class, () -> read(new byte[0]));
    }

    private String refusal(byte[] b) { return assertThrows(IOException.class, () -> read(b)).getMessage(); }

    @Test
    void encryptedFile_isNotCalledBroken() {
        for (int size : new int[]{4096, 70_000, 9 << 20}) {
            byte[] b = new byte[size];
            new java.util.Random(size).nextBytes(b);
            assertTrue(refusal(b).contains("şifreli ya da bilinmeyen bir biçimde"), size + ": " + refusal(b));
        }
        byte[] half = new byte[200_000]; // indirme yarıda kalmış: sonu sıfır
        new java.util.Random(1).nextBytes(half);
        Arrays.fill(half, 90_000, half.length, (byte) 0);
        assertTrue(refusal(half).contains("geçerli bir JAR/ZIP değil"), refusal(half));
    }

    @Test
    void otherFormats_areNamed() {
        byte[] b = new byte[50_000];
        new java.util.Random(2).nextBytes(b);
        System.arraycopy(new byte[]{'7', 'z', (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C}, 0, b, 0, 6);
        assertTrue(refusal(b).contains("7z arşivi"), refusal(b));
        assertTrue(refusal("\n<!DOCTYPE html><html>404</html>".getBytes(StandardCharsets.UTF_8)).contains("web sayfası"));
    }
}
