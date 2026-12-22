package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

import java.util.*;

/**
 * Undoes control flow flattening: {@code while (true) switch (state) { case 17: ...; state = 42; break; ... }}. When the
 * state is a known constant on every way into the switch, each way is linked straight to the case it would pick and the
 * switch disappears. A single way whose state is not known leaves the whole method as it is.
 */
final class Unflatten {
    private Unflatten() {}

    static final class Stats { int methods, links, left; }

    static void apply(Map<String, byte[]> entries, Stats stats) {
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                boolean changed = false;
                for (int i = 0; i < cn.methods.size(); i++) {
                    MethodNode m = cn.methods.get(i);
                    if (m.instructions.size() == 0 || m.instructions.size() > 30_000) continue;
                    MethodNode done = method(cn.name, m, stats);
                    if (done == null) continue;
                    cn.methods.set(i, done);
                    changed = true;
                }
                if (!changed) continue;
                ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                cn.accept(cw);
                e.setValue(cw.toByteArray());
            } catch (RuntimeException ignored) {}
        }
    }

    /** @return the method without its dispatchers, or null when there is none that can be removed for certain */
    static MethodNode method(String owner, MethodNode original, Stats stats) {
        MethodNode m = null;
        Set<Integer> failed = new HashSet<>();
        for (int guard = 0; guard < 24; guard++) {
            MethodNode work = copy(m == null ? original : m);
            Dispatcher d = find(owner, work, failed);
            if (d == null) break;
            int links = link(owner, work, d);
            if (links == 0) { failed.add(d.state); stats.left++; continue; }
            work.localVariables = null; // the ranges belong to the old layout
            FlowClean.removeUnreachable(work);
            FlowClean.linearize(work);
            Opaque.settle(work);
            FlowClean.linearize(work);
            stats.links += links;
            m = work;
        }
        if (m != null) stats.methods++;
        return m;
    }

    private record Dispatcher(LabelNode head, AbstractInsnNode load, AbstractInsnNode sw, int state) {}

    /** {@code head: iload state; switch}, looped back to from its own cases. */
    private static Dispatcher find(String owner, MethodNode m, Set<Integer> failed) {
        Set<Integer> named = new HashSet<>();
        if (m.localVariables != null) for (LocalVariableNode v : m.localVariables) named.add(v.index);
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (!(in instanceof TableSwitchInsnNode) && !(in instanceof LookupSwitchInsnNode)) continue;
            AbstractInsnNode load = FlowClean.prev(in);
            if (load == null || load.getOpcode() != Opcodes.ILOAD) continue;
            int state = ((VarInsnNode) load).var;
            // a variable that has a name in the source is a state machine somebody wrote
            if (failed.contains(state) || named.contains(state) || !privateToSwitch(m, state, load)) continue;
            LabelNode head = null;
            for (AbstractInsnNode p = load.getPrevious(); p != null && p.getOpcode() < 0; p = p.getPrevious()) if (p instanceof LabelNode l) head = l;
            if (head == null) continue;
            if (loops(m, head)) return new Dispatcher(head, load, in, state);
        }
        return null;
    }

    /** A variable of the method's own that is assigned and read by nothing but the switch; {@link #link} proves the values. */
    private static boolean privateToSwitch(MethodNode m, int var, AbstractInsnNode load) {
        int slot = (m.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        for (Type t : Type.getArgumentTypes(m.desc)) slot += t.getSize();
        if (var < slot) return false;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof IincInsnNode ii && ii.var == var) return false;
            if (in instanceof VarInsnNode v && v.var == var && in != load && in.getOpcode() != Opcodes.ISTORE) return false;
        }
        return true;
    }

    /**
     * At least two of the ways in come from code only the switch itself leads to. The switch javac makes for strings also
     * reads a variable full of constants, but nothing behind it leads back.
     */
    private static boolean loops(MethodNode m, LabelNode head) {
        AbstractInsnNode[] insns = m.instructions.toArray();
        Map<AbstractInsnNode, Integer> index = new IdentityHashMap<>();
        for (int i = 0; i < insns.length; i++) index.put(insns[i], i);
        int h = index.get(head);
        BitSet before = new BitSet(); // reachable from the start without the switch
        Deque<Integer> q = new ArrayDeque<>();
        q.add(0);
        for (TryCatchBlockNode t : m.tryCatchBlocks) q.add(index.get(t.handler));
        while (!q.isEmpty()) {
            int i = q.poll();
            if (i >= insns.length || i == h || before.get(i)) continue;
            before.set(i);
            for (LabelNode l : FlowClean.targets(insns[i])) q.add(index.get(l));
            if (falls(insns[i])) q.add(i + 1);
        }
        int back = 0;
        for (int i = 0; i < insns.length; i++) {
            if (before.get(i)) continue;
            if (FlowClean.targets(insns[i]).contains(head)) back++;
            else if (i + 1 == h && falls(insns[i])) back++;
        }
        return back >= 2;
    }

    static boolean falls(AbstractInsnNode in) {
        int op = in.getOpcode();
        return !(op == Opcodes.GOTO || op == Opcodes.ATHROW || op >= Opcodes.IRETURN && op <= Opcodes.RETURN
                || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH || op == Opcodes.RET);
    }

    /** @return number of ways linked, 0 when one of them could not be decided */
    private static int link(String owner, MethodNode m, Dispatcher d) {
        // the way that falls into the switch becomes a jump like the others
        AbstractInsnNode above = d.head.getPrevious();
        while (above != null && above.getOpcode() < 0) above = above.getPrevious();
        if (above != null && falls(above)) m.instructions.insert(above, new JumpInsnNode(Opcodes.GOTO, d.head));
        int links = 0;
        for (int round = 0; round < 400; round++) {
            Frame<SourceConst>[] frames;
            try {
                m.maxStack += 16;
                frames = new org.objectweb.asm.tree.analysis.Analyzer<>(new Constants()).analyze(owner, m);
            } catch (AnalyzerException | RuntimeException e) {
                return 0;
            }
            AbstractInsnNode[] insns = m.instructions.toArray();
            boolean open = false;
            AbstractInsnNode merge = null;
            for (int i = 0; i < insns.length; i++) {
                if (frames[i] == null || !FlowClean.targets(insns[i]).contains(d.head)) continue;
                if (!(insns[i] instanceof JumpInsnNode j)) return 0;
                Integer k = frames[i].getLocal(d.state).value;
                if (k == null) { open = true; merge = insns[i]; continue; }
                j.label = Opaque.caseOf(d.sw, k);
                links++;
            }
            if (!open) return links;
            // "state = x ? 17 : 42" meets before the jump: give each side its own copy of the short tail
            if (!splitTail(m, merge)) return 0;
        }
        return 0;
    }

    /** Copies the few plain instructions between the last meeting point and {@code jump} into every GOTO that leads there. */
    private static boolean splitTail(MethodNode m, AbstractInsnNode jump) {
        if (jump.getOpcode() != Opcodes.GOTO) return false;
        Set<LabelNode> targets = new HashSet<>();
        for (AbstractInsnNode in : m.instructions) targets.addAll(FlowClean.targets(in));
        List<AbstractInsnNode> tail = new ArrayList<>();
        LabelNode meet = null;
        for (AbstractInsnNode p = jump; p != null && meet == null; p = p.getPrevious()) {
            if (p instanceof LabelNode l) { if (targets.contains(l)) meet = l; continue; }
            if (p.getOpcode() < 0) continue;
            if (p != jump && (p instanceof MethodInsnNode || p instanceof InvokeDynamicInsnNode || !FlowClean.targets(p).isEmpty() || !falls(p))) return false;
            tail.add(0, p);
            if (tail.size() > 8) return false;
        }
        if (meet == null) return false;
        for (TryCatchBlockNode t : m.tryCatchBlocks) if (t.handler == meet) return false;
        AbstractInsnNode above = meet.getPrevious();
        while (above != null && above.getOpcode() < 0) above = above.getPrevious();
        boolean any = false;
        Map<LabelNode, LabelNode> same = new HashMap<>();
        same.put(((JumpInsnNode) jump).label, ((JumpInsnNode) jump).label);
        for (AbstractInsnNode in : m.instructions.toArray()) {
            boolean way = in.getOpcode() == Opcodes.GOTO && ((JumpInsnNode) in).label == meet;
            if (!way && in != above) continue;
            if (!way && !falls(in)) continue;
            InsnList c = new InsnList();
            for (AbstractInsnNode t : tail) c.add(t.clone(same));
            if (way) { m.instructions.insert(in, c); m.instructions.remove(in); }
            else m.instructions.insert(in, c);
            any = true;
        }
        return any;
    }

    private static MethodNode copy(MethodNode m) {
        MethodNode c = new MethodNode(Opcodes.ASM9, m.access, m.name, m.desc, m.signature, m.exceptions.toArray(new String[0]));
        m.accept(c);
        return c;
    }

    // ------------------------------------------------------------------ data flow: int literals only

    private record SourceConst(int size, Integer value) implements Value {
        @Override public int getSize() { return size; }
    }

    private static final class Constants extends Interpreter<SourceConst> {
        private static final SourceConst ONE = new SourceConst(1, null), TWO = new SourceConst(2, null);
        private final BasicInterpreter sizes = new BasicInterpreter();
        Constants() { super(Opcodes.ASM9); }
        private static SourceConst of(BasicValue v) { return v == null ? null : v.getSize() == 2 ? TWO : ONE; }

        @Override public SourceConst newValue(Type t) { return of(sizes.newValue(t)); }
        @Override public SourceConst newOperation(AbstractInsnNode in) throws AnalyzerException {
            Integer k = FlowClean.intConst(in);
            return k != null ? new SourceConst(1, k) : of(sizes.newOperation(in));
        }
        @Override public SourceConst copyOperation(AbstractInsnNode in, SourceConst v) { return v; }
        @Override public SourceConst unaryOperation(AbstractInsnNode in, SourceConst v) throws AnalyzerException { return of(sizes.unaryOperation(in, BasicValue.INT_VALUE)); }
        @Override public SourceConst binaryOperation(AbstractInsnNode in, SourceConst a, SourceConst b) throws AnalyzerException {
            return of(sizes.binaryOperation(in, BasicValue.INT_VALUE, BasicValue.INT_VALUE));
        }
        @Override public SourceConst ternaryOperation(AbstractInsnNode in, SourceConst a, SourceConst b, SourceConst c) { return null; }
        @Override public SourceConst naryOperation(AbstractInsnNode in, List<? extends SourceConst> v) throws AnalyzerException {
            return of(sizes.naryOperation(in, null));
        }
        @Override public void returnOperation(AbstractInsnNode in, SourceConst v, SourceConst e) {}
        @Override public SourceConst merge(SourceConst a, SourceConst b) {
            return a.equals(b) ? a : a.size == 2 && b.size == 2 ? TWO : ONE;
        }
    }
}
