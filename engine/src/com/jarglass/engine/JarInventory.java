package com.jarglass.engine;

import org.objectweb.asm.Opcodes;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Manifest;

/**
 * A flat, UI-friendly inventory of one JAR's contents: every class (with a light ASM-derived structural
 * summary — superclass, interfaces, field/method counts, size), every resource, the manifest, and two
 * conservative integrity checks:
 * <ul>
 *   <li><b>Duplicate classes</b> — the same internal class name present in more than one archive (the main
 *       jar plus any directly nested/shaded jar), a classic "shaded dependency conflict" symptom.</li>
 *   <li><b>Unresolved supertypes</b> — a class' superclass or a directly-implemented interface that is not
 *       found anywhere in the combined class set and is not a JDK/well-known-library package.</li>
 * </ul>
 * Both are intentionally shallow: this does not walk method bodies, so a missing type referenced only from
 * inside a method body is not reported. That is a real limitation, not a bug — it is stated here instead of
 * silently implying full reachability analysis.
 */
public final class JarInventory {
    private JarInventory() {}

    public static final class ClassEntry {
        public String name;         // internal name, '/'-separated
        public String pkg;          // dotted package, "" for the default package
        public String simpleName;
        public String access;       // "public class", "public final interface", ...
        public String superName;
        public List<String> interfaces = new ArrayList<>();
        public int methods, fields;
        public long size;
        public boolean nested;      // inner/anonymous/local class
        public String fromArchive;  // "" for the main jar, else the nested jar's entry path
    }

    public static final class ResourceEntry {
        public String path;
        public long size;
    }

    public static final class Report {
        public List<ClassEntry> classes = new ArrayList<>();
        public List<ResourceEntry> resources = new ArrayList<>();
        public Map<String, String> manifest = new LinkedHashMap<>();
        public List<String> duplicateClasses = new ArrayList<>();
        public List<String> unresolvedSupertypes = new ArrayList<>();
        public int totalClasses, totalResources;
        public long totalSize;
        public int brokenClasses; // entries named *.class that ASM could not parse at all
    }

    public static Report build(JarContents main) {
        Report r = new Report();
        Map<String, List<String>> ownersOf = new LinkedHashMap<>();
        addArchive(r, main, "", ownersOf);
        for (Map.Entry<String, byte[]> e : main.entries.entrySet()) {
            if (!JarContents.isNestedJar(e.getKey())) continue;
            try {
                JarContents nested = JarContents.read(e.getKey().substring(e.getKey().lastIndexOf('/') + 1), e.getValue());
                addArchive(r, nested, e.getKey(), ownersOf);
            } catch (Exception ignored) {
                // an unreadable nested archive is not a class parse failure; left uncounted rather than guessed at
            }
        }
        for (Map.Entry<String, List<String>> en : ownersOf.entrySet())
            if (en.getValue().size() > 1) r.duplicateClasses.add(en.getKey().replace('/', '.') + "  (" + String.join(", ", en.getValue()) + ")");

        Set<String> allClasses = ownersOf.keySet();
        for (ClassEntry c : r.classes) {
            checkSupertype(c.name, c.superName, allClasses, r.unresolvedSupertypes);
            for (String i : c.interfaces) checkSupertype(c.name, i, allClasses, r.unresolvedSupertypes);
        }
        r.totalClasses = r.classes.size();
        r.totalResources = r.resources.size();
        for (ClassEntry c : r.classes) r.totalSize += c.size;
        for (ResourceEntry res : r.resources) r.totalSize += res.size;
        return r;
    }

    private static void checkSupertype(String owner, String target, Set<String> allClasses, List<String> out) {
        if (target == null || allClasses.contains(target) || isKnownSafe(target)) return;
        out.add(owner.replace('/', '.') + " -> " + target.replace('/', '.'));
    }

    /** A JDK package, or a well-known bundled library already recognised elsewhere in JarGlass ({@link Libraries}). */
    private static boolean isKnownSafe(String internalName) {
        for (String p : new String[]{"java/", "javax/", "jdk/", "sun/", "jdk/internal/", "org/w3c/", "org/xml/", "org/ietf/"})
            if (internalName.startsWith(p)) return true;
        for (String p : Libraries.KNOWN.keySet()) if (internalName.startsWith(p)) return true;
        return false;
    }

    private static void addArchive(Report r, JarContents jar, String label, Map<String, List<String>> ownersOf) {
        Manifest mf = null;
        byte[] mfb = jar.entries.get("META-INF/MANIFEST.MF");
        if (mfb != null) {
            try { mf = new Manifest(new ByteArrayInputStream(mfb)); } catch (Exception ignored) {}
        }
        if (mf != null && label.isEmpty()) mf.getMainAttributes().forEach((k, v) -> r.manifest.put(k.toString(), String.valueOf(v)));
        for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
            String n = e.getKey();
            if (n.startsWith("META-INF/versions/") && n.endsWith(".class")) continue; // that unit is inventoried on its own
            if (JarContents.isNestedJar(n)) continue;
            if (JarContents.isClass(n)) {
                ClassEntry c = fromClass(n, e.getValue(), label);
                if (c == null) { r.brokenClasses++; continue; }
                r.classes.add(c);
                ownersOf.computeIfAbsent(c.name, k -> new ArrayList<>()).add(label.isEmpty() ? "ana jar" : label);
            } else {
                ResourceEntry res = new ResourceEntry();
                res.path = (label.isEmpty() ? "" : label + "!/") + n;
                res.size = e.getValue().length;
                r.resources.add(res);
            }
        }
    }

    private static ClassEntry fromClass(String name, byte[] bytes, String archive) {
        try {
            ClassInfo ci = ClassInfo.read(bytes);
            if (ci.name == null) return null;
            ClassEntry c = new ClassEntry();
            c.name = ci.name;
            int slash = c.name.lastIndexOf('/');
            c.pkg = slash < 0 ? "" : c.name.substring(0, slash).replace('/', '.');
            c.simpleName = slash < 0 ? c.name : c.name.substring(slash + 1);
            c.access = accessLabel(ci.access);
            c.superName = ci.superName;
            c.interfaces.addAll(Arrays.asList(ci.interfaces));
            c.methods = ci.methods.size();
            c.fields = ci.fields.size();
            c.size = bytes.length;
            c.nested = c.simpleName.contains("$") || ci.outerClass != null;
            c.fromArchive = archive;
            return c;
        } catch (Throwable ex) {
            return null;
        }
    }

    private static String accessLabel(int access) {
        List<String> parts = new ArrayList<>();
        if ((access & Opcodes.ACC_PUBLIC) != 0) parts.add("public");
        else parts.add("package");
        if ((access & Opcodes.ACC_ABSTRACT) != 0 && (access & Opcodes.ACC_INTERFACE) == 0) parts.add("abstract");
        if ((access & Opcodes.ACC_FINAL) != 0) parts.add("final");
        if ((access & Opcodes.ACC_ANNOTATION) != 0) parts.add("annotation");
        else if ((access & Opcodes.ACC_ENUM) != 0) parts.add("enum");
        else if ((access & Opcodes.ACC_RECORD) != 0) parts.add("record");
        else if ((access & Opcodes.ACC_INTERFACE) != 0) parts.add("interface");
        else parts.add("class");
        return String.join(" ", parts);
    }
}
