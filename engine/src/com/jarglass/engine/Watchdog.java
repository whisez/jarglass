package com.jarglass.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Time limits for work that may never end. The work runs in a thread group of its own; when it shows no sign of life
 * for too long, every thread of the group is interrupted, which ends it (see {@link Interruptible}).
 */
final class Watchdog {
    private Watchdog() {}

    interface Work { void run() throws Exception; }

    private static final long TICK = 250;
    /** A class that is being worked on for this long is named to the UI: if the process dies, it is the suspect. */
    static final long SLOW_MS = 2000;

    /** Signs of life of one piece of work, and what each of its threads is busy with. */
    static class Activity {
        private volatile long beats;
        volatile boolean cancelled;
        private static final class Task {
            final String name;
            final long since = System.nanoTime();
            int depth = 1;
            Task(String name) { this.name = name; }
        }
        private final Map<Thread, Task> tasks = new ConcurrentHashMap<>();
        private List<String> reported = List.of();

        /** Changes for as long as the work goes on. */
        long pulse() { return beats; }

        void beat() { beats++; } // lost updates do not matter, only that the value moves

        /** The current thread starts on a class. Nested classes count as part of their outer class. */
        void enter(String cls) {
            beats++;
            String name = DecompileJob.groupOf(cls);
            Task t = tasks.get(Thread.currentThread());
            if (t != null && t.name.equals(name)) t.depth++;
            else tasks.put(Thread.currentThread(), new Task(name)); // a class that ended in an exception never says so
        }

        void leave() {
            beats++;
            Task t = tasks.get(Thread.currentThread());
            if (t != null && --t.depth <= 0) tasks.remove(Thread.currentThread());
        }

        /** What the threads are working on right now, if they have been for at least this long. */
        List<String> busy(long minMs) {
            TreeSet<String> s = new TreeSet<>();
            for (Task t : tasks.values()) if ((System.nanoTime() - t.since) / 1_000_000 >= minMs) s.add(t.name);
            return new ArrayList<>(s);
        }

        private void report() {
            List<String> slow = busy(SLOW_MS);
            if (slow.equals(reported)) return;
            reported = slow;
            Out.emit("busy", Map.of("classes", slow));
        }
    }

    /** The work did not get to its end. */
    static final class Failed extends Exception {
        /** What was being worked on at that moment; empty when that is not known. */
        final List<String> suspects;
        /** It showed no sign of life any more, as opposed to: it threw. */
        final boolean stalled;

        Failed(String message, Throwable cause, List<String> suspects, boolean stalled) {
            super(message, cause);
            this.suspects = suspects;
            this.stalled = stalled;
        }
    }

    /**
     * Runs the work and waits for it. Silence is counted in ticks of this loop, not by the clock: a computer that was
     * asleep, or a JVM that stood still for a long garbage collection, is no reason to give up.
     */
    static void run(String name, long limitMs, Activity act, Work work) throws Failed, InterruptedException {
        Throwable[] failure = new Throwable[1];
        ThreadGroup group = new ThreadGroup(name);
        Thread t = new Thread(group, () -> {
            try {
                work.run();
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, name, 256L << 20);
        t.setDaemon(true);
        t.start();
        long seen = act.pulse(), silent = 0;
        while (true) {
            t.join(TICK);
            if (!t.isAlive()) break;
            act.report();
            if (act.pulse() != seen) { seen = act.pulse(); silent = 0; continue; }
            if ((silent += TICK) < limitMs) continue;
            List<String> suspects = act.busy(0);
            act.cancelled = true; // whatever it still writes no longer counts
            boolean stopped = stop(group, t);
            throw new Failed(limitMs / 1000 + " sn boyunca ilerleme olmadı, " + (stopped ? "durduruldu" : "bırakıldı"), null, suspects, true);
        }
        if (failure[0] != null) throw new Failed(Main.explain(failure[0]), failure[0], act.busy(0), false);
    }

    private static boolean stop(ThreadGroup group, Thread main) throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            group.interrupt(); // again and again: a thread may have been started, or have cleared its flag, meanwhile
            if (main.isAlive()) main.join(100);
            else Thread.sleep(100); // its helpers may need a moment longer
            if (group.activeCount() == 0) return true;
        }
        Thread[] left = new Thread[group.activeCount() + 8];
        int n = group.enumerate(left);
        for (int i = 0; i < n; i++) left[i].setPriority(Thread.MIN_PRIORITY);
        return n == 0;
    }

    /**
     * Last resort for the engine as a whole: when nothing has been reported for this long, the process says where it
     * hangs and ends itself, instead of looking busy for ever.
     */
    static void guardProcess(Thread main, long limitMs) {
        Thread t = new Thread(() -> {
            long seen = Out.events(), silent = 0;
            try {
                while (main.isAlive()) {
                    Thread.sleep(1000);
                    if (Out.events() != seen) { seen = Out.events(); silent = 0; continue; }
                    if ((silent += 1000) >= limitMs) break;
                }
            } catch (InterruptedException e) { return; }
            if (!main.isAlive()) return;
            StringBuilder at = new StringBuilder();
            for (StackTraceElement e : main.getStackTrace()) at.append("\tat ").append(e).append('\n');
            System.err.println("Motor yanıt vermiyor:\n" + at);
            Out.emit("error", Map.of("msg", "Motor takıldı: " + limitMs / 60_000 + " dakikadır hiçbir ilerleme yok (aşama: " + Out.currentStage() + ")", "detail", at.toString()));
            com.jarglass.cancel.ParentWatch.killChildren();
            Runtime.getRuntime().halt(STUCK);
        }, "process-watch");
        t.setDaemon(true);
        t.start();
    }

    /** Exit code of a process that ended itself because it was stuck. */
    static final int STUCK = 5;
}
