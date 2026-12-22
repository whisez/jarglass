package sample.plain;

import java.util.ArrayDeque;
import java.util.Deque;

final class Locks {
    private final Object lock = new Object();
    private final Deque<Integer> queue = new ArrayDeque<>();
    private volatile boolean closed;
    private int taken;

    void put(int v) throws InterruptedException {
        synchronized (lock) {
            while (queue.size() >= 2 && !closed) lock.wait();
            queue.addLast(v);
            lock.notifyAll();
        }
    }

    int take() {
        synchronized (lock) {
            try {
                while (queue.isEmpty()) {
                    if (closed) return -1;
                    lock.wait();
                }
                taken++;
                return queue.removeFirst();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -2;
            } finally {
                lock.notifyAll();
            }
        }
    }

    synchronized int count() { return taken; }

    static synchronized int id(int n) {
        synchronized (Locks.class) {
            if (n < 0) throw new IllegalArgumentException();
            return n + 1;
        }
    }

    static void test() throws Exception {
        final Locks l = new Locks();
        final long[] sum = {0};
        Thread consumer = new Thread(() -> {
            for (int v; (v = l.take()) >= 0; ) sum[0] = sum[0] * 3 + v;
        });
        consumer.start();
        for (int i = 1; i <= 12; i++) l.put(i);
        synchronized (l.lock) {
            while (!l.queue.isEmpty()) l.lock.wait();
            l.closed = true;
            l.lock.notifyAll();
        }
        consumer.join();
        Log.p("lock.sum", sum[0] + "," + l.count());
        Log.p("lock.id", id(4));
    }
}
