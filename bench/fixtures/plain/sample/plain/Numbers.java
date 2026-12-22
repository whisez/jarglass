package sample.plain;

final class Numbers {
    private Numbers() {}

    static final int MASK = 0xFF00FF00;
    static final long BIG = 0x7FFF_FFFF_FFFF_FFFFL;
    static final double TINY = Double.MIN_VALUE;

    static int compound() {
        byte b = 120;
        b += 10;
        short s = (short) 40000;
        s >>= 2;
        char c = 'a';
        c++;
        c += 1.7;
        int i = 7;
        i *= 1.5;
        i <<= 33;
        long l = i;
        l ^= l << 40;
        l >>>= 38;
        return b * 31 + s + c * 7 + i + (int) l;
    }

    static int order(int[] a) {
        int i = 0;
        a[i++] += i * 10;
        a[i] = i = 2;
        a[i] -= a[--i] + i++;
        return a[0] + a[1] * 100 + a[2] * 10000 + i;
    }

    static String compare(double x, double y) {
        return (x < y) + "," + !(x >= y) + "," + (x == y) + "," + (x != x) + "," + (x > y ? 1 : x < y ? -1 : 0);
    }

    static String boxes() {
        Integer a = 127, b = 127, c = 1000, d = 1000;
        Object o = true ? 1 : 2.0;
        Object p = true ? (Object) 1 : (Object) 2.0;
        Long l = 5L;
        Character ch = 'x';
        int sum = a + ch;
        c++;
        return (a == b) + "," + (c.equals(d)) + "," + (c > d) + "," + o + "," + p + "," + l.equals(5) + "," + l.equals(5L) + "," + sum;
    }

    static int hash(byte[] data) {
        int h = 0x811C9DC5;
        for (byte b : data) {
            h ^= b & 0xFF;
            h *= 16777619;
        }
        return h;
    }

    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    static float fastInvSqrt(float x) {
        float half = 0.5F * x;
        int i = Float.floatToIntBits(x);
        i = 0x5f3759df - (i >> 1);
        x = Float.intBitsToFloat(i);
        return x * (1.5F - half * x * x);
    }

    static int casts(double d, long l) {
        return (int) d + (byte) l + (short) (l >> 4) + (char) (d * 3) + (int) (float) l;
    }

    static void test() {
        Log.p("num.compound", compound());
        Log.p("num.order", order(new int[]{1, 2, 3}));
        Log.p("num.compare", compare(1, 2) + ";" + compare(Double.NaN, 1) + ";" + compare(-0.0, 0.0));
        Log.p("num.boxes", boxes());
        Log.p("num.hash", hash(new byte[]{1, -2, 3, -128, 127}));
        Log.p("num.mix", mix(42) + "," + mix(BIG));
        Log.p("num.sqrt", fastInvSqrt(4f));
        Log.p("num.casts", casts(1e10, 0x1234_5678_9ABCL) + "," + casts(-3.99, -200));
        Log.p("num.const", MASK + "," + BIG + "," + TINY + "," + Float.MAX_VALUE + "," + Integer.MIN_VALUE + "," + Long.MIN_VALUE + "," + (1.0 / 0) + "," + 0x1p-3 + "," + 1e-7f);
        Log.p("num.div", -7 / 2 + "," + -7 % 3 + "," + (-7 >> 1) + "," + (-7 >>> 28) + "," + 5.5 % 2 + "," + ~5 + "," + -(-5));
        long big = Integer.MAX_VALUE + 1;
        long right = Integer.MAX_VALUE + 1L;
        Log.p("num.widen", big + "," + right + "," + ('a' + 1) + "," + (char) ('a' + 1) + "," + (5 & 3 | 4 ^ 1));
    }
}
