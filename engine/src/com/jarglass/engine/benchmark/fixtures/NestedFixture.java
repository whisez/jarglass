package com.jarglass.engine.benchmark.fixtures;

/** Benchmark fixture: a static nested class and a non-static inner class (synthetic outer-this field). */
public final class NestedFixture {
    private int base = 10;

    public static final class Point {
        final int x, y;
        Point(int x, int y) { this.x = x; this.y = y; }
        int sum() { return x + y; }
    }

    public final class Offset {
        int delta;
        Offset(int delta) { this.delta = delta; }
        int apply() { return base + delta; } // reads the enclosing instance's field
    }

    public int run() {
        return new Point(2, 3).sum() + new Offset(5).apply();
    }
}
