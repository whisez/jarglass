package com.jarglass.engine;

import com.jarglass.cancel.Checkpoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static com.jarglass.engine.RawZip.type;
import static org.junit.jupiter.api.Assertions.*;

/** İşin tamamı, kötü niyetli ve bozuk girdilerle: ne olursa olsun biter ve okunabilen her sınıfı yazar. */
class RobustJobTest {
    @TempDir Path dir;

    /** Biten iş hiçbir dosyayı açık bırakmaz. Virüs tarayıcısı kısa süre tutabilir; motorun sızdırdığı tutamaç ise hiç bırakılmaz. */
    @AfterEach
    void everyFileCanBeDeleted() throws Exception {
        List<Path> left = List.of();
        for (int i = 0; i < 100; i++) {
            left = new ArrayList<>();
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                    if (p.equals(dir)) continue;
                    try { Files.deleteIfExists(p); } catch (IOException e) { left.add(p); }
                }
            }
            if (left.isEmpty()) return;
            Thread.sleep(100);
        }
        fail("açık kalan dosya: " + left);
    }

    private DecompileJob.Config config(Path jar, Path out) {
        DecompileJob.Config c = new DecompileJob.Config();
        c.input = jar.toString();
        c.output = out.toString();
        c.mapping = "none";
        c.zip = false;
        c.stallSeconds = 3;
        return c;
    }

    private Map<String, String> run(RawZip z) throws Exception { return run(z, null); }

    private Map<String, String> run(RawZip z, DecompileJob.Engine engine) throws Exception {
        Path jar = Files.write(dir.resolve("girdi.jar"), z.build()), out = dir.resolve("cikti" + System.nanoTime());
        DecompileJob job = new DecompileJob(config(jar, out));
        if (engine != null) job.engine = engine;
        job.run();
        return files(out);
    }

    /** Yol (kök klasör adı olmadan) → içerik. */
    private static Map<String, String> files(Path out) throws IOException {
        Map<String, String> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(out)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String rel = out.relativize(p).toString().replace('\\', '/');
                m.put(rel.replaceFirst("^.*?(?=(src|nested)/)", ""), new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
            }
        }
        return m;
    }

    private static RawZip plain(int n) {
        RawZip z = new RawZip();
        for (int i = 0; i < n; i++) z.add("p/C" + i + ".class", type("p/C" + i, "metin" + i));
        return z;
    }

    private static void assertAll(Map<String, String> out, int n) {
        for (int i = 0; i < n; i++) {
            String s = out.get("src/main/java/p/C" + i + ".java");
            assertNotNull(s, "C" + i + " yok: " + out.keySet());
            assertTrue(s.contains("\"metin" + i + "\""), s);
        }
    }

    /** Gerçek decompiler, ama verilen sınıfı görünce kötü davranır. */
    private DecompileJob.Engine trap(String victim, boolean hang) {
        DecompileJob real = new DecompileJob(config(dir, dir));
        return (input, libs, renamer, saver, logger) -> {
            boolean has;
            try (java.util.zip.ZipFile f = new java.util.zip.ZipFile(input.toFile())) { has = f.getEntry(victim + ".class") != null; }
            catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            if (has) {
                logger.startProcessingClass(victim);
                if (!hang) throw new StackOverflowError();
                while (true) Checkpoint.check();
            }
            real.engine.decompile(input, libs, renamer, saver, logger);
        };
    }

    @Test
    void oneClassThatHangsVineflower_isWrittenByAnotherDecompiler() throws Exception {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(90), () -> assertAll(run(plain(12), trap("p/C5", true)), 12));
        assertTrue(Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().equals("vineflower")), "arkada dönen iş kalmamalı");
    }

    @Test
    void oneClassThatOverflowsTheStack_isWrittenByAnotherDecompiler() throws Exception {
        assertAll(run(plain(12), trap("p/C5", false)), 12);
    }

    @Test
    void damagedClasses_doNotStopTheOthers() throws Exception {
        RawZip z = plain(4);
        byte[] ok = type("p/Yarim", "y");
        z.add("p/Yarim.class", Arrays.copyOf(ok, ok.length * 2 / 3));
        z.add("p/Bos.class", new byte[0]);
        z.add("p/Cop.class", "merhaba dunya, ben sinif degilim");
        assertAll(run(z), 4);
    }

    @Test
    void namesWindowsCannotHold_areWrittenAndStillCompile() throws Exception {
        RawZip z = plain(1);
        for (String n : List.of("p/a", "p/A", "p/CON", "p/aux", "p/NUL")) z.add(n + ".class", type(n, "ad " + n));
        z.add("con.txt", "kaynak1");
        z.add("x.txt", "kaynak2");
        z.add("X.txt", "kaynak3");
        Map<String, String> out = run(z);
        String all = String.join("\n", out.values());
        for (String n : List.of("p/a", "p/A", "p/CON", "p/aux", "p/NUL")) assertTrue(all.contains("\"ad " + n + "\""), n);
        for (Map.Entry<String, String> e : out.entrySet()) if (e.getKey().startsWith("src/main/java/p/")) {
            String name = e.getKey().substring(e.getKey().lastIndexOf('/') + 1).replace(".java", "");
            assertTrue(e.getValue().contains("class " + name + " "), "dosya adı sınıf adıyla aynı olmalı: " + e.getKey());
        }
        for (String r : List.of("kaynak1", "kaynak2", "kaynak3")) assertTrue(out.containsValue(r), r);
    }

    @Test
    void longTurkishPathWithSpaces_works() throws Exception {
        Path deep = dir;
        while (deep.toString().length() < 300) deep = deep.resolve("Şu ğüzel İçerik ıöç klasörü");
        Files.createDirectories(deep);
        Path jar = Files.write(deep.resolve("Örnek mod ğışİ 1.0.jar"), plain(3).build());
        DecompileJob.Config c = config(jar, deep.resolve("çıktı klasörü"));
        c.zip = true;
        new DecompileJob(c).run();
        assertAll(files(deep.resolve("çıktı klasörü")), 3);
    }

    @Test
    void nestedJars_sameNameAndTooDeep() throws Exception {
        byte[] inner = null;
        for (int depth = 8; depth >= 1; depth--) {
            RawZip z = new RawZip();
            z.add("n/D" + depth + ".class", type("n/D" + depth, "kat" + depth));
            if (inner != null) z.add("META-INF/jars/kat" + (depth + 1) + ".jar", inner);
            inner = z.build();
        }
        RawZip a = new RawZip(), b = new RawZip(), z = plain(1);
        a.add("q/A.class", type("q/A", "birinci"));
        b.add("q/B.class", type("q/B", "ikinci"));
        z.add("META-INF/jars/kat1.jar", inner);
        z.add("META-INF/jars/ayni.jar", a.build());
        z.add("META-INF/libraries/ayni.jar", b.build());
        z.add("META-INF/jars/bozuk.jar", "jar degil");
        Map<String, String> out = run(z);
        String all = String.join("\n", out.values());
        for (int d = 1; d <= 5; d++) assertTrue(all.contains("\"kat" + d + "\""), "kat " + d);
        assertTrue(out.keySet().stream().anyMatch(k -> k.endsWith("kat6.jar")), "açılmayan jar dosya olarak kalır");
        assertTrue(out.keySet().stream().anyMatch(k -> k.endsWith("bozuk.jar")), "bozuk jar dosya olarak kalır");
        assertTrue(all.contains("\"birinci\"") && all.contains("\"ikinci\""), out.keySet().toString());
    }

    @Test
    void multiRelease_mainAndNested_keepEveryVersion() throws Exception {
        RawZip in = new RawZip(), z = plain(1);
        in.add("m/M.class", type("m/M", "ic8"));
        in.add("META-INF/versions/17/m/M.class", type("m/M", "ic17"));
        z.add("META-INF/versions/9/p/C0.class", type("p/C0", "surum9"));
        z.add("META-INF/versions/21/p/C0.class", type("p/C0", "surum21"));
        z.add("META-INF/versions/99999/p/C0.class", type("p/C0", "sahte"));
        z.add("META-INF/jars/m.jar", in.build());
        Map<String, String> out = run(z);
        assertAll(out, 1);
        assertTrue(out.get("src/main/java9/p/C0.java").contains("\"surum9\""));
        assertTrue(out.get("src/main/java21/p/C0.java").contains("\"surum21\""));
        String all = String.join("\n", out.values());
        assertTrue(all.contains("\"ic8\"") && all.contains("\"ic17\""), out.keySet().toString());
    }
}
