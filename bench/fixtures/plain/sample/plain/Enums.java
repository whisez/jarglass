package sample.plain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;

final class Enums {
    private Enums() {}

    interface Weighted {
        int weight();
    }

    enum Op implements Weighted {
        ADD("+") {
            @Override
            int apply(int a, int b) { return a + b; }
        },
        SUB("-") {
            @Override
            int apply(int a, int b) { return a - b; }
        },
        MUL("*", 5) {
            @Override
            int apply(int a, int b) { return a * b; }

            @Override
            public int weight() { return super.weight() * 2; }
        };

        private static final Map<String, Op> BY_SIGN = new java.util.HashMap<>();

        static {
            for (Op o : values()) BY_SIGN.put(o.sign, o);
        }

        final String sign;
        private final int weight;

        Op(String sign) { this(sign, 1); }

        Op(String sign, int weight) {
            this.sign = sign;
            this.weight = weight;
        }

        abstract int apply(int a, int b);

        @Override
        public int weight() { return weight; }

        static Op of(String s) { return BY_SIGN.get(s); }
    }

    enum Level { LOW, MID, HIGH; Level next() { return values()[(ordinal() + 1) % values().length]; } }

    static String describe(Level l) {
        switch (l) {
            case LOW: return "low";
            case HIGH: return "high";
            default: return "other-" + l.name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    static int score(Op op, Level l) {
        int s = 0;
        switch (op) {
            case ADD: s = 1; break;
            case MUL:
                switch (l) {
                    case LOW: s = 10;
                    case MID: s += 20; break;
                    case HIGH: return -1;
                }
        }
        return s;
    }

    static void test() {
        StringBuilder sb = new StringBuilder();
        for (Op o : Op.values()) sb.append(o).append(o.sign).append(o.apply(6, 3)).append('w').append(o.weight()).append(' ');
        Log.p("enum.ops", sb);
        Log.p("enum.lookup", Op.of("*") + "," + Op.of("?") + "," + Op.valueOf("SUB").getDeclaringClass().getEnumConstants().length);
        Log.p("enum.switch", describe(Level.LOW) + describe(Level.MID) + describe(Level.HIGH) + Level.HIGH.next());
        Log.p("enum.nested", score(Op.ADD, Level.LOW) + "," + score(Op.MUL, Level.LOW) + "," + score(Op.MUL, Level.MID) + "," + score(Op.MUL, Level.HIGH) + "," + score(Op.SUB, Level.LOW));
        EnumMap<Level, Integer> m = new EnumMap<>(Level.class);
        for (Level l : EnumSet.complementOf(EnumSet.of(Level.MID))) m.merge(l, l.ordinal() + 1, Integer::sum);
        Log.p("enum.map", m);
        try {
            Level.valueOf("NONE");
        } catch (IllegalArgumentException e) {
            Log.p("enum.missing", "ok");
        }
    }
}
