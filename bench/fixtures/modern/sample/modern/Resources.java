package sample.modern;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

final class Resources {
    private Resources() {}

    record Handle(String name, List<String> log) implements AutoCloseable {
        Handle {
            log.add("+" + name);
        }

        @Override
        public void close() { log.add("-" + name); }
    }

    static String copy(List<String> log, boolean fail) {
        Handle in = new Handle("in", log);
        final Handle out = new Handle("out", log);
        try (in; out; var tmp = new Handle("tmp", log)) {
            if (fail) throw new IllegalStateException(tmp.name());
            return in.name() + out.name();
        } catch (IllegalStateException e) {
            return "failed " + e.getMessage();
        } finally {
            log.add("finally");
        }
    }

    static int loop(List<String> log) {
        int n = 0;
        for (String s : List.of("a", "b", "c", "d")) {
            try (Handle h = s.equals("b") ? null : new Handle(s, log)) {
                if (h == null) continue;
                if (s.equals("d")) break;
                n += h.name().length();
            }
        }
        return n;
    }

    static int locked(ReentrantLock lock, int v) {
        lock.lock();
        try {
            if (v > 3) return v;
            synchronized (lock) {
                return v * lock.getHoldCount();
            }
        } finally {
            lock.unlock();
        }
    }

    static void test() {
        List<String> log = new ArrayList<>();
        Log.p("rs.ok", copy(log, false) + log);
        log.clear();
        Log.p("rs.fail", copy(log, true) + log);
        log.clear();
        Log.p("rs.loop", loop(log) + "," + log);
        ReentrantLock l = new ReentrantLock();
        Log.p("rs.lock", locked(l, 2) + "," + locked(l, 9) + "," + l.isLocked());
    }
}
