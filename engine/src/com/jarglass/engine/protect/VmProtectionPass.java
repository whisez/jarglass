package com.jarglass.engine.protect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.security.SecureRandom;
import java.util.*;

/**
 * Custom Stack-Based Bytecode Virtual Machine (VM) pass.
 * <p>
 * Compiles eligible integer/branch/loop methods into a per-class randomized, stream-encrypted
 * virtual instruction set ({@code int[]}) packed into a safe BMP {@code String}, and replaces
 * the original JVM method body with a call to an injected VM fetch-decode-execute interpreter.
 * <p>
 * Methods using unsupported opcodes or exception handlers are cleanly skipped and left for
 * {@link ControlFlowPass} CFG flattening.
 */
public final class VmProtectionPass {
    // Logical VM opcodes (permuted randomly per class!)
    private static final int V_PUSH    = 0;  // push imm
    private static final int V_ILOAD   = 1;  // push locals[idx]
    private static final int V_ISTORE  = 2;  // locals[idx] = pop()
    private static final int V_IINC    = 3;  // locals[idx] += delta (2 operands)
    private static final int V_POP     = 4;
    private static final int V_DUP     = 5;
    private static final int V_SWAP    = 6;
    private static final int V_IADD    = 7;
    private static final int V_ISUB    = 8;
    private static final int V_IMUL    = 9;
    private static final int V_IDIV    = 10;
    private static final int V_IREM    = 11;
    private static final int V_INEG    = 12;
    private static final int V_ISHL    = 13;
    private static final int V_ISHR    = 14;
    private static final int V_IUSHR   = 15;
    private static final int V_IAND    = 16;
    private static final int V_IOR     = 17;
    private static final int V_IXOR    = 18;
    private static final int V_GOTO    = 19; // pc = target
    private static final int V_IFEQ    = 20;
    private static final int V_IFNE    = 21;
    private static final int V_IFLT    = 22;
    private static final int V_IFGE    = 23;
    private static final int V_IFGT    = 24;
    private static final int V_IFLE    = 25;
    private static final int V_ICMPEQ  = 26;
    private static final int V_ICMPNE  = 27;
    private static final int V_ICMPLT  = 28;
    private static final int V_ICMPGE  = 29;
    private static final int V_ICMPGT  = 30;
    private static final int V_ICMPLE  = 31;
    private static final int V_IRET    = 32;
    private static final int OP_COUNT  = 33;

    private static final String VM_DESC = "([ILjava/lang/String;I)I";

    private VmProtectionPass() {}

