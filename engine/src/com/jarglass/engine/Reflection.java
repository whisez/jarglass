package com.jarglass.engine;

import com.sun.source.util.JavacTask;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import javax.lang.model.element.*;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.JavaCompiler;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.net.URI;
import java.util.*;

/**
 * {@code Class.forName("a.B").getMethod("c", int.class).invoke(null, 5)} written in one go becomes {@code B.c(5)}. Only
 * when the method is found, may be called from there and no catch block around the call could tell the difference
 * (reflection wraps what the method throws).
 */
final class Reflection {
    private Reflection() {}

    static final class Stats { int direct, left; }

    private record Target(String owner, String name, String desc, boolean isStatic, boolean itf, boolean isPrivate, List<String> thrown) {}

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
        Jdk jdk = new Jdk();
        for (ClassNode cn : classes.values()) {
            boolean changed = false;
            for (MethodNode m : cn.methods)
                for (AbstractInsnNode in : m.instructions.toArray()) {
                    if (!(in instanceof MethodInsnNode mi) || !mi.owner.equals("java/lang/Class") || !mi.name.equals("getMethod") && !mi.name.equals("getDeclaredMethod")) continue;
                    if (direct(cn, m, mi, classes, jdk)) { stats.direct++; changed = true; } else stats.left++;
                }
            if (!changed) continue;
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cn.accept(cw);
            entries.put(entryOf.get(cn.name), cw.toByteArray());
        }
    }

    private static boolean direct(ClassNode cn, MethodNode m, MethodInsnNode get, Map<String, ClassNode> classes, Jdk jdk) {
        // ---- backwards: the parameter classes, the name, the class
        List<AbstractInsnNode> gone = new ArrayList<>();
        List<String> params = new ArrayList<>();
        AbstractInsnNode p = FlowClean.prev(get);
        if (p != null && p.getOpcode() == Opcodes.CHECKCAST) p = keep(gone, p);
        if (p == null) return false;
        if (p.getOpcode() == Opcodes.ACONST_NULL) p = keep(gone, p);
        else {
            while (p != null && p.getOpcode() == Opcodes.AASTORE) {
                AbstractInsnNode type = keep(gone, p);
                String d = type == null ? null : classLiteral(type);
                AbstractInsnNode idx = d == null ? null : keep(gone, type), dup = idx == null ? null : keep(gone, idx);
                if (dup == null || FlowClean.intConst(idx) == null || dup.getOpcode() != Opcodes.DUP) return false;
                params.add(0, d);
                p = keep(gone, dup);
            }
            if (p == null || p.getOpcode() != Opcodes.ANEWARRAY || !((TypeInsnNode) p).desc.equals("java/lang/Class")) return false;
            AbstractInsnNode size = keep(gone, p);
            if (size == null || !Integer.valueOf(params.size()).equals(FlowClean.intConst(size))) return false;
            p = keep(gone, size);
        }
        if (!(p instanceof LdcInsnNode ln) || !(ln.cst instanceof String name)) return false;
        p = keep(gone, p);
        String owner;
        if (p instanceof LdcInsnNode l && l.cst instanceof Type t && t.getSort() == Type.OBJECT) owner = t.getInternalName();
        else if (p instanceof MethodInsnNode f && f.owner.equals("java/lang/Class") && f.name.equals("forName") && f.desc.equals("(Ljava/lang/String;)Ljava/lang/Class;")
                && FlowClean.prev(p) instanceof LdcInsnNode l && l.cst instanceof String s && s.matches("[^/\\[;]+")) {
            owner = s.replace('.', '/');
            p = keep(gone, p);
        } else return false;
        gone.add(p);
        AbstractInsnNode first = p;

        // ---- forwards: receiver, arguments, invoke
        gone.add(get);
        AbstractInsnNode q = next(get);
        if (q != null && q.getOpcode() == Opcodes.DUP && next(q) != null && next(next(q)) instanceof MethodInsnNode sa && sa.name.equals("setAccessible")) {
            gone.addAll(List.of(q, next(q), sa));
            q = next(sa);
        }
        AbstractInsnNode recv = q;
        q = expression(q);
        if (q == null) return false;
        AbstractInsnNode args = q; // first instruction after the receiver
        List<AbstractInsnNode> ends = new ArrayList<>(); // the AASTORE behind each argument
        if (q.getOpcode() == Opcodes.ACONST_NULL) {
            gone.add(q);
            q = next(q);
            if (q != null && q.getOpcode() == Opcodes.CHECKCAST) { gone.add(q); q = next(q); }
        } else {
            Integer n = FlowClean.intConst(q);
            AbstractInsnNode arr = next(q);
            if (n == null || arr == null || arr.getOpcode() != Opcodes.ANEWARRAY || !((TypeInsnNode) arr).desc.equals("java/lang/Object")) return false;
            gone.addAll(List.of(q, arr));
            q = next(arr);
            for (int i = 0; i < n; i++) {
                AbstractInsnNode idx = q == null ? null : next(q), from = idx == null ? null : next(idx);
                if (from == null || q.getOpcode() != Opcodes.DUP || !Integer.valueOf(i).equals(FlowClean.intConst(idx))) return false;
                AbstractInsnNode store = expression(from);
                if (store == null || store.getOpcode() != Opcodes.AASTORE) return false;
                gone.addAll(List.of(q, idx));
                ends.add(store);
                q = next(store);
            }
        }
        if (!(q instanceof MethodInsnNode invoke) || !invoke.owner.equals("java/lang/reflect/Method") || !invoke.name.equals("invoke") || ends.size() != params.size()) return false;

        // ---- is it certain?
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            if (t.type == null) continue;
            int s = m.instructions.indexOf(t.start), e = m.instructions.indexOf(t.end);
            if (s <= m.instructions.indexOf(invoke) && e > m.instructions.indexOf(first)) return false;
        }
        Target t = find(owner, name, params, get.name.equals("getDeclaredMethod"), cn, classes, jdk);
        if (t == null) return false;
        for (String x : t.thrown)
            if (!m.exceptions.contains(x) && !m.exceptions.contains("java/lang/Exception") && !m.exceptions.contains("java/lang/Throwable")) return false;
        if (t.isStatic && recv.getOpcode() != Opcodes.ACONST_NULL) return false;

        // ---- rewrite
        if (t.isStatic) gone.add(recv);
        else m.instructions.insertBefore(args, new TypeInsnNode(Opcodes.CHECKCAST, t.owner));
        Type[] want = Type.getArgumentTypes(t.desc);
        for (int i = 0; i < want.length; i++) {
            AbstractInsnNode store = ends.get(i), box = store.getPrevious();
            if (want[i].getSort() < Type.ARRAY) {
                String b = BOX[want[i].getSort()];
                if (box instanceof MethodInsnNode v && v.owner.equals(b) && v.name.equals("valueOf") && v.desc.startsWith("(" + want[i].getDescriptor())) gone.add(box);
                else {
                    m.instructions.insertBefore(store, new TypeInsnNode(Opcodes.CHECKCAST, b));
                    m.instructions.insertBefore(store, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, b, want[i].getClassName() + "Value", "()" + want[i].getDescriptor(), false));
                }
            } else if (!want[i].getInternalName().equals("java/lang/Object")) m.instructions.insertBefore(store, new TypeInsnNode(Opcodes.CHECKCAST, want[i].getInternalName()));
            gone.add(store);
        }
        int op = t.isStatic ? Opcodes.INVOKESTATIC : t.itf ? Opcodes.INVOKEINTERFACE : t.isPrivate ? Opcodes.INVOKESPECIAL : Opcodes.INVOKEVIRTUAL;
        InsnList call = new InsnList();
        call.add(new MethodInsnNode(op, t.owner, t.name, t.desc, t.itf));
        Type rt = Type.getReturnType(t.desc);
        AbstractInsnNode after = next(invoke);
        if (after != null && after.getOpcode() == Opcodes.POP) {
            gone.add(after);
            if (rt.getSort() != Type.VOID) call.add(new InsnNode(rt.getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
        } else if (rt.getSort() == Type.VOID) call.add(new InsnNode(Opcodes.ACONST_NULL));
        else if (rt.getSort() < Type.ARRAY) {
            String b = BOX[rt.getSort()];
            if (after instanceof TypeInsnNode c && c.desc.equals(b) && next(after) instanceof MethodInsnNode u && u.owner.equals(b) && u.name.equals(rt.getClassName() + "Value")) gone.addAll(List.of(after, u));
            else call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, b, "valueOf", "(" + rt.getDescriptor() + ")L" + b + ";", false));
        }
        m.instructions.insert(invoke, call);
        gone.add(invoke);
        for (AbstractInsnNode g : gone) m.instructions.remove(g);
        return true;
    }

    private static final String[] BOX = {"java/lang/Void", "java/lang/Boolean", "java/lang/Character", "java/lang/Byte", "java/lang/Short", "java/lang/Integer",
            "java/lang/Float", "java/lang/Long", "java/lang/Double"};

    private static AbstractInsnNode keep(List<AbstractInsnNode> gone, AbstractInsnNode in) { gone.add(in); return FlowClean.prev(in); }

    private static AbstractInsnNode next(AbstractInsnNode in) {
        AbstractInsnNode p = in.getNext();
        while (p != null && p.getOpcode() < 0) p = p.getNext();
        return p;
    }

    private static String classLiteral(AbstractInsnNode in) {
        if (in instanceof LdcInsnNode l && l.cst instanceof Type t && t.getSort() >= Type.ARRAY && t.getSort() <= Type.OBJECT) return t.getDescriptor();
        if (in instanceof FieldInsnNode f && in.getOpcode() == Opcodes.GETSTATIC && f.name.equals("TYPE"))
            for (int i = 1; i < BOX.length; i++) if (BOX[i].equals(f.owner)) return "ZCBSIFJD".substring(i - 1, i);
        return null;
    }

    /** Steps over straight code that leaves exactly one more value. @return the instruction after it */
    private static AbstractInsnNode expression(AbstractInsnNode from) {
        int depth = 0;
        for (AbstractInsnNode in = from; in != null; in = in.getNext()) {
            if (in.getOpcode() < 0) continue;
            int[] e = effect(in);
            if (e == null || depth < e[0]) return null;
            depth += e[1] - e[0];
            AbstractInsnNode n = next(in);
            if (depth == 1 && n != null && startsArgument(n)) return n;
        }
        return null;
    }

    private static boolean startsArgument(AbstractInsnNode n) {
        if (n.getOpcode() == Opcodes.AASTORE) return true;
        AbstractInsnNode a = next(n);
        if (n.getOpcode() == Opcodes.ACONST_NULL) return a instanceof MethodInsnNode m && m.name.equals("invoke") || a != null && a.getOpcode() == Opcodes.CHECKCAST;
        return FlowClean.intConst(n) != null && a != null && a.getOpcode() == Opcodes.ANEWARRAY && ((TypeInsnNode) a).desc.equals("java/lang/Object");
    }

    /** {values taken, values left}, or null for anything but loads, field reads, calls, boxing and arithmetic. */
    private static int[] effect(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op <= Opcodes.ALOAD && op >= Opcodes.ACONST_NULL || op == Opcodes.GETSTATIC || op == Opcodes.NEW) return new int[]{0, 1};
        if (op == Opcodes.DUP) return new int[]{1, 2};
        if (op == Opcodes.GETFIELD || op == Opcodes.CHECKCAST) return new int[]{1, 1};
        if (in instanceof MethodInsnNode m) {
            int n = Type.getArgumentTypes(m.desc).length + (op == Opcodes.INVOKESTATIC ? 0 : 1);
            return new int[]{n, Type.getReturnType(m.desc).getSort() == Type.VOID ? 0 : 1};
        }
        int[] ops = StringDecrypt.operandSizes(op);
        return ops == null ? null : new int[]{ops.length, 1};
    }

    // ------------------------------------------------------------------ the method behind the name

    private static Target find(String owner, String name, List<String> params, boolean declared, ClassNode from, Map<String, ClassNode> classes, Jdk jdk) {
        String head = "(" + String.join("", params) + ")";
        if (!classes.containsKey(owner)) return declared ? null : jdk.find(owner, name, head, from.version & 0xffff);
        for (String c = owner; c != null && classes.containsKey(c); c = declared ? null : classes.get(c).superName) {
            ClassNode cn = classes.get(c);
            MethodNode hit = null;
            for (MethodNode m : cn.methods) {
                if (!m.name.equals(name) || !m.desc.startsWith(head)) continue;
                if (hit != null) return null; // two results only the return type tells apart
                hit = m;
            }
            if (hit == null) continue;
            boolean pub = (hit.access & Opcodes.ACC_PUBLIC) != 0, own = c.equals(from.name), pkg = pack(c).equals(pack(from.name));
            if (!declared && !pub) return null;
            boolean priv = (hit.access & Opcodes.ACC_PRIVATE) != 0;
            if (!own && (priv || !pkg && !(pub && (cn.access & Opcodes.ACC_PUBLIC) != 0 && (classes.get(owner).access & Opcodes.ACC_PUBLIC) != 0))) return null;
            return new Target(owner, name, hit.desc, (hit.access & Opcodes.ACC_STATIC) != 0, (cn.access & Opcodes.ACC_INTERFACE) != 0, priv, hit.exceptions);
        }
        return null;
    }

    private static String pack(String n) { return n.substring(0, n.lastIndexOf('/') + 1); }

    /** Public methods of the Java version the class was compiled for, read from the compiler's own signature file. */
    private static final class Jdk {
        private final Map<Integer, JavacTask> tasks = new HashMap<>();

        Target find(String owner, String name, String head, int major) {
            if (!owner.startsWith("java/")) return null;
            int release = Math.max(8, Math.min(major - 44, Runtime.version().feature()));
            try {
                JavacTask task = tasks.computeIfAbsent(release, Jdk::open);
                if (task == null) return null;
                TypeElement type = task.getElements().getTypeElement(owner.replace('/', '.').replace('$', '.'));
                if (type == null || !type.getModifiers().contains(Modifier.PUBLIC)) return null;
                Target hit = null;
                for (Element e : type.getEnclosedElements()) {
                    if (e.getKind() != ElementKind.METHOD || !e.getSimpleName().contentEquals(name) || !e.getModifiers().contains(Modifier.PUBLIC)) continue;
                    ExecutableElement x = (ExecutableElement) e;
                    StringBuilder d = new StringBuilder("(");
                    for (VariableElement v : x.getParameters()) d.append(desc(task, v.asType()));
                    if (!d.append(')').toString().equals(head)) continue;
                    if (hit != null) return null;
                    List<String> thrown = new ArrayList<>();
                    for (TypeMirror t : x.getThrownTypes()) { String s = desc(task, t); thrown.add(s.substring(1, s.length() - 1)); }
                    hit = new Target(owner, name, head + desc(task, x.getReturnType()), x.getModifiers().contains(Modifier.STATIC), type.getKind().isInterface(), false, thrown);
                }
                return hit;
            } catch (RuntimeException | LinkageError e) {
                return null; // no compiler in this Java, or a class it does not know
            }
        }

        private static JavacTask open(int release) {
            JavaCompiler c = ToolProvider.getSystemJavaCompiler();
            if (c == null) return null;
            SimpleJavaFileObject empty = new SimpleJavaFileObject(URI.create("string:///X.java"), javax.tools.JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignore) { return ""; }
            };
            return (JavacTask) c.getTask(null, null, d -> {}, List.of("--release", String.valueOf(release), "-proc:none"), null, List.of(empty));
        }

        private static String desc(JavacTask task, TypeMirror t) {
            TypeMirror e = task.getTypes().erasure(t);
            if (e.getKind() == TypeKind.ARRAY) return "[" + desc(task, ((javax.lang.model.type.ArrayType) e).getComponentType());
            if (e.getKind() == TypeKind.DECLARED)
                return "L" + task.getElements().getBinaryName((TypeElement) ((javax.lang.model.type.DeclaredType) e).asElement()).toString().replace('.', '/') + ";";
            return switch (e.getKind()) {
                case BOOLEAN -> "Z"; case CHAR -> "C"; case BYTE -> "B"; case SHORT -> "S"; case INT -> "I";
                case LONG -> "J"; case FLOAT -> "F"; case DOUBLE -> "D"; case VOID -> "V";
                default -> throw new IllegalStateException(e.toString());
            };
        }
    }
}
