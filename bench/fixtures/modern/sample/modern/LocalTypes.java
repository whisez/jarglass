package sample.modern;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

final class LocalTypes {
    private LocalTypes() {}

    static String ranking(List<String> words) {
        record Scored(String word, int score) {
            Scored(String word) { this(word, word.chars().map(c -> c - 'a' + 1).sum()); }
        }
        enum Grade {
            LOW, HIGH;

            static Grade of(int n) { return n > 30 ? HIGH : LOW; }
        }
        interface Printer {
            String print(Scored s);
        }
        Printer p = s -> s.word() + "=" + s.score() + Grade.of(s.score()).name().charAt(0);
        return words.stream().map(Scored::new).sorted(Comparator.comparing(Scored::score).reversed()).map(p::print).collect(Collectors.joining(","));
    }

    class Inner {
        static int shared = 5;

        record Id(int n) {}

        static Id next() { return new Id(shared++); }
    }

    static int counter(int start) {
        var state = new Object() {
            int n = start;
            final String tag = "n" + n;

            int inc() { return ++n; }
        };
        for (var i = 0; i < 3; i++) state.inc();
        return state.n * 10 + state.tag.length();
    }

    static int fib(int n) {
        class Memo {
            final long[] m = new long[n + 2];

            long get(int k) { return k < 2 ? k : m[k] != 0 ? m[k] : (m[k] = get(k - 1) + get(k - 2)); }
        }
        return (int) new Memo().get(n);
    }

    static void test() {
        Log.p("loc.rank", ranking(List.of("cab", "zoo", "axe", "jar")));
        Log.p("loc.inner", Inner.next().n() + Inner.next().n() + "," + Inner.shared);
        Log.p("loc.anon", counter(4));
        Log.p("loc.fib", fib(30));
    }
}
