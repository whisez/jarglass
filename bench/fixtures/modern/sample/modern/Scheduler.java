package sample.modern;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;

/** A tick scheduler: inner classes, iterators, state machines — the kind of code games have. */
class Scheduler {
    enum State {
        IDLE, RUNNING, DONE;

        boolean canGo(State to) {
            return switch (this) {
                case IDLE -> to == RUNNING;
                case RUNNING -> to != RUNNING;
                case DONE -> false;
            };
        }
    }

    abstract class Task implements Comparable<Task> {
        private State state = State.IDLE;
        long due;
        final int order = ++sequence;

        Task(long delay) {
            due = now + delay;
            tasks.add(this);
        }

        protected abstract long tick() throws Exception;

        final void move(State s) {
            if (!state.canGo(s)) throw new IllegalStateException(state + "->" + s);
            log.add(order + ":" + (state = s).name().charAt(0));
        }

        @Override
        public int compareTo(Task o) { return due != o.due ? Long.compare(due, o.due) : order - o.order; }
    }

    class Repeat extends Task {
        private int left;

        Repeat(long delay, int times) {
            super(delay);
            left = times;
        }

        @Override
        protected long tick() { return --left > 0 ? 5 : -1; }
    }

    private final PriorityQueue<Task> tasks = new PriorityQueue<>(Comparator.naturalOrder());
    private final List<String> log = new ArrayList<>();
    private long now;
    private int sequence;

    void run(long until) {
        while (!tasks.isEmpty() && tasks.peek().due <= until) {
            Task t = tasks.poll();
            now = t.due;
            t.move(State.RUNNING);
            long next;
            try {
                next = t.tick();
            } catch (Exception e) {
                log.add("!" + e.getMessage());
                next = -1;
            } finally {
                now++;
            }
            if (next < 0) t.move(State.DONE);
            else {
                t.move(State.IDLE);
                t.due = now + next;
                tasks.add(t);
            }
        }
        now = until;
    }

    Iterable<Long> times(int n) {
        return () -> new Iterator<>() {
            int i;

            @Override
            public boolean hasNext() { return i < n; }

            @Override
            public Long next() { return now + (long) i++ * i; }
        };
    }

    static void test() {
        Scheduler s = new Scheduler();
        s.new Repeat(3, 2);
        s.new Task(1) {
            @Override
            protected long tick() throws Exception { throw new Exception("boom"); }
        };
        s.run(20);
        Log.p("sched.log", s.log + "," + s.now);
        long sum = 0;
        for (long t : s.times(4)) sum = sum * 2 + t;
        Log.p("sched.times", sum);
    }
}
