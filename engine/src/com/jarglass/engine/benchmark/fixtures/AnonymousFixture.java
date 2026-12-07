package com.jarglass.engine.benchmark.fixtures;

import java.util.Comparator;

/** Benchmark fixture: an anonymous class capturing an enclosing local variable. */
public final class AnonymousFixture {
    public Comparator<String> byLengthThenNatural(boolean reverse) {
        final int sign = reverse ? -1 : 1;
        return new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                int c = Integer.compare(a.length(), b.length());
                return sign * (c != 0 ? c : a.compareTo(b));
            }
        };
    }
}
