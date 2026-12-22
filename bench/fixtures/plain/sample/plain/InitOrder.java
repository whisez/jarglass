package sample.plain;

import java.util.ArrayList;
import java.util.List;

class InitOrder {
    private static final List<String> LOG = new ArrayList<>();
    static final int A = log("A", 1);
    static int b;
    static final int[] TABLE = new int[8];

    static {
        b = A + log("static", 2);
        for (int i = 0; i < TABLE.length; i++) TABLE[i] = i * i - b;
        if (TABLE[3] > 5) LOG.add("big");
    }

    static final String LATE = "late" + b;

    final int first = log("first", 10);
    final int second;
    int third;

    {
        third = first + log("block", 20);
    }

    InitOrder(int n) {
        this(n, n > 5 ? "many" : "few");
        third += log("one-arg", 1);
    }

    InitOrder(int n, String s) {
        super();
        if (n > 3) second = n * 2;
        else second = s.length();
        LOG.add(s);
        hook();
    }

    void hook() { LOG.add("hook" + third); }

    static int log(String s, int v) {
        LOG.add(s);
        return v;
    }

    static final class Child extends InitOrder {
        private String set = "set";
        private final long stamp;

        Child() {
            super(log("arg", 4));
            stamp = second + set.length();
        }

        @Override
        void hook() { LOG.add("child-hook " + set); }
    }

    static void test() {
        Child c = new Child();
        InitOrder o = new InitOrder(9);
        Log.p("init.log", LOG);
        Log.p("init.values", c.stamp + "," + c.third + "," + o.second + "," + o.third + "," + LATE + "," + TABLE[7]);
    }
}
