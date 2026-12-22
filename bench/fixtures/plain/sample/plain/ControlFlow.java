package sample.plain;

final class ControlFlow {
    private ControlFlow() {}

    static int labeled(int[][] grid, int target) {
        int steps = 0;
        outer:
        for (int y = 0; y < grid.length; y++) {
            for (int x = 0; x < grid[y].length; x++) {
                steps++;
                if (grid[y][x] < 0) continue outer;
                if (grid[y][x] == target) break outer;
            }
            steps += 100;
        }
        return steps;
    }

    static String fallThrough(int n) {
        StringBuilder sb = new StringBuilder();
        switch (n) {
            case 1:
                sb.append("one ");
            case 2:
                sb.append("two ");
                break;
            case 5: {
                int k = n * 2;
                sb.append(k).append(' ');
            }
            default:
                sb.append("default ");
            case 9:
                sb.append("nine");
        }
        return sb.toString();
    }

    /** "Aa" and "BB" share a hash code. */
    static int stringSwitch(String s) {
        switch (s) {
            case "Aa": return 1;
            case "BB": return 2;
            case "": return 3;
            case "C#":
            case "Bb": return 4;
            default: return s.length() > 3 ? -1 : 0;
        }
    }

    static int collatz(long n) {
        int c = 0;
        while (n != 1) {
            n = (n & 1) == 0 ? n >> 1 : 3 * n + 1;
            if (++c > 1000) break;
        }
        return c;
    }

    static String classify(int a, boolean b, String c) {
        if (a > 10 && (b || c == null) && !(c != null && c.isEmpty())) return "A";
        else if (a < 0 || b && a % 2 == 0) return b ? a < -5 ? "B1" : "B2" : "B3";
        return a == 0 ? b ? "C1" : "C2" : c == null ? "C3" : "C4";
    }

    static int doWhile(int n) {
        int i = 0, s = 0;
        do {
            i++;
            if (i % 3 == 0) continue;
            if (i > 20) break;
            s += i;
        } while (s < n);
        return s * 100 + i;
    }

    static int searchForever(int[] a) {
        for (;;) {
            for (int i = 0; i < a.length; i++) {
                if (a[i] == 7) return i;
                a[i]++;
            }
        }
    }

    static int loopWithTwoCounters(String s) {
        int score = 0;
        for (int i = 0, j = s.length() - 1; i < j; i++, j--) {
            char l = s.charAt(i), r = s.charAt(j);
            if (l == ' ') { j++; continue; }
            if (r == ' ') { i--; continue; }
            if (l != r) return -score;
            score += l;
        }
        return score;
    }

    static String state(String input) {
        int state = 0;
        StringBuilder out = new StringBuilder();
        for (char c : input.toCharArray()) {
            switch (state) {
                case 0:
                    if (c == '<') state = 1;
                    else if (c == '&') state = 3;
                    else out.append(c);
                    break;
                case 1:
                    if (c == '!') { state = 2; break; }
                    if (c == '>') state = 0;
                    break;
                case 2:
                    if (c != '>') continue;
                    state = 0;
                    out.append('!');
                    break;
                case 3:
                    if (c == ';') { state = 0; out.append('?'); }
                    else if (!Character.isLetter(c)) return out + "#error";
            }
        }
        return out.append(state).toString();
    }

    static boolean shortCircuit(int[] calls, int x) {
        return (touch(calls, x > 1) & touch(calls, x < 9)) | touch(calls, x == 0) && touch(calls, true) || touch(calls, x == 4);
    }

    private static boolean touch(int[] calls, boolean r) {
        calls[0]++;
        return r;
    }

    static void test() {
        int[][] g = {{1, 2, 3}, {4, -1, 6}, {7, 8, 9}};
        Log.p("flow.labeled", labeled(g, 8) + "," + labeled(g, 42) + "," + labeled(g, 1));
        StringBuilder sb = new StringBuilder();
        for (int i : new int[]{1, 2, 5, 7, 9}) sb.append(fallThrough(i)).append('|');
        Log.p("flow.fall", sb);
        Log.p("flow.string", stringSwitch("Aa") + stringSwitch("BB") * 10 + stringSwitch("") * 100 + stringSwitch("Bb") * 1000 + "," + stringSwitch("long") + stringSwitch("no"));
        Log.p("flow.collatz", collatz(27) + "," + collatz(1));
        Log.p("flow.classify", classify(11, true, "x") + classify(11, false, null) + classify(-9, true, "") + classify(-1, true, "") + classify(-1, false, "")
                + classify(0, false, "") + classify(3, false, null) + classify(3, true, "q"));
        Log.p("flow.doWhile", doWhile(30) + "," + doWhile(10000));
        Log.p("flow.forever", searchForever(new int[]{1, 3, 5}));
        Log.p("flow.two", loopWithTwoCounters("ab c ba") + "," + loopWithTwoCounters("abca"));
        Log.p("flow.state", state("a<b>c<!x>d&amp;e") + "," + state("x&1") + "," + state("q<"));
        int[] calls = {0};
        Log.p("flow.circuit", shortCircuit(calls, 0) + "," + shortCircuit(calls, 4) + "," + shortCircuit(calls, 12) + "," + calls[0]);
    }
}
