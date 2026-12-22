package com.jarglass.engine;

import java.util.*;

/**
 * In {@code a.b.c()} Java takes {@code a} for a variable first, for a class next and only then for a package. A shrinker
 * calls all three {@code a}. Classes are handled with the file names ({@link DecompileJob#fixFileNames}); here fields
 * called like a one or two letter root package get another name.
 */
final class PackageShadow {
    private PackageShadow() {}

    /** @return how many fields got a new name in {@code map}, whose pool must hold the classes of all archives */
    static int fields(List<? extends Map<String, byte[]>> archives, Mappings map) {
        Set<String> roots = new HashSet<>();
        for (Map<String, byte[]> a : archives) for (String n : a.keySet())
            if (JarContents.isClass(n)) {
                String c = map.mapClass(n.substring(0, n.length() - 6));
                int slash = c.indexOf('/');
                if (slash == 1 || slash == 2) roots.add(c.substring(0, slash));
            }
        if (roots.isEmpty()) return 0;
        Map<String, Set<String>> below = new HashMap<>();
        for (ClassInfo c : map.pool.values()) if (c.superName != null) below.computeIfAbsent(c.superName, k -> new TreeSet<>()).add(c.name);
        int n = 0;
        for (ClassInfo c : map.pool.values()) for (ClassInfo.Member f : c.fields) {
            if (!roots.contains(map.resolveField(c.name, f.name, f.desc))) continue;
            Set<String> taken = new HashSet<>();
            Deque<String> down = new ArrayDeque<>(List.of(c.name));
            while (!down.isEmpty()) {
                String x = down.poll();
                for (ClassInfo.Member o : map.pool.get(x).fields) taken.add(map.resolveField(x, o.name, o.desc));
                down.addAll(below.getOrDefault(x, Set.of()));
            }
            String name = map.resolveField(c.name, f.name, f.desc) + "_";
            while (taken.contains(name)) name += "_";
            map.ownerFields.put(c.name + " " + f.name + " " + f.desc, name);
            map.clearCaches();
            n++;
        }
        return n;
    }
}
