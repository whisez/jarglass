package sample.plain;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Annotation-driven listeners, the way mod loaders do it. */
final class EventBus {
    enum Priority { HIGH, NORMAL, LOW }

    @interface Range {
        int min() default Integer.MIN_VALUE;
        long max() default Long.MAX_VALUE;
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.METHOD, ElementType.TYPE})
    @interface Subscribe {
        Priority priority() default Priority.NORMAL;
        String[] tags() default {};
        Class<?> type() default Object.class;
        Range[] ranges() default {@Range(min = 1), @Range(max = 5)};
        char mark() default '\'';
        double scale() default 1.0 / 3;
    }

    static class Event {
        final List<String> trace = new ArrayList<>();
        private boolean canceled;

        boolean isCanceled() { return canceled; }
        void cancel() { canceled = true; }
    }

    static final class Damage extends Event {
        float amount;
        Damage(float amount) { this.amount = amount; }
    }

    private final class Handler implements Comparable<Handler> {
        final Object owner;
        final Method m;
        final Subscribe s;

        Handler(Object owner, Method m, Subscribe s) {
            this.owner = owner;
            this.m = m;
            this.s = s;
        }

        @Override
        public int compareTo(Handler o) {
            int c = s.priority().compareTo(o.s.priority());
            return c != 0 ? c : Integer.compare(s.tags().length, o.s.tags().length);
        }
    }

    private final List<Handler> handlers = new ArrayList<>();

    void register(Object o) {
        for (Method m : o.getClass().getDeclaredMethods()) {
            Subscribe s = m.getAnnotation(Subscribe.class);
            if (s == null || m.getParameterCount() != 1) continue;
            m.setAccessible(true);
            handlers.add(new Handler(o, m, s));
        }
        Collections.sort(handlers);
    }

    <E extends Event> E post(E e) {
        for (Handler h : handlers) {
            if (!h.m.getParameterTypes()[0].isInstance(e)) continue;
            if (e.isCanceled()) break;
            try {
                h.m.invoke(h.owner, e);
            } catch (InvocationTargetException x) {
                e.trace.add("error " + x.getCause().getMessage());
            } catch (IllegalAccessException x) {
                throw new AssertionError(x);
            }
        }
        return e;
    }

    @Subscribe
    static final class Armor {
        @Subscribe(priority = Priority.HIGH, tags = {"a", "b"})
        void reduce(Damage d) {
            d.amount *= 0.5f;
            d.trace.add("armor");
        }

        @Subscribe(priority = Priority.LOW, ranges = {}, type = Damage[].class)
        void log(Event e) { e.trace.add("log"); }

        @Subscribe(mark = '\n', scale = Double.NaN)
        void limit(Damage d) {
            if (d.amount > 10) {
                d.cancel();
                throw new IllegalStateException("too much");
            }
        }
    }

    static void test() {
        EventBus bus = new EventBus();
        bus.register(new Armor());
        Damage d = bus.post(new Damage(8));
        Log.p("bus.normal", d.amount + "," + d.trace + "," + d.isCanceled());
        d = bus.post(new Damage(50));
        Log.p("bus.cancel", d.amount + "," + d.trace + "," + d.isCanceled());
        Subscribe s = Armor.class.getAnnotation(Subscribe.class);
        Log.p("bus.meta", s.priority() + "," + s.tags().length + "," + s.type().getSimpleName() + "," + s.ranges()[0].min() + "," + s.ranges()[1].max() + "," + s.mark() + "," + s.scale());
    }
}
