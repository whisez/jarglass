package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * Compares a recompiled class with the class it was decompiled from, without running either. A method is described by
 * what it does in which order: every call, field access, object creation and constant is an event, and the description
 * is the set of "this event can be followed by that one". Copying a tail, turning a loop round or renaming a local does
 * not change that set; a lost call, a wrong overload, a changed constant or a loop that leaves at the wrong place does.
 */
final class Twin {
    private Twin() {}

    private static final int MAX_INSNS = 6000;

    /** What differs in one method. {@code line} is its first line in the recompiled source, or 0. */
    record Difference(String owner, String method, int line, int size, String sample) {}

    record Result(int methods, List<Difference> differences) {
        int size() { int n = 0; for (Difference d : differences) n += d.size; return n; }
    }

    /** @param original class name -> bytes, null when there is no such class */
    static Result compare(Map<String, byte[]> recompiled, java.util.function.Function<String, byte[]> original) {
        int methods = 0;
        List<Difference> out = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : recompiled.entrySet()) {
            byte[] o = original.apply(e.getKey());
            if (o == null) continue;
            ClassNode a, b;
            try { a = read(o); b = read(e.getValue()); } catch (RuntimeException ex) { continue; }
            if (!Objects.equals(a.superName, b.superName) || !new HashSet<>(a.interfaces).equals(new HashSet<>(b.interfaces))) continue; // anonymous classes numbered differently
            Map<String, MethodNode> bm = new HashMap<>();
            for (MethodNode m : b.methods) bm.put(m.name + m.desc, m);
            Map<String, MethodNode> am = new HashMap<>();
            for (MethodNode m : a.methods) am.put(m.name + m.desc, m);
            for (MethodNode m : a.methods) {
                if ((m.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
                MethodNode r = bm.get(m.name + m.desc);
                if (r == null || m.instructions.size() > MAX_INSNS || r.instructions.size() > 2 * MAX_INSNS) continue;
                methods++;
                Set<String> x = new HashSet<>(), y = new HashSet<>();
                describe(a, m, am, x, 0);
                describe(b, r, bm, y, 0);
                Set<String> lost = new TreeSet<>(x), extra = new TreeSet<>(y);
                lost.removeAll(y);
                extra.removeAll(x);
                if (lost.isEmpty() && extra.isEmpty()) continue;
                out.add(new Difference(b.name, m.name, firstLine(r), lost.size() + extra.size(),
                        (lost.isEmpty() ? "fazla: " + extra.iterator().next() : "eksik: " + lost.iterator().next())));
            }
        }
        return new Result(methods, out);
    }

    private static ClassNode read(byte[] b) {
        ClassNode cn = new ClassNode();
        new ClassReader(b).accept(cn, ClassReader.SKIP_FRAMES);
        return cn;
    }

    private static int firstLine(MethodNode m) {
        int line = 0;
        for (AbstractInsnNode in : m.instructions) if (in instanceof LineNumberNode l && (line == 0 || l.line < line)) line = l.line;
        return line;
    }

    private static void describe(ClassNode cn, MethodNode m, Map<String, MethodNode> own, Set<String> out, int depth) {
        InsnList code = m.instructions;
        int n = code.size();
        String[] event = new String[n];
        for (int i = 0; i < n; i++) event[i] = event(cn, code.get(i), own, out, depth);
        List<int[]> next = new ArrayList<>(n);
        for (int i = 0; i < n; i++) next.add(successors(code, i));
        follow("başlangıç", 0, event, next, out);
        for (int i = 0; i < n; i++) if (event[i] != null) for (int s : next.get(i)) follow(event[i], s, event, next, out);
        for (TryCatchBlockNode t : m.tryCatchBlocks) follow("catch " + t.type, code.indexOf(t.handler), event, next, out);
    }

    private static void follow(String from, int at, String[] event, List<int[]> next, Set<String> out) {
        Deque<Integer> q = new ArrayDeque<>(List.of(at));
        BitSet seen = new BitSet();
        while (!q.isEmpty()) {
            int i = q.poll();
            if (i >= event.length || seen.get(i)) continue;
            seen.set(i);
            if (event[i] != null) { out.add(from + " → " + event[i]); continue; }
            for (int s : next.get(i)) q.add(s);
        }
    }

    private static int[] successors(InsnList code, int i) {
        AbstractInsnNode in = code.get(i);
        int op = in.getOpcode();
        if (in instanceof JumpInsnNode j) return op == Opcodes.GOTO ? new int[]{code.indexOf(j.label)} : new int[]{i + 1, code.indexOf(j.label)};
        if (in instanceof TableSwitchInsnNode s) return targets(code, s.dflt, s.labels);
        if (in instanceof LookupSwitchInsnNode s) return targets(code, s.dflt, s.labels);
        if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN || op == Opcodes.ATHROW) return new int[0];
        return new int[]{i + 1};
    }

