package sample.plain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;

final class Generics {
    private Generics() {}

    static <T extends Comparable<? super T>> T max(Collection<? extends T> c) {
        Iterator<? extends T> it = c.iterator();
        T best = it.next();
        while (it.hasNext()) {
            T t = it.next();
            if (t.compareTo(best) > 0) best = t;
        }
        return best;
    }

    static void swapFirst(List<?> list) {
        swapHelper(list);
    }

    private static <E> void swapHelper(List<E> list) {
        E e = list.get(0);
        list.set(0, list.get(1));
        list.set(1, e);
    }

    static double sum(Map<String, ? extends List<? extends Number>> m) {
        double d = 0;
        for (Map.Entry<String, ? extends List<? extends Number>> e : m.entrySet())
            for (Number n : e.getValue()) d += n.doubleValue() * e.getKey().length();
        return d;
    }

    @SafeVarargs
    static <T> List<T> listOf(T... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    @SuppressWarnings("unchecked")
    static <T> T[] grow(T[] a, int n) {
        T[] r = (T[]) java.lang.reflect.Array.newInstance(a.getClass().getComponentType(), n);
        System.arraycopy(a, 0, r, 0, Math.min(a.length, n));
        return r;
    }

    /** Linked list with a non-static node class and an iterator that touches the outer instance. */
    static final class Chain<T> implements Iterable<T> {
        private Node head, tail;
        private int size;

        private final class Node {
            final T value;
            Node next;

            Node(T value) { this.value = value; size++; }
        }

        Chain<T> add(T v) {
            Node n = new Node(v);
            if (head == null) head = n;
            else tail.next = n;
            tail = n;
            return this;
        }

        @Override
        public Iterator<T> iterator() {
            return new Iterator<T>() {
                private Node at = head;

                @Override
                public boolean hasNext() { return at != null; }

                @Override
                public T next() {
                    if (at == null) throw new NoSuchElementException("size " + size);
                    T v = at.value;
                    at = at.next;
                    return v;
                }

                @Override
                public void remove() { throw new UnsupportedOperationException(); }
            };
        }

        <R extends Collection<? super T>> R into(R target) {
            for (T t : this) target.add(t);
            return target;
        }
    }

    interface Key<V> {
        V cast(Object o);
    }

    static final class TypedMap {
        private final Map<Key<?>, Object> values = new HashMap<>();

        <V> TypedMap put(Key<V> k, V v) {
            values.put(k, v);
            return this;
        }

        <V> V get(Key<V> k) {
            return k.cast(values.get(k));
        }
    }

    static final Key<String> NAME = new Key<String>() {
        @Override
        public String cast(Object o) { return (String) o; }
    };
    static final Key<List<Integer>> SIZES = new Key<List<Integer>>() {
        @Override
        @SuppressWarnings("unchecked")
        public List<Integer> cast(Object o) { return (List<Integer>) o; }
    };

    static <K, V extends Comparable<V>> List<Map.Entry<K, V>> byValue(Map<K, V> m) {
        List<Map.Entry<K, V>> l = new ArrayList<>(m.entrySet());
        Collections.sort(l, new Comparator<Map.Entry<K, V>>() {
            @Override
            public int compare(Map.Entry<K, V> a, Map.Entry<K, V> b) {
                return b.getValue().compareTo(a.getValue());
            }
        });
        return l;
    }

    abstract static class Animal<S extends Animal<S>> {
        int age;

        @SuppressWarnings("unchecked")
        S age(int a) { age = a; return (S) this; }
    }

    static final class Dog extends Animal<Dog> {
        String name;

        Dog name(String n) { name = n; return this; }
    }

    static void test() {
        Log.p("gen.max", max(Arrays.asList(3, 9, 2)) + max(Arrays.asList("b", "zz", "a")));
        List<String> l = listOf("x", "y", "z");
        swapFirst(l);
        Log.p("gen.swap", l);
        Map<String, List<Integer>> m = new TreeMap<>();
        m.put("ab", Arrays.asList(1, 2));
        m.put("c", Collections.singletonList(5));
        Log.p("gen.sum", sum(m));
        Integer[] grown = grow(new Integer[]{1, 2}, 3);
        Log.p("gen.grow", Arrays.toString(grown) + grown.getClass().getComponentType().getSimpleName());
        Chain<Integer> c = new Chain<Integer>().add(4).add(5).add(6);
        List<Number> numbers = c.into(new ArrayList<Number>());
        int total = 0;
        for (int i : c) total += i;
        Log.p("gen.chain", numbers + "," + total + "," + c.size);
        TypedMap t = new TypedMap().put(NAME, "neo").put(SIZES, Arrays.asList(7, 8));
        int first = t.get(SIZES).get(0);
        Log.p("gen.typed", t.get(NAME).length() + first);
        Map<String, Integer> v = new TreeMap<>();
        v.put("a", 1);
        v.put("b", 3);
        v.put("c", 2);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : byValue(v)) sb.append(e.getKey()).append(e.getValue());
        Log.p("gen.byValue", sb);
        Dog d = new Dog().age(3).name("Rex");
        Log.p("gen.self", d.name + d.age);
    }
}
