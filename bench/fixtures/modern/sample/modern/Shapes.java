package sample.modern;

import java.util.List;

sealed interface Shapes permits Shapes.Circle, Shapes.Poly, Shapes.Group {
    record Circle(double r) implements Shapes {}

    sealed abstract class Poly implements Shapes permits Square, Rect, Free {
        abstract double[] sides();
    }

    final class Square extends Poly {
        final double a;

        Square(double a) { this.a = a; }

        @Override
        double[] sides() { return new double[]{a, a, a, a}; }
    }

    final class Rect extends Poly {
        final double w, h;

        Rect(double w, double h) {
            this.w = w;
            this.h = h;
        }

        @Override
        double[] sides() { return new double[]{w, h, w, h}; }
    }

    non-sealed class Free extends Poly {
        private final double[] s;

        Free(double... s) { this.s = s; }

        @Override
        double[] sides() { return s; }
    }

    record Group(String name, List<? extends Shapes> parts) implements Shapes {}

    static double area(Shapes s) {
        return switch (s) {
            case Circle c -> Math.PI * c.r() * c.r();
            case Square q -> q.a * q.a;
            case Rect r -> r.w * r.h;
            case Free f -> f.sides().length == 3 ? heron(f.sides()) : Double.NaN;
            case Group g -> {
                double sum = 0;
                for (Shapes x : g.parts()) sum += area(x);
                yield sum;
            }
        };
    }

    private static double heron(double[] s) {
        double p = (s[0] + s[1] + s[2]) / 2;
        return Math.sqrt(p * (p - s[0]) * (p - s[1]) * (p - s[2]));
    }

    default double perimeter() {
        if (this instanceof Circle(double r)) return 2 * Math.PI * r;
        if (this instanceof Poly p) {
            double sum = 0;
            for (double d : p.sides()) sum += d;
            return sum;
        }
        return this instanceof Group(var n, var parts) && !n.isEmpty() ? parts.stream().mapToDouble(Shapes::perimeter).sum() : -1;
    }

    static void test() {
        Shapes g = new Group("g", List.of(new Circle(1), new Square(2), new Group("h", List.of(new Rect(2, 3), new Free(3, 4, 5)))));
        Log.p("sealed.area", Math.round(area(g) * 1000));
        Log.p("sealed.free", area(new Free(1, 2)));
        Log.p("sealed.perimeter", Math.round(g.perimeter() * 1000) + "," + new Group("", List.of()).perimeter());
    }
}
