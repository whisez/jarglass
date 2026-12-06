package com.jarglass.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Splits a class jar into "subset" (the given top-level classes and all their nested classes) and
 * "context" (everything else). The context jar is passed to a decompiler as a library so the subset
 * still resolves its supertypes, while no class is defined twice.
 */
public final class JarSubset {
    private JarSubset() {}

    /** @return number of class entries written to the subset jar */
    public static int split(Path fullJar, Collection<String> topLevel, Path subset, Path context) throws IOException {
        Set<String> tops = new HashSet<>(topLevel);
        int picked = 0;
        Files.createDirectories(subset.getParent());
        try (ZipFile zf = new ZipFile(fullJar.toFile());
             ZipOutputStream sub = new ZipOutputStream(Files.newOutputStream(subset));
             ZipOutputStream ctx = new ZipOutputStream(Files.newOutputStream(context))) {
            sub.setLevel(1);
            ctx.setLevel(1);
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) continue;
                String cls = e.getName().substring(0, e.getName().length() - 6);
                boolean in = belongs(cls, tops);
                ZipOutputStream target = in ? sub : ctx;
                target.putNextEntry(new ZipEntry(e.getName()));
                zf.getInputStream(e).transferTo(target);
                target.closeEntry();
                if (in) picked++;
            }
        }
        return picked;
    }

    static boolean belongs(String cls, Set<String> tops) {
        if (tops.contains(cls)) return true;
        for (int d = cls.indexOf('$'); d > 0; d = cls.indexOf('$', d + 1)) if (tops.contains(cls.substring(0, d))) return true;
        return false;
    }
}
