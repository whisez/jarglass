package sample.modern;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

final class Lambdas {
    private int counter;
    private final List<Runnable> queue = new ArrayList<>();

    @FunctionalInterface
    interface Thrower<T, E extends Exception> {
        T get() throws E;

        default Supplier<T> quiet(T fallback) {
            return () -> {
                try {
                    return get();
                } catch (Exception e) {
                    return fallback;
                }
            };
        }
    }

    interface TriFunction<A, B, C, R> {
        R apply(A a, B b, C c);

        default Function<A, Function<B, Function<C, R>>> curry() { return a -> b -> c -> apply(a, b, c); }
    }

    static <T, R> Function<T, R> memo(Function<? super T, ? extends R> f) {
        Map<T, R> cache = new TreeMap<>();
        return t -> cache.computeIfAbsent(t, k -> f.apply(k));
    }

    void later(int n) {
        for (int i = 0; i < n; i++) {
            int step = i;
            queue.add(() -> counter += step);
            queue.add(() -> {
                counter++;
                if (step == 1) queue.add(this::reset);
            });
        }
    }

    private void reset() { counter *= 100; }

    static <A> A pick(boolean first, Supplier<? extends A> a, Supplier<? extends A> b) { return (first ? a : b).get(); }

    static String which(Callable<String> c) throws Exception { return "callable " + c.call(); }

    static String which(Runnable r) { return "runnable"; }

    static long total(ToLongFunction<String> f, String... s) {
        long r = 0;
        for (String x : s) r += f.applyAsLong(x);
        return r;
    }

    static void test() throws Exception {
        Log.p("lam.quiet", ((Thrower<Integer, java.io.IOException>) () -> { throw new java.io.IOException(); }).quiet(-1).get());
        TriFunction<Integer, String, Character, String> f = (a, b, c) -> b.repeat(a) + c;
        Log.p("lam.curry", f.curry().apply(2).apply("xy").apply('!'));
        int[] calls = {0};
        Function<Integer, String> m = memo(n -> { calls[0]++; return "#" + n; });
        Log.p("lam.memo", m.apply(1) + m.apply(1) + m.apply(2) + calls[0]);
        Lambdas l = new Lambdas();
        l.later(3);
        for (int i = 0; i < l.queue.size(); i++) l.queue.get(i).run();
        Log.p("lam.queue", l.counter);
        Log.p("lam.pick", pick(true, () -> 1, () -> "two") + "," + pick(false, () -> 1, () -> 2.0));
        Log.p("lam.which", which(() -> "v") + "," + which(() -> { }) + "," + which(() -> { while (true) if (calls[0] > 0) return "loop"; }));
        BinaryOperator<Integer> gcd = new BinaryOperator<>() {
            @Override
            public Integer apply(Integer a, Integer b) { return b == 0 ? a : apply(b, a % b); }
        };
        Log.p("lam.gcd", gcd.apply(84, 36));
        BiFunction<Integer, Integer, IntBinaryOperator> bf = (a, b) -> (x, y) -> a * x + b * y;
        Log.p("lam.nested", bf.apply(2, 3).applyAsInt(10, 1));
        StringBuilder sb = new StringBuilder();
        Consumer<String> c = sb::append;
        c.andThen(s -> sb.append(s.length())).accept("abc");
        Log.p("lam.consumer", sb);
        Log.p("lam.total", total(String::length, "a", "bcd") + total(Long::parseLong, "40", "2"));
        Function<Object, String> os = String::valueOf;
        Function<? super String, ? extends CharSequence> narrowed = os;
        Log.p("lam.variance", narrowed.apply("q").length());
    }
}
