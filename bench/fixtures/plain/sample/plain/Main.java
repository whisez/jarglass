package sample.plain;

/** Kept deliberately dull: if this class breaks, nothing can be compared. */
public final class Main {
    private static final int TESTS = 19;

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
        if (i == 0) ControlFlow.test();
        if (i == 1) Exceptions.test();
        if (i == 2) Generics.test();
        if (i == 3) InnerClasses.test();
        if (i == 4) Enums.test();
        if (i == 5) Numbers.test();
        if (i == 6) Strings.test();
        if (i == 7) Interfaces.test();
        if (i == 8) InitOrder.test();
        if (i == 9) ArrayOps.test();
        if (i == 10) Overloads.test();
        if (i == 11) Locks.test();
        if (i == 12) LruCache.test();
        if (i == 13) Tokenizer.test();
        if (i == 14) Graph.test();
        if (i == 15) Lz.test();
        if (i == 16) Expr.test();
        if (i == 17) EventBus.test();
        if (i == 18) Packet.test();
    }
}
