package sample.plain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Calls whose meaning changes when a decompiler drops or invents a cast. */
final class Overloads {
    private Overloads() {}

    static String f(Object o) { return "O"; }
    static String f(String s) { return "S"; }
    static String f(Integer i) { return "I"; }
    static String f(int i) { return "i"; }
    static String f(long l) { return "l"; }
    static String f(char c) { return "c"; }
    static String f(double d) { return "d"; }
    static String f(int... a) { return "v" + a.length; }

    static String g(List<?> l) { return "list"; }
    static String g(Iterable<?> l) { return "iterable"; }

    static class Base {
        String who() { return "base"; }
        static String stat() { return "static-base"; }
        String field = "base-field";
    }

    static class Derived extends Base {
        @Override
        String who() { return "derived/" + super.who(); }
        static String stat() { return "static-derived"; }
        String field = "derived-field";

        String fields() { return field + ((Base) this).field + super.field; }
    }

    static void test() {
        byte b = 1;
        short s = 2;
        Integer boxed = 3;
        Object text = "text";
        Log.p("over.f", f((Object) null) + f((String) null) + f((Integer) null) + f(text) + f((String) text) + f(b) + f(s) + f(boxed) + f((int) boxed)
                + f('c') + f('c' + 1) + f(1L) + f(1f) + f((Object) 5) + f() + f(1, 2) + f((char) 65) + f((long) 'a'));
        List<Integer> l = new ArrayList<>(Arrays.asList(10, 20, 30, 1));
        l.remove(1);
        l.remove((Integer) 1);
        l.remove(Integer.valueOf(99));
        Log.p("over.remove", l);
        List<String> strings = new ArrayList<>();
        Log.p("over.g", g(strings) + g((Iterable<String>) strings));
        Base d = new Derived();
        Log.p("over.static", d.who() + Base.stat() + Derived.stat() + d.field + ((Derived) d).field + ((Derived) d).fields());
        StringBuilder sb = new StringBuilder();
        sb.append((char) 66).append(66).append((Object) "o").append(new char[]{'x', 'y'}).append((String) null).append(1.0f).append((int) 'A');
        Log.p("over.append", sb);
        Log.p("over.ternary", (Object) (b > 0 ? 'a' : 0) + "" + (b > 0 ? boxed : 'a') + (b > 0 ? null : 0));
        Log.p("over.math", Math.max(1, 2L) + "," + Math.abs(-1.5f) + "," + Math.round(2.5) + "," + Math.round(2.5f));
    }
}
