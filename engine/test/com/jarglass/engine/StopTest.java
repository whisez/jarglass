package com.jarglass.engine;

import com.jarglass.cancel.Checkpoint;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Takılan iş gerçekten durur, ilerleyen iş rahat bırakılır, tek kötü sınıf diğerlerini götürmez. */
class StopTest {
    private static void spin() { while (true) Checkpoint.check(); }

    /** Bitmeyen döngü; her turda bütün hataları yutar (decompiler'ların yaptığı gibi). Yalnız testin kendi ürettiği sınıf yüklenir. */
    private static byte[] endless() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "t/Endless", null, "java/lang/Object", new String[]{"java/lang/Runnable"});
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        m.visitCode(); m.visitVarInsn(Opcodes.ALOAD, 0); m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false); m.visitInsn(Opcodes.RETURN); m.visitMaxs(0, 0); m.visitEnd();
        m = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
        Label from = new Label(), to = new Label(), handler = new Label(), outer = new Label();
        m.visitTryCatchBlock(from, to, handler, "java/lang/RuntimeException");
        m.visitCode();
        m.visitInsn(Opcodes.ICONST_0);
        m.visitVarInsn(Opcodes.ISTORE, 1);
        m.visitLabel(outer);
        m.visitLabel(from);
        m.visitIincInsn(1, 1);
        m.visitVarInsn(Opcodes.ILOAD, 1);
        m.visitJumpInsn(Opcodes.IFNE, from);
        m.visitLabel(to);
        m.visitJumpInsn(Opcodes.GOTO, outer);
        m.visitLabel(handler);
        m.visitInsn(Opcodes.POP);
        m.visitJumpInsn(Opcodes.GOTO, outer);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static Runnable load(byte[] b) throws Exception {
        return (Runnable) new ClassLoader(StopTest.class.getClassLoader()) {
            Class<?> def() { return defineClass("t.Endless", b, 0, b.length); }
        }.def().getConstructor().newInstance();
    }

    @Test
    void wovenLoop_endsOnInterrupt_evenBehindACatchAll() throws Exception {
        Thread t = new Thread(load(Interruptible.weave(endless())));
        t.setDaemon(true);
        t.start();
        Thread.sleep(200);
        assertTrue(t.isAlive());
        t.setUncaughtExceptionHandler((x, e) -> {});
        t.interrupt();
        t.join(3000);
        assertFalse(t.isAlive(), "örülmüş döngü kesilince bitmeli");
    }

    @Test
    void threadStop_becomesInterrupt() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "t/Kill", null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_STATIC, "k", "(Ljava/lang/Thread;)V", null, null);
        m.visitCode(); m.visitVarInsn(Opcodes.ALOAD, 0); m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "stop", "()V", false); m.visitInsn(Opcodes.RETURN); m.visitMaxs(0, 0); m.visitEnd();
        ClassScan s = ClassScan.of(Interruptible.weave(cw.toByteArray()));
        assertTrue(s.utf8.contains("interrupt") && !s.utf8.contains("stop"));
    }

    @Test
    void silentWork_isStopped_withItsHelperThreads_andNamesTheSuspect() {
        Watchdog.Activity act = new Watchdog.Activity();
        List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
        Watchdog.Failed f = assertThrows(Watchdog.Failed.class, () -> Watchdog.run("t", 1000, act, () -> {
            act.enter("p/Biten"); act.leave();
            for (int i = 0; i < 2; i++) {
                String name = "p/Takilan" + i;
                Thread h = new Thread(() -> { act.enter(name + "$Ic"); spin(); });
                threads.add(h);
                h.setUncaughtExceptionHandler((x, e) -> {});
                h.start();
            }
            threads.add(Thread.currentThread());
            spin();
        }));
        assertTrue(f.stalled);
        assertEquals(List.of("p/Takilan0", "p/Takilan1"), f.suspects);
        assertTrue(f.getMessage().endsWith("durduruldu"), f.getMessage());
        assertTrue(act.cancelled);
        for (Thread t : threads) assertFalse(t.isAlive(), "arka planda dönen iş kalmamalı");
    }

    @Test
    void slowButLivingWork_isLeftAlone() throws Exception {
        Watchdog.Activity act = new Watchdog.Activity();
        AtomicBoolean end = new AtomicBoolean();
        Watchdog.run("t", 700, act, () -> {
            for (int i = 0; i < 12; i++) { Thread.sleep(250); act.beat(); } // toplam 3 sn, sınırın dört katı
            end.set(true);
        });
        assertTrue(end.get());
    }

    @Test
    void errorsOfTheWork_comeBackWithASuspect() {
        Watchdog.Activity act = new Watchdog.Activity();
        Watchdog.Failed f = assertThrows(Watchdog.Failed.class, () -> Watchdog.run("t", 5000, act, () -> { act.enter("p/A"); throw new StackOverflowError(); }));
        assertFalse(f.stalled);
        assertEquals(List.of("p/A"), f.suspects);
        assertInstanceOf(StackOverflowError.class, f.getCause());
    }

    @Test
    void oneBadClass_costsOnlyItself() throws Exception {
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 100; i++) all.add("C" + i);
        for (int mode = 0; mode < 3; mode++) { // 0: takılır ve bilinir, 1: hata, kimse bilinmez, 2: hata, masumlar da şüpheli
            int kind = mode;
            Set<String> written = new HashSet<>();
            AtomicInteger runs = new AtomicInteger();
            Map<String, String> lost = Isolator.run(all, written::contains, (part, again) -> {
                runs.incrementAndGet();
                if (part.contains("C37")) throw new Watchdog.Failed("x", null, kind == 0 ? List.of("C37") : kind == 1 ? List.of() : List.of("C36", "C37", "C38"), kind == 0);
                written.addAll(part);
            }, f -> {}, 10_000);
            assertEquals(Set.of("C37"), lost.keySet());
            assertEquals(99, written.size());
            assertTrue(runs.get() <= (mode == 0 ? 2 : mode == 1 ? 16 : 5), "mod " + mode + ": " + runs + " koşu");
        }
    }

    @Test
    void hangingCfr_losesOnlyTheHangingClass() {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 40; i++) names.add("p/C" + i);
        Map<String, String> out = assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () ->
                CfrFallback.decompileParallel(names, 2, System.currentTimeMillis() + 60_000, 700, (part, sink) -> {
                    for (String n : part) { if (n.equals("p/C5")) spin(); sink.accept(n + ".java", "class"); }
                }));
        assertEquals(39, out.size());
        assertFalse(out.containsKey("p/C5.java"));
    }
}
