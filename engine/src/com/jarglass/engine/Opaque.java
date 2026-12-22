package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * Constant folding and opaque predicates. Each basic block is walked with a symbolic stack: arithmetic on literals is
 * replaced by its value, and a branch is decided when its condition comes out the same for every possible input. For
 * integer algebra ({@code x*(x+1) & 1}, {@code 7*y*y-1 != x*x}) that is proven by trying every combination of the low
 * bits of the unknowns, never guessed. Values that ordinary code keeps in local variables are left as they are.
 */
final class Opaque {
    private Opaque() {}

    static final class Stats { int constants, branches, fields; }

    /** Combined low bits of all unknowns that are enumerated (2^12 combinations). */
    private static final int MAX_BITS = 12;
    private static final int MAX_NODES = 64;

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
        Map<String, Object> fields = hiddenConstants(classes);
        for (ClassNode cn : classes.values()) {
            boolean changed = false;
            for (MethodNode m : cn.methods) {
                try {
                    changed |= fold(cn.name, m, fields, stats);
                } catch (RuntimeException ignored) {}
            }
            if (!changed) continue;
            dropFlags(cn, classes, fields, stats);
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cn.accept(cw);
            entries.put(entryOf.get(cn.name), cw.toByteArray());
        }
    }

    /**
     * Private static numbers with a ConstantValue that no code of the archive writes. A compiler puts the value of a
     * constant straight into the code, so reading such a field is something only a protector does.
     */
    private static Map<String, Object> hiddenConstants(Map<String, ClassNode> classes) {
        Map<String, Object> out = new HashMap<>();
        for (ClassNode cn : classes.values())
            for (FieldNode f : cn.fields)
                if ((f.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)
                        && (f.value instanceof Integer || f.value instanceof Long)) out.put(cn.name + "." + f.name, f.value);
        if (out.isEmpty()) return out;
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods)
                for (AbstractInsnNode in : m.instructions)
                    if (in.getOpcode() == Opcodes.PUTSTATIC) out.remove(((FieldInsnNode) in).owner + "." + ((FieldInsnNode) in).name);
        return out;
    }

    private static void dropFlags(ClassNode cn, Map<String, ClassNode> classes, Map<String, Object> fields, Stats stats) {
        Set<String> read = new HashSet<>();
        for (ClassNode c : classes.values())
            for (MethodNode m : c.methods)
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof FieldInsnNode f && f.owner.equals(cn.name)) read.add(f.name);
                    if (in instanceof LdcInsnNode l && l.cst instanceof String s) read.add(s); // may be looked up by name
                }
        int before = cn.fields.size();
        cn.fields.removeIf(f -> (f.access & Opcodes.ACC_SYNTHETIC) != 0 && fields.containsKey(cn.name + "." + f.name) && !read.contains(f.name));
        stats.fields += before - cn.fields.size();
    }

    static boolean fold(String owner, MethodNode m, Map<String, Object> fields, Stats stats) {
        if (m.instructions.size() == 0 || m.instructions.size() > 40_000) return false;
        boolean any = false;
        for (int round = 0; round < 40; round++) {
            if (!once(m, fields, stats)) break;
            any = true;
            tidy(m);
            FlowClean.removeUnreachable(m);
        }
        if (!any) return false;
        settle(m);
        return true;
    }

    /** Removes what a rewrite left without a reader: unreachable code, dead stores, discarded values. */
    static void settle(MethodNode m) {
        FlowClean.removeUnreachable(m);
        for (int r = 0; r < 8; r++) {
            int size = m.instructions.size();
            FlowClean.deadStores(m);
            tidy(m);
            StringDecrypt.removeNoOpRuns(m);
            dropIdleJumps(m);
            if (m.instructions.size() == size) break;
        }
    }

    /** Jumps to the very next instruction. */
    static void dropIdleJumps(MethodNode m) {
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (in.getOpcode() != Opcodes.GOTO) continue;
            AbstractInsnNode p = in.getNext();
            while (p != null && p.getOpcode() < 0 && p != ((JumpInsnNode) in).label) p = p.getNext();
            if (p == ((JumpInsnNode) in).label) m.instructions.remove(in);
        }
    }

    private static void tidy(MethodNode m) {
        for (int r = 0; r < 20; r++) {
            int size = m.instructions.size();
            // "swap; pop; pop" discards both values: the swap hides the producers from the clean-up
            for (AbstractInsnNode in : m.instructions.toArray()) {
                if (in.getOpcode() != Opcodes.SWAP) continue;
                AbstractInsnNode a = straight(in), b = a == null ? null : straight(a);
                if (a != null && b != null && a.getOpcode() == Opcodes.POP && b.getOpcode() == Opcodes.POP) m.instructions.remove(in);
            }
            StringDecrypt.cleanPops(m);
            if (m.instructions.size() == size) break;
        }
    }

    private static AbstractInsnNode straight(AbstractInsnNode in) {
        AbstractInsnNode p = in.getNext();
        while (p != null && p.getOpcode() < 0 && !(p instanceof LabelNode)) p = p.getNext();
        return p != null && p.getOpcode() >= 0 ? p : null;
    }

    // ------------------------------------------------------------------ expressions

    /** op 0: a constant ({@link #c}) or, with c == null, an unknown. */
    private static final class Ex {
        final int op, size;
        final Object c;
        final Ex a, b;
        final int nodes;
        final boolean isNull;

        Ex(int size, Object c, boolean isNull) { this.op = 0; this.size = size; this.c = c; this.a = null; this.b = null; this.nodes = 1; this.isNull = isNull; }
        Ex(int op, int size, Ex a, Ex b) {
            this.op = op; this.size = size; this.c = null; this.a = a; this.b = b; this.isNull = false;
            this.nodes = Math.min(MAX_NODES + 1, 1 + a.nodes + (b == null ? 0 : b.nodes)); // "dup; iadd" doubles it every time
        }
        Integer num() { return c instanceof Integer i ? i : null; }
    }

    private static Ex unknown(int size) { return new Ex(size, null, false); }
    private static Ex constant(Object v) { return new Ex(v instanceof Long || v instanceof Double ? 2 : 1, v, false); }

    private static boolean once(MethodNode m, Map<String, Object> fields, Stats stats) {
        Set<LabelNode> targets = new HashSet<>();
        for (AbstractInsnNode in : m.instructions) targets.addAll(FlowClean.targets(in));
        for (TryCatchBlockNode t : m.tryCatchBlocks) targets.add(t.handler);
        boolean changed = false;
        List<Ex> st = new ArrayList<>();
        Map<Integer, Ex> vars = new HashMap<>();
        for (AbstractInsnNode in : m.instructions.toArray()) {
            int op = in.getOpcode();
            if (op < 0) {
                if (in instanceof LabelNode l && targets.contains(l)) { st.clear(); vars.clear(); }
                continue;
            }
            // ---- values
            if (op == Opcodes.GETSTATIC) {
                FieldInsnNode f = (FieldInsnNode) in;
                Object v = fields.get(f.owner + "." + f.name);
                if (v != null && Type.getType(f.desc).getSize() == (v instanceof Long ? 2 : 1)) {
                    m.instructions.set(in, StringDecrypt.push(v));
                    st.add(constant(v));
                    stats.constants++;
                    changed = true;
                } else st.add(unknown(Type.getType(f.desc).getSize()));
                continue;
            }
            Object lit = literal(in);
            if (lit != null) { st.add(constant(lit)); continue; }
            if (op == Opcodes.ACONST_NULL) { st.add(new Ex(1, null, true)); continue; }
            if (in instanceof VarInsnNode v) {
                int size = op == Opcodes.LLOAD || op == Opcodes.DLOAD || op == Opcodes.LSTORE || op == Opcodes.DSTORE ? 2 : 1;
                if (op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) {
                    st.add(vars.computeIfAbsent(v.var, k -> unknown(size)));
                } else if (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE) {
                    Ex e = pop(st, size);
                    // a plain constant in a variable is how ordinary code is written: it stays a variable
                    vars.put(v.var, e.c != null || e.isNull || e.nodes > MAX_NODES ? unknown(size) : e);
                    if (size == 2) vars.remove(v.var + 1);
                    Ex below = vars.get(v.var - 1);
                    if (below != null && below.size == 2) vars.remove(v.var - 1);
                }
                continue;
            }
            if (in instanceof IincInsnNode ii) { vars.remove(ii.var); continue; }
            // ---- stack shuffling
            if (op >= Opcodes.POP && op <= Opcodes.SWAP) {
                if (!shuffle(op, st)) st.clear();
                continue;
            }
            // ---- arithmetic
            int[] ops = StringDecrypt.operandSizes(op);
            if (op == Opcodes.IDIV || op == Opcodes.IREM) ops = new int[]{1, 1};
            else if (op == Opcodes.LDIV || op == Opcodes.LREM) ops = new int[]{2, 2};
            if (ops != null && op != Opcodes.CHECKCAST) {
                Ex b = ops.length == 2 ? pop(st, ops[1]) : null, a = pop(st, ops[0]);
                int size = StringDecrypt.resultSizeOf(op);
                if (op == Opcodes.LDIV || op == Opcodes.LREM) size = 2;
                Object v = a.c != null && (b == null || b.c != null) ? value(op, a.c, b == null ? null : b.c) : null;
                if (v != null) {
                    InsnList r = new InsnList();
                    if (b != null) r.add(new InsnNode(b.size == 2 ? Opcodes.POP2 : Opcodes.POP));
                    r.add(new InsnNode(a.size == 2 ? Opcodes.POP2 : Opcodes.POP));
                    r.add(StringDecrypt.push(v));
                    m.instructions.insert(in, r);
                    m.instructions.remove(in);
                    st.add(constant(v));
                    stats.constants++;
                    changed = true;
                } else st.add(new Ex(op, size, a, b));
                continue;
            }
            // ---- branches
            if (in instanceof JumpInsnNode j) {
                Boolean taken = null;
                int pops = 0;
                if (op >= Opcodes.IFEQ && op <= Opcodes.IFLE) {
                    taken = decide(op, pop(st, 1), constant(0));
                    pops = 1;
                } else if (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ICMPLE) {
                    Ex b = pop(st, 1), a = pop(st, 1);
                    taken = decide(op - Opcodes.IF_ICMPEQ + Opcodes.IFEQ, a, b);
                    pops = 2;
                } else if (op == Opcodes.IFNULL || op == Opcodes.IFNONNULL) {
                    if (pop(st, 1).isNull) taken = op == Opcodes.IFNULL;
                    pops = 1;
                } else if (op == Opcodes.IF_ACMPEQ || op == Opcodes.IF_ACMPNE) {
                    pop(st, 1); pop(st, 1);
                }
                if (taken != null) {
                    for (int k = 0; k < pops; k++) m.instructions.insertBefore(in, new InsnNode(Opcodes.POP));
                    if (taken) m.instructions.set(in, new JumpInsnNode(Opcodes.GOTO, j.label));
                    else m.instructions.remove(in);
                    stats.branches++;
                    changed = true;
                }
                continue;
            }
            if (op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH) {
                Integer k = pop(st, 1).num();
                if (k == null) continue;
                m.instructions.insertBefore(in, new InsnNode(Opcodes.POP));
                m.instructions.set(in, new JumpInsnNode(Opcodes.GOTO, caseOf(in, k)));
                stats.branches++;
                changed = true;
                continue;
            }
            effect(in, st);
        }
        return changed;
    }

    static LabelNode caseOf(AbstractInsnNode in, int k) {
        if (in instanceof TableSwitchInsnNode t) return k < t.min || k > t.max ? t.dflt : t.labels.get(k - t.min);
        LookupSwitchInsnNode t = (LookupSwitchInsnNode) in;
        int i = t.keys.indexOf(k);
        return i < 0 ? t.dflt : t.labels.get(i);
    }

    private static Ex pop(List<Ex> st, int size) {
        if (st.isEmpty()) return unknown(size); // pushed by an earlier block
        return st.remove(st.size() - 1);
    }

    private static Object literal(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (op == Opcodes.LCONST_0 || op == Opcodes.LCONST_1) return (long) (op - Opcodes.LCONST_0);
        if (op >= Opcodes.FCONST_0 && op <= Opcodes.FCONST_2) return (float) (op - Opcodes.FCONST_0);
        if (op == Opcodes.DCONST_0 || op == Opcodes.DCONST_1) return (double) (op - Opcodes.DCONST_0);
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return ((IntInsnNode) in).operand;
        return op == Opcodes.LDC && ((LdcInsnNode) in).cst instanceof Number n ? n : null;
    }

    private static boolean shuffle(int op, List<Ex> st) {
        int n = st.size();
        switch (op) {
            case Opcodes.POP -> { if (n > 0) st.remove(n - 1); return true; }
            case Opcodes.POP2 -> {
                if (n > 0 && st.remove(n - 1).size == 1 && n > 1) st.remove(n - 2);
                return true;
            }
            case Opcodes.DUP -> { if (n < 1) return false; st.add(st.get(n - 1)); return true; }
            case Opcodes.SWAP -> { if (n < 2) return false; st.add(st.remove(n - 2)); return true; }
            case Opcodes.DUP_X1 -> { if (n < 2) return false; st.add(n - 2, st.get(n - 1)); return true; }
            case Opcodes.DUP2 -> {
                if (n < 1) return false;
                if (st.get(n - 1).size == 2) { st.add(st.get(n - 1)); return true; }
                if (n < 2) return false;
                st.add(st.get(n - 2));
                st.add(st.get(n - 1));
                return true;
            }
            default -> { return false; } // the deeper forms: forget the stack rather than model it
        }
    }

    /** Any other instruction: its operands leave the stack, an unknown takes their place. */
    private static void effect(AbstractInsnNode in, List<Ex> st) {
        int op = in.getOpcode();
        int out;
        List<Integer> take = new ArrayList<>();
        if (in instanceof MethodInsnNode || in instanceof InvokeDynamicInsnNode) {
            String desc = in instanceof MethodInsnNode mi ? mi.desc : ((InvokeDynamicInsnNode) in).desc;
            for (Type t : Type.getArgumentTypes(desc)) take.add(0, t.getSize());
            if (in instanceof MethodInsnNode && op != Opcodes.INVOKESTATIC) take.add(1);
            out = Type.getReturnType(desc).getSize();
        } else if (op == Opcodes.NEW) out = 1;
        else if (op == Opcodes.LDC) {
            out = ((LdcInsnNode) in).cst instanceof org.objectweb.asm.ConstantDynamic cd ? cd.getSize() : 1;
        } else if (op == Opcodes.GETFIELD) { take.add(1); out = Type.getType(((FieldInsnNode) in).desc).getSize(); }
        else if (op == Opcodes.CHECKCAST || op == Opcodes.INSTANCEOF || op == Opcodes.NEWARRAY || op == Opcodes.ANEWARRAY || op == Opcodes.ARRAYLENGTH) { take.add(1); out = 1; }
        else if (op >= Opcodes.IALOAD && op <= Opcodes.SALOAD) { take.add(1); take.add(1); out = op == Opcodes.LALOAD || op == Opcodes.DALOAD ? 2 : 1; }
        else { st.clear(); return; } // stores, returns, monitors: what lies below is not needed
        for (int s : take) pop(st, s);
        if (out > 0) st.add(unknown(out));
    }

    // ------------------------------------------------------------------ deciding a condition

    private static Object value(int op, Object a, Object b) {
        try {
            if (b != null) {
                switch (op) {
                    case Opcodes.LCMP: return Long.compare((Long) a, (Long) b);
                    case Opcodes.FCMPL: case Opcodes.FCMPG: return StringDecrypt.compare((Float) a, (Float) b, op == Opcodes.FCMPG);
                    case Opcodes.DCMPL: case Opcodes.DCMPG: return StringDecrypt.compare((Double) a, (Double) b, op == Opcodes.DCMPG);
                    default: return StringDecrypt.arith(op, a, b);
                }
            }
            return switch (op) {
                case Opcodes.INEG -> -(Integer) a;
                case Opcodes.LNEG -> -(Long) a;
                case Opcodes.I2L -> (long) (Integer) a;
                case Opcodes.L2I -> (int) (long) (Long) a;
                case Opcodes.I2B -> (int) (byte) (int) (Integer) a;
                case Opcodes.I2C -> (int) (char) (int) (Integer) a;
                case Opcodes.I2S -> (int) (short) (int) (Integer) a;
                default -> null; // "(float) 3" and the like are ordinary source code
            };
        } catch (ClassCastException e) {
            return null;
        }
    }

    /** @param op IFEQ..IFLE, comparing a with b. @return whether it always holds or never holds, null when it depends */
    private static Boolean decide(int op, Ex a, Ex b) {
        if (a.num() != null && b.num() != null) return holds(op, a.num(), b.num());
        if (a.nodes + b.nodes > MAX_NODES) return null;
        // x % 2^k against zero says the same as the low k bits
        if ((op == Opcodes.IFEQ || op == Opcodes.IFNE) && Integer.valueOf(0).equals(b.num()) && a.op == Opcodes.IREM
                && a.b.num() != null && Integer.bitCount(a.b.num()) == 1 && a.b.num() > 0) a = new Ex(Opcodes.IAND, 1, a.a, constant(a.b.num() - 1));
        if (!algebra(a) || !algebra(b)) return null;
        List<Ex> leaves = new ArrayList<>();
        leaves(a, leaves);
        leaves(b, leaves);
        if (leaves.isEmpty()) return null;
        int width = Math.max(width(a), width(b));
        for (int bits = 1; bits <= 6 && bits * leaves.size() <= MAX_BITS; bits++) {
            boolean whole = width <= bits; // the low bits are the complete value
            if (!whole && op != Opcodes.IFEQ && op != Opcodes.IFNE) continue;
            int mask = (1 << bits) - 1;
            boolean always = true, never = true;
            for (int k = 0; k < 1 << bits * leaves.size() && (always || never); k++) {
                Map<Ex, Integer> in = new IdentityHashMap<>();
                for (int i = 0; i < leaves.size(); i++) in.put(leaves.get(i), k >> i * bits & mask);
                int x = eval(a, in) & mask, y = eval(b, in) & mask;
                if (whole) {
                    if (holds(op, x, y)) never = false; else always = false;
                } else if (x == y) { always = never = false; } // equal low bits prove nothing
                else if (op == Opcodes.IFEQ) always = false;
                else never = false;
            }
            if (always) return true;
            if (never) return false;
        }
        return null;
    }

    private static boolean holds(int op, int x, int y) {
        return switch (op) {
            case Opcodes.IFEQ -> x == y; case Opcodes.IFNE -> x != y; case Opcodes.IFLT -> x < y;
            case Opcodes.IFGE -> x >= y; case Opcodes.IFGT -> x > y; default -> x <= y;
        };
    }

    /** Only operations whose low bits depend on nothing but the low bits of their operands. */
    private static boolean algebra(Ex e) {
        if (e.op == 0) return e.size == 1 && !e.isNull && (e.c == null || e.c instanceof Integer);
        return switch (e.op) {
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR -> algebra(e.a) && algebra(e.b);
            case Opcodes.ISHL -> algebra(e.a) && e.b.num() != null;
            case Opcodes.INEG -> algebra(e.a);
            default -> false;
        };
    }

    private static void leaves(Ex e, List<Ex> out) {
        if (e.op != 0) { leaves(e.a, out); if (e.b != null) leaves(e.b, out); }
        else if (e.c == null && !out.contains(e)) out.add(e);
    }

    private static int eval(Ex e, Map<Ex, Integer> in) {
        if (e.op == 0) return e.c != null ? e.num() : in.get(e);
        int a = eval(e.a, in);
        if (e.op == Opcodes.INEG) return -a;
        int b = eval(e.b, in);
        return (Integer) StringDecrypt.arith(e.op, a, b);
    }

    /** Number of low bits that can be set; 32 when the value may be anything. */
    private static int width(Ex e) {
        if (e.op == 0) return e.c == null ? 32 : 32 - Integer.numberOfLeadingZeros(e.num());
        int a = width(e.a), b = e.b == null ? 32 : width(e.b);
        return Math.min(32, switch (e.op) {
            case Opcodes.IAND -> Math.min(a, b);
            case Opcodes.IOR, Opcodes.IXOR -> Math.max(a, b);
            case Opcodes.IADD -> Math.max(a, b) + 1;
            case Opcodes.IMUL -> a + b;
            default -> 32;
        });
    }
}
