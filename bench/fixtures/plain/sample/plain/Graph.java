package sample.plain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

final class Graph {
    private static final class Edge {
        final int to;
        final double cost;

        Edge(int to, double cost) { this.to = to; this.cost = cost; }
    }

    private final List<List<Edge>> adj = new ArrayList<>();

    Graph(int n) { for (int i = 0; i < n; i++) adj.add(new ArrayList<Edge>()); }

    Graph edge(int a, int b, double c) {
        adj.get(a).add(new Edge(b, c));
        adj.get(b).add(new Edge(a, c));
        return this;
    }

    List<Integer> path(int from, int to) {
        final double[] dist = new double[adj.size()];
        int[] prev = new int[dist.length];
        Arrays.fill(dist, Double.POSITIVE_INFINITY);
        Arrays.fill(prev, -1);
        dist[from] = 0;
        PriorityQueue<Integer> q = new PriorityQueue<>(11, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) { return Double.compare(dist[a], dist[b]); }
        });
        q.add(from);
        BitSet done = new BitSet();
        while (!q.isEmpty()) {
            int u = q.poll();
            if (done.get(u)) continue;
            done.set(u);
            if (u == to) break;
            for (Edge e : adj.get(u)) {
                double d = dist[u] + e.cost;
                if (d < dist[e.to]) {
                    dist[e.to] = d;
                    prev[e.to] = u;
                    q.remove(e.to);
                    q.add(e.to);
                }
            }
        }
        if (prev[to] < 0 && from != to) return Collections.emptyList();
        List<Integer> r = new ArrayList<>();
        for (int at = to; at >= 0; at = prev[at]) r.add(at);
        Collections.reverse(r);
        return r;
    }

    int components() {
        boolean[] seen = new boolean[adj.size()];
        int n = 0;
        for (int i = 0; i < seen.length; i++) {
            if (seen[i]) continue;
            n++;
            int[] stack = new int[seen.length * 4];
            int sp = 0;
            stack[sp++] = i;
            while (sp > 0) {
                int u = stack[--sp];
                if (seen[u]) continue;
                seen[u] = true;
                for (Edge e : adj.get(u)) if (!seen[e.to]) stack[sp++] = e.to;
            }
        }
        return n;
    }

    static void test() {
        Graph g = new Graph(7).edge(0, 1, 4).edge(0, 2, 1).edge(2, 1, 2).edge(1, 3, 5).edge(2, 3, 8.5).edge(4, 5, 1);
        Log.p("graph.path", g.path(0, 3) + "," + g.path(0, 4) + "," + g.path(6, 6));
        Log.p("graph.components", g.components());
    }
}
