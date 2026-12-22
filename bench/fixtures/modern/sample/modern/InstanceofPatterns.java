package sample.modern;

import java.util.ArrayList;
import java.util.List;

final class InstanceofPatterns {
    private InstanceofPatterns() {}

    private final int id = 7;

    static int length(Object o) {
        if (!(o instanceof String s)) return -1;
        return s.length();
    }

    static String mixed(Object a, Object b) {
        if (a instanceof String s && !s.isEmpty() && b instanceof Integer i && i > s.length()) return s.repeat(i - s.length());
        if (!(a instanceof Number n) || n.intValue() == 0) return "no";
        return n.doubleValue() + (b instanceof String t ? t : "?");
    }

    static int loop(List<?> l) {
        int sum = 0;
        for (Object o : l) {
            if (!(o instanceof Integer i)) {
                if (o instanceof List<?> inner) sum += 10 * loop(inner);
                continue;
            }
            sum += i;
        }
        return sum;
    }

    static String whilePattern(Object o) {
        StringBuilder sb = new StringBuilder();
        while (o instanceof Object[] arr && arr.length == 2) {
            sb.append(arr[0]);
            o = arr[1];
        }
        return sb.append('.').append(o).toString();
    }

    @Override
    public boolean equals(Object o) { return this == o || o instanceof InstanceofPatterns that && that.id == id; }

    @Override
    public int hashCode() { return Integer.hashCode(id); }

    static void test() {
        Log.p("io.length", length("four") + "," + length(4));
        Log.p("io.mixed", mixed("ab", 4) + "," + mixed(5, "x") + "," + mixed(0, "x") + "," + mixed(2.5f, 1) + "," + mixed("", 1));
        List<Object> l = new ArrayList<>(List.of(1, "x", List.of(2, List.of(3)), 4L));
        l.add(null);
        Log.p("io.loop", loop(l));
        Log.p("io.while", whilePattern(new Object[]{"a", new Object[]{"b", "end"}}));
        Log.p("io.equals", new InstanceofPatterns().equals(new InstanceofPatterns()) + "," + new InstanceofPatterns().equals("x"));
    }
}
