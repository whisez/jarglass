package com.jarglass.engine.benchmark.fixtures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Benchmark fixture: a bounded generic class and a generic method with a wildcard parameter. */
public final class GenericsFixture<T extends Comparable<T>> {
    private final List<T> items = new ArrayList<>();

    public void add(T item) { items.add(item); }

    public T max() {
        return Collections.max(items);
    }

    public static <E> List<E> reversed(List<? extends E> in) {
        List<E> out = new ArrayList<>(in);
        Collections.reverse(out);
        return out;
    }
}
