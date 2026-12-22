package com.jarglass.engine;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Maps archive paths to file-system paths that are always writable on Windows:
 * no reserved device names, no illegal characters, no case-insensitive collisions, no traversal.
 */
public final class SafePaths {
    private static final Set<String> RESERVED = Set.of("con", "prn", "aux", "nul", "conin$", "conout$",
            "com\u00b9", "com\u00b2", "com\u00b3", "lpt\u00b9", "lpt\u00b2", "lpt\u00b3",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    private final Path root;
    private final Set<String> files = new HashSet<>();            // keys of the safe paths given out
    private final Set<String> folders = new HashSet<>();
    private final Map<String, String> assigned = new HashMap<>(); // archive path -> safe relative path
    private final Map<String, String> assignedFolders = new HashMap<>();
    public int renamed;

    public SafePaths(Path root) {
        this.root = root;
    }

    /** Two names with the same key are one file on Windows. NTFS folds letter by letter and leaves the Turkish i's alone. */
    static String key(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(c == '\u0131' || c == '\u0130' ? c : Character.toLowerCase(Character.toUpperCase(c)));
        }
        return sb.toString();
    }

    public synchronized Path resolve(String archivePath) {
        String safe = assigned.get(archivePath);
        if (safe == null) {
            String p = archivePath.replace('\\', '/');
            StringBuilder clean = new StringBuilder();
            for (String seg : p.split("/")) {
                if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) continue;
                if (clean.length() > 0) clean.append('/');
                clean.append(seg);
            }
            String path = clean.length() == 0 ? "_" : clean.toString();
            int slash = path.lastIndexOf('/');
            String folder = slash < 0 ? "" : folder(path.substring(0, slash)) + "/";
            String wanted = folder + segment(path.substring(slash + 1));
            safe = free(wanted, k -> files.contains(k) || folders.contains(k));
            if (!safe.equals(path)) renamed++;
            files.add(key(safe));
            assigned.put(archivePath, safe);
        }
        Path p = root.resolve(safe).normalize();
        if (!p.startsWith(root)) throw new IllegalArgumentException("Güvensiz yol: " + archivePath);
        return p;
    }

    /** Folders that differ only in letter case may share one folder; a file of the same name may not. */
    private String folder(String path) {
        String known = assignedFolders.get(path);
        if (known != null) return known;
        int slash = path.lastIndexOf('/');
        String wanted = (slash < 0 ? "" : folder(path.substring(0, slash)) + "/") + segment(path.substring(slash + 1));
        String safe = free(wanted, files::contains);
        folders.add(key(safe));
        assignedFolders.put(path, safe);
        return safe;
    }

    private static String free(String wanted, java.util.function.Predicate<String> taken) {
        if (!taken.test(key(wanted))) return wanted;
        int dot = wanted.lastIndexOf('.'), slash = wanted.lastIndexOf('/');
        String base = dot > slash ? wanted.substring(0, dot) : wanted, ext = dot > slash ? wanted.substring(dot) : "";
        int n = 2;
        while (taken.test(key(base + "_" + n + ext))) n++;
        return base + "_" + n + ext;
    }

    static String segment(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || c == 127 || "<>:\"|?*".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        String r = sb.toString();
        while (r.endsWith(".") || r.endsWith(" ")) r = r.substring(0, r.length() - 1) + "_";
        String stem = r.contains(".") ? r.substring(0, r.indexOf('.')) : r;
        if (RESERVED.contains(stem.stripTrailing().toLowerCase(Locale.ROOT))) r = "_" + r;
        if (r.length() > 120) {
            int dot = r.lastIndexOf('.');
            String ext = dot > 0 && r.length() - dot <= 12 ? r.substring(dot) : "";
            int cut = Character.isHighSurrogate(r.charAt(99)) ? 99 : 100;
            r = r.substring(0, cut) + "_" + Integer.toHexString(r.hashCode()) + ext;
        }
        return r;
    }
}
