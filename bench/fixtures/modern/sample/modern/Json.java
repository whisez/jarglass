package sample.modern;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** JSON tree written with sealed records and pattern switches. */
sealed interface Json {
    record Str(String s) implements Json {}

    record Num(double n) implements Json {}

    record Bool(boolean b) implements Json {}

    enum Null implements Json { NULL }

    record Arr(List<Json> items) implements Json {}

    record Obj(Map<String, Json> fields) implements Json {}

    static String write(Json j, int indent) {
        String pad = "  ".repeat(indent);
        return switch (j) {
            case Str(var s) -> '"' + s.replace("\"", "\\\"") + '"';
            case Num(double n) when n == Math.rint(n) && !Double.isInfinite(n) -> Long.toString((long) n);
            case Num(double n) -> Double.toString(n);
            case Bool(boolean b) -> b ? "true" : "false";
            case Null.NULL -> "null";
            case Arr(var items) when items.isEmpty() -> "[]";
            case Arr a -> a.items.stream().map(i -> write(i, indent)).collect(Collectors.joining(", ", "[", "]"));
            case Obj(Map<String, Json> f) -> f.entrySet().stream()
                    .map(e -> pad + "  \"" + e.getKey() + "\": " + write(e.getValue(), indent + 1))
                    .collect(Collectors.joining(",\n", "{\n", "\n" + pad + "}"));
        };
    }

    static Json of(Object o) {
        if (o == null) return Null.NULL;
        if (o instanceof Json j) return j;
        if (o instanceof CharSequence || o instanceof Character) return new Str(o.toString());
        if (o instanceof Number n) return new Num(n.doubleValue());
        if (o instanceof Boolean b) return new Bool(b);
        if (o instanceof Iterable<?> it) {
            List<Json> l = new ArrayList<>();
            for (var x : it) l.add(of(x));
            return new Arr(l);
        }
        if (o instanceof Map<?, ?> m) {
            Map<String, Json> r = new LinkedHashMap<>();
            m.forEach((k, v) -> r.put(String.valueOf(k), of(v)));
            return new Obj(r);
        }
        throw new IllegalArgumentException(o.getClass().getName());
    }

    default Json at(Object... path) {
        Json at = this;
        for (Object p : path) {
            at = switch (at) {
                case Obj o when p instanceof String k -> o.fields().getOrDefault(k, Null.NULL);
                case Arr(var items) when p instanceof Integer i && i < items.size() -> items.get(i);
                case Json other -> Null.NULL;
            };
        }
        return at;
    }

    static int size(Json j) {
        return 1 + switch (j) {
            case Arr a -> a.items().stream().mapToInt(Json::size).sum();
            case Obj o -> o.fields().values().stream().mapToInt(Json::size).sum();
            case Str s -> 0;
            case Num n -> 0;
            case Bool b -> 0;
            case Null n -> 0;
        };
    }

    static void test() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", "a\"b");
        m.put("n", List.of(1, 2.5, 'c', true));
        m.put("empty", List.of());
        m.put("nil", null);
        m.put("deep", new LinkedHashMap<>(Map.of("k", new Num(1e300))));
        Json j = of(m);
        Log.p("js.write", write(j, 0));
        Log.p("js.at", j.at("n", 1) + "," + j.at("n", 9) + "," + j.at("deep", "k") + "," + j.at(3));
        Log.p("js.size", size(j));
    }
}
