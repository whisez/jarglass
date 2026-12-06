package com.jarglass.engine.deobf;

import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Stage 9: Hierarchy-Aware Unicode Identifier Renamer + Smart Class Name Inference.
 * <p>
 * Must run AFTER Stage 6 (Allatori string decryption) so inferred names come from decrypted ASCII literals.
 * Preserves classes referenced in JSON metadata (e.g. {@code fabric.mod.json}, {@code mixins.*.json}) and mixin packages.
 */
public final class UnicodeRenamerPass {
    private UnicodeRenamerPass() {}

    public static final class Result {
        public final Map<String, String> classMap = new LinkedHashMap<>();
        public int classesRenamed;
        public int fieldsRenamed;
        public int methodsRenamed;
    }

    public static Result run(Map<String, ClassNode> classes, Map<String, byte[]> resources) {
        Result res = new Result();

        // Quick exit if no non-ASCII identifier exists anywhere in the JAR
        if (!anyNonAscii(classes)) {
            return res;
        }

        // 1. Collect protected classes from JSON resources & mixin packages
        Set<String> protectedClasses = new HashSet<>();
        for (Map.Entry<String, byte[]> entry : resources.entrySet()) {
            String name = entry.getKey();
            if (!name.endsWith(".json")) continue;
            String txt = new String(entry.getValue(), StandardCharsets.UTF_8);
            for (String token : txt.split("[\"\\s,:\\[\\]\\{\\}]+")) {
                if (token.indexOf('.') <= 0) continue;
                String internal = token.replace('.', '/');
                if (classes.containsKey(internal)) {
                    protectedClasses.add(internal);
                }
            }
        }
        for (String name : classes.keySet()) {
            if (name.contains("/mixin/") || name.startsWith("mixin/")) {
                protectedClasses.add(name);
            }
        }

        // 2. Build class rename map (top-level classes first, then inner classes)
        Set<String> usedClassNames = new HashSet<>(classes.keySet());
        List<String> sortedNames = new ArrayList<>(classes.keySet());
        sortedNames.sort(Comparator.comparingInt(s -> s.indexOf('$') >= 0 ? 1 : 0));

        int classCounter = 0;
        for (String name : sortedNames) {
            if (protectedClasses.contains(name)) continue;
            if (!hasNonAscii(name)) continue;

            int slash = name.lastIndexOf('/');
            String pkg = slash >= 0 ? name.substring(0, slash + 1) : "";
            String simple = slash >= 0 ? name.substring(slash + 1) : name;

            String newName;
            int dollar = simple.indexOf('$');
            if (dollar > 0) {
                String outerOrig = pkg + simple.substring(0, dollar);
                String outerNew = res.classMap.getOrDefault(outerOrig, outerOrig);
                String innerPart = simple.substring(dollar + 1);
                if (hasNonAscii(innerPart)) {
                    newName = outerNew + "$Inner_" + (++classCounter);
                } else {
                    newName = outerNew + "$" + innerPart;
                }
            } else {
                String inferred = inferClassName(classes.get(name), classes);
                if (inferred != null) {
                    newName = pkg + inferred;
                    if (usedClassNames.contains(newName)) {
                        int n = 2;
                        while (usedClassNames.contains(pkg + inferred + "_" + n)) n++;
                        newName = pkg + inferred + "_" + n;
                    }
                } else {
                    newName = pkg + "Class_" + String.format(Locale.ROOT, "%04d", ++classCounter);
                }
            }
            while (usedClassNames.contains(newName)) {
                newName = newName + "_" + (++classCounter);
            }
            usedClassNames.add(newName);
            res.classMap.put(name, newName);
        }

        // 3. Build hierarchy maps for consistent method & field renaming
        Map<String, List<String>> children = new HashMap<>();
        Map<String, List<String>> parents = new HashMap<>();
        for (ClassNode cn : classes.values()) {
            List<String> ps = new ArrayList<>();
            if (cn.superName != null && classes.containsKey(cn.superName)) {
                ps.add(cn.superName);
                children.computeIfAbsent(cn.superName, k -> new ArrayList<>()).add(cn.name);
            }
            if (cn.interfaces != null) {
                for (String itf : cn.interfaces) {
                    if (classes.containsKey(itf)) {
                        ps.add(itf);
                        children.computeIfAbsent(itf, k -> new ArrayList<>()).add(cn.name);
                    }
                }
            }
            parents.put(cn.name, ps);
        }

        // 4. Build field rename map (propagate to subclasses)
        Map<String, String> fieldMap = new HashMap<>();
        int fieldCounter = 0;
        for (ClassNode cn : classes.values()) {
            for (FieldNode fn : cn.fields) {
                if (!hasNonAscii(fn.name)) continue;
                String newName = "field_" + (++fieldCounter);
                Queue<String> q = new ArrayDeque<>();
                Set<String> vis = new HashSet<>();
                q.add(cn.name);
                vis.add(cn.name);
                while (!q.isEmpty()) {
                    String cur = q.poll();
                    fieldMap.putIfAbsent(cur + "." + fn.name + ":" + fn.desc, newName);
                    for (String ch : children.getOrDefault(cur, List.of())) {
                        if (vis.add(ch)) q.add(ch);
                    }
                }
            }
        }

        // 5. Build method rename map (BFS across entire connected component in hierarchy)
        Map<String, String> methodMap = new HashMap<>();
        int methodCounter = 0;
        for (ClassNode cn : classes.values()) {
            for (MethodNode mn : cn.methods) {
                if (!hasNonAscii(mn.name)) continue;
                String key = cn.name + "." + mn.name + mn.desc;
                if (methodMap.containsKey(key)) continue;

                String newName = "method_" + (++methodCounter);
                Queue<String> q = new ArrayDeque<>();
                Set<String> vis = new HashSet<>();
                q.add(cn.name);
                vis.add(cn.name);
                while (!q.isEmpty()) {
                    String cur = q.poll();
                    methodMap.put(cur + "." + mn.name + mn.desc, newName);
                    for (String p : parents.getOrDefault(cur, List.of())) {
                        if (vis.add(p)) q.add(p);
                    }
                    for (String ch : children.getOrDefault(cur, List.of())) {
                        if (vis.add(ch)) q.add(ch);
                    }
                }
            }
        }

        res.classesRenamed = res.classMap.size();
        res.fieldsRenamed = fieldCounter;
        res.methodsRenamed = methodCounter;

        if (res.classesRenamed == 0 && res.fieldsRenamed == 0 && res.methodsRenamed == 0) {
            return res;
        }

        // 6. Apply Remapper to all classes in place
        Remapper remapper = new Remapper() {
            @Override
            public String map(String internalName) {
                return res.classMap.getOrDefault(internalName, internalName);
            }

            @Override
            public String mapMethodName(String owner, String name, String descriptor) {
                return methodMap.getOrDefault(owner + "." + name + descriptor, name);
            }

            @Override
            public String mapFieldName(String owner, String name, String descriptor) {
                return fieldMap.getOrDefault(owner + "." + name + ":" + descriptor, name);
            }
        };

        Map<String, ClassNode> remappedAll = new LinkedHashMap<>(classes.size());
        for (ClassNode cn : classes.values()) {
            ClassNode remapped = new ClassNode();
            cn.accept(new ClassRemapper(remapped, remapper));
            remappedAll.put(remapped.name, remapped);
        }
        classes.clear();
        classes.putAll(remappedAll);
        return res;
    }

