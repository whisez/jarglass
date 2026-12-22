package sample.plain;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

final class Interfaces {
    private final int base;

    private Interfaces(int base) { this.base = base; }

    interface Named {
        default String name() { return "named"; }

        static Named of(String n) {
            return new Named() {
                @Override
                public String name() { return n; }
            };
        }
    }

    interface Titled {
        default String name() { return "titled"; }
    }

    static final class Both implements Named, Titled {
        @Override
        public String name() { return Named.super.name() + "+" + Titled.super.name(); }
    }

    int add(int n) { return base + n; }

    static int twice(int n) { return n * 2; }

    static <A, B, C> Function<A, C> compose(Function<? super A, ? extends B> f, Function<? super B, ? extends C> g) {
        return a -> g.apply(f.apply(a));
    }

    static <T> Predicate<T> not(Predicate<T> p) { return p.negate(); }

    Supplier<IntSupplier> nestedLambda(int k) {
        return () -> {
            int local = k * base;
            return () -> local + this.base;
        };
    }

    static int call(Callable<Integer> c) {
        try {
            return c.call();
        } catch (Exception e) {
            return -1;
        }
    }

    static String overloaded(Runnable r) { return "runnable"; }

    static String overloaded(Callable<?> c) { return "callable"; }

    static final Function<Integer, Integer> FACT = new Function<Integer, Integer>() {
        @Override
        public Integer apply(Integer n) { return n <= 1 ? 1 : n * this.apply(n - 1); }
    };

    static void test() {
        Log.p("itf.default", new Both().name() + Named.of("x").name() + new Named() {}.name());
        Interfaces i = new Interfaces(100);
        Function<Integer, Integer> bound = i::add, stat = Interfaces::twice;
        BiFunction<Interfaces, Integer, Integer> unbound = Interfaces::add;
        Function<Integer, Interfaces> ctor = Interfaces::new;
        IntFunction<int[][]> arr = int[][]::new;
        Log.p("itf.refs", bound.apply(1) + "," + stat.apply(4) + "," + unbound.apply(i, 7) + "," + ctor.apply(9).base + "," + arr.apply(3).length);
        Log.p("itf.compose", compose(Interfaces::twice, (Integer n) -> "<" + n + ">").apply(21));
        List<String> l = new ArrayList<>(Arrays.asList("a", "", "ccc", "bb"));
        l.removeIf(not(s -> !s.isEmpty()));
        l.sort((a, b) -> b.length() - a.length());
        Log.p("itf.sort", l);
        Log.p("itf.nested", i.nestedLambda(3).get().getAsInt());
        Log.p("itf.call", call(() -> 5) + call(() -> { throw new Exception("no"); }));
        Log.p("itf.overload", overloaded(() -> {}) + overloaded(() -> 1) + overloaded((Runnable) () -> twice(1)));
        Runnable r = (Runnable & Serializable) () -> Log.p("itf.serial", "ran");
        r.run();
        Log.p("itf.serializable", r instanceof Serializable);
        Log.p("itf.fact", FACT.andThen(Interfaces::twice).apply(5));
        ToIntFunction<String> len = String::length;
        Supplier<Supplier<String>> ss = () -> () -> "deep";
        Log.p("itf.misc", len.applyAsInt("four") + ss.get().get());
    }
}
