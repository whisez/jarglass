package sample.modern;

/** One line per check. The benchmark compares the lines printed by the original and by the recompiled program. */
final class Log {
    private Log() {}

    static void p(String key, Object value) {
        System.out.println(key + "=" + String.valueOf(value).replace("\n", "\\n").replace("\r", "\\r"));
    }
}
