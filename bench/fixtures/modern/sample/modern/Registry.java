package sample.modern;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Deferred registration with typed keys: the shape of a mod's content classes. */
final class Registry<T> implements Iterable<Registry.Entry<? extends T>> {
    record Key<T>(Class<T> type, String path) {
        <U extends T> Optional<Key<U>> cast(Class<U> to) {
            @SuppressWarnings("unchecked") Key<U> k = type.isAssignableFrom(to) ? (Key<U>) this : null;
            return Optional.ofNullable(k);
        }
    }

    static final class Entry<T> implements Supplier<T> {
        private final Key<? super T> key;
        private Supplier<? extends T> factory;
        private T value;

        private Entry(Key<? super T> key, Supplier<? extends T> factory) {
            this.key = key;
            this.factory = factory;
        }

        @Override
        public T get() {
            if (factory != null) {
                value = factory.get();
                factory = null;
            }
            return value;
        }

        @SuppressWarnings("unchecked")
        <R> R mapKey(Function<? super Key<? super T>, ? extends R> f) { return f.apply(key); }
    }

    static class Item {
        final int stack;

        Item(int stack) { this.stack = stack; }
    }

    static class Sword extends Item {
        final float damage;

        Sword(float damage) {
            super(1);
            this.damage = damage;
        }
    }

    private final Class<T> type;
    private final Map<String, Entry<? extends T>> entries = new LinkedHashMap<>();
    private List<BiConsumer<String, ? super T>> hooks;

    Registry(Class<T> type) { this.type = type; }

    <I extends T> Entry<I> register(String name, Supplier<? extends I> f) {
        Entry<I> e = new Entry<>(new Key<>(type, name), f);
        if (entries.putIfAbsent(name, e) != null) throw new IllegalStateException("duplicate " + name);
        return e;
    }

    Registry<T> hook(BiConsumer<String, ? super T> h) {
        (hooks == null ? hooks = new ArrayList<>(2) : hooks).add(h);
        return this;
    }

    int bake() {
        int n = 0;
        for (Map.Entry<String, Entry<? extends T>> e : entries.entrySet()) {
            T v = e.getValue().get();
            for (BiConsumer<String, ? super T> h : hooks != null ? hooks : Collections.<BiConsumer<String, ? super T>>emptyList()) h.accept(e.getKey(), v);
            n++;
        }
        return n;
    }

    <X extends T> Collection<X> all(Class<X> c) {
        List<X> r = new ArrayList<>();
        for (Entry<? extends T> e : this) if (c.isInstance(e.get())) r.add(c.cast(e.get()));
        return r;
    }

    @Override
    public Iterator<Entry<? extends T>> iterator() { return entries.values().iterator(); }

    static void test() {
        Registry<Item> items = new Registry<>(Item.class);
        Entry<Item> stone = items.register("stone", () -> new Item(64));
        Entry<Sword> sword = items.register("sword", () -> new Sword(7.5f));
        StringBuilder sb = new StringBuilder();
        items.hook((n, i) -> sb.append(n).append(i.stack).append(' ')).hook((n, o) -> sb.append(o instanceof Sword s ? s.damage : "-"));
        Log.p("reg.bake", items.bake() + ":" + sb);
        Log.p("reg.typed", sword.get().damage + stone.get().stack + "," + items.all(Sword.class).size() + "," + items.all(Item.class).size());
        Log.p("reg.key", sword.<String>mapKey(k -> k.toString().replaceAll("class .*Registry", "")) + new Key<>(Item.class, "a").cast(Sword.class).isPresent());
        try {
            items.register("stone", () -> null);
        } catch (IllegalStateException e) {
            Log.p("reg.dup", e.getMessage());
        }
    }
}