    private static boolean anyNonAscii(Map<String, ClassNode> classes) {
        for (ClassNode cn : classes.values()) {
            if (hasNonAscii(cn.name)) return true;
            for (FieldNode fn : cn.fields) {
                if (hasNonAscii(fn.name)) return true;
            }
            for (MethodNode mn : cn.methods) {
                if (hasNonAscii(mn.name)) return true;
            }
        }
        return false;
    }

    public static boolean hasNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) >= 128) return true;
        }
        return false;
    }

    private static String inferClassName(ClassNode cn, Map<String, ClassNode> classes) {
        if (cn == null) return null;
        String suffix = resolveInferredSuffix(cn, classes);
        if (suffix == null) return null;

        for (MethodNode mn : cn.methods) {
            if (!mn.name.equals("<init>")) continue;
            for (AbstractInsnNode insn : mn.instructions) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s) {
                    String clean = sanitizeIdent(s);
                    if (clean.length() >= 2 && clean.length() <= 32) {
                        return clean + suffix;
                    }
                }
            }
        }
        return null;
    }

    private static String resolveInferredSuffix(ClassNode cn, Map<String, ClassNode> classes) {
        String cur = cn.superName;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            if (cur.endsWith("ToggleableModule") || cur.endsWith("/Module")) return "Module";
            if (cur.endsWith("HudElement") || cur.endsWith("ListHudElement") || cur.endsWith("ResizeableHudElement")) return "Hud";
            if (cur.endsWith("/Command") || cur.endsWith("AbstractCommand")) return "Command";
            if (cur.endsWith("/Window") || cur.endsWith("TabbedView")) return "Window";
            ClassNode parent = classes.get(cur);
            cur = parent != null ? parent.superName : null;
        }
        return null;
    }

    private static String sanitizeIdent(String s) {
        StringBuilder sb = new StringBuilder();
        boolean capNext = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9' && sb.length() > 0)) {
                sb.append(capNext ? Character.toUpperCase(c) : c);
                capNext = false;
            } else {
                capNext = true;
            }
        }
        return sb.toString();
    }
}
