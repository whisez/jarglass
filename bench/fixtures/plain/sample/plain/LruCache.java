package sample.plain;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

final class LruCache<K, V> {
    interface Loader<K, V> {
        V load(K key) throws Exception;
    }

    private final Map<K, V> map;
    private final Loader<? super K, ? extends V> loader;
    private int hits, misses;

    LruCache(final int max, Loader<? super K, ? extends V> loader) {
        this.loader = Objects.requireNonNull(loader, "loader");
        this.map = new LinkedHashMap<K, V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > max;
            }
        };
    }

    V get(K key) {
        V v = map.get(key);
        if (v != null || map.containsKey(key)) {
            hits++;
            return v;
        }
        misses++;
        try {
            v = loader.load(key);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            v = null;
        }
        map.put(key, v);
        return v;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        LruCache<?, ?> c = (LruCache<?, ?>) o;
        return hits == c.hits && misses == c.misses && map.equals(c.map);
    }

    @Override
    public int hashCode() {
        int r = map.hashCode();
        r = 31 * r + hits;
        return 31 * r + misses;
    }

    static void test() {
        LruCache<String, Integer> c = new LruCache<>(2, k -> {
            if (k.equals("bad")) throw new java.io.IOException();
            return k.length();
        });
        int sum = 0;
        for (String s : "a bb a ccc bb a bad bad".split(" ")) {
            Integer v = c.get(s);
            sum = sum * 7 + (v == null ? 5 : v);
        }
        Log.p("lru.sum", sum + "," + c.hits + "," + c.misses + "," + c.map.keySet());
        Log.p("lru.equals", c.equals(c) + "," + c.equals(null) + "," + c.equals("x") + "," + c.equals(new LruCache<String, Integer>(1, String::length)));
        Log.p("lru.hash", c.hashCode());
    }
}
