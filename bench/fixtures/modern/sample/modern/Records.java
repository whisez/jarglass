package sample.modern;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

final class Records {
    private Records() {}

    record Point(int x, int y) implements Comparable<Point> {
        static final Point ZERO = new Point(0, 0);
        private static int made;

        Point {
            if (x < -1000) throw new IllegalArgumentException("x");
            y = Math.min(y, 100);
            made++;
        }

        Point(int both) { this(both, both); }

        double length() { return Math.hypot(x, y); }

        Point with(UnaryOperator<Integer> f) { return new Point(f.apply(x), f.apply(y)); }

        @Override
        public int compareTo(Point o) { return Comparator.comparingInt(Point::x).thenComparing(Point::y, Comparator.reverseOrder()).compare(this, o); }
    }

    record Pair<A, B extends Comparable<B>>(A first, B second) {
        <C> Pair<C, B> mapFirst(java.util.function.Function<? super A, ? extends C> f) { return new Pair<>(f.apply(first), second); }

        static <T extends Comparable<T>> Pair<T, T> twice(T t) { return new Pair<>(t, t); }
    }

    record Matrix(double[] cells, String... names) {
        Matrix(double[] cells, String... names) {
            this.cells = cells.clone();
            this.names = Objects.requireNonNullElse(names, new String[0]);
        }

        @Override
        public boolean equals(Object o) { return o instanceof Matrix m && Arrays.equals(cells, m.cells) && Arrays.equals(names, m.names); }

        @Override
        public int hashCode() { return 31 * Arrays.hashCode(cells) + Arrays.hashCode(names); }

        @Override
        public String toString() { return "Matrix" + Arrays.toString(cells) + Arrays.toString(names); }
    }

    record Empty() {}

    record Tree(String name, List<Tree> kids) {
        Tree(String name, Tree... kids) { this(name, List.of(kids)); }

        int depth() { return 1 + kids.stream().mapToInt(Tree::depth).max().orElse(0); }

        public List<Tree> kids() { return List.copyOf(kids); }
    }

    static void test() {
        Point p = new Point(3, 400);
        Log.p("rec.point", p + "," + p.length() + "," + new Point(7) + "," + p.with(v -> v * 2) + "," + p.equals(new Point(3, 100)));
        Log.p("rec.order", new java.util.TreeSet<>(List.of(new Point(2, 1), new Point(1, 5), new Point(1, 9), Point.ZERO)));
        Pair<Integer, String> q = new Pair<>("abc", "z").mapFirst(String::length);
        Log.p("rec.pair", q + "," + (q.first() + 1) + "," + Pair.twice("t").hashCode() + "," + Pair.twice(5));
        Log.p("rec.matrix", new Matrix(new double[]{1, 2}, "a") + "," + new Matrix(new double[]{1}).equals(new Matrix(new double[]{1})) + new Matrix(new double[0]).hashCode());
        Log.p("rec.empty", new Empty() + "," + new Empty().equals(new Empty()));
        Tree t = new Tree("root", new Tree("a"), new Tree("b", new Tree("c")));
        Log.p("rec.tree", t.depth() + "," + t.kids().get(1));
        try {
            new Point(-5000, 0);
        } catch (IllegalArgumentException e) {
            Log.p("rec.check", e.getMessage() + Point.made);
        }
        Log.p("rec.map", Map.of(new Point(1), "one").get(new Point(1, 1)));
    }
}