    public static int virtualizeClass(
            ClassNode cn,
            SecureRandom rng,
            NameGenerator names,
            boolean antiDecomp,
            Set<String> generatedHelpers) {

        if (!BytecodeUtil.isEligibleClass(cn)) return 0;

        // Per-class randomized opcode table (maps logical V_* -> random 32-bit case key)
        int[] opKeys = new int[OP_COUNT];
        Set<Integer> used = new HashSet<>();
        for (int i = 0; i < OP_COUNT; i++) {
            int k;
            do {
                k = rng.nextInt();
            } while (!used.add(k));
            opKeys[i] = k;
        }
        int streamMult = (rng.nextInt() | 1);
        int streamAdd = (rng.nextInt() | 1);

        String vmMethodName = names.nextMethodName(cn, VM_DESC);
        int virtualized = 0;

        for (MethodNode mn : cn.methods) {
            if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
            if (mn.name.equals("<init>") || mn.name.equals("<clinit>")) continue;
            if (generatedHelpers.contains(cn.name + "." + mn.name)) continue;
            if (!mn.tryCatchBlocks.isEmpty()) continue;
            if (mn.instructions.size() < 8 || mn.instructions.size() > 800) continue;

            // Only virtualize methods returning int with pure int parameters (static only for clean int[] locals)
            if ((mn.access & Opcodes.ACC_STATIC) == 0) continue;
            Type retType = Type.getReturnType(mn.desc);
            if (retType.getSort() != Type.INT) continue;
            Type[] argTypes = Type.getArgumentTypes(mn.desc);
            boolean allInt = true;
            for (Type t : argTypes) {
                if (t.getSort() != Type.INT) { allInt = false; break; }
            }
            if (!allInt) continue;

            int[] vmCode = compileToVm(mn, opKeys);
            if (vmCode == null || vmCode.length < 4) continue;

            int seed = rng.nextInt();
            String packed = encryptAndPack(vmCode, seed, streamMult, streamAdd);
            int localCount = Math.max(Math.max(mn.maxLocals, BytecodeUtil.computeMaxLocal(mn)) + 2, argTypes.length + 2);

            InsnList stub = new InsnList();
            stub.add(BytecodeUtil.pushInt(localCount));
            stub.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT));
            for (int i = 0; i < argTypes.length; i++) {
                stub.add(new InsnNode(Opcodes.DUP));
                stub.add(BytecodeUtil.pushInt(i));
                stub.add(new VarInsnNode(Opcodes.ILOAD, i));
                stub.add(new InsnNode(Opcodes.IASTORE));
            }
            stub.add(new LdcInsnNode(packed));
            stub.add(BytecodeUtil.pushInt(seed));
            stub.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, vmMethodName, VM_DESC, false));
            stub.add(new InsnNode(Opcodes.IRETURN));

            mn.instructions.clear();
            mn.instructions.add(stub);
            mn.maxLocals = Math.max(argTypes.length, 2);
            mn.maxStack = 6;
            virtualized++;
        }

        if (virtualized > 0) {
            MethodNode vm = buildVmInterpreter(vmMethodName, opKeys, streamMult, streamAdd, antiDecomp);
            cn.methods.add(vm);
            generatedHelpers.add(cn.name + "." + vmMethodName);
        }
        return virtualized;
    }

    private static int[] compileToVm(MethodNode mn, int[] opKeys) {
        List<Integer> code = new ArrayList<>();
        Map<LabelNode, Integer> labelPc = new HashMap<>();
        List<int[]> fixups = new ArrayList<>(); // [codeIndex, labelOrdinal]
        List<LabelNode> fixupLabels = new ArrayList<>();

        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof LabelNode ln) {
                labelPc.put(ln, code.size());
                continue;
            }
            if (insn instanceof LineNumberNode || insn instanceof FrameNode) continue;

            int op = insn.getOpcode();
            Integer ic = BytecodeUtil.getIntConst(insn);
            if (ic != null) {
                code.add(opKeys[V_PUSH]);
                code.add(ic);
                continue;
            }
            if (insn instanceof VarInsnNode vi) {
                if (op == Opcodes.ILOAD) {
                    code.add(opKeys[V_ILOAD]);
                    code.add(vi.var);
                    continue;
                }
                if (op == Opcodes.ISTORE) {
                    code.add(opKeys[V_ISTORE]);
                    code.add(vi.var);
                    continue;
                }
                return null;
            }
            if (insn instanceof IincInsnNode ii) {
                code.add(opKeys[V_IINC]);
                code.add(ii.var);
                code.add(ii.incr);
                continue;
            }
            if (insn instanceof JumpInsnNode ji) {
                int vop = switch (op) {
                    case Opcodes.GOTO -> V_GOTO;
                    case Opcodes.IFEQ -> V_IFEQ;
                    case Opcodes.IFNE -> V_IFNE;
                    case Opcodes.IFLT -> V_IFLT;
                    case Opcodes.IFGE -> V_IFGE;
                    case Opcodes.IFGT -> V_IFGT;
                    case Opcodes.IFLE -> V_IFLE;
                    case Opcodes.IF_ICMPEQ -> V_ICMPEQ;
                    case Opcodes.IF_ICMPNE -> V_ICMPNE;
                    case Opcodes.IF_ICMPLT -> V_ICMPLT;
                    case Opcodes.IF_ICMPGE -> V_ICMPGE;
                    case Opcodes.IF_ICMPGT -> V_ICMPGT;
                    case Opcodes.IF_ICMPLE -> V_ICMPLE;
                    default -> -1;
                };
                if (vop < 0) return null;
                code.add(opKeys[vop]);
                fixups.add(new int[]{code.size(), fixupLabels.size()});
                fixupLabels.add(ji.label);
                code.add(0);
                continue;
            }

            int vop = switch (op) {
                case Opcodes.POP -> V_POP;
                case Opcodes.DUP -> V_DUP;
                case Opcodes.SWAP -> V_SWAP;
                case Opcodes.IADD -> V_IADD;
                case Opcodes.ISUB -> V_ISUB;
                case Opcodes.IMUL -> V_IMUL;
                case Opcodes.IDIV -> V_IDIV;
                case Opcodes.IREM -> V_IREM;
                case Opcodes.INEG -> V_INEG;
                case Opcodes.ISHL -> V_ISHL;
                case Opcodes.ISHR -> V_ISHR;
                case Opcodes.IUSHR -> V_IUSHR;
                case Opcodes.IAND -> V_IAND;
                case Opcodes.IOR -> V_IOR;
                case Opcodes.IXOR -> V_IXOR;
                case Opcodes.IRETURN -> V_IRET;
                default -> -1;
            };
            if (vop < 0) return null;
            code.add(opKeys[vop]);
        }

        for (int[] f : fixups) {
            Integer target = labelPc.get(fixupLabels.get(f[1]));
            if (target == null) return null;
            code.set(f[0], target);
        }

        int[] out = new int[code.size()];
        for (int i = 0; i < code.size(); i++) out[i] = code.get(i);
        return out;
    }

    private static String encryptAndPack(int[] code, int seed, int mult, int add) {
        char[] chars = new char[code.length * 4];
        int st = seed;
        for (int i = 0; i < code.length; i++) {
            st = (st * mult) + add + i;
            int enc = code[i] ^ st;
            chars[i * 4]     = (char) (0x0100 | ((enc >>> 24) & 0xFF));
            chars[i * 4 + 1] = (char) (0x0100 | ((enc >>> 16) & 0xFF));
            chars[i * 4 + 2] = (char) (0x0100 | ((enc >>> 8) & 0xFF));
            chars[i * 4 + 3] = (char) (0x0100 | (enc & 0xFF));
        }
        return new String(chars);
    }

    /**
     * Generates the stack-based VM interpreter method:
     * {@code private static int vm(int[] locals, String packed, int seed)}
     */
    private static MethodNode buildVmInterpreter(
            String name, int[] opKeys, int streamMult, int streamAdd, boolean antiDecomp) {

        int acc = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        MethodNode mn = new MethodNode(acc, name, VM_DESC, null, null);
        InsnList il = mn.instructions;

        // Locals:
        // 0 = int[] locals
        // 1 = String packed
        // 2 = int seed / st
        // 3 = int len (code.length)
        // 4 = int[] code
        // 5 = int i
        // 6 = int[] stack
        // 7 = int sp
        // 8 = int pc
        // 9 = int op / tmpA
        // 10 = int tmpB

        // len = packed.length() >>> 2
        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "length", "()I", false));
        il.add(new InsnNode(Opcodes.ICONST_2));
        il.add(new InsnNode(Opcodes.IUSHR));
        il.add(new VarInsnNode(Opcodes.ISTORE, 3));

        // code = new int[len]
        il.add(new VarInsnNode(Opcodes.ILOAD, 3));
        il.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT));
        il.add(new VarInsnNode(Opcodes.ASTORE, 4));

        // Unpack & stream-decrypt code[]
        LabelNode decLoop = new LabelNode();
        LabelNode decEnd = new LabelNode();
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 5));

        il.add(decLoop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new VarInsnNode(Opcodes.ILOAD, 3));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, decEnd));

        // st = (st * mult) + add + i
        il.add(new VarInsnNode(Opcodes.ILOAD, 2));
        il.add(BytecodeUtil.pushInt(streamMult));
        il.add(new InsnNode(Opcodes.IMUL));
        il.add(BytecodeUtil.pushInt(streamAdd));
        il.add(new InsnNode(Opcodes.IADD));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new InsnNode(Opcodes.IADD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 2));

        // enc = ((c0&255)<<24) | ((c1&255)<<16) | ((c2&255)<<8) | (c3&255)
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));

        emitReadByte(il, 1, 5, 0);
        il.add(BytecodeUtil.pushInt(24));
        il.add(new InsnNode(Opcodes.ISHL));
        emitReadByte(il, 1, 5, 1);
        il.add(BytecodeUtil.pushInt(16));
        il.add(new InsnNode(Opcodes.ISHL));
        il.add(new InsnNode(Opcodes.IOR));
        emitReadByte(il, 1, 5, 2);
        il.add(BytecodeUtil.pushInt(8));
        il.add(new InsnNode(Opcodes.ISHL));
        il.add(new InsnNode(Opcodes.IOR));
        emitReadByte(il, 1, 5, 3);
        il.add(new InsnNode(Opcodes.IOR));
        il.add(new VarInsnNode(Opcodes.ILOAD, 2));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new InsnNode(Opcodes.IASTORE));

        il.add(new IincInsnNode(5, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, decLoop));
        il.add(decEnd);

        // stack = new int[64]; sp = 0; pc = 0;
        il.add(BytecodeUtil.pushInt(64));
        il.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT));
        il.add(new VarInsnNode(Opcodes.ASTORE, 6));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 7));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 8));

        LabelNode vmLoop = new LabelNode();
        LabelNode vmDef = new LabelNode();
        LabelNode[] opLabels = new LabelNode[OP_COUNT];
        for (int i = 0; i < OP_COUNT; i++) opLabels[i] = new LabelNode();

        // Sort (key, label) ascending for LookupSwitch
        Integer[] order = new Integer[OP_COUNT];
        for (int i = 0; i < OP_COUNT; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingInt(i -> opKeys[i]));
        int[] sortedKeys = new int[OP_COUNT];
        LabelNode[] sortedLabels = new LabelNode[OP_COUNT];
        for (int i = 0; i < OP_COUNT; i++) {
            sortedKeys[i] = opKeys[order[i]];
            sortedLabels[i] = opLabels[order[i]];
        }

        // Fetch-decode loop
        il.add(vmLoop);
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new LookupSwitchInsnNode(vmDef, sortedKeys, sortedLabels));

        // V_PUSH: stack[sp++] = code[pc++]
        il.add(opLabels[V_PUSH]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new IincInsnNode(7, 1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // V_ILOAD: stack[sp++] = locals[code[pc++]]
        il.add(opLabels[V_ILOAD]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new IincInsnNode(7, 1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // V_ISTORE: locals[code[pc++]] = stack[--sp]
        il.add(opLabels[V_ISTORE]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new IincInsnNode(7, -1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // V_IINC: idx = code[pc++]; locals[idx] += code[pc++]
        il.add(opLabels[V_IINC]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 9));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ILOAD, 9));
        il.add(new InsnNode(Opcodes.DUP2));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IADD));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // V_POP
        il.add(opLabels[V_POP]);
        il.add(new IincInsnNode(7, -1));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // V_DUP: stack[sp] = stack[sp - 1]; sp++
        il.add(opLabels[V_DUP]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new IincInsnNode(7, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // V_SWAP
        il.add(opLabels[V_SWAP]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 9));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.ICONST_2));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.ICONST_2));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new VarInsnNode(Opcodes.ILOAD, 9));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // Binary arithmetic/bitwise ops
        emitBinOp(il, opLabels[V_IADD], Opcodes.IADD, vmLoop);
        emitBinOp(il, opLabels[V_ISUB], Opcodes.ISUB, vmLoop);
        emitBinOp(il, opLabels[V_IMUL], Opcodes.IMUL, vmLoop);
        emitBinOp(il, opLabels[V_IDIV], Opcodes.IDIV, vmLoop);
        emitBinOp(il, opLabels[V_IREM], Opcodes.IREM, vmLoop);
        emitBinOp(il, opLabels[V_ISHL], Opcodes.ISHL, vmLoop);
        emitBinOp(il, opLabels[V_ISHR], Opcodes.ISHR, vmLoop);
        emitBinOp(il, opLabels[V_IUSHR], Opcodes.IUSHR, vmLoop);
        emitBinOp(il, opLabels[V_IAND], Opcodes.IAND, vmLoop);
        emitBinOp(il, opLabels[V_IOR], Opcodes.IOR, vmLoop);
        emitBinOp(il, opLabels[V_IXOR], Opcodes.IXOR, vmLoop);

        // V_INEG: stack[sp-1] = -stack[sp-1]
        il.add(opLabels[V_INEG]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new InsnNode(Opcodes.DUP2));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.INEG));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // V_GOTO: pc = code[pc]
        il.add(opLabels[V_GOTO]);
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 8));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));

        // Unary branches
        emitUnaryJump(il, opLabels[V_IFEQ], Opcodes.IFEQ, vmLoop);
        emitUnaryJump(il, opLabels[V_IFNE], Opcodes.IFNE, vmLoop);
        emitUnaryJump(il, opLabels[V_IFLT], Opcodes.IFLT, vmLoop);
        emitUnaryJump(il, opLabels[V_IFGE], Opcodes.IFGE, vmLoop);
        emitUnaryJump(il, opLabels[V_IFGT], Opcodes.IFGT, vmLoop);
        emitUnaryJump(il, opLabels[V_IFLE], Opcodes.IFLE, vmLoop);

        // Binary branches
        emitBinaryJump(il, opLabels[V_ICMPEQ], Opcodes.IF_ICMPEQ, vmLoop);
        emitBinaryJump(il, opLabels[V_ICMPNE], Opcodes.IF_ICMPNE, vmLoop);
        emitBinaryJump(il, opLabels[V_ICMPLT], Opcodes.IF_ICMPLT, vmLoop);
        emitBinaryJump(il, opLabels[V_ICMPGE], Opcodes.IF_ICMPGE, vmLoop);
        emitBinaryJump(il, opLabels[V_ICMPGT], Opcodes.IF_ICMPGT, vmLoop);
        emitBinaryJump(il, opLabels[V_ICMPLE], Opcodes.IF_ICMPLE, vmLoop);

        // V_IRET: return stack[--sp]
        il.add(opLabels[V_IRET]);
        il.add(new IincInsnNode(7, -1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new InsnNode(Opcodes.IRETURN));

        // Default: throw IllegalStateException
        il.add(vmDef);
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/IllegalStateException"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false));
        il.add(new InsnNode(Opcodes.ATHROW));

        return mn;
    }

    private static void emitReadByte(InsnList il, int strVar, int idxVar, int offset) {
        il.add(new VarInsnNode(Opcodes.ALOAD, strVar));
        il.add(new VarInsnNode(Opcodes.ILOAD, idxVar));
        il.add(new InsnNode(Opcodes.ICONST_2));
        il.add(new InsnNode(Opcodes.ISHL));
        if (offset > 0) {
            il.add(BytecodeUtil.pushInt(offset));
            il.add(new InsnNode(Opcodes.IADD));
        }
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "charAt", "(I)C", false));
        il.add(BytecodeUtil.pushInt(0xFF));
        il.add(new InsnNode(Opcodes.IAND));
    }

    private static void emitBinOp(InsnList il, LabelNode label, int jvmOp, LabelNode vmLoop) {
        il.add(label);
        // b = stack[--sp]; a = stack[sp - 1]; stack[sp - 1] = a op b
        il.add(new IincInsnNode(7, -1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 10)); // b
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new InsnNode(Opcodes.DUP2));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new InsnNode(jvmOp));
        il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));
    }

    private static void emitUnaryJump(InsnList il, LabelNode label, int ifOp, LabelNode vmLoop) {
        LabelNode taken = new LabelNode();
        il.add(label);
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 9)); // target
        il.add(new IincInsnNode(7, -1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new JumpInsnNode(ifOp, taken));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));
        il.add(taken);
        il.add(new VarInsnNode(Opcodes.ILOAD, 9));
        il.add(new VarInsnNode(Opcodes.ISTORE, 8));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));
    }

    private static void emitBinaryJump(InsnList il, LabelNode label, int ifOp, LabelNode vmLoop) {
        LabelNode taken = new LabelNode();
        il.add(label);
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 8));
        il.add(new IincInsnNode(8, 1));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 9)); // target
        il.add(new IincInsnNode(7, -1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 10)); // b
        il.add(new IincInsnNode(7, -1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new InsnNode(Opcodes.IALOAD)); // a
        il.add(new VarInsnNode(Opcodes.ILOAD, 10)); // b
        il.add(new JumpInsnNode(ifOp, taken));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));
        il.add(taken);
        il.add(new VarInsnNode(Opcodes.ILOAD, 9));
        il.add(new VarInsnNode(Opcodes.ISTORE, 8));
        il.add(new JumpInsnNode(Opcodes.GOTO, vmLoop));
    }
}