    private static int[] targets(InsnList code, LabelNode dflt, List<LabelNode> labels) {
        int[] r = new int[labels.size() + 1];
        r[0] = code.indexOf(dflt);
        for (int k = 0; k < labels.size(); k++) r[k + 1] = code.indexOf(labels.get(k));
        return r;
    }

    private static String event(ClassNode cn, AbstractInsnNode in, Map<String, MethodNode> own, Set<String> out, int depth) {
        int op = in.getOpcode();
        if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) return "dönüş";
        if (op == Opcodes.ATHROW) return "throw";
        if (op == Opcodes.ARRAYLENGTH) return "uzunluk";
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return number(((IntInsnNode) in).operand);
        if (op >= Opcodes.ICONST_2 && op <= Opcodes.ICONST_5) return number(op - Opcodes.ICONST_0);
        if (in instanceof LdcInsnNode l) return constant(l.cst, out);
        if (in instanceof TypeInsnNode t) return op == Opcodes.CHECKCAST || t.desc.equals("java/lang/StringBuilder") ? null : (op == Opcodes.INSTANCEOF ? "instanceof " : "new ") + t.desc;
        if (in instanceof FieldInsnNode f) return f.name.startsWith("$SwitchMap$") ? null : (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC ? "yaz " : "oku ") + f.name + " " + f.desc;
        if (in instanceof MethodInsnNode c) {
            if (c.owner.equals("java/lang/StringBuilder") || c.name.equals("requireNonNull") || c.name.equals("getClass")) return null;
            MethodNode acc = c.owner.equals(cn.name) || c.name.startsWith("access$") ? own.get(c.name + c.desc) : null;
            if (c.name.startsWith("access$")) {
                if (acc != null) for (AbstractInsnNode x : acc.instructions) if (x instanceof MethodInsnNode || x instanceof FieldInsnNode) return event(cn, x, own, out, depth);
                return null;
            }
            boolean named = op == Opcodes.INVOKESTATIC || c.name.equals("<init>");
            return (named ? c.owner + "." : "") + c.name + c.desc;
        }
        if (in instanceof InvokeDynamicInsnNode d) {
            if (d.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory")) {
                for (int i = 0; i < d.bsmArgs.length; i++) {
                    if (i == 0 && d.bsmArgs[0] instanceof String s) for (String p : s.split("[\\u0001\\u0002]")) { if (!p.isEmpty()) out.add("metin " + p); }
                    else if (d.bsmArgs[i] instanceof String s) out.add("metin " + s);
                }
                return null;
            }
            for (Object a : d.bsmArgs) {
                if (!(a instanceof Handle h)) continue;
                MethodNode body = h.getOwner().equals(cn.name) ? own.get(h.getName() + h.getDesc()) : null;
                if (body != null && (body.access & Opcodes.ACC_SYNTHETIC) != 0) { if (depth < 6) describe(cn, body, own, out, depth + 1); }
                else if (h.getTag() > Opcodes.H_PUTSTATIC && d.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory")) {
                    boolean named = h.getTag() == Opcodes.H_INVOKESTATIC || h.getName().equals("<init>");
                    String call = (named ? h.getOwner() + "." : "") + h.getName() + h.getDesc();
                    if (h.getName().equals("<init>")) { out.add("başlangıç → new " + h.getOwner()); out.add("new " + h.getOwner() + " → " + call); }
                    else out.add("başlangıç → " + call);
                    out.add(call + " → dönüş");
                }
            }
            return "lambda " + d.name + " " + Type.getReturnType(d.desc);
        }
        return null;
    }

    private static String number(long v) { return v >= -1 && v <= 1 ? null : "sayı " + Math.abs(v); }

    private static String constant(Object c, Set<String> out) {
        if (c instanceof String s) { if (!s.isEmpty()) out.add("metin " + s); return null; }
        if (c instanceof Integer i) return number(i);
        if (c instanceof Long l) return number(l);
        return "sabit " + c;
    }
}
