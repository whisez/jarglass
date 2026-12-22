package sample.rubylib;

import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;

public class Cooldowns<K> {
    private final Map<K, Entry> until = new WeakHashMap<>();

    private record Entry(int end, int uses) {
        Entry use(int now, int ticks) {
            return new Entry(now + ticks, uses + 1);
        }
    }

    public synchronized boolean tryUse(K key, int now, int ticks) {
        Entry e = until.get(key);
        if (e != null && e.end > now) return false;
        until.put(key, (e == null ? new Entry(0, 0) : e).use(now, ticks));
        return true;
    }

    public synchronized void expire(K key, int now) {
        until.computeIfPresent(key, (k, e) -> now - e.end() > 1200 ? null : e);
    }

    public synchronized int purge(int now) {
        int n = 0;
        for (Iterator<Entry> it = until.values().iterator(); it.hasNext(); ) {
            if (it.next().end() >= now) continue;
            it.remove();
            n++;
        }
        return n;
    }
}
