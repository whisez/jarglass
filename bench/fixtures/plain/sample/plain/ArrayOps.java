package sample.plain;

import java.util.Arrays;
import java.util.List;

final class ArrayOps {
    private ArrayOps() {}

    private static final String[][] NAMES = {{"a", "b"}, {}, {"c", null, "d"}};
    private static final byte[] BYTES = {0, 1, -1, 127, -128, 'z'};
    private static final long[][][] CUBE = new long[2][3][];

    static double[][] multiply(double[][] a, double[][] b) {
        int n = a.length, m = b[0].length, k = b.length;
        double[][] r = new double[n][m];
        for (int i = 0; i < n; i++)
            for (int j = 0; j < m; j++) {
                double s = 0;
                for (int x = 0; x < k; x++) s += a[i][x] * b[x][j];
                r[i][j] = s;
            }
        return r;
    }

    static int[] sieve(int n) {
        boolean[] composite = new boolean[n + 1];
        int count = 0;
        for (int i = 2; i <= n; i++) {
            if (composite[i]) continue;
            count++;
            for (long j = (long) i * i; j <= n; j += i) composite[(int) j] = true;
        }
        int[] r = new int[count];
        for (int i = 2, k = 0; i <= n; i++) if (!composite[i]) r[k++] = i;
        return r;
    }

    static void quickSort(int[] a, int lo, int hi) {
        while (lo < hi) {
            int p = a[lo + hi >>> 1], i = lo - 1, j = hi + 1;
            while (true) {
                do i++; while (a[i] < p);
                do j--; while (a[j] > p);
                if (i >= j) break;
                int t = a[i];
                a[i] = a[j];
                a[j] = t;
            }
            if (j - lo < hi - j) {
                quickSort(a, lo, j);
                lo = j + 1;
            } else {
                quickSort(a, j + 1, hi);
                hi = j;
            }
        }
    }

    static int count(Object... args) { return args == null ? -1 : args.length; }

    static void test() {
        CUBE[1][2] = new long[]{5, 6};
        Log.p("arr.init", NAMES[2].length + "," + NAMES[2][1] + "," + BYTES[5] + "," + CUBE[1][2][1] + "," + (CUBE[0][0] == null));
        Log.p("arr.mul", Arrays.deepToString(multiply(new double[][]{{1, 2}, {3, 4}}, new double[][]{{5}, {6}})));
        Log.p("arr.sieve", Arrays.toString(sieve(40)));
        int[] a = {5, 3, 9, -1, 0, 3, 12, 7, 7, -8};
        int[] copy = a.clone();
        quickSort(copy, 0, copy.length - 1);
        Log.p("arr.sort", Arrays.toString(copy) + a[0]);
        Log.p("arr.varargs", count() + "," + count((Object[]) null) + "," + count((Object) null) + "," + count(1, "b") + "," + count(new int[3]) + "," + count(new String[]{"x", "y", "z"}));
        try {
            Object[] o = new String[1];
            o[0] = 1;
        } catch (ArrayStoreException e) {
            Log.p("arr.store", e.getMessage());
        }
        List<int[]> l = Arrays.asList(new int[]{1}, new int[]{2, 3});
        int s = 0;
        for (int[] x : l) for (int v : x) s = s * 10 + v;
        Log.p("arr.list", s);
    }
}
