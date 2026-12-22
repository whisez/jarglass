package com.jarglass.engine;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Maps archive paths to file-system paths that are always writable on Windows:
 * no reserved device names, no illegal characters, no case-insensitive collisions, no traversal.
 */
public final class SafePaths {
    private static final Set<String> RESERVED = Set.of("con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    private final Path root;
    private final Map<String, String> taken = new HashMap<>();   // lower-case path -> original path
    private final Map<String, String> assigned = new HashMap<>(); // original path -> safe relative path
    public int renamed;

    public SafePaths(Path root) {
        this.root = root;
    }

    public synchronized Path resolve(String archivePath) {
        String safe = assigned.get(archivePath);
        if (safe == null) {
            StringBuilder sb = new StringBuilder();
            String[] segs = archivePath.replace('\\', '/').split("/");
            for (int i = 0; i < segs.length; i++) {
                if (segs[i].isEmpty() || segs[i].equals(".") || segs[i].equals("..")) continue;
                if (sb.length() > 0) sb.append('/');
                sb.append(segment(segs[i]));
            }
            String candidate = sb.length() == 0 ? "_" : sb.toString();
            String lower = candidate.toLowerCase(Locale.ROOT);
            String owner = taken.get(lower);
            if (owner != null && !owner.equals(archivePath)) {
                int dot = candidate.lastIndexOf('.');
                int slash = candidate.lastIndexOf('/');
                String base = dot > slash ? candidate.substring(0, dot) : candidate;
                String ext = dot > slash ? candidate.substring(dot) : "";
                int n = 2;
                while (taken.containsKey((base + "_" + n + ext).toLowerCase(Locale.ROOT))) n++;
                candidate = base + "_" + n + ext;
                lower = candidate.toLowerCase(Locale.ROOT);
                renamed++;
            }
            if (!candidate.equals(sb.toString())) {
                // already counted above for collisions; count sanitization too
                if (owner == null) renamed++;
            }
            taken.put(lower, archivePath);
            assigned.put(archivePath, candidate);
            safe = candidate;
        }
        Path p = root.resolve(safe).normalize();
        if (!p.startsWith(root)) throw new IllegalArgumentException("Güvensiz yol: " + archivePath);
        return p;
    }

    static String segment(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || "<>:\"|?*".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        String r = sb.toString();
        while (r.endsWith(".") || r.endsWith(" ")) r = r.substring(0, r.length() - 1) + "_";
        String stem = r.contains(".") ? r.substring(0, r.indexOf('.')) : r;
        if (RESERVED.contains(stem.toLowerCase(Locale.ROOT))) r = "_" + r;
        if (r.length() > 120) {
            int dot = r.lastIndexOf('.');
            String ext = dot > 0 && r.length() - dot <= 12 ? r.substring(dot) : "";
            r = r.substring(0, 100) + "_" + Integer.toHexString(r.hashCode()) + ext;
        }
        return r;
    }
}
