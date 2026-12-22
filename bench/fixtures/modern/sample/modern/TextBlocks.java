package sample.modern;

final class TextBlocks {
    private TextBlocks() {}

    static final String JSON = """
            {
              "id": "%s",\t"tab"
              "path": "C:\\\\dir",
              "quote": \"""
            }
            """;

    static String page(String title, int n) {
        return """
               <h1>%s</h1>
               <p>line \
               joined</p>  \s
               <b>%d</b>""".formatted(title, n);
    }

    /** The recipe string of invokedynamic concatenation uses \1 and \2 as markers. */
    static String markers(Object o, int n, char c, long l) {
        return "\1" + o + "\2" + n + c + "|" + l + 1 + 2.0f + null + 'x' + "\u0001" + (n + n) + ("" + n + n);
    }

    static String many(int a) {
        String s = "s";
        s += a;
        s += "-" + a + '-' + (a > 0 ? "p" : 'n') + (byte) a;
        return s;
    }

    static void test() {
        Log.p("tb.json", JSON.formatted("x"));
        Log.p("tb.page", page("t", 3));
        String m = markers("o", 4, 'c', 5L);
        Log.p("tb.markers", m.length() + "," + m.hashCode());
        Log.p("tb.many", many(300) + many(-1));
    }
}
