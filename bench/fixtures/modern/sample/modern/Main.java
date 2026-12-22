package sample.modern;

/** Kept deliberately dull: if this class breaks, nothing can be compared. */
public final class Main {
    private static final int TESTS = 17;

    public static void main(String[] args) {
        for (int i = 0; i < TESTS; i++) {
            try {
                run(i);
            } catch (Throwable t) {
                Log.p("test" + i, "threw " + t);
            }
        }
    }

    private static void run(int i) throws Exception {
        if (i == 0) Records.test();
        if (i == 1) Shapes.test();
        if (i == 2) PatternSwitch.test();
        if (i == 3) InstanceofPatterns.test();
        if (i == 4) SwitchExpressions.test();
        if (i == 5) Lambdas.test();
        if (i == 6) Streams.test();
        if (i == 7) TextBlocks.test();
        if (i == 8) Resources.test();
        if (i == 9) Result.test();
        if (i == 10) LocalTypes.test();
        if (i == 11) Builders.test();
        if (i == 12) Registry.test();
        if (i == 13) Json.test();
        if (i == 14) Functional.test();
        if (i == 15) Async.test();
        if (i == 16) Scheduler.test();
    }
}
