package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/**
 * A class that implements {@code Comparable<Foo>} carries a hidden {@code compareTo(Object)} next to the real method.
 * When a shrinker dropped the generic signature, hiding that bridge leaves a class that does not implement its own
 * interface. If the interface comes from the JDK, the type argument is read back from the bridge; otherwise the bridge
 * is shown as an ordinary method.
 */
final class Bridges {
    private Bridges() {}

    static byte[] fix(byte[] bytes) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassNode cn = new ClassNode();
            cr.accept(cn, 0);
            if (cn.signature != null) return bytes;
            List<MethodNode[]> pairs = new ArrayList<>();
            for (MethodNode m : cn.methods) {
                if ((m.access & Opcodes.ACC_BRIDGE) == 0 || (m.access & Opcodes.ACC_STATIC) != 0) continue;
                MethodNode real = target(cn, m);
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
                if (explained.contains(p[0]) || Arrays.equals(Type.getArgumentTypes(p[0].desc), Type.getArgumentTypes(p[1].desc))) continue; // a narrower return type needs no help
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

    private static MethodNode target(ClassNode cn, MethodNode bridge) {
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
