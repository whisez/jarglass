package sample.plain;

import java.util.ArrayList;
import java.util.List;

class InnerClasses {
    private int x = 1;
    private static int created;
    protected final List<String> log = new ArrayList<>();

    private InnerClasses() { created++; }

    private int secret(int n) { return x * 10 + n; }

    /** Private constructor: javac needs an access constructor for targets below 11. */
    static final class Builder {
        private String name = "none";
        private int size;

        private Builder() {}

        Builder name(String n) { this.name = n; return this; }

        Builder size(int s) { this.size = s; return this; }

        Product build() { return new Product(this); }
    }

    static final class Product {
        private final String name;
        private final int size;

        private Product(Builder b) {
            name = b.name;
            size = b.size;
        }
    }

    class Member {
        int x = 2;

        class Deep {
            int x = 3;

            String show(int x) {
                return x + "," + this.x + "," + Member.this.x + "," + InnerClasses.this.x + "," + secret(x);
            }
        }

        void bump() {
            InnerClasses.this.x += 5;
            InnerClasses.this.x++;
            --InnerClasses.this.x;
            log.add("bumped");
        }
    }

    static class Sub extends InnerClasses.Member {
        Sub(InnerClasses outer) {
            outer.super();
            x = 20;
        }
    }

    abstract static class Task {
        final String id;

        Task(String id) { this.id = id; }

        abstract int run(int n);

        @Override
        public String toString() { return id + ":" + run(id.length()); }
    }

    static List<Task> tasks(final int base, final String suffix) {
        List<Task> r = new ArrayList<>();
        final int[] counter = {0};
        for (int i = 0; i < 3; i++) {
            final int n = i;
            r.add(new Task("t" + i + suffix) {
                private final int offset;

                {
                    offset = base + n;
                    counter[0] += offset;
                }

                @Override
                int run(int k) { return k * offset + counter[0]; }
            });
        }
        class Local extends Task {
            private final int extra;

            Local(int extra) {
                super("local" + suffix);
                this.extra = extra;
            }

            @Override
            int run(int n) { return n + base + extra + (extra > 0 ? new Local(extra - 1).run(n) : 0); }
        }
        r.add(new Local(2));
        return r;
    }

    static void test() {
        InnerClasses o = new InnerClasses();
        Member m = o.new Member();
        Member.Deep d = m.new Deep();
        Log.p("inner.deep", d.show(4));
        m.bump();
        Log.p("inner.bump", o.x + "," + o.log);
        Log.p("inner.sub", new Sub(o).x);
        Product p = new Builder().name("cube").size(8).build();
        Log.p("inner.builder", p.name + p.size + new Builder().build().name);
        Log.p("inner.tasks", tasks(10, "!"));
        Log.p("inner.created", created);
        Runnable r = new Runnable() {
            int count;

            @Override
            public void run() {
                if (count++ < 2) this.run();
                else Log.p("inner.anon", count);
            }
        };
        r.run();
    }
}
