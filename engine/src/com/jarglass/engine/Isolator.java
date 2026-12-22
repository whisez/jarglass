package com.jarglass.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Keeps one bad class from costing the others: when a decompiler run over many classes fails, the classes that are
 * still missing are run again without the suspects, and in ever smaller groups when nobody is suspected.
 */
final class Isolator {
    private Isolator() {}

    interface Run { void on(List<String> classes, boolean again) throws Watchdog.Failed, InterruptedException; }

    /**
     * @param written tells whether a class has its source by now
     * @param first gets the reason why the very first run failed
     * @param maxMs time for all further runs together
     * @return classes that were given up -> reason
     */
    static Map<String, String> run(Collection<String> classes, Predicate<String> written, Run run, Consumer<Watchdog.Failed> first, long maxMs) throws InterruptedException {
        Map<String, String> lost = new LinkedHashMap<>();
        Deque<List<String>> todo = new ArrayDeque<>();
        todo.add(new ArrayList<>(classes));
        long deadline = 0;
        while (!todo.isEmpty()) {
            boolean again = deadline != 0;
            List<String> part = todo.poll();
            if (again) part = part.stream().filter(written.negate()).toList();
            if (part.isEmpty()) continue;
            if (again && System.currentTimeMillis() > deadline) {
                for (String c : part) lost.put(c, "yeniden deneme süresi doldu");
                continue;
            }
            try {
                run.on(part, again);
            } catch (Watchdog.Failed f) {
                if (!again) {
                    first.accept(f);
                    deadline = System.currentTimeMillis() + maxMs;
                }
                split(part.stream().filter(written.negate()).toList(), f, todo, lost);
            }
        }
        return lost;
    }

    private static void split(List<String> left, Watchdog.Failed f, Deque<List<String>> todo, Map<String, String> lost) {
        if (left.isEmpty()) return;
        Set<String> suspects = new LinkedHashSet<>(f.suspects);
        suspects.retainAll(left);
        List<String> rest = left.stream().filter(c -> !suspects.contains(c)).toList();
        if (f.stalled && !suspects.isEmpty()) {
            // everything else had come to its end: these are the ones that hang, and would again
            for (String c : suspects) lost.put(c, f.getMessage());
            if (!rest.isEmpty()) todo.add(rest);
        } else if (left.size() == 1) {
            lost.put(left.get(0), f.getMessage());
        } else if (!suspects.isEmpty() && !rest.isEmpty()) {
            todo.add(rest);
            for (String c : suspects) todo.add(List.of(c));
        } else {
            todo.add(left.subList(0, left.size() / 2));
            todo.add(left.subList(left.size() / 2, left.size()));
        }
    }
}
