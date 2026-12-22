package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Motor, onu başlatan süreç nasıl ölürse ölsün arkada kalmaz. */
class ProcessEndTest {
    @TempDir Path dir;

    /** Kendisi hiçbir şey yapmadan bekleyen süreç: ölen uygulamanın yerine geçer. */
    public static final class Sleeper { public static void main(String[] a) throws Exception { Thread.sleep(120_000); } }
    /** Çocuk başlatıp bekleyen süreç: motorun yerine geçer. */
    public static final class Worker {
        public static void main(String[] a) throws Exception {
            com.jarglass.cancel.ParentWatch.start();
            Process child = new ProcessBuilder(java(), "-cp", cp(), Sleeper.class.getName()).start();
            Files.writeString(Path.of(a[0]), Long.toString(child.pid()));
            Thread.sleep(120_000);
        }
    }

    /** JUnit sınıfları kendi yükleyicisiyle açar; başlatılan süreç onların yerini ayrıca bilmeli. */
    static String cp() {
        try {
            return Path.of(ProcessEndTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()) + java.io.File.pathSeparator
                    + Path.of(com.jarglass.cancel.ParentWatch.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException e) { throw new IllegalStateException(e); }
    }

    static String java() { return ProcessHandle.current().info().command().orElse("java"); }

    private Process start(String... args) throws Exception {
        List<String> l = new ArrayList<>(List.of(java()));
        l.addAll(List.of(args));
        return new ProcessBuilder(l).redirectErrorStream(true).redirectOutput(dir.resolve("log" + System.nanoTime() + ".txt").toFile()).start();
    }

    @Test
    void killedParent_takesTheEngineAndItsChildrenAlong() throws Exception {
        String cp = cp();
        Path note = dir.resolve("pid");
        Process parent = start("-cp", cp, Sleeper.class.getName());
        Process worker = start("-Djarglass.parent=" + parent.pid(), "-cp", cp, Worker.class.getName(), note.toString());
        ProcessHandle child = null;
        try {
            for (int i = 0; i < 100 && (!Files.exists(note) || Files.size(note) == 0); i++) Thread.sleep(100);
            child = ProcessHandle.of(Long.parseLong(Files.readString(note))).orElseThrow();
            Thread.sleep(1500);
            assertTrue(worker.isAlive() && child.isAlive(), "ebeveyn yaşarken çalışır");
            parent.destroyForcibly();
            assertTrue(worker.waitFor(8, TimeUnit.SECONDS), "motor kapanmalı");
            assertEquals(4, worker.exitValue());
            for (int i = 0; i < 30 && child.isAlive(); i++) Thread.sleep(100);
            assertFalse(child.isAlive(), "motorun çocuğu da kapanmalı");
        } finally {
            parent.destroyForcibly();
            worker.destroyForcibly();
            if (child != null) child.destroyForcibly();
        }
    }

    @Test
    void parentAlreadyGone_endsAtOnce() throws Exception {
        Process gone = start("-version");
        gone.waitFor();
        Process worker = start("-Djarglass.parent=" + gone.pid(), "-cp", cp(), Worker.class.getName(), dir.resolve("p2").toString());
        try { assertTrue(worker.waitFor(10, TimeUnit.SECONDS)); } finally { worker.destroyForcibly(); }
    }

    @Test
    void encodedArguments_areReadBack() throws Exception {
        String path = "C:\\Kullanıcılar\\Şule Ğ\\日本.jar";
        assertEquals(path, Main.argument("b64:" + Base64.getEncoder().encodeToString(path.getBytes(StandardCharsets.UTF_8))));
        assertEquals("düz.jar", Main.argument("düz.jar"));
    }
}
