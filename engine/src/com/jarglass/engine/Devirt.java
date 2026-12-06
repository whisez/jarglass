package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.*;
import java.util.zip.GZIPInputStream;

/**
 * Devirtualizer for Radon's VM ("me.itzsomebody.vm"): virtualized methods keep only
 * {@code new VM(new VMContext(maxStack, registers, offset[, catches])).execute()} and their real code lives in the
 * gzipped "radon.vm" resource as VM instructions. The instruction stream is read and translated back to JVM bytecode
 * with a type-inferring pass (VM stack entries correspond 1:1 to JVM stack slots, wide values carry a "top" entry).
 * Nothing is executed. A method is only rewritten when every instruction translates.
 */
final class Devirt {
    static final class Stats {
        int methods, failed;
    }

    private record Insn(int op, Object[] operands) {}

    static void apply(Map<String, byte[]> entries, Stats stats) {
        String res = null;
        for (String k : entries.keySet()) if (k.endsWith("radon.vm")) { res = k; break; }
        if (res == null) return;
        Insn[][] program;
        try {
            program = parse(entries.get(res));
        } catch (Exception e) {
            Out.warn("Radon VM programı okunamadı: " + e.getMessage());
            return;
        }
        Map<String, ClassNode> classes = new LinkedHashMap<>();
        Map<String, String> entryOf = new HashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                if (classes.putIfAbsent(cn.name, cn) == null) entryOf.put(cn.name, e.getKey());
            } catch (Throwable ignored) {}
        }
        // the VM class and its opcode -> handler table
        String[] handlers = null;
        String vmClass = null;
        for (ClassNode cn : classes.values()) {
            String[] h = handlerTable(cn);
            if (h != null) { handlers = h; vmClass = cn.name; break; }
        }
        if (handlers == null) return;
        String vmPkg = vmClass.substring(0, vmClass.lastIndexOf('/') + 1);
        Devirt d = new Devirt(classes, handlers, program);
        for (ClassNode cn : classes.values()) {
            if (cn.name.startsWith(vmPkg)) continue;
            boolean changed = false;
            for (MethodNode m : cn.methods) {
                Site site = site(m, vmPkg);
                if (site == null) continue;
                try {
                    if (d.rewrite(cn, m, site)) { changed = true; stats.methods++; }
                    else stats.failed++;
                } catch (RuntimeException e) {
                    stats.failed++;
                }
            }
            if (!changed) continue;
            try {
                ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                cn.accept(cw);
                entries.put(entryOf.get(cn.name), cw.toByteArray());
            } catch (Throwable t) {
                stats.failed++;
            }
        }
    }

    // ------------------------------------------------------------------ program and call sites

    private static Insn[][] parse(byte[] data) throws Exception {
        try (DataInputStream din = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(data)))) {
            int n = din.readShort();
            Insn[][] out = new Insn[n][];
            for (int i = 0; i < n; i++) {
                int count = din.readInt();
                if (count < 0 || count > 1_000_000) throw new IllegalStateException("bozuk program");
                out[i] = new Insn[count];
                for (int j = 0; j < count; j++) {
                    int op = din.readByte();
                    int nOps = din.readByte();
                    Object[] ops = new Object[nOps];
                    for (int k = 0; k < nOps; k++) {
                        int t = din.readByte();
                        ops[k] = switch (t) {
                            case 0 -> din.readInt();
                            case 1 -> din.readLong();
                            case 2 -> Float.intBitsToFloat(din.readInt());
                            case 3 -> Double.longBitsToDouble(din.readLong());
                            case 4 -> din.readUTF();
                            case 5 -> new ClassRef(din.readUTF());
                            default -> throw new IllegalStateException("operand " + t);
                        };
                    }
                    out[i][j] = new Insn(op, ops);
                }
            }
            return out;
        }
    }

    private record ClassRef(String name) {}

    /** {@code HANDLERS[i] = new Add();} ... in the VM's static initialiser. */
    private static String[] handlerTable(ClassNode cn) {
        MethodNode clinit = null;
        for (MethodNode m : cn.methods) if (m.name.equals("<clinit>")) clinit = m;
        if (clinit == null) return null;
        Map<Integer, String> table = new HashMap<>();
        for (AbstractInsnNode in : clinit.instructions) {
            if (in.getOpcode() != Opcodes.AASTORE) continue;
            AbstractInsnNode init = prev(in), dup = prev(init), nw = prev(dup), idx = prev(nw);
            if (!(init instanceof MethodInsnNode mi) || !mi.name.equals("<init>") || nw == null || nw.getOpcode() != Opcodes.NEW || idx == null) continue;
            Integer i = intConst(idx);
            if (i == null) continue;
            String t = ((TypeInsnNode) nw).desc;
            table.put(i, t.substring(t.lastIndexOf('/') + 1));
        }
        if (table.size() < 40 || !table.containsValue("StaticCall") || !table.containsValue("Kill")) return null;
        String[] out = new String[Collections.max(table.keySet()) + 1];
        for (Map.Entry<Integer, String> e : table.entrySet()) out[e.getKey()] = e.getValue();
        return out;
    }

    private static final class Site {
        int maxStack, registers, offset;
        final List<Object[]> catches = new ArrayList<>(); // {start, end, handler, type|null}
    }

    /** {@code new VM(new VMContext(s, r, offset, catches)).execute()} with registers initialised from the parameters. */
    private static Site site(MethodNode m, String vmPkg) {
        MethodInsnNode ctx = null;
        boolean executes = false;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode mi && mi.owner.startsWith(vmPkg)) {
                if (mi.name.equals("<init>") && mi.owner.endsWith("VMContext")) ctx = mi;
                if (mi.name.equals("execute")) executes = true;
            }
        }
        if (ctx == null || !executes) return null;
        Site s = new Site();
        // the three ints are the first three int constants of the method
        List<Integer> ints = new ArrayList<>();
        for (AbstractInsnNode in = m.instructions.getFirst(); in != null && ints.size() < 3; in = in.getNext()) {
            Integer v = intConst(in);
            if (v != null) ints.add(v);
        }
        if (ints.size() < 3) return null;
        s.maxStack = ints.get(0);
        s.registers = ints.get(1);
        s.offset = ints.get(2);
        // catches: new VMTryCatch(start, end, handler, type)
        for (AbstractInsnNode in : m.instructions) {
            if (!(in instanceof MethodInsnNode mi) || !mi.name.equals("<init>") || !mi.owner.endsWith("VMTryCatch")) continue;
            AbstractInsnNode t = prev(in), h = prev(t), e = prev(h), st = prev(e);
            Integer a = intConst(st), b = intConst(e), c = intConst(h);
            String type = t instanceof LdcInsnNode l && l.cst instanceof String str ? str : t != null && t.getOpcode() == Opcodes.ACONST_NULL ? null : "?";
            if (a == null || b == null || c == null || "?".equals(type)) return null;
            s.catches.add(new Object[]{a, b, c, type});
        }
        // registers must be the parameters' own slots
        for (AbstractInsnNode in : m.instructions) {
            if (!(in instanceof MethodInsnNode mi) || !mi.name.equals("initRegister")) continue;
            Integer reg = intConst(prev(in));
            AbstractInsnNode p = prev(prev(in));
            while (p != null && !(p instanceof VarInsnNode)) p = prev(p);
            if (reg == null || !(p instanceof VarInsnNode v) || v.var != reg) return null;
        }
        return s;
    }

    private static AbstractInsnNode prev(AbstractInsnNode in) {
        if (in == null) return null;
        AbstractInsnNode p = in.getPrevious();
        while (p != null && p.getOpcode() < 0) p = p.getPrevious();
        return p;
    }

    private static Integer intConst(AbstractInsnNode in) {
        if (in == null) return null;
        int op = in.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return ((IntInsnNode) in).operand;
        if (op == Opcodes.LDC && ((LdcInsnNode) in).cst instanceof Integer i) return i;
        return null;
    }

    // ------------------------------------------------------------------ translation

    private final Map<String, ClassNode> classes;
    private final String[] handlers;
    private final Insn[][] program;

    private Devirt(Map<String, ClassNode> classes, String[] handlers, Insn[][] program) {
        this.classes = classes;
        this.handlers = handlers;
        this.program = program;
    }

    private static final class Fail extends RuntimeException {
        Fail(String m) { super(m, null, false, false); }
    }

    /** Abstract VM state: stack entries and register types. */
    private static final class State {
        final List<String> stack;
        final Map<Integer, String> regs;

        State(List<String> stack, Map<Integer, String> regs) { this.stack = stack; this.regs = regs; }

        State copy() { return new State(new ArrayList<>(stack), new HashMap<>(regs)); }

        String pop() {
            if (stack.isEmpty()) throw new Fail("stack underflow");
            return stack.remove(stack.size() - 1);
        }

        /** Pops a value; a wide value's top entry is consumed with it. */
        String popValue() {
            String t = pop();
            if (t.equals("T")) {
                String v = pop();
                if (!v.equals("J") && !v.equals("D")) throw new Fail("top without wide value");
                return v;
            }
            return t;
        }

        void push(String t) {
            stack.add(t);
            if (t.equals("J") || t.equals("D")) stack.add("T");
        }

        String peek() { return stack.isEmpty() ? null : stack.get(stack.size() - 1); }
    }

    private static boolean isRef(String t) { return t.startsWith("A") || t.startsWith("N@"); }

    private static String kind(String t) {
        if (t.startsWith("I")) return "I";
        if (isRef(t)) return "A";
        return t; // J F D T
    }

    /** A register/stack type for a field/param descriptor. */
    private static String typeOf(String desc) {
        return switch (desc.charAt(0)) {
            case 'Z', 'B', 'C', 'S', 'I' -> "I";
            case 'J' -> "J";
            case 'F' -> "F";
            case 'D' -> "D";
            default -> "A" + desc;
        };
    }

    /** "int", "java.lang.String", "[I", "[Ljava.lang.String;" -> descriptor. */
    private static String descOf(String javaName) {
        return switch (javaName) {
            case "int" -> "I"; case "long" -> "J"; case "float" -> "F"; case "double" -> "D"; case "char" -> "C";
            case "short" -> "S"; case "byte" -> "B"; case "boolean" -> "Z"; case "void" -> "V";
            default -> javaName.startsWith("[") ? javaName.replace('.', '/') : "L" + javaName.replace('.', '/') + ";";
        };
    }

    private static String internalOf(String javaName) {
        String d = descOf(javaName);
        return d.startsWith("L") ? d.substring(1, d.length() - 1) : d;
    }

    private boolean rewrite(ClassNode owner, MethodNode m, Site site) {
        if (site.offset < 0 || site.offset >= program.length) return false;
        Insn[] code = program[site.offset];
        current = code;
        int n = code.length;
        String[] name = new String[n];
        for (int i = 0; i < n; i++) {
            int op = code[i].op();
            if (op < 0 || op >= handlers.length || handlers[op] == null) return false;
            name[i] = handlers[op];
        }
        Type ret = Type.getReturnType(m.desc);
        String dbg = System.getenv("JARGLASS_DEBUG_DEVIRT");
        if (dbg != null && dbg.equals(m.name))
            for (int i = 0; i < n; i++) System.err.println("[devirt] " + i + ": " + code[i].op() + " " + name[i] + " " + Arrays.toString(code[i].operands()));
        // ---- pass 1: types, jump targets, NEW placeholders
        State[] in = new State[n];
        Map<Integer, String> newAt = new HashMap<>();       // NullPush pc -> instantiated class
        Set<Integer> targetPush = new HashSet<>();          // IntPush pcs that only carry a jump target
        Map<Integer, Integer> jumpTarget = new HashMap<>(); // jump pc -> target pc
        Map<Integer, String[]> callInfo = new HashMap<>();  // call pc -> {owner, name, desc, opcode}
        State init = new State(new ArrayList<>(), new HashMap<>());
        int slot = 0;
        if ((m.access & Opcodes.ACC_STATIC) == 0) init.regs.put(slot++, "AL" + owner.name + ";");
        for (Type t : Type.getArgumentTypes(m.desc)) { init.regs.put(slot, typeOf(t.getDescriptor())); slot += t.getSize(); }
        Deque<Integer> work = new ArrayDeque<>();
        in[0] = init;
        work.add(0);
        for (Object[] c : site.catches) {
            int h = (Integer) c[2];
            if (h < 0 || h >= n) return false;
        }
        int guard = 0;
        while (!work.isEmpty()) {
            if (++guard > n * 50 + 1000) return false;
            int pc = work.poll();
            State s = in[pc].copy();
            List<Integer> succ = new ArrayList<>();
            boolean falls = step(pc, code[pc], name[pc], s, owner, newAt, targetPush, jumpTarget, callInfo, ret, succ);
            if (falls) succ.add(pc + 1);
            for (int x : succ) {
                if (x < 0 || x >= n) {
                    if (x == n) continue;
                    return false;
                }
                if (merge(in, x, s)) work.add(x);
            }
            // exception edges: handler entry with the caught exception
            for (Object[] c : site.catches) {
                if (pc < (Integer) c[0] || pc >= (Integer) c[1]) continue;
                int h = (Integer) c[2];
                String type = c[3] == null ? "java/lang/Throwable" : ((String) c[3]).replace('.', '/');
                State hs = new State(new ArrayList<>(List.of("AL" + type + ";")), new HashMap<>(in[pc].regs));
                if (merge(in, h, hs)) work.add(h);
            }
        }
        // ---- pass 2: emit
        LabelNode[] labels = new LabelNode[n + 1];
        for (int i = 0; i <= n; i++) labels[i] = new LabelNode();
        InsnList out = new InsnList();
        for (int pc = 0; pc < n; pc++) {
            out.add(labels[pc]);
            if (in[pc] == null || targetPush.contains(pc)) continue;
            emit(pc, code[pc], name[pc], in[pc], out, labels, newAt, jumpTarget, callInfo, ret);
        }
        out.add(labels[n]);
        Set<LabelNode> targeted = new HashSet<>();
        for (AbstractInsnNode x : out) if (x instanceof JumpInsnNode j) targeted.add(j.label);
        for (Object[] c : site.catches) {
            targeted.add(labels[(Integer) c[0]]);
            targeted.add(labels[Math.min((Integer) c[1], n)]);
            targeted.add(labels[(Integer) c[2]]);
        }
        tidy(out, ret, targeted);
        List<TryCatchBlockNode> tcbs = new ArrayList<>();
        for (Object[] c : site.catches) {
            int a = (Integer) c[0], b = Math.min((Integer) c[1], n);
            if (a >= b) continue;
            tcbs.add(new TryCatchBlockNode(labels[a], labels[b], labels[(Integer) c[2]], c[3] == null ? null : ((String) c[3]).replace('.', '/')));
        }
        // verify the result is analysable before committing
        MethodNode test = new MethodNode(Opcodes.ASM9, m.access, m.name, m.desc, m.signature, null);
        test.instructions = out;
        test.tryCatchBlocks = tcbs;
        test.maxLocals = Math.max(site.registers, slot) + 2;
        test.maxStack = site.maxStack + 4;
        try {
            new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.BasicVerifier()).analyze(owner.name, test);
        } catch (Exception e) {
            if (System.getenv("JARGLASS_DEBUG_DEVIRT") != null) System.err.println("[devirt] " + owner.name + "." + m.name + ": " + e.getMessage());
            return false;
        }
        m.instructions = out;
        m.tryCatchBlocks = tcbs;
        m.maxLocals = test.maxLocals;
        m.maxStack = test.maxStack;
        m.localVariables = null;
        return true;
    }

    /**
     * Undoes Radon's lowering: {@code a - b; if (<cond> 0)} was {@code if (a <cond> b)} (the subtraction even changes the
     * result on overflow), and the null pushed as the "result" of a void method before it stops is not code.
     */
    private static void tidy(InsnList out, Type ret, Set<LabelNode> targets) {
        for (AbstractInsnNode in : out.toArray()) {
            AbstractInsnNode nx = in.getNext();
            while (nx != null && nx.getOpcode() < 0 && !(nx instanceof LabelNode l && targets.contains(l))) nx = nx.getNext();
            if (nx == null) continue;
            if (in.getOpcode() == Opcodes.ISUB && nx.getOpcode() >= Opcodes.IFEQ && nx.getOpcode() <= Opcodes.IFLE) {
                JumpInsnNode j = (JumpInsnNode) nx;
                out.set(j, new JumpInsnNode(j.getOpcode() - Opcodes.IFEQ + Opcodes.IF_ICMPEQ, j.label));
                out.remove(in);
            } else if (in.getOpcode() == Opcodes.ACONST_NULL && nx.getOpcode() == Opcodes.RETURN && ret.getSort() == Type.VOID) {
                out.remove(in);
            }
        }
    }

    private static boolean merge(State[] in, int pc, State s) {
        State cur = in[pc];
        if (cur == null) { in[pc] = s.copy(); return true; }
        if (cur.stack.size() != s.stack.size()) throw new Fail("stack height");
        boolean changed = false;
        for (int i = 0; i < cur.stack.size(); i++) {
            String a = cur.stack.get(i), b = s.stack.get(i);
            if (a.equals(b)) continue;
            String k = kind(a);
            if (!k.equals(kind(b))) throw new Fail("stack type " + a + "/" + b);
            String m = k.equals("A") ? (a.startsWith("N@") || b.startsWith("N@") ? (a.startsWith("N@") ? b : a) : "A?") : k;
            if (k.equals("A") && a.startsWith("N@") && b.startsWith("N@")) m = "A?";
            if (!m.equals(a)) { cur.stack.set(i, m); changed = true; }
        }
        for (Map.Entry<Integer, String> e : s.regs.entrySet()) {
            String a = cur.regs.get(e.getKey()), b = e.getValue();
            if (a == null) { cur.regs.put(e.getKey(), b); changed = true; continue; }
            if (a.equals(b) || a.equals("X")) continue;
            String m = kind(a).equals(kind(b)) ? (kind(a).equals("A") ? "A?" : kind(a)) : "X"; // X: dead/conflicting
            if (!m.equals(a)) { cur.regs.put(e.getKey(), m); changed = true; }
        }
        return changed;
    }

    /** Simulates one VM instruction on the abstract state; returns whether execution falls through. */
    private boolean step(int pc, Insn insn, String h, State s, ClassNode owner, Map<Integer, String> newAt, Set<Integer> targetPush,
                         Map<Integer, Integer> jumpTarget, Map<Integer, String[]> callInfo, Type ret, List<Integer> succ) {
        Object[] o = insn.operands();
        switch (h) {
            case "NullPush" -> s.push("N@" + pc);
            case "IntPush" -> s.push("I@" + pc);
            case "LongPush" -> s.push("J"); // value + top entry
            case "FloatPush" -> s.push("F");
            case "DoublePush" -> s.push("D");
            case "ObjPush" -> {
                if (o[0] instanceof String) s.push("ALjava/lang/String;");
                else if (o[0] instanceof ClassRef) s.push("ALjava/lang/Class;");
                else throw new Fail("ObjPush " + o[0]);
            }
            case "Add", "Sub", "Mul", "Div", "Mod", "And", "Or", "Xor" -> {
                String b = s.popValue();
                String a = s.popValue();
                if (!kind(a).equals(kind(b))) throw new Fail("arith types");
                s.push(kind(b));
            }
            case "Shl", "Shr", "Ushr" -> {
                if (!kind(s.popValue()).equals("I")) throw new Fail("shift amount");
                String v = s.popValue();
                s.push(kind(v));
            }
            case "Neg" -> s.push(kind(s.popValue()));
            case "Load" -> {
                String t = s.regs.get((Integer) o[0]);
                if (t == null || t.equals("X")) throw new Fail("load of unknown register");
                s.push(t.startsWith("N@") ? "A?" : t);
            }
            case "Store" -> s.regs.put((Integer) o[0], s.popValue());
            case "ArrLoad" -> {
                s.pop();
                String arr = s.pop();
                s.push(elementType(arr, (Integer) o[0] == 0));
            }
            case "ArrStore" -> { s.popValue(); s.pop(); s.pop(); }
            case "Pop" -> s.pop();
            case "Pop2" -> { s.pop(); s.pop(); }
            case "Dup" -> dup(s, (Integer) o[0]);
            case "Swap" -> { String a = s.pop(), b = s.pop(); s.stack.add(a); s.stack.add(b); }
            case "Inc" -> {}
            case "PrimCast" -> { s.popValue(); s.push(CAST_RESULT[(Integer) o[0]]); }
            case "Lcmp", "Fcmpl", "Fcmpg", "Dcmpl", "Dcmpg" -> { s.popValue(); s.popValue(); s.push("I"); }
            case "Jz", "Jnz", "Jlt", "Jle", "Jgt", "Jge", "Jn", "Jnn", "Jeq", "Jne", "Jmp" -> {
                String t = s.pop();
                if (!t.startsWith("I@")) throw new Fail("computed jump");
                int tp = Integer.parseInt(t.substring(2));
                targetPush.add(tp);
                if (!(current[tp].operands()[0] instanceof Integer tv)) throw new Fail("jump target");
                int target = tv + 1; // the VM increments pc after every handler, jumps included
                jumpTarget.put(pc, target);
                if (!h.equals("Jmp")) {
                    s.pop();
                    if (h.equals("Jeq") || h.equals("Jne")) s.pop();
                }
                succ.add(target);
                return !h.equals("Jmp");
            }
            case "Jsr", "Ret" -> throw new Fail("subroutine");
            case "VirtGet", "StaticGet" -> {
                if (h.equals("VirtGet")) s.pop();
                s.push(typeOf(descOf((String) o[2])));
            }
            case "VirtSet", "StaticSet" -> {
                s.popValue();
                if (h.equals("VirtSet")) s.pop();
            }
            case "VirtCall", "StaticCall" -> {
                String[] params = params((String) o[2]);
                for (int i = params.length - 1; i >= 0; i--) s.popValue();
                if (h.equals("VirtCall")) s.pop();
                String[] info = resolveCall((String) o[0], (String) o[1], params, h.equals("StaticCall"));
                callInfo.put(pc, info);
                Type rt = Type.getReturnType(info[2]);
                if (rt.getSort() != Type.VOID) s.push(typeOf(rt.getDescriptor()));
            }
            case "Instantiate" -> {
                String[] params = params((String) o[1]);
                for (int i = params.length - 1; i >= 0; i--) s.popValue();
                String ref = s.pop();
                if (!ref.startsWith("N@")) throw new Fail("instantiate without placeholder");
                String cls = internalOf((String) o[0]);
                String prevOwner = newAt.put(Integer.parseInt(ref.substring(2)), cls);
                if (prevOwner != null && !prevOwner.equals(cls)) throw new Fail("placeholder reused");
                for (int i = 0; i < s.stack.size(); i++) if (s.stack.get(i).equals(ref)) s.stack.set(i, "AL" + cls + ";");
                for (Map.Entry<Integer, String> e : s.regs.entrySet()) if (e.getValue().equals(ref)) e.setValue("AL" + cls + ";");
            }
            case "NewArr" -> { s.pop(); s.push("A[" + descOf(nameOf(o[0]))); }
            case "ArrLength" -> { s.pop(); s.push("I"); }
            case "Throw" -> { s.pop(); return false; }
            case "Checkcast" -> { s.pop(); s.push(typeOf(descOf(nameOf(o[0])))); }
            case "Instanceof" -> { s.pop(); s.push("I"); }
            case "Monitor" -> s.pop();
            case "Nop" -> {}
            case "Kill" -> { return false; }
            default -> throw new Fail("handler " + h);
        }
        return true;
    }

    private static String nameOf(Object o) {
        if (o instanceof ClassRef c) return c.name();
        if (o instanceof String s) return s;
        throw new Fail("class operand");
    }

    /** The function being translated (jump targets are read from its IntPush operands). */
    private Insn[] current;

    private static final String[] CAST_RESULT = {"J", "F", "D", "I", "F", "D", "I", "J", "D", "I", "J", "F", "I", "I", "I"};
    private static final int[] CAST_OP = {Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.F2I,
            Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S};

    private static String elementType(String arr, boolean primitiveHint) {
        if (arr.startsWith("A[")) return typeOf(arr.substring(2));
        throw new Fail("array of unknown type");
    }

    private static void dup(State s, int kind) {
        List<String> st = s.stack;
        int n = st.size();
        switch (kind) {
            case 0 -> st.add(st.get(n - 1));
            case 1 -> st.add(n - 2, st.get(n - 1));
            case 2 -> st.add(n - 3, st.get(n - 1));
            case 3 -> { st.add(st.get(n - 2)); st.add(st.get(n - 1)); }
            case 4 -> { st.add(n - 3, st.get(n - 1)); st.add(n - 3, st.get(n - 2)); }
            case 5 -> { st.add(n - 4, st.get(n - 1)); st.add(n - 4, st.get(n - 2)); }
            default -> throw new Fail("dup " + kind);
        }
    }

    private static String[] params(String s) {
        String[] p = s.split("\u0001\u0001");
        if (p.length == 1 && p[0].equals("\u0000\u0000\u0000")) return new String[0];
        return p;
    }

    /** {owner, name, desc, opcode} of a call, with the return type looked up in the jar or the JDK. */
    private String[] resolveCall(String ownerName, String name, String[] params, boolean isStatic) {
        StringBuilder pd = new StringBuilder("(");
        for (String p : params) pd.append(descOf(p));
        pd.append(')');
        String owner = internalOf(ownerName);
        String found = returnDesc(owner, name, pd.toString(), new HashSet<>());
        if (found == null) throw new Fail("unresolved call " + owner + "." + name + pd);
        boolean itf = isInterface(owner);
        int op = isStatic ? Opcodes.INVOKESTATIC : itf ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL;
        return new String[]{owner, name, pd + found, String.valueOf(op), String.valueOf(itf)};
    }

    private String returnDesc(String owner, String name, String paramsDesc, Set<String> seen) {
        if (!seen.add(owner)) return null;
        ClassNode cn = classes.get(owner);
        if (cn != null) {
            for (MethodNode m : cn.methods) if (m.name.equals(name) && m.desc.startsWith(paramsDesc)) return m.desc.substring(paramsDesc.length());
            if (cn.superName != null) { String r = returnDesc(cn.superName, name, paramsDesc, seen); if (r != null) return r; }
            for (String i : cn.interfaces) { String r = returnDesc(i, name, paramsDesc, seen); if (r != null) return r; }
            return null;
        }
        try {
            Class<?> c = Class.forName(owner.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            for (Class<?> k = c; k != null; k = k.getSuperclass()) {
                String r = jdkReturn(k, name, paramsDesc);
                if (r != null) return r;
            }
            for (Class<?> i : allInterfaces(c)) {
                String r = jdkReturn(i, name, paramsDesc);
                if (r != null) return r;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static List<Class<?>> allInterfaces(Class<?> c) {
        List<Class<?>> out = new ArrayList<>();
        Deque<Class<?>> q = new ArrayDeque<>();
        for (Class<?> k = c; k != null; k = k.getSuperclass()) q.addAll(Arrays.asList(k.getInterfaces()));
        while (!q.isEmpty()) {
            Class<?> i = q.poll();
            if (out.contains(i)) continue;
            out.add(i);
            q.addAll(Arrays.asList(i.getInterfaces()));
        }
        return out;
    }

    private static String jdkReturn(Class<?> c, String name, String paramsDesc) {
        for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(name)) continue;
            String d = Type.getMethodDescriptor(m);
            if (d.startsWith(paramsDesc)) return d.substring(paramsDesc.length());
        }
        return null;
    }

    private boolean isInterface(String owner) {
        ClassNode cn = classes.get(owner);
        if (cn != null) return (cn.access & Opcodes.ACC_INTERFACE) != 0;
        try {
            return Class.forName(owner.replace('/', '.'), false, ClassLoader.getPlatformClassLoader()).isInterface();
        } catch (Throwable e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ emission

    private void emit(int pc, Insn insn, String h, State s, InsnList out, LabelNode[] labels, Map<Integer, String> newAt,
                      Map<Integer, Integer> jumpTarget, Map<Integer, String[]> callInfo, Type ret) {
        Object[] o = insn.operands();
        List<String> st = s.stack;
        String top = st.isEmpty() ? null : st.get(st.size() - 1);
        String valueTop = top != null && top.equals("T") ? st.get(st.size() - 2) : top; // type under a wide top
        switch (h) {
            case "NullPush" -> {
                String cls = newAt.get(pc);
                out.add(cls != null ? new TypeInsnNode(Opcodes.NEW, cls) : new InsnNode(Opcodes.ACONST_NULL));
            }
            case "IntPush" -> out.add(StringDecrypt.push(o[0]));
            case "LongPush" -> out.add(StringDecrypt.push(o[0]));
            case "FloatPush", "DoublePush" -> out.add(new LdcInsnNode(o[0]));
            case "ObjPush" -> out.add(new LdcInsnNode(o[0] instanceof ClassRef c ? Type.getType(descOf(c.name())) : o[0]));
            case "Add", "Sub", "Mul", "Div", "Mod", "And", "Or", "Xor" -> {
                int base = switch (h) {
                    case "Add" -> Opcodes.IADD; case "Sub" -> Opcodes.ISUB; case "Mul" -> Opcodes.IMUL; case "Div" -> Opcodes.IDIV;
                    case "Mod" -> Opcodes.IREM; case "And" -> Opcodes.IAND; case "Or" -> Opcodes.IOR; default -> Opcodes.IXOR;
                };
                out.add(new InsnNode(base + typeOffset(kind(valueTop), h.equals("And") || h.equals("Or") || h.equals("Xor"))));
            }
            case "Shl", "Shr", "Ushr" -> {
                String v = st.get(st.size() - 2);
                boolean wide = v.equals("T");
                int base = h.equals("Shl") ? Opcodes.ISHL : h.equals("Shr") ? Opcodes.ISHR : Opcodes.IUSHR;
                out.add(new InsnNode(base + (wide ? 1 : 0)));
            }
            case "Neg" -> out.add(new InsnNode(Opcodes.INEG + typeOffset(kind(valueTop), false)));
            case "Load" -> {
                String t = s.regs.get((Integer) o[0]);
                out.add(new VarInsnNode(Opcodes.ILOAD + typeOffset(kind(t), false), (Integer) o[0]));
            }
            case "Store" -> out.add(new VarInsnNode(Opcodes.ISTORE + typeOffset(kind(valueTop), false), (Integer) o[0]));
            case "ArrLoad" -> out.add(new InsnNode(arrayOp(st.get(st.size() - 2), true)));
            case "ArrStore" -> {
                int arrIdx = st.size() - (top.equals("T") ? 4 : 3);
                out.add(new InsnNode(arrayOp(st.get(arrIdx), false)));
            }
            case "Pop" -> out.add(new InsnNode(Opcodes.POP));
            case "Pop2" -> out.add(new InsnNode(Opcodes.POP2));
            case "Dup" -> out.add(new InsnNode(new int[]{Opcodes.DUP, Opcodes.DUP_X1, Opcodes.DUP_X2, Opcodes.DUP2, Opcodes.DUP2_X1, Opcodes.DUP2_X2}[(Integer) o[0]]));
            case "Swap" -> out.add(new InsnNode(Opcodes.SWAP));
            case "Inc" -> out.add(new IincInsnNode((Integer) o[0], (Integer) o[1]));
            case "PrimCast" -> out.add(new InsnNode(CAST_OP[(Integer) o[0]]));
            case "Lcmp" -> out.add(new InsnNode(Opcodes.LCMP));
            case "Fcmpl" -> out.add(new InsnNode(Opcodes.FCMPL));
            case "Fcmpg" -> out.add(new InsnNode(Opcodes.FCMPG));
            case "Dcmpl" -> out.add(new InsnNode(Opcodes.DCMPL));
            case "Dcmpg" -> out.add(new InsnNode(Opcodes.DCMPG));
            case "Jz", "Jnz", "Jlt", "Jle", "Jgt", "Jge", "Jn", "Jnn", "Jeq", "Jne", "Jmp" -> {
                int op = switch (h) {
                    case "Jz" -> Opcodes.IFEQ; case "Jnz" -> Opcodes.IFNE; case "Jlt" -> Opcodes.IFLT; case "Jle" -> Opcodes.IFLE;
                    case "Jgt" -> Opcodes.IFGT; case "Jge" -> Opcodes.IFGE; case "Jn" -> Opcodes.IFNULL; case "Jnn" -> Opcodes.IFNONNULL;
                    case "Jeq" -> Opcodes.IF_ACMPEQ; case "Jne" -> Opcodes.IF_ACMPNE; default -> Opcodes.GOTO;
                };
                out.add(new JumpInsnNode(op, labels[jumpTarget.get(pc)]));
            }
            case "VirtGet", "StaticGet", "VirtSet", "StaticSet" -> {
                int op = h.equals("VirtGet") ? Opcodes.GETFIELD : h.equals("StaticGet") ? Opcodes.GETSTATIC : h.equals("VirtSet") ? Opcodes.PUTFIELD : Opcodes.PUTSTATIC;
                out.add(new FieldInsnNode(op, internalOf((String) o[0]), (String) o[1], descOf((String) o[2])));
            }
            case "VirtCall", "StaticCall" -> {
                String[] c = callInfo.get(pc);
                out.add(new MethodInsnNode(Integer.parseInt(c[3]), c[0], c[1], c[2], Boolean.parseBoolean(c[4])));
            }
            case "Instantiate" -> {
                StringBuilder pd = new StringBuilder("(");
                for (String p : params((String) o[1])) pd.append(descOf(p));
                out.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, internalOf((String) o[0]), "<init>", pd + ")V", false));
            }
            case "NewArr" -> {
                String comp = descOf(nameOf(o[0]));
                int t = switch (comp) {
                    case "Z" -> Opcodes.T_BOOLEAN; case "C" -> Opcodes.T_CHAR; case "F" -> Opcodes.T_FLOAT; case "D" -> Opcodes.T_DOUBLE;
                    case "B" -> Opcodes.T_BYTE; case "S" -> Opcodes.T_SHORT; case "I" -> Opcodes.T_INT; case "J" -> Opcodes.T_LONG; default -> -1;
                };
                out.add(t >= 0 ? new IntInsnNode(Opcodes.NEWARRAY, t) : new TypeInsnNode(Opcodes.ANEWARRAY, comp.startsWith("L") ? comp.substring(1, comp.length() - 1) : comp));
            }
            case "ArrLength" -> out.add(new InsnNode(Opcodes.ARRAYLENGTH));
            case "Throw" -> out.add(new InsnNode(Opcodes.ATHROW));
            case "Checkcast", "Instanceof" -> {
                String d = descOf(nameOf(o[0]));
                out.add(new TypeInsnNode(h.equals("Checkcast") ? Opcodes.CHECKCAST : Opcodes.INSTANCEOF, d.startsWith("L") ? d.substring(1, d.length() - 1) : d));
            }
            case "Monitor" -> out.add(new InsnNode((Integer) o[0] == 0 ? Opcodes.MONITORENTER : Opcodes.MONITOREXIT));
            case "Nop" -> {}
            case "Kill" -> out.add(new InsnNode(ret.getSort() == Type.VOID ? Opcodes.RETURN : ret.getOpcode(Opcodes.IRETURN)));
            default -> throw new Fail("emit " + h);
        }
    }

    /** Offset from the int opcode of a typed family (IADD -> LADD +1, FADD +2, DADD +3; loads/stores add A at +4). */
    private static int typeOffset(String kind, boolean bitwise) {
        return switch (kind) {
            case "I" -> 0;
            case "J" -> 1;
            case "F" -> { if (bitwise) throw new Fail("float bitwise"); yield 2; }
            case "D" -> { if (bitwise) throw new Fail("double bitwise"); yield 3; }
            case "A" -> 4;
            default -> throw new Fail("type " + kind);
        };
    }

    private static int arrayOp(String arr, boolean load) {
        if (!arr.startsWith("A[")) throw new Fail("array type");
        int base = load ? Opcodes.IALOAD : Opcodes.IASTORE;
        return base + switch (arr.charAt(2)) {
            case 'I' -> 0; case 'J' -> 1; case 'F' -> 2; case 'D' -> 3; case 'L', '[' -> 4; case 'B', 'Z' -> 5; case 'C' -> 6; case 'S' -> 7;
            default -> throw new Fail("array element");
        };
    }
}
