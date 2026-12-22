package sample.modern;

import java.time.DayOfWeek;
import java.util.Collection;
import java.util.List;
import java.util.Map;

final class PatternSwitch {
    private PatternSwitch() {}

    record Pos(int x, int y) {}

    record Line(Pos a, Pos b) {}

    record Box<T>(T value) {}

    enum Coin { HEADS, TAILS }

    sealed interface Event {}

    record Key(char c, boolean ctrl) implements Event {}

    record Click(Pos at, int button) implements Event {}

    enum Signal implements Event { OPEN, CLOSE }

    static String describe(Object o) {
        return switch (o) {
            case null -> "null!";
            case Integer i when i > 100 -> "big " + i;
            case Integer i when i < 0 && i % 2 == 0 -> "negative even";
            case Integer i -> "int " + (i + 1);
            case Long l -> "long " + l;
            case String s when s.isBlank() -> "blank";
            case String s -> {
                String t = s.strip();
                yield t.length() > 3 ? t.substring(0, 3) + "…" : t;
            }
            case int[] a when a.length > 0 -> "ints " + a[0];
            case Object[] a -> "array " + a.length;
            case Collection<?> c -> "collection " + c.size();
            case Coin c when c == Coin.HEADS -> "heads";
            case Coin c -> c.name();
            default -> o.getClass().getSimpleName();
        };
    }

    static int slope(Object o) {
        return switch (o) {
            case Line(Pos(var x1, var y1), Pos(int x2, int y2)) when x1 == x2 -> y1 > y2 ? Integer.MAX_VALUE : Integer.MIN_VALUE;
            case Line(Pos a, Pos(int x, int y)) -> (y - a.y()) / (x - a.x());
            case Pos(int x, int y) when x == 0 || y == 0 -> 0;
            case Pos p -> p.x() * p.y();
            default -> -1;
        };
    }

    static String handle(Event e) {
        String r;
        switch (e) {
            case Key(char c, boolean ctrl) when ctrl && Character.isLetter(c):
                r = "ctrl-" + Character.toUpperCase(c);
                break;
            case Key k:
                r = "key " + k.c();
                break;
            case Click(Pos(int x, int y), int b):
                r = b == 1 ? "left@" + x + ":" + y : "other";
                break;
            case Signal.OPEN:
                r = "open";
                break;
            case Signal.CLOSE:
                r = "close";
                break;
        }
        return r;
    }

    static String unbox(Box<? extends Comparable<?>> b) {
        return switch (b) {
            case Box<?>(String s) -> "s" + s.length();
            case Box<?>(Integer i) when i == 7 -> "seven";
            case Box<?>(var v) -> "other " + v;
        };
    }

    static int weekday(DayOfWeek d) {
        return switch (d) {
            case MONDAY, TUESDAY -> 1;
            case FRIDAY -> {
                int n = 0;
                for (char c : d.name().toCharArray()) n += c == 'F' || c == 'Y' ? 10 : 1;
                yield n;
            }
            default -> d.getValue() * 2;
        };
    }

    static void test() {
        StringBuilder sb = new StringBuilder();
        for (Object o : new Object[]{null, 500, -4, -3, 5L, "  ", " hello ", "ab", new int[]{9}, new int[0], new String[2], List.of(1, 2), Coin.HEADS, Coin.TAILS, 1.5f, Map.of()})
            sb.append(describe(o)).append('|');
        Log.p("ps.describe", sb);
        Log.p("ps.slope", slope(new Line(new Pos(1, 1), new Pos(1, 0))) + "," + slope(new Line(new Pos(0, 0), new Pos(2, 6))) + "," + slope(new Pos(0, 5)) + "," + slope(new Pos(3, 5)) + "," + slope("x"));
        Log.p("ps.handle", handle(new Key('s', true)) + handle(new Key('1', true)) + handle(new Click(new Pos(4, 5), 1)) + handle(new Click(new Pos(0, 0), 2)) + handle(Signal.OPEN) + handle(Signal.CLOSE));
        Log.p("ps.unbox", unbox(new Box<>("four")) + unbox(new Box<>(7)) + unbox(new Box<>(8)));
        Log.p("ps.weekday", weekday(DayOfWeek.MONDAY) + "," + weekday(DayOfWeek.FRIDAY) + "," + weekday(DayOfWeek.SUNDAY));
        try {
            handle(null);
        } catch (NullPointerException e) {
            Log.p("ps.null", "npe");
        }
    }
}
