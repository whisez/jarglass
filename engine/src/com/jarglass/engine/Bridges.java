package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * A compiler gives a bridge the name of the method it forwards to; renaming obfuscators give the two different names.
 * Source code then has a class that no longer implements its interface. The method gets the bridge's name back, which
 * is the one its supertype declares.
 */
final class Bridges {
    private Bridges() {}

    static final class Stats { int renamed; }

    static void apply(Map<String, byte[]> entries, Stats stats) {
        Map<String, ClassNode> classes = new LinkedHashMap<>();
        Map<String, String> entryOf = new HashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                if (classes.putIfAbsent(cn.name, cn) == null) entryOf.put(cn.name, e.getKey());
            } catch (RuntimeException ignored) {}
        }
        Map<String, Set<String>> declaredIn = new HashMap<>(); // name+desc -> classes
        for (ClassNode cn : classes.values()) for (MethodNode m : cn.methods) declaredIn.computeIfAbsent(m.name + m.desc, k -> new HashSet<>()).add(cn.name);
        Map<String, String> names = new HashMap<>(); // owner.name+desc -> new name
        Set<String> twice = new HashSet<>();
        for (ClassNode cn : classes.values())
            for (MethodNode b : cn.methods) {
                MethodNode t = target(cn, b);
                if (t == null || t.name.equals(b.name)) continue;
                String key = cn.name + "." + t.name + t.desc;
                String other = names.putIfAbsent(key, b.name);
                if (other != null && !other.equals(b.name)) twice.add(key);
                // the new name must be free up and down the hierarchy
                boolean free = true;
                for (String c : declaredIn.getOrDefault(b.name + t.desc, Set.of())) free &= !related(c, cn.name, classes);
                if (!free || outsideMayDeclare(cn, t, classes)) twice.add(key);
            }
        names.keySet().removeAll(twice);
        // an overridden method is renamed in every class of its family or in none
        for (boolean again = true; again; ) {
            again = names.entrySet().removeIf(e -> {
                String owner = e.getKey().substring(0, e.getKey().indexOf('.')), member = e.getKey().substring(owner.length() + 1);
                for (String c : declaredIn.get(member)) if (related(c, owner, classes) && !e.getValue().equals(names.get(c + "." + member))) return true;
                return false;
            });
        }
        if (names.isEmpty()) return;
        for (ClassNode cn : classes.values()) {
            boolean changed = false;
            for (MethodNode m : cn.methods) {
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof MethodInsnNode mi) {
                        String n = lookup(names, classes, mi.owner, mi.name, mi.desc);
                        if (n != null) { mi.name = n; changed = true; }
                    } else if (in instanceof InvokeDynamicInsnNode d) {
                        for (int i = 0; i < d.bsmArgs.length; i++)
                            if (d.bsmArgs[i] instanceof Handle h) { Handle r = handle(h, names, classes); if (r != h) { d.bsmArgs[i] = r; changed = true; } }
                    } else if (in instanceof LdcInsnNode l && l.cst instanceof Handle h) {
                        Handle r = handle(h, names, classes);
                        if (r != h) { l.cst = r; changed = true; }
                    }
                }
            }
            for (MethodNode m : cn.methods) {
                String n = names.get(cn.name + "." + m.name + m.desc);
                if (n == null) continue;
                m.name = n;
                stats.renamed++;
                changed = true;
            }
            if (!changed) continue;
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cn.accept(cw);
            entries.put(entryOf.get(cn.name), cw.toByteArray());
        }
    }

    /** The method of the same class a bridge hands its (cast) arguments to, or null when {@code b} is anything else. */
    private static MethodNode target(ClassNode cn, MethodNode b) {
        int flags = Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC;
        if ((b.access & flags) != flags || (b.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0 || b.name.startsWith("<")) return null;
        Type[] args = Type.getArgumentTypes(b.desc);
        int arg = -1, slot = 0;
        MethodInsnNode call = null;
        for (AbstractInsnNode in : b.instructions) {
            int op = in.getOpcode();
            if (op < 0) continue;
            if (call != null) {
                if (op == Opcodes.CHECKCAST) continue;
                if (op != Type.getReturnType(b.desc).getOpcode(Opcodes.IRETURN)) return null;
            } else if (op == Opcodes.CHECKCAST && arg > 0) {
                continue;
            } else if (in instanceof VarInsnNode v) {
                if (arg >= args.length || v.var != slot || op != (arg < 0 ? Opcodes.ALOAD : args[arg].getOpcode(Opcodes.ILOAD))) return null;
                slot += arg < 0 ? 1 : args[arg].getSize();
                arg++;
            } else if (in instanceof MethodInsnNode mi && op == Opcodes.INVOKEVIRTUAL && mi.owner.equals(cn.name) && arg == args.length) call = mi;
            else return null;
        }
        if (call == null || Type.getArgumentTypes(call.desc).length != args.length || call.desc.equals(b.desc)) return null;
        for (MethodNode m : cn.methods)
            if (m.name.equals(call.name) && m.desc.equals(call.desc)) return (m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0 ? m : null;
        return null;
    }

    private static Handle handle(Handle h, Map<String, String> names, Map<String, ClassNode> classes) {
        String n = h.getTag() <= Opcodes.H_PUTSTATIC ? null : lookup(names, classes, h.getOwner(), h.getName(), h.getDesc());
        return n == null ? h : new Handle(h.getTag(), h.getOwner(), n, h.getDesc(), h.isInterface());
    }

    private static String lookup(Map<String, String> names, Map<String, ClassNode> classes, String owner, String name, String desc) {
        for (String c = owner; c != null && classes.containsKey(c); c = classes.get(c).superName) {
            String n = names.get(c + "." + name + desc);
            if (n != null) return n;
        }
        return null;
    }

    private static boolean related(String a, String b, Map<String, ClassNode> classes) {
        return supers(a, classes).contains(b) || supers(b, classes).contains(a);
    }

    private static Set<String> supers(String of, Map<String, ClassNode> classes) {
        Set<String> out = new LinkedHashSet<>();
        Deque<String> q = new ArrayDeque<>(List.of(of));
        while (!q.isEmpty()) {
            String c = q.poll();
            if (!out.add(c) || !classes.containsKey(c)) continue;
            q.addAll(classes.get(c).interfaces);
            if (classes.get(c).superName != null) q.add(classes.get(c).superName);
        }
        return out;
    }

    /** A supertype outside the archive has (or, when it cannot be looked at, may have) this very method. */
    private static boolean outsideMayDeclare(ClassNode cn, MethodNode m, Map<String, ClassNode> classes) {
        for (String s : supers(cn.name, classes)) {
            if (classes.containsKey(s)) continue;
            if (!s.startsWith("java/")) return true;
            try {
                for (Class<?> c = Class.forName(s.replace('/', '.'), false, ClassLoader.getPlatformClassLoader()); c != null; c = c.getSuperclass()) {
                    for (java.lang.reflect.Method r : c.getDeclaredMethods()) if (r.getName().equals(m.name) && Type.getMethodDescriptor(r).equals(m.desc)) return true;
                    for (Class<?> i : c.getInterfaces()) for (java.lang.reflect.Method r : i.getMethods()) if (r.getName().equals(m.name) && Type.getMethodDescriptor(r).equals(m.desc)) return true;
                }
            } catch (ClassNotFoundException | LinkageError e) {
                return true;
            }
        }
        return false;
    }
}
