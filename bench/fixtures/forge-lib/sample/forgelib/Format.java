package sample.forgelib;

public final class Format {
    private static final String[] UNITS = {"", "k", "M", "G", "T"};

    private Format() {}

    public static String si(long v) {
        int u = 0;
        double d = v;
        while (Math.abs(d) >= 1000 && u < UNITS.length - 1) {
            d /= 1000;
            u++;
        }
        return (u == 0 ? Long.toString(v) : String.format(java.util.Locale.ROOT, "%.1f", d)) + UNITS[u];
    }

    public static String roman(int n) {
        StringBuilder sb = new StringBuilder();
        int[] v = {10, 9, 5, 4, 1};
        String[] s = {"X", "IX", "V", "IV", "I"};
        for (int i = 0; i < v.length; i++) for (; n >= v[i]; n -= v[i]) sb.append(s[i]);
        return sb.toString();
    }
}
