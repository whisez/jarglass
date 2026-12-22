package sample.plain;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class Exceptions {
    private Exceptions() {}

    static final class CodeException extends Exception {
        final int code;

        CodeException(int code, Throwable cause) {
            super("code " + code, cause);
            this.code = code;
        }
    }

    static final class Res implements Closeable {
        private final String name;
        private final List<String> log;
        private final boolean failClose;

        Res(String name, List<String> log, boolean failClose) {
            this.name = name;
            this.log = log;
            this.failClose = failClose;
            log.add("open " + name);
        }

        @Override
        public void close() throws IOException {
            log.add("close " + name);
            if (failClose) throw new IOException("close-" + name);
        }
    }

    @SuppressWarnings("finally")
    static int finallyWins(int n) {
        try {
            if (n > 5) throw new IllegalStateException();
            return n;
        } catch (IllegalStateException e) {
            return -1;
        } finally {
            if (n == 3) return 33;
        }
    }

    static String order(int mode) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            try {
                sb.append('t').append(i);
                if (mode == 1 && i == 1) continue;
                if (mode == 2 && i == 1) break;
                if (mode == 3) throw new RuntimeException("x");
                sb.append('e');
            } catch (RuntimeException e) {
                sb.append('c');
                if (i == 1) return sb.append("!").toString();
            } finally {
                sb.append('f');
            }
        }
        return sb.toString();
    }

    static int parse(String s) throws CodeException {
        try {
            return Integer.parseInt(s) / (s.length() - 2);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new CodeException(e instanceof ArithmeticException ? 1 : 2, e);
        }
    }

    static String resources(boolean failBody, boolean failClose) {
        List<String> log = new ArrayList<>();
        try (Res a = new Res("a", log, false); Res b = new Res("b", log, failClose)) {
            log.add("body " + a.name + b.name);
            if (failBody) throw new IllegalArgumentException("body");
        } catch (IOException e) {
            log.add("io " + e.getMessage());
        } catch (IllegalArgumentException e) {
            log.add("ia " + e.getMessage() + " suppressed " + e.getSuppressed().length);
        } finally {
            log.add("end");
        }
        return log.toString();
    }

    static int nested(int[] a, int i) {
        int r = 0;
        try {
            try {
                r = a[i];
                r = 100 / r;
            } finally {
                r += 1000;
            }
        } catch (ArithmeticException e) {
            r += 1;
        } catch (ArrayIndexOutOfBoundsException e) {
            r += 2;
            try {
                r += a[i - a.length];
            } catch (RuntimeException inner) {
                r = -r;
            }
        }
        return r;
    }

    static <X extends Throwable> void sneaky(Throwable t) throws X {
        @SuppressWarnings("unchecked") X x = (X) t;
        throw x;
    }

    static String catchLoop() {
        int tries = 0;
        while (true) {
            try {
                if (++tries < 4) throw new IOException("try " + tries);
                return "done after " + tries;
            } catch (IOException e) {
                if (tries == 10) return e.getMessage();
            }
        }
    }

    static void test() {
        Log.p("ex.finally", finallyWins(1) + "," + finallyWins(3) + "," + finallyWins(9));
        Log.p("ex.order", order(0) + "|" + order(1) + "|" + order(2) + "|" + order(3));
        StringBuilder sb = new StringBuilder();
        for (String s : new String[]{"100", "12", "abc"}) {
            try {
                sb.append(parse(s)).append(' ');
            } catch (CodeException e) {
                sb.append(e.getMessage()).append(e.code).append(e.getCause() != null).append(' ');
            }
        }
        Log.p("ex.parse", sb);
        Log.p("ex.res1", resources(false, false));
        Log.p("ex.res2", resources(true, true));
        Log.p("ex.res3", resources(false, true));
        Log.p("ex.nested", nested(new int[]{4, 0}, 0) + "," + nested(new int[]{4, 0}, 1) + "," + nested(new int[]{4, 0}, 2) + "," + nested(new int[]{4, 0}, 9));
        try {
            Exceptions.<RuntimeException>sneaky(new IOException("sneaky"));
        } catch (Exception e) {
            Log.p("ex.sneaky", e.getClass() == IOException.class);
        }
        Log.p("ex.loop", catchLoop());
    }
}
