package sample.modern;

import java.util.function.IntUnaryOperator;

final class SwitchExpressions {
    private SwitchExpressions() {}

    enum Dir {
        NORTH, EAST, SOUTH, WEST;

        Dir turn(int n) {
            return switch (n % 4) {
                case 0 -> this;
                case 1, -3 -> values()[(ordinal() + 1) % 4];
                case 2, -2 -> switch (this) {
                    case NORTH -> SOUTH;
                    case SOUTH -> NORTH;
                    case EAST -> WEST;
                    case WEST -> EAST;
                };
                default -> turn(1).turn(2);
            };
        }
    }

    static int daysIn(int month, int year) {
        return switch (month) {
            case 4, 6, 9, 11 -> 30;
            case 2 -> {
                if (year % 400 == 0) yield 29;
                boolean leap = year % 4 == 0 && year % 100 != 0;
                yield leap ? 29 : 28;
            }
            default -> {
                if (month < 1 || month > 12) throw new IllegalArgumentException("month " + month);
                yield 31;
            }
        };
    }

    static String http(String verb, int code) {
        return verb + switch (verb.toLowerCase()) {
            case "get", "head" -> code / 100 == 2 ? "+" : "-";
            case "post" -> switch (code) {
                case 201 -> "created";
                case 409 -> "conflict";
                default -> String.valueOf(code);
            };
            default -> throw new UnsupportedOperationException(verb);
        } + code;
    }

    static IntUnaryOperator op(char c) {
        return switch (c) {
            case '+' -> n -> n + 1;
            case '-' -> n -> n - 1;
            case 'd' -> {
                int k = c / 50;
                yield n -> n * k;
            }
            default -> IntUnaryOperator.identity();
        };
    }

    static long statement(int n) {
        long r = 1;
        switch (n) {
            case 0 -> r = 5;
            case 1, 2 -> {
                r += n;
                r *= 2;
            }
            case 3 -> { }
            default -> r = -r;
        }
        return r + (switch (n) { case 0 -> 1; case 1 -> 2L; default -> 'a'; });
    }

    static boolean condition(int n) {
        if (switch (n) { case 1, 3 -> true; default -> n > 10; }) return n != 3;
        return n == 0;
    }

    static void test() {
        StringBuilder sb = new StringBuilder();
        for (int i = -3; i < 5; i++) sb.append(Dir.EAST.turn(i).name().charAt(0));
        Log.p("sw.turn", sb);
        Log.p("sw.days", daysIn(2, 2000) + "," + daysIn(2, 1900) + "," + daysIn(2, 2024) + "," + daysIn(9, 1) + "," + daysIn(12, 1));
        Log.p("sw.http", http("GET", 200) + http("head", 404) + http("Post", 201) + http("post", 500));
        Log.p("sw.op", op('+').andThen(op('d')).andThen(op('-')).andThen(op('?')).applyAsInt(4));
        Log.p("sw.statement", statement(0) + "," + statement(1) + "," + statement(3) + "," + statement(9));
        Log.p("sw.condition", condition(1) + "," + condition(3) + "," + condition(11) + "," + condition(0) + "," + condition(5));
        try {
            http("put", 1);
        } catch (UnsupportedOperationException e) {
            Log.p("sw.throw", e.getMessage());
        }
    }
}
