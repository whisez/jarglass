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
                Names names = new Names();
                Facts x = new Facts(names), y = new Facts(names);
                // captured values are stored before super() by the compiler and behind it in source; that is no difference
                Set<String> early = new HashSet<>();
                storedBeforeSuper(a, m, early);
                storedBeforeSuper(b, r, early);
                describe(a, m, am, x, 0, early);
                describe(b, r, bm, y, 0, early);
                x.close();
                y.close();
                long[] lost = x.without(y), extra = y.without(x);
                if (lost.length + extra.length == 0) continue;
                out.add(new Difference(b.name, m.name, firstLine(r), lost.length + extra.length,
                        lost.length == 0 ? "fazla: " + names.first(extra) : "eksik: " + names.first(lost)));
            }
        }
        return new Result(methods, out);
    }

    /** Events as numbers: the same few names come back in thousands of facts. */
    private static final class Names {
        private static final int BITS = 21, MASK = (1 << BITS) - 1;
        final Map<String, Integer> ids = new HashMap<>();
        final List<String> text = new ArrayList<>(List.of(""));
        int id(String s) {
            Integer i = ids.get(s);
            if (i != null) return i;
            text.add(s);
            ids.put(s, text.size() - 1);
            return text.size() - 1;
        }
        String of(long fact) {
            String s = text.get((int) (fact >>> 2 * BITS));
            int b = (int) (fact >>> BITS) & MASK, c = (int) fact & MASK;
            if (b != 0) s += " → " + text.get(b);
            return c == 0 ? s : s + " → " + text.get(c);
        }
        String first(long[] facts) {
            String min = null;
            for (long f : facts) { String s = of(f); if (min == null || s.compareTo(min) < 0) min = s; }
            return min;
        }
    }

    /** A set of single events, pairs and triples. */
    private static final class Facts {
        final Names names;
        private long[] all = new long[256];
        private int n;
        Facts(Names names) { this.names = names; }
        void add(String a) { add(names.id(a), 0, 0); }
        void add(String a, String b) { add(names.id(a), names.id(b), 0); }
        void add(String a, String b, String c) { add(names.id(a), names.id(b), names.id(c)); }
        void add(int a, int b, int c) {
            if (n == all.length) { close(); if (n > all.length / 2) all = Arrays.copyOf(all, 2 * all.length); }
            all[n++] = (long) a << 2 * Names.BITS | (long) b << Names.BITS | c;
        }
        /** Sorts and drops what is there twice. */
        void close() {
            Arrays.sort(all, 0, n);
            int k = 0;
            for (int i = 0; i < n; i++) if (k == 0 || all[i] != all[k - 1]) all[k++] = all[i];
            n = k;
        }
        long[] without(Facts o) {
            long[] r = new long[n];
            int k = 0;
            for (int i = 0, j = 0; i < n; i++) {
                while (j < o.n && o.all[j] < all[i]) j++;
                if (j == o.n || o.all[j] != all[i]) r[k++] = all[i];
            }
            return Arrays.copyOf(r, k);
        }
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

    private static void storedBeforeSuper(ClassNode cn, MethodNode m, Set<String> out) {
        if (!m.name.equals("<init>")) return;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode c && c.name.equals("<init>") && (c.owner.equals(cn.superName) || c.owner.equals(cn.name))) return;
            if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD) out.add("yaz " + f.name + " " + f.desc);
        }
    }

    private static void describe(ClassNode cn, MethodNode m, Map<String, MethodNode> own, Facts out, int depth, Set<String> ignored) {
        InsnList code = m.instructions;
        smallResults(m, out);
        int n = code.size();
        String[] event = new String[n];
        for (int i = 0; i < n; i++) {
            event[i] = event(cn, code.get(i), own, out, depth);
            if (event[i] != null && ignored.contains(event[i])) event[i] = null;
        }
        if (depth == 0) {
            // how often something is called: "f(null) + f(null)" with two different overloads has the same order of events
            Map<String, Integer> times = new TreeMap<>();
            for (int i = 0; i < n; i++) if (event[i] != null && (code.get(i) instanceof MethodInsnNode || event[i].startsWith("new "))) times.merge(event[i], 1, Integer::sum);
            times.forEach((k, v) -> { if (v > 1) out.add(v + " kez " + k); });
        }
        List<int[]> next = new ArrayList<>(n);
        for (int i = 0; i < n; i++) next.add(successors(code, i));
        // a branch or a case is an event of its own ("condition holds", "case 5"), with what comes behind it
        List<String> label = new ArrayList<>(Arrays.asList(event));
        List<int[]> after = new ArrayList<>(next);
        for (int i = 0; i < n; i++) {
            AbstractInsnNode in = code.get(i);
            List<Integer> to = new ArrayList<>();
            if (in instanceof JumpInsnNode j && event[i] != null) {
                boolean flip = flipped(j.getOpcode());
                to.add(branch(label, after, event[i] + (flip ? " değil" : " evet"), code.indexOf(j.label)));
                to.add(branch(label, after, event[i] + (flip ? " evet" : " değil"), i + 1));
            } else if (in instanceof TableSwitchInsnNode s) {
                boolean map = in.getPrevious() != null && in.getPrevious().getOpcode() == Opcodes.IALOAD; // the numbers of an enum switch are the compiler's own
                for (int k = 0; k < s.labels.size(); k++) if (s.labels.get(k) != s.dflt) to.add(branch(label, after, map ? "case" : "case " + (s.min + k), code.indexOf(s.labels.get(k))));
                to.add(branch(label, after, "default", code.indexOf(s.dflt)));
            } else if (in instanceof LookupSwitchInsnNode s) {
                boolean map = in.getPrevious() != null && in.getPrevious().getOpcode() == Opcodes.IALOAD;
                for (int k = 0; k < s.labels.size(); k++) if (s.labels.get(k) != s.dflt) to.add(branch(label, after, map ? "case" : "case " + s.keys.get(k), code.indexOf(s.labels.get(k))));
                to.add(branch(label, after, "default", code.indexOf(s.dflt)));
            } else continue;
            after.set(i, to.stream().mapToInt(x -> x).toArray());
        }
        branch(label, after, "başlangıç", 0);
        for (TryCatchBlockNode t : m.tryCatchBlocks) branch(label, after, "catch " + t.type, code.indexOf(t.handler));
        int all = label.size();
        List<BitSet> then = new ArrayList<>(all);
        int events = 0;
        for (int i = 0; i < all; i++) {
            then.add(label.get(i) == null ? null : follow(i, label, after));
            if (label.get(i) != null) events++;
        }
        int[] id = new int[all];
        for (int i = 0; i < all; i++) if (label.get(i) != null) id[i] = out.names.id(label.get(i));
        for (int i = 0; i < all; i++) {
            if (then.get(i) == null) continue;
            for (int j = then.get(i).nextSetBit(0); j >= 0; j = then.get(i).nextSetBit(j + 1)) {
                BitSet third = then.get(j);
                if (third.isEmpty() || events > 1500) { out.add(id[i], id[j], 0); continue; }
                for (int k = third.nextSetBit(0); k >= 0; k = third.nextSetBit(k + 1)) out.add(id[i], id[j], id[k]);
            }
        }
    }

    private static int branch(List<String> label, List<int[]> after, String name, int target) {
        label.add(name);
        after.add(new int[]{target});
        return label.size() - 1;
    }

    /** The events that can come next after {@code at}. */
    private static BitSet follow(int at, List<String> label, List<int[]> after) {
        BitSet r = new BitSet(), seen = new BitSet();
        Deque<Integer> q = new ArrayDeque<>();
        for (int s : after.get(at)) q.add(s);
        while (!q.isEmpty()) {
            int i = q.poll();
            if (i < 0 || i >= label.size() || seen.get(i)) continue;
            seen.set(i);
            if (label.get(i) != null) { r.set(i); continue; }
            for (int s : after.get(i)) q.add(s);
        }
        return r;
    }

    private static boolean flipped(int op) {
        return switch (op) {
            case Opcodes.IFNE, Opcodes.IF_ICMPNE, Opcodes.IF_ACMPNE, Opcodes.IFNONNULL, Opcodes.IFGE, Opcodes.IF_ICMPGE, Opcodes.IFLE, Opcodes.IF_ICMPLE -> true;
            default -> false;
        };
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

    private static String event(ClassNode cn, AbstractInsnNode in, Map<String, MethodNode> own, Facts out, int depth) {
        int op = in.getOpcode();
        if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) return "dönüş";
        if (op == Opcodes.ATHROW) return "throw";
        if (in instanceof JumpInsnNode && op != Opcodes.GOTO) return switch (op) {
            case Opcodes.IFEQ, Opcodes.IFNE -> "koşul sıfır";
            case Opcodes.IFNULL, Opcodes.IFNONNULL -> "koşul null";
            case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> "koşul eşit";
            case Opcodes.IFLT, Opcodes.IFGE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE -> "koşul küçük";
            default -> "koşul büyük";
        };
        if (op == Opcodes.ARRAYLENGTH) return "uzunluk";
        if (feedsText(in)) { letters(in, out); return null; }
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return number(((IntInsnNode) in).operand, in);
        if (op >= Opcodes.ICONST_2 && op <= Opcodes.ICONST_5) return number(op - Opcodes.ICONST_0, in);
        if (in instanceof LdcInsnNode l) return constant(l.cst, in, out);
        if (op == Opcodes.CHECKCAST) out.add("tür dönüşümü " + ((TypeInsnNode) in).desc);
        if (in instanceof TypeInsnNode t) return op == Opcodes.CHECKCAST || t.desc.equals("java/lang/StringBuilder") ? null : (op == Opcodes.INSTANCEOF ? "instanceof " : "new ") + t.desc;
        // captured variables: which of them a class keeps is up to the compiler
        if (in instanceof FieldInsnNode f) return f.name.startsWith("$SwitchMap$") || f.name.startsWith("this$") || f.name.startsWith("val$") ? null : (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC ? "yaz " : "oku ") + f.name + " " + f.desc;
        if (in instanceof MethodInsnNode c) {
            // newer compilers put String.valueOf around the parts of a concatenation
            if (c.name.equals("valueOf") && c.desc.equals("(Ljava/lang/Object;)Ljava/lang/String;") && c.owner.equals("java/lang/String")) return null;
            if (c.owner.equals("java/lang/StringBuilder") || c.name.equals("requireNonNull") || c.name.equals("getClass")) return null;
            MethodNode acc = c.owner.equals(cn.name) || c.name.startsWith("access$") ? own.get(c.name + c.desc) : null;
            if (c.name.startsWith("access$")) {
                if (acc != null) for (AbstractInsnNode x : acc.instructions) if (x instanceof MethodInsnNode || x instanceof FieldInsnNode) return event(cn, x, own, out, depth);
                return null;
            }
            boolean named = op == Opcodes.INVOKESTATIC || c.name.equals("<init>");
            // a private constructor reached through a synthetic one with an extra Outer$1 parameter
            String desc = c.name.equals("<init>") ? c.desc.replaceAll("L[^;]*\\$\\d+;\\)", ")") : c.desc;
            return (named ? c.owner + "." : "") + c.name + desc;
        }
        if (in instanceof InvokeDynamicInsnNode d) {
            if (d.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory")) {
                for (int i = 0; i < d.bsmArgs.length; i++) {
                    if (i == 0 && d.bsmArgs[0] instanceof String s) letters(s.replaceAll("[\\u0001\\u0002]", ""), out);
                    else if (d.bsmArgs[i] instanceof String s) letters(s, out);
                }
                return null;
            }
            for (Object a : d.bsmArgs) {
                if (!(a instanceof Handle h)) continue;
                MethodNode body = h.getOwner().equals(cn.name) ? own.get(h.getName() + h.getDesc()) : null;
                if (body != null && (body.access & Opcodes.ACC_SYNTHETIC) != 0) { if (depth < 6) describe(cn, body, own, out, depth + 1, Set.of()); }
                else if (h.getTag() > Opcodes.H_PUTSTATIC && d.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory")) {
                    boolean named = h.getTag() == Opcodes.H_INVOKESTATIC || h.getName().equals("<init>");
                    String call = (named ? h.getOwner() + "." : "") + h.getName() + h.getDesc();
                    if (h.getName().equals("<init>")) { out.add("başlangıç", "new " + h.getOwner(), call); out.add("new " + h.getOwner(), call, "dönüş"); }
                    else out.add("başlangıç", call, "dönüş");
                    out.add(call, "dönüş");
                }
            }
            return "lambda " + d.name + " " + Type.getReturnType(d.desc);
        }
        return null;
    }

    /** A constant that goes straight into a concatenation. Compilers join such parts differently, so only letters count. */
    private static boolean feedsText(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (!(in instanceof LdcInsnNode) && op != Opcodes.BIPUSH && op != Opcodes.SIPUSH && (op < Opcodes.ICONST_M1 || op > Opcodes.DCONST_1)) return false;
        AbstractInsnNode n = in.getNext();
        while (n instanceof LabelNode || n instanceof LineNumberNode) n = n.getNext();
        return n instanceof MethodInsnNode c && c.owner.equals("java/lang/StringBuilder");
    }

    private static void letters(AbstractInsnNode in, Facts out) {
        AbstractInsnNode n = in.getNext();
        while (!(n instanceof MethodInsnNode)) n = n.getNext();
        boolean ch = ((MethodInsnNode) n).desc.startsWith("(C)");
        Object v = in instanceof LdcInsnNode l ? l.cst : in instanceof IntInsnNode i ? (Object) i.operand : in.getOpcode() <= Opcodes.ICONST_5 ? (Object) (in.getOpcode() - Opcodes.ICONST_0)
                : List.of("0", "1", "0.0", "1.0", "2.0", "0.0", "1.0").get(in.getOpcode() - Opcodes.LCONST_0);
        if (((MethodInsnNode) n).name.equals("<init>") && !(v instanceof String)) return;
        letters(ch && v instanceof Integer i ? String.valueOf((char) (int) i) : String.valueOf(v), out);
    }

    private static void letters(String s, Facts out) {
        for (int i = 0; i < s.length(); i++) out.add("harf " + s.charAt(i));
    }

    /** "x - 5" may come back as "x + -5"; everywhere else the sign means something. */
    private static String number(long v, AbstractInsnNode in) {
        if (v >= -1 && v <= 1) return null;
        int op = behind(in).getOpcode();
        boolean sum = op == Opcodes.IADD || op == Opcodes.ISUB || op == Opcodes.LADD || op == Opcodes.LSUB;
        return "sayı " + (sum ? Math.abs(v) : v);
    }

    /** The next real instruction, with jumps followed. */
    private static AbstractInsnNode behind(AbstractInsnNode in) {
        AbstractInsnNode n = in.getNext();
        for (int i = 0; n != null && i < 50; i++) {
            if (n instanceof JumpInsnNode j && j.getOpcode() == Opcodes.GOTO) n = j.label;
            else if (n.getOpcode() >= 0) return n;
            else n = n.getNext();
        }
        return in;
    }

    /** -1, 0 and 1 are left out elsewhere because conditions produce them; returned as a number they are a result. */
    private static void smallResults(MethodNode m, Facts out) {
        if (m.desc.endsWith(")Z")) return;
        for (AbstractInsnNode in : m.instructions) {
            int op = in.getOpcode();
            if (op < Opcodes.ICONST_M1 || op > Opcodes.LCONST_1 || op > Opcodes.ICONST_1 && op < Opcodes.LCONST_0) continue;
            int next = behind(in).getOpcode();
            if (next == Opcodes.IRETURN || next == Opcodes.LRETURN) out.add("döner " + (op >= Opcodes.LCONST_0 ? op - Opcodes.LCONST_0 : op - Opcodes.ICONST_0));
        }
    }

    private static String constant(Object c, AbstractInsnNode in, Facts out) {
        if (c instanceof String s) { if (!s.isEmpty()) out.add("metin " + s); return null; }
        if (c instanceof Integer i) return number(i, in);
        if (c instanceof Long l) return number(l, in);
        return "sabit " + c;
    }
}
