package sample.plain;

import java.util.HashMap;
import java.util.Map;

/** Visitor with generic result types, protected nested classes and a recursive-descent parser. */
abstract class Expr {
    interface Visitor<R> {
        R num(Num n);
        R var(Var v);
        R bin(Bin b);
    }

    abstract <R> R accept(Visitor<R> v);

    static final class Num extends Expr {
        final double v;
        Num(double v) { this.v = v; }
        @Override <R> R accept(Visitor<R> x) { return x.num(this); }
    }

    static final class Var extends Expr {
        final String name;
        Var(String name) { this.name = name; }
        @Override <R> R accept(Visitor<R> x) { return x.var(this); }
    }

    static final class Bin extends Expr {
        final char op;
        final Expr l, r;
        Bin(char op, Expr l, Expr r) { this.op = op; this.l = l; this.r = r; }
        @Override <R> R accept(Visitor<R> x) { return x.bin(this); }
    }

    static class Show implements Visitor<String> {
        @Override public String num(Num n) { return n.v == (long) n.v ? Long.toString((long) n.v) : Double.toString(n.v); }
        @Override public String var(Var v) { return v.name; }
        @Override public String bin(Bin b) { return "(" + b.l.accept(this) + b.op + b.r.accept(this) + ")"; }
    }

    static final class Eval implements Visitor<Double> {
        final Map<String, Double> env = new HashMap<>();
        @Override public Double num(Num n) { return n.v; }
        @Override public Double var(Var v) { Double d = env.get(v.name); return d == null ? Double.NaN : d; }

        @Override
        public Double bin(Bin b) {
            double l = b.l.accept(this), r = b.r.accept(this);
            switch (b.op) {
                case '+': return l + r;
                case '-': return l - r;
                case '*': return l * r;
                case '/': return l / r;
                case '^': return Math.pow(l, r);
                default: throw new IllegalStateException("op " + b.op);
            }
        }
    }

    static final class Simplify implements Visitor<Expr> {
        @Override public Expr num(Num n) { return n; }
        @Override public Expr var(Var v) { return v; }

        @Override
        public Expr bin(Bin b) {
            Expr l = b.l.accept(this), r = b.r.accept(this);
            boolean ln = l instanceof Num, rn = r instanceof Num;
            if (ln && rn) return new Num(new Bin(b.op, l, r).accept(new Eval()));
            if (b.op == '*' && (ln && ((Num) l).v == 0 || rn && ((Num) r).v == 0)) return new Num(0);
            if (b.op == '*' && ln && ((Num) l).v == 1 || b.op == '+' && ln && ((Num) l).v == 0) return r;
            if ((b.op == '*' || b.op == '/') && rn && ((Num) r).v == 1 || (b.op == '+' || b.op == '-') && rn && ((Num) r).v == 0) return l;
            return l == b.l && r == b.r ? b : new Bin(b.op, l, r);
        }
    }

    static Expr parse(final String s) {
        return new Object() {
            int i;

            Expr parse() {
                Expr e = sum();
                if (i < s.length()) throw new IllegalArgumentException("at " + i);
                return e;
            }

            private Expr sum() {
                Expr e = product();
                while (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) e = new Bin(s.charAt(i++), e, product());
                return e;
            }

            private Expr product() {
                Expr e = power();
                for (char c; i < s.length() && ((c = s.charAt(i)) == '*' || c == '/'); ) {
                    i++;
                    e = new Bin(c, e, power());
                }
                return e;
            }

            private Expr power() {
                Expr e = atom();
                return i < s.length() && s.charAt(i) == '^' ? new Bin(s.charAt(i++), e, power()) : e;
            }

            private Expr atom() {
                char c = s.charAt(i);
                if (c == '(') {
                    i++;
                    Expr e = sum();
                    i++;
                    return e;
                }
                int start = i;
                if (Character.isDigit(c)) {
                    while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
                    return new Num(Double.parseDouble(s.substring(start, i)));
                }
                while (i < s.length() && Character.isLetter(s.charAt(i))) i++;
                return new Var(s.substring(start, i));
            }
        }.parse();
    }

    static void test() {
        Expr e = parse("1*x+(2+3)*y^2^1-0*z/4");
        Log.p("expr.show", e.accept(new Show()));
        Expr s = e.accept(new Simplify());
        Log.p("expr.simple", s.accept(new Show()));
        Eval ev = new Eval();
        ev.env.put("x", 1.5);
        ev.env.put("y", 3.0);
        Log.p("expr.eval", s.accept(ev) + "," + e.accept(ev));
        Log.p("expr.brackets", parse("a").accept(new Show() {
            @Override public String var(Var v) { return "[" + super.var(v) + "]"; }
        }));
    }
}
