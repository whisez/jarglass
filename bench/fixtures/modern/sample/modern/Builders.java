package sample.modern;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Self-typed builders and configuration trees, as in mod configuration libraries. */
final class Builders {
    private Builders() {}

    abstract static class Node<N extends Node<N>> {
        protected final Map<String, Object> props = new LinkedHashMap<>();

        abstract N self();

        N set(String k, Object v) {
            props.put(k, v);
            return self();
        }

        <T extends Node<T>> N child(T c, Consumer<? super T> setup) {
            setup.accept(c);
            props.merge("children", List.of(c), (a, b) -> {
                var l = new java.util.ArrayList<Object>((List<?>) a);
                l.addAll((List<?>) b);
                return l;
            });
            return self();
        }

        @Override
        public String toString() { return getClass().getSimpleName() + props; }
    }

    static final class Group extends Node<Group> {
        @Override
        Group self() { return this; }

        Group title(String t) { return set("title", t); }
    }

    static final class Slider extends Node<Slider> {
        private int min, max = 10;

        @Override
        Slider self() { return this; }

        Slider range(int min, int max) {
            this.min = min;
            this.max = Math.max(min, max);
            return set("range", min + ".." + this.max);
        }

        int clamp(int v) { return v < min ? min : v > max ? max : v; }
    }

    static final class Option<T> {
        private final T def;
        private T value;
        private Consumer<? super T> listener = t -> { };

        Option(T def) { this.def = Objects.requireNonNull(def); }

        Option<T> onChange(Consumer<? super T> c) {
            Consumer<? super T> old = listener;
            listener = t -> {
                old.accept(t);
                c.accept(t);
            };
            return this;
        }

        T get() { return value != null ? value : def; }

        void set(T v) {
            if (Objects.equals(v, value)) return;
            value = v;
            listener.accept(v);
        }
    }

    static void test() {
        Group g = new Group().title("main").child(new Slider(), s -> s.range(5, 1).set("x", 1)).child(new Group(), c -> c.title("sub").child(new Slider(), s -> { }));
        Log.p("bld.tree", g);
        Log.p("bld.clamp", new Slider().range(2, 6).clamp(9) + new Slider().clamp(-4));
        StringBuilder sb = new StringBuilder();
        Option<Integer> o = new Option<>(3).onChange(v -> sb.append('a').append(v)).onChange(v -> sb.append('b').append(v * 2));
        o.set(4);
        o.set(4);
        Log.p("bld.option", sb + "," + o.get() + "," + new Option<>("d").get());
    }
}
