package com.jarglass.engine;

import org.objectweb.asm.*;

import java.util.*;

/**
 * Classes javac makes without a name: the bodies of enum constants, the empty marker of a private constructor's
 * accessor, the tables of a switch over an enum. A shrinker gives them names and drops the note saying where they came
 * from, but Java has no other way to write them, so they go back where they were.
 */
final class Nameless {
    private Nameless() {}

    private static final class C {
        String name, superName;
        int access, fields, others;                          // others: methods besides <clinit>
        final Map<String, String> tables = new LinkedHashMap<>();   // int[] field -> enum whose ordinals it translates
        boolean anonymous;                                   // the jar still says so itself
        final Set<String> uses = new HashSet<>(), markers = new HashSet<>();
        boolean synthetic() { return (access & Opcodes.ACC_SYNTHETIC) != 0; }
    }

    /** Adds the classes to {@link Mappings#nameless} and gives them the names javac gave them. @return how many were renamed */
    static int apply(Map<String, byte[]> entries, Mappings map) {
        Map<String, C> pool = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try { C c = read(e.getValue()); pool.putIfAbsent(c.name, c); } catch (RuntimeException unreadable) { /* written as it is */ }
        }
        Map<String, String> markers = new HashMap<>();
        Map<String, Set<String>> users = new HashMap<>();
        for (C c : pool.values()) {
            for (String s : c.markers) markers.put(s, c.name);
            for (String s : c.uses) users.computeIfAbsent(s, k -> new TreeSet<>()).add(outermost(c.name, pool.keySet()));
        }
        Map<String, Integer> next = new HashMap<>();
        int renamed = 0;
        for (C c : pool.values()) {
            if (c.anonymous) continue;
            String host = null;
            C sup = c.superName == null ? null : pool.get(c.superName);
            if (sup != null && "java/lang/Enum".equals(sup.superName)) host = sup.name;
            else if (!c.synthetic()) continue;
            else if (c.fields == 0 && c.others == 0 && markers.containsKey(c.name)) host = markers.get(c.name);
            else if (c.fields > 0 && c.tables.size() == c.fields && c.others == 0) {
                Set<String> u = new TreeSet<>(users.getOrDefault(c.name, Set.of()));
                u.remove(c.name);
                if (u.size() == 1) host = u.iterator().next();
            }
            if (host == null || host.equals(c.name) || map.nameless.containsKey(host) || map.nameless.containsKey(c.name)) continue;
            String rest = c.name.startsWith(host + "$") ? c.name.substring(host.length() + 1) : "";
            if (rest.isEmpty() || !rest.chars().allMatch(Character::isDigit)) {
                if (outermost(c.name, pool.keySet()) != c.name) continue; // a real member class of something else
                int n = next.getOrDefault(host, 0) + 1;
                while (pool.containsKey(host + "$" + n)) n++;
                next.put(host, n);
                map.classes.put(c.name, map.mapClassRaw(host) + "$" + n);
                renamed++;
            }
            map.nameless.put(c.name, host);
            Set<String> used = new HashSet<>();
            for (Map.Entry<String, String> f : c.tables.entrySet()) { // decompilers know the tables by this name
                String name = "$SwitchMap$" + map.mapClass(f.getValue()).replace('/', '$');
                while (!used.add(name)) name += "_";
                if (!f.getKey().startsWith("$SwitchMap$")) map.ownerFields.put(c.name + " " + f.getKey() + " [I", name);
            }
        }
        if (renamed > 0) map.clearCaches();
        return renamed;
    }

    private static String outermost(String name, Set<String> all) {
        for (int d = name.indexOf('$', name.lastIndexOf('/') + 2); d > 0; d = name.indexOf('$', d + 1)) if (all.contains(name.substring(0, d))) return name.substring(0, d);
        return name;
    }

    private static C read(byte[] b) {
        C c = new C();
        new ClassReader(b).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int v, int access, String name, String sig, String sup, String[] itf) { c.name = name; c.superName = sup; c.access = access; }

            @Override
            public void visitInnerClass(String name, String outer, String inner, int access) { if (name.equals(c.name) && inner == null) c.anonymous = true; }

            @Override
            public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                c.fields++;
                if (desc.equals("[I") && (access & Opcodes.ACC_STATIC) != 0 && (access & Opcodes.ACC_SYNTHETIC) != 0) c.tables.put(name, name);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if (!name.equals("<clinit>")) c.others++;
                if (name.equals("<init>") && (access & Opcodes.ACC_SYNTHETIC) != 0) {
                    Type[] a = Type.getArgumentTypes(desc);
                    if (a.length > 0 && a[a.length - 1].getSort() == Type.OBJECT) c.markers.add(a[a.length - 1].getInternalName());
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    String values;
                    @Override public void visitMethodInsn(int op, String owner, String n, String d, boolean itf) { if (d.equals("()[L" + owner + ";")) values = owner; }
                    @Override public void visitFieldInsn(int op, String owner, String n, String d) { 
                        if (d.equals("[I")) c.uses.add(owner);
                        if (op == Opcodes.PUTSTATIC && values != null && owner.equals(c.name)) { c.tables.replace(n, values); values = null; }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return c;
    }
}
