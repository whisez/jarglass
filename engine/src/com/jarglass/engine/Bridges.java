package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/**
 * Bridge methods an obfuscator left in a state source code cannot express. {@link #apply} gives a method the name of its
 * bridge back when the two were renamed apart. {@link #fix} helps when the generic signature is gone: a class that
 * implements {@code Comparable<Foo>} gets the type argument read back from the bridge if the interface comes from the
 * JDK, otherwise the bridge is shown as an ordinary method.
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

    /** @param typed a super type inside the jar still has its type parameters: the compiler knows what the bridge is for */
    static byte[] fix(byte[] bytes, boolean typed) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassNode cn = new ClassNode();
            cr.accept(cn, 0);
            if (cn.signature != null) return bytes;
            List<MethodNode[]> pairs = new ArrayList<>();
            for (MethodNode m : cn.methods) {
                if ((m.access & Opcodes.ACC_BRIDGE) == 0 || (m.access & Opcodes.ACC_STATIC) != 0) continue;
                MethodNode real = forwarded(cn, m);
                if (real != null) pairs.add(new MethodNode[]{m, real});
            }
            if (pairs.isEmpty()) return bytes;
            List<String> supers = new ArrayList<>();
            supers.add(cn.superName);
            supers.addAll(cn.interfaces);
            Set<MethodNode> explained = new HashSet<>();
            StringBuilder sig = new StringBuilder();
            boolean generic = false;
            for (String s : supers) {
                sig.append('L').append(s);
                Generic g = Generic.of(s);
                if (g != null && !g.formals.isEmpty()) {
                    Map<String, String> bound = new HashMap<>();
                    Set<MethodNode> mine = new HashSet<>();
                    for (MethodNode[] p : pairs) {
                        List<String> types = g.methods.get(p[0].name + p[0].desc);
                        if (types == null) continue;
                        List<Type> old = types(p[0].desc), now = types(p[1].desc);
                        boolean ok = true;
                        for (int i = 0; i < old.size(); i++) {
                            String v = types.get(i);
                            if (v != null && now.get(i).getSort() >= Type.ARRAY) { String b = bound.putIfAbsent(v, now.get(i).getDescriptor()); ok &= b == null || b.equals(now.get(i).getDescriptor()); }
                            else ok &= old.get(i).equals(now.get(i));
                        }
                        if (ok) mine.add(p[0]);
                    }
                    if (!mine.isEmpty() && !bound.isEmpty()) {
                        sig.append('<');
                        for (Map.Entry<String, String> f : g.formals.entrySet()) sig.append(bound.getOrDefault(f.getKey(), f.getValue()));
                        sig.append('>');
                        explained.addAll(mine);
                        generic = true;
                    }
                }
                sig.append(';');
            }
            boolean changed = generic;
            for (MethodNode[] p : pairs) {
                if (typed || explained.contains(p[0]) || Arrays.equals(Type.getArgumentTypes(p[0].desc), Type.getArgumentTypes(p[1].desc))) continue; // a narrower return type needs no help
                p[0].access &= ~(Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC);
                changed = true;
            }
            if (!changed) return bytes;
            if (generic) cn.signature = sig.toString();
            ClassWriter cw = new ClassWriter(0);
            cn.accept(cw);
            return cw.toByteArray();
        } catch (RuntimeException unusual) {
            return bytes;
        }
    }

    private static List<Type> types(String desc) {
        List<Type> l = new ArrayList<>(List.of(Type.getArgumentTypes(desc)));
        l.add(Type.getReturnType(desc));
        return l;
    }

    private static MethodNode forwarded(ClassNode cn, MethodNode bridge) {
        MethodInsnNode call = null;
        for (AbstractInsnNode i : bridge.instructions) if (i instanceof MethodInsnNode k) { if (call != null) return null; call = k; }
        if (call == null || !call.owner.equals(cn.name) || !call.name.equals(bridge.name)) return null;
        for (MethodNode m : cn.methods) if (m.name.equals(call.name) && m.desc.equals(call.desc)) return m;
        return null;
    }

    /** Type parameters of a JDK class and, for its methods, which parameter (last: the result) is one of them. */
    private static final class Generic {
        final Map<String, String> formals = new LinkedHashMap<>();       // T -> its bound as a signature
        final Map<String, List<String>> methods = new HashMap<>();
        private static final Map<String, Optional<Generic>> CACHE = new java.util.concurrent.ConcurrentHashMap<>();

        static Generic of(String internal) {
            if (!internal.startsWith("java/")) return null;
            return CACHE.computeIfAbsent(internal, Generic::read).orElse(null);
        }

        private static Optional<Generic> read(String internal) {
            Generic g = new Generic();
            try (InputStream in = ClassLoader.getPlatformClassLoader().getResourceAsStream(internal + ".class")) {
                if (in == null) return Optional.empty();
                new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(int v, int access, String name, String sig, String sup, String[] itf) {
                        if (sig != null) new SignatureReader(sig).accept(new SignatureVisitor(Opcodes.ASM9) {
                            @Override public void visitFormalTypeParameter(String n) { g.formals.put(n, "Ljava/lang/Object;"); }
                        });
                        // "K extends Enum<K>" cannot be guessed from outside
                        if (sig != null && sig.startsWith("<") && !sig.replaceAll("<((?:\\w+:Ljava/lang/Object;)+)>.*", "").isEmpty()) g.formals.clear();
                    }

                    @Override
                    public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                        if (sig == null || (access & Opcodes.ACC_STATIC) != 0) return null;
                        List<String> l = new ArrayList<>();
                        int i = sig.indexOf('(') + 1;
                        for (int n = Type.getArgumentTypes(desc).length; n >= 0; n--) {
                            if (sig.charAt(i) == ')') i++;
                            int end = end(sig, i);
                            String t = sig.substring(i, end);
                            l.add(t.startsWith("T") && g.formals.containsKey(t.substring(1, t.length() - 1)) ? t.substring(1, t.length() - 1) : null);
                            i = end;
                        }
                        g.methods.put(name + desc, l);
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            }
            return Optional.of(g);
        }

        private static int end(String s, int i) {
            while (s.charAt(i) == '[') i++;
            if (s.charAt(i) != 'L' && s.charAt(i) != 'T') return i + 1;
            int depth = 0;
            for (; ; i++) {
                char c = s.charAt(i);
                if (c == '<') depth++;
                else if (c == '>') depth--;
                else if (c == ';' && depth == 0) return i + 1;
            }
        }
    }
}
