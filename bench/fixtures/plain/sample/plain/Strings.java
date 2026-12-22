package sample.plain;

import java.util.Locale;

final class Strings {
    private Strings() {}

    static final String PREFIX = "pre" + "-" + 1 + 'c' + 2.5 + true;
    static final String ESCAPES = "tab\t quote\" back\\ nul\0 nl\n cr\r bell\u0007 uni\u2028 \u011f\u00fc\u015f\u0131\u00f6\u00e7\u0130 \ud83d\ude00 end";

    static String concat(Object o, char c, int[] a) {
        String s = null;
        s += o;
        s += c + 1;
        s += "" + c + 1;
        s += a.length + 'x' + "y";
        return s;
    }

    static String build(int n) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < n; i++) sb.append(i == 0 ? "" : ", ").append(i % 2 == 0 ? (Object) i : "odd").append(i > 2 ? 'x' : 0);
        return sb.append(']').reverse().toString();
    }

    static String join(String sep, Object... parts) {
        String r = "";
        for (Object p : parts) r += (r.isEmpty() ? "" : sep) + p;
        return r;
    }

    static String caesar(String s, int k) {
        char[] c = s.toCharArray();
        for (int i = 0; i < c.length; i++) {
            if (c[i] >= 'a' && c[i] <= 'z') c[i] = (char) ((c[i] - 'a' + k + 26) % 26 + 'a');
            else if (Character.isUpperCase(c[i])) c[i] ^= 0x20;
        }
        return new String(c);
    }

    static void test() {
        Log.p("str.const", PREFIX);
        Log.p("str.escapes", ESCAPES.length() + "," + ESCAPES.hashCode());
        Log.p("str.concat", concat(null, 'b', new int[2]));
        Log.p("str.build", build(5));
        Log.p("str.join", join("-", 1, null, 'c', 2.0, "z") + join("+"));
        Log.p("str.caesar", caesar("Hello, abc xyz", 3) + caesar(caesar("round", 7), -7));
        Log.p("str.format", String.format(Locale.ROOT, "%05d|%-4s|%.2f|%x|%%", 42, "ab", Math.PI, 255));
        Log.p("str.intern", ("pre" + "-1c2.5true" == PREFIX) + "," + "".isEmpty());
    }
}
