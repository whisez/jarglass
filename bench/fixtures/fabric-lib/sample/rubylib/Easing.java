package sample.rubylib;

import java.util.function.DoubleUnaryOperator;

public enum Easing implements DoubleUnaryOperator {
    LINEAR(t -> t),
    IN_OUT(t -> t < 0.5 ? 2 * t * t : 1 - Math.pow(-2 * t + 2, 2) / 2),
    BOUNCE(Easing::bounce);

    private final DoubleUnaryOperator f;

    Easing(DoubleUnaryOperator f) {
        this.f = f;
    }

    @Override
    public double applyAsDouble(double t) {
        return f.applyAsDouble(Math.min(1, Math.max(0, t)));
    }

    private static double bounce(double t) {
        final double n = 7.5625, d = 2.75;
        if (t < 1 / d) return n * t * t;
        if (t < 2 / d) return n * (t -= 1.5 / d) * t + 0.75;
        if (t < 2.5 / d) return n * (t -= 2.25 / d) * t + 0.9375;
        return n * (t -= 2.625 / d) * t + 0.984375;
    }
}
