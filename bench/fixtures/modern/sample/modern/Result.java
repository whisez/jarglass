package sample.modern;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Sealed generic result type with variance in every method. */
sealed interface Result<T, E> {
    record Ok<T, E>(T value) implements Result<T, E> {}

    record Err<T, E>(E error) implements Result<T, E> {}

    static <T, E> Result<T, E> ok(T v) { return new Ok<>(v); }

    static <T, E> Result<T, E> err(E e) { return new Err<>(e); }

    static <T> Result<T, Exception> of(java.util.concurrent.Callable<? extends T> c) {
        try {
            return ok(c.call());
        } catch (Exception e) {
            return err(e);
        }
    }

    default <U> Result<U, E> map(Function<? super T, ? extends U> f) {
        return switch (this) {
            case Ok<T, E>(var v) -> ok(f.apply(v));
            case Err<T, E>(var e) -> err(e);
        };
    }

    default <U> Result<U, E> then(Function<? super T, ? extends Result<? extends U, ? extends E>> f) {
        if (this instanceof Ok<T, E> o) {
            Result<? extends U, ? extends E> r = f.apply(o.value());
            return switch (r) {
                case Ok<? extends U, ? extends E> k -> ok(k.value());
                case Err<? extends U, ? extends E> k -> err(k.error());
            };
        }
        return err(((Err<T, E>) this).error());
    }

    default T orElse(Supplier<? extends T> s) { return this instanceof Ok<T, E>(T v) ? v : s.get(); }

    static <T, E> Result<List<T>, E> all(Iterable<? extends Result<T, E>> in) {
        List<T> r = new ArrayList<>();
        for (Result<T, E> x : in) {
            switch (x) {
                case Ok<T, E> o -> r.add(o.value());
                case Err<T, E> e -> { return err(e.error()); }
            }
        }
        return ok(r);
    }

    static void test() {
        Result<Integer, String> a = ok(20), b = err("bad");
        Log.p("res.map", a.map(v -> v + 1).map(Integer::toHexString) + "," + b.map(v -> v + 1));
        Log.p("res.then", a.then(v -> v > 10 ? ok("yes" + v) : err("small")) + "," + a.map(v -> 1).then(v -> v > 10 ? ok("yes") : err("small")));
        Log.p("res.orElse", a.orElse(() -> 0) + b.orElse(() -> 5));
        Log.p("res.all", all(List.of(a, Result.<Integer, String>ok(3))) + "," + all(List.of(a, b)));
        Log.p("res.of", of(() -> Integer.parseInt("12")).map(n -> n * 2) + "," + of(() -> Integer.parseInt("x")).map(Object::toString).orElse(() -> "nan"));
    }
}
