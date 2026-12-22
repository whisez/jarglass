package sample.plain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A hand-written JSON reader: long methods, many exits, nested loops. */
final class Tokenizer {
    private final String s;
    private int pos;

    private Tokenizer(String s) { this.s = s; }

    static Object parse(String s) {
        Tokenizer t = new Tokenizer(s);
        Object v = t.value();
        t.skip();
        if (t.pos != s.length()) throw t.error("trailing");
        return v;
    }

    private IllegalArgumentException error(String m) {
        return new IllegalArgumentException(m + " at " + pos);
    }

    private void skip() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c == '/' && pos + 1 < s.length() && s.charAt(pos + 1) == '*') {
                int end = s.indexOf("*/", pos + 2);
                if (end < 0) throw error("comment");
                pos = end + 2;
            } else if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
            else break;
        }
    }

    private Object value() {
        skip();
        if (pos >= s.length()) throw error("eof");
        char c = s.charAt(pos);
        switch (c) {
            case '{': {
                pos++;
                Map<String, Object> m = new LinkedHashMap<>();
                skip();
                if (s.charAt(pos) == '}') { pos++; return m; }
                do {
                    skip();
                    String k = string();
                    skip();
                    if (s.charAt(pos++) != ':') throw error("colon");
                    m.put(k, value());
                    skip();
                } while (s.charAt(pos++) == ',');
                if (s.charAt(pos - 1) != '}') throw error("object");
                return m;
            }
            case '[': {
                pos++;
                List<Object> l = new ArrayList<>();
                skip();
                if (s.charAt(pos) == ']') { pos++; return l; }
                for (;;) {
                    l.add(value());
                    skip();
                    char d = s.charAt(pos++);
                    if (d == ']') return l;
                    if (d != ',') throw error("array");
                }
            }
            case '"': return string();
            case 't': case 'f': case 'n':
                for (String w : new String[]{"true", "false", "null"})
                    if (s.startsWith(w, pos)) {
                        pos += w.length();
                        return w.length() == 4 && c == 'n' ? null : (Object) (c == 't');
                    }
                throw error("word");
            default: return number();
        }
    }

    private Object number() {
        int start = pos;
        boolean real = false;
        if (s.charAt(pos) == '-') pos++;
        loop:
        while (pos < s.length()) {
            switch (s.charAt(pos)) {
                case '.': case 'e': case 'E': case '+': case '-':
                    real = true;
                case '0': case '1': case '2': case '3': case '4': case '5': case '6': case '7': case '8': case '9':
                    pos++;
                    continue loop;
                default:
                    break loop;
            }
        }
        if (start == pos) throw error("number");
        String n = s.substring(start, pos);
        if (real) return Double.valueOf(n);
        long l = Long.parseLong(n);
        return l == (int) l ? (Object) (int) l : (Object) l;
    }

    private String string() {
        if (s.charAt(pos++) != '"') throw error("quote");
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= s.length()) throw error("open string");
            char c = s.charAt(pos++);
            if (c == '"') return sb.toString();
            if (c != '\\') { sb.append(c); continue; }
            c = s.charAt(pos++);
            switch (c) {
                case 'n': sb.append('\n'); break;
                case 't': sb.append('\t'); break;
                case 'u':
                    sb.append((char) Integer.parseInt(s.substring(pos, pos += 4), 16));
                    break;
                default: sb.append(c);
            }
        }
    }

    static void test() {
        String in = "{\"a\": [1, -2.5e2, 3000000000, true, null], /* c */ \"b\\n\\u0041\": {\"k\": \"v\\\"\"}, \"e\": [], \"o\": {}}";
        Object v = parse(in);
        Log.p("json.ok", v);
        Log.p("json.types", ((List<?>) ((Map<?, ?>) v).get("a")).get(2).getClass().getSimpleName());
        for (String bad : new String[]{"", "[1 2]", "{\"a\" 1}", "tru", "\"x", "[1] 2", "-x", "/* "}) {
            try {
                Log.p("json.bad", parse(bad));
            } catch (IllegalArgumentException e) {
                Log.p("json.bad", bad + " -> " + (e instanceof NumberFormatException ? "nfe" : e.getMessage()));
            }
        }
    }
}
