package sample.modern;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Inference-heavy code: intersection types, wildcard capture, chained generic calls. */
final class Functional {
    private Functional() {}

    static <T extends Comparable<? super T> & Serializable> T median(Collection<? extends T> c) {
        List<T> l = new ArrayList<>(c);
        Collections.sort(l);
        return l.get(l.size() / 2);
    }

    static <T, C extends Collection<? super T>> C drain(Iterable<? extends T> from, Supplier<C> to) {
        C c = to.get();
        for (T t : from) c.add(t);
        return c;
    }

    static <T> T[] fill(int n, IntFunction<T[]> array, IntFunction<? extends T> f) {
        T[] a = array.apply(n);
        for (int i = 0; i < n; i++) a[i] = f.apply(i);
        return a;
    }

    @SafeVarargs
    static <T> Predicate<T> all(Predicate<? super T>... ps) {
        Predicate<T> r = t -> true;
        for (Predicate<? super T> p : ps) r = r.and(p);
        return r;
    }

    static <A, B> Function<List<? extends A>, List<B>> lift(Function<? super A, ? extends B> f) {
        return l -> {
            List<B> r = new ArrayList<>(l.size());
            l.forEach(a -> r.add(f.apply(a)));
            return r;
        };
    }

    static <K, V extends Comparable<? super V>> Comparator<Map.Entry<K, V>> byValueDesc() {
        return (Comparator<Map.Entry<K, V>> & Serializable) (a, b) -> b.getValue().compareTo(a.getValue());
    }

    static <T> UnaryOperator<T> repeat(int n, UnaryOperator<T> f) {
        return n == 0 ? UnaryOperator.identity() : t -> repeat(n - 1, f).apply(f.apply(t));
    }

    static <T> Function<T, T> chain(List<? extends Function<? super T, ? extends T>> fs) {
        return fs.stream().<Function<T, T>>map(f -> f::apply).reduce(Function.identity(), Function::andThen);
    }

    static int addAll(Map<? super String, ? super Integer> m, String... keys) {
        for (String k : keys) m.put(k, k.length());
        return m.size();
    }

    static void test() {
        Log.p("fn.median", median(List.of(5, 1, 9)) + median(List.of("b", "c", "a")));
        Log.p("fn.drain", drain(List.of(3, 1, 3, 2), java.util.TreeSet<Number>::new));
        Integer[] sq = fill(4, Integer[]::new, i -> i * i);
        Log.p("fn.fill", sq.length + sq[3]);
        Predicate<String> p = all(s -> s.length() > 1, (CharSequence s) -> s.charAt(0) == 'a', o -> o != null);
        Log.p("fn.all", p.test("ab") + "," + p.test("b") + "," + p.negate().test("a"));
        Log.p("fn.lift", lift(Object::toString).andThen(l -> String.join("+", l)).apply(List.of(1, 'x', 2L)));
        List<Map.Entry<String, Integer>> es = new ArrayList<>(List.of(Map.entry("a", 1), Map.entry("b", 3)));
        es.sort(byValueDesc());
        Log.p("fn.sorted", es);
        Log.p("fn.repeat", repeat(5, (Integer n) -> n * 2).apply(1));
        Log.p("fn.chain", chain(List.<Function<Integer, Integer>>of(n -> n + 1, n -> n * 10)).apply(4));
        Map<Object, Number> sink = new java.util.TreeMap<>();
        Log.p("fn.super", addAll(sink, "aa", "b") + "" + sink);
    }
}
