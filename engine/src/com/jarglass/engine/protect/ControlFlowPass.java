package com.jarglass.engine.protect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.security.SecureRandom;
import java.util.*;

/**
 * BasicBlock / CFG-based Control-Flow Engine.
 * <p>
 * <ul>
 *   <li><b>CFG Flattening</b>: Splits methods (including those with {@code IF*} branches and loops!) into BasicBlocks,
 *       verifies stack-height-0 boundaries via ASM {@code Analyzer<BasicValue>}, assigns non-sequential random 32-bit
 *       state keys dispatched through a shuffled {@code lookupswitch}, pre-initializes locals, and re-verifies the
 *       transformed method before committing. Transparently records every skipped method and its exact reason.</li>
 *   <li><b>Opaque Flow &amp; Exception Traps</b>: Uses 4 algebraic invariants with obfuscated field/helper names from
 *       {@link NameGenerator} and diverse non-signatured dead-block actions (zero plaintext watermark strings).</li>
 * </ul>
 */
public final class ControlFlowPass {
    public static final class FlattenReport {
        public int flattened;
        public int skippedTryCatch;
        public int skippedSwitch;
        public int skippedSize;
        public int skippedStack;
        public int skippedLocalConflict;
        public int skippedTooFewBlocks;
        public int skippedVerify;

        public int totalSkipped() {
            return skippedTryCatch + skippedSwitch + skippedSize + skippedStack
                    + skippedLocalConflict + skippedTooFewBlocks + skippedVerify;
        }
    }

    private static final class Block {
        final int id;
        final int startIdx;
        final int endIdx; // exclusive
        final LabelNode entryLabel = new LabelNode();
        int stateKey;

        Block(int id, int startIdx, int endIdx) {
            this.id = id;
            this.startIdx = startIdx;
            this.endIdx = endIdx;
        }
    }

    private ControlFlowPass() {}

    // ================================================================== CFG BasicBlock Flattening

    public static void flattenControlFlowInClass(
            ClassNode cn, SecureRandom rng, Set<String> generatedHelpers, FlattenReport report) {

        for (MethodNode mn : cn.methods) {
            if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
            if (mn.name.equals("<init>") || mn.name.equals("<clinit>")) continue;
            if (generatedHelpers.contains(cn.name + "." + mn.name)) continue;

            if (!mn.tryCatchBlocks.isEmpty()) {
                report.skippedTryCatch++;
                continue;
            }
            if (mn.instructions.size() < 10 || mn.instructions.size() > 1500) {
                report.skippedSize++;
                continue;
            }
            if (hasSwitchOrJsr(mn)) {
                report.skippedSwitch++;
                continue;
            }

            Frame<BasicValue>[] frames = BytecodeUtil.analyzeSafe(cn.name, mn);
            if (frames == null) {
                report.skippedStack++;
                continue;
            }

            AbstractInsnNode[] arr = mn.instructions.toArray();
            Map<LabelNode, Integer> labelIndex = new HashMap<>();
            for (int i = 0; i < arr.length; i++) {
                if (arr[i] instanceof LabelNode ln) {
                    labelIndex.put(ln, i);
                }
            }

            // 1. Collect CFG leaders (entry, jump targets, post-branch/terminator instructions)
            TreeSet<Integer> leaders = new TreeSet<>();
            leaders.add(0);
            for (int i = 0; i < arr.length; i++) {
                AbstractInsnNode insn = arr[i];
                if (insn instanceof JumpInsnNode ji) {
                    Integer target = labelIndex.get(ji.label);
                    if (target != null) leaders.add(target);
                    if (i + 1 < arr.length) leaders.add(i + 1);
                } else if (isTerminator(insn.getOpcode())) {
                    if (i + 1 < arr.length) leaders.add(i + 1);
                }
            }

            // 2. Verify stack height == 0 at every reachable leader
            boolean stackOk = true;
            for (int leader : leaders) {
                int firstExec = firstExecutableIndex(arr, leader, arr.length);
                if (firstExec >= 0 && frames[firstExec] != null && frames[firstExec].getStackSize() != 0) {
                    stackOk = false;
                    break;
                }
            }
            if (!stackOk) {
                report.skippedStack++;
                continue;
            }

            // 3. If fewer than 3 blocks (e.g. straight-line method), split at verified stack-0 points
            if (leaders.size() < 3) {
                List<Integer> zeroPoints = new ArrayList<>();
                for (int i = 2; i < arr.length - 2; i++) {
                    if (arr[i].getOpcode() >= 0 && frames[i] != null && frames[i].getStackSize() == 0 && !leaders.contains(i)) {
                        zeroPoints.add(i);
                    }
                }
                if (zeroPoints.size() >= 2) {
                    leaders.add(zeroPoints.get(zeroPoints.size() / 3));
                    leaders.add(zeroPoints.get((zeroPoints.size() * 2) / 3));
                }
            }

            List<Integer> leaderList = new ArrayList<>(leaders);
            List<Block> blocks = new ArrayList<>();
            Map<Integer, Block> leaderToBlock = new HashMap<>();
            for (int b = 0; b < leaderList.size(); b++) {
                int start = leaderList.get(b);
                int end = (b + 1 < leaderList.size()) ? leaderList.get(b + 1) : arr.length;
                int firstExec = firstExecutableIndex(arr, start, end);
                if (firstExec < 0 || frames[firstExec] == null) continue; // skip empty/unreachable block
                Block blk = new Block(blocks.size(), start, end);
                blocks.add(blk);
                leaderToBlock.put(start, blk);
            }
            if (blocks.size() < 3) {
                report.skippedTooFewBlocks++;
                continue;
            }

            // Map every label inside [start, end) to its owning block (only entry labels are jump targets because all jump targets are leaders)
            Map<LabelNode, Block> labelToBlock = new HashMap<>();
            for (Block blk : blocks) {
                for (int i = blk.startIdx; i < blk.endIdx; i++) {
                    if (arr[i] instanceof LabelNode ln) {
                        labelToBlock.put(ln, blk);
                    } else if (arr[i].getOpcode() >= 0) {
                        break; // only leading labels before first real opcode map to this block
                    }
                }
            }

            // Verify every JumpInsnNode inside reachable blocks resolves to a known block entry
            boolean jumpsResolved = true;
            for (Block blk : blocks) {
                for (int i = blk.startIdx; i < blk.endIdx; i++) {
                    if (arr[i] instanceof JumpInsnNode ji) {
                        if (!labelToBlock.containsKey(ji.label)) {
                            jumpsResolved = false;
                            break;
                        }
                    }
                }
                if (!jumpsResolved) break;
            }
            if (!jumpsResolved) {
                report.skippedStack++;
                continue;
            }

            // 4. Collect non-parameter locals written in the method to pre-initialize before dispatcher.
            //    Also guard against JVM StackMapTable reference-type widening at `dispatch`:
            //    if a reference slot is overwritten with multiple ASTORE sites (e.g. Class[] and Class
            //    reusing the same local slot) or if a reference parameter is overwritten, merging at
            //    `dispatch` can widen the type to java/lang/Object and trigger VerifyError.
            int paramSlots = (Type.getArgumentsAndReturnSizes(mn.desc) >> 2);
            if ((mn.access & Opcodes.ACC_STATIC) != 0) paramSlots -= 1;
            Map<Integer, Integer> localStoreOps = new LinkedHashMap<>();
            Map<Integer, Integer> astoreCounts = new HashMap<>();
            boolean hasConflict = false;
            for (AbstractInsnNode insn : arr) {
                if (insn instanceof VarInsnNode vi) {
                    int op = vi.getOpcode();
                    if (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE) {
                        if (op == Opcodes.ASTORE) {
                            if (vi.var < paramSlots) {
                                hasConflict = true;
                                break;
                            }
                            int c = astoreCounts.merge(vi.var, 1, Integer::sum);
                            if (c > 1) {
                                hasConflict = true;
                                break;
                            }
                        }
                        if (vi.var >= paramSlots) {
                            Integer prev = localStoreOps.putIfAbsent(vi.var, op);
                            if (prev != null && prev != op) {
                                hasConflict = true;
                                break;
                            }
                        }
                    }
                }
            }
            if (hasConflict) {
                report.skippedLocalConflict++;
                continue;
            }

            // 5. Assign unique non-sequential random 32-bit state keys
            Set<Integer> usedKeys = new HashSet<>();
            for (Block blk : blocks) {
                int k;
                do {
                    k = rng.nextInt();
                } while (!usedKeys.add(k));
                blk.stateKey = k;
            }

            int stateVar = Math.max(mn.maxLocals, BytecodeUtil.computeMaxLocal(mn)) + 2;
            LabelNode dispatch = new LabelNode();
            LabelNode defLabel = new LabelNode();

            // Build sorted LookupSwitch table
            List<Block> sortedByKey = new ArrayList<>(blocks);
            sortedByKey.sort(Comparator.comparingInt(b -> b.stateKey));
            int[] switchKeys = new int[sortedByKey.size()];
            LabelNode[] switchLabels = new LabelNode[sortedByKey.size()];
            for (int i = 0; i < sortedByKey.size(); i++) {
                switchKeys[i] = sortedByKey.get(i).stateKey;
                switchLabels[i] = sortedByKey.get(i).entryLabel;
            }

            // Build candidate flattened InsnList by cloning instructions (so original mn stays intact if verify fails)
            Map<LabelNode, LabelNode> cloneLabels = new IdentityHashMap<>();
            for (AbstractInsnNode insn : arr) {
                if (insn instanceof LabelNode ln) cloneLabels.put(ln, new LabelNode());
            }

            InsnList flat = new InsnList();
            for (Map.Entry<Integer, Integer> le : localStoreOps.entrySet()) {
                int v = le.getKey();
                int storeOp = le.getValue();
                switch (storeOp) {
                    case Opcodes.ISTORE -> flat.add(new InsnNode(Opcodes.ICONST_0));
                    case Opcodes.LSTORE -> flat.add(new InsnNode(Opcodes.LCONST_0));
                    case Opcodes.FSTORE -> flat.add(new InsnNode(Opcodes.FCONST_0));
                    case Opcodes.DSTORE -> flat.add(new InsnNode(Opcodes.DCONST_0));
                    case Opcodes.ASTORE -> flat.add(new InsnNode(Opcodes.ACONST_NULL));
                }
                flat.add(new VarInsnNode(storeOp, v));
            }
            flat.add(BytecodeUtil.pushInt(blocks.get(0).stateKey));
            flat.add(new VarInsnNode(Opcodes.ISTORE, stateVar));
            flat.add(dispatch);
            flat.add(new VarInsnNode(Opcodes.ILOAD, stateVar));
            flat.add(new LookupSwitchInsnNode(defLabel, switchKeys, switchLabels));

            // Shuffle physical block order in bytecode
            List<Block> physicalOrder = new ArrayList<>(blocks);
            Collections.shuffle(physicalOrder, rng);

            for (Block blk : physicalOrder) {
                flat.add(blk.entryLabel);
                int lastExec = lastExecutableIndex(arr, blk.startIdx, blk.endIdx);
                AbstractInsnNode lastInsn = lastExec >= 0 ? arr[lastExec] : null;

                // Emit all instructions before the terminator (or all if no jump terminator)
                int copyEnd = (lastInsn instanceof JumpInsnNode) ? lastExec : blk.endIdx;
                for (int i = blk.startIdx; i < copyEnd; i++) {
                    AbstractInsnNode insn = arr[i];
                    if (insn instanceof LabelNode || insn instanceof LineNumberNode || insn instanceof FrameNode) {
                        continue;
                    }
                    flat.add(insn.clone(cloneLabels));
                }

                if (lastInsn instanceof JumpInsnNode ji) {
                    Block targetBlk = labelToBlock.get(ji.label);
                    if (ji.getOpcode() == Opcodes.GOTO) {
                        flat.add(BytecodeUtil.pushInt(targetBlk.stateKey));
                        flat.add(new VarInsnNode(Opcodes.ISTORE, stateVar));
                        flat.add(new JumpInsnNode(Opcodes.GOTO, dispatch));
                    } else {
                        // Conditional branch: IF* -> taken sets targetKey; fallthrough sets nextKey
                        Block fallBlk = (blk.id + 1 < blocks.size()) ? blocks.get(blk.id + 1) : null;
                        LabelNode taken = new LabelNode();
                        flat.add(new JumpInsnNode(ji.getOpcode(), taken));
                        if (fallBlk != null) {
                            flat.add(BytecodeUtil.pushInt(fallBlk.stateKey));
                            flat.add(new VarInsnNode(Opcodes.ISTORE, stateVar));
                            flat.add(new JumpInsnNode(Opcodes.GOTO, dispatch));
                        } else {
                            flat.add(new JumpInsnNode(Opcodes.GOTO, defLabel));
                        }
                        flat.add(taken);
                        flat.add(BytecodeUtil.pushInt(targetBlk.stateKey));
                        flat.add(new VarInsnNode(Opcodes.ISTORE, stateVar));
                        flat.add(new JumpInsnNode(Opcodes.GOTO, dispatch));
                    }
                } else if (lastInsn == null || !isTerminator(lastInsn.getOpcode())) {
                    // Normal fallthrough to next logical block
                    if (blk.id + 1 < blocks.size()) {
                        Block nextBlk = blocks.get(blk.id + 1);
                        flat.add(BytecodeUtil.pushInt(nextBlk.stateKey));
                        flat.add(new VarInsnNode(Opcodes.ISTORE, stateVar));
                        flat.add(new JumpInsnNode(Opcodes.GOTO, dispatch));
                    } else {
                        flat.add(new JumpInsnNode(Opcodes.GOTO, defLabel));
                    }
                }
            }

            flat.add(defLabel);
            flat.add(new TypeInsnNode(Opcodes.NEW, "java/lang/IllegalStateException"));
            flat.add(new InsnNode(Opcodes.DUP));
            flat.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false));
            flat.add(new InsnNode(Opcodes.ATHROW));

            // 6. Verify candidate flattened method with ASM Analyzer BEFORE committing!
            MethodNode candidate = new MethodNode(mn.access, mn.name, mn.desc, mn.signature,
                    mn.exceptions == null ? null : mn.exceptions.toArray(new String[0]));
            candidate.instructions.add(flat);
            candidate.maxLocals = stateVar + 1;
            candidate.maxStack = Math.max(mn.maxStack + 4, 8);
            if (BytecodeUtil.analyzeSafe(cn.name, candidate) == null) {
                report.skippedVerify++;
                continue;
            }

            mn.instructions.clear();
            mn.instructions.add(candidate.instructions);
            mn.maxLocals = candidate.maxLocals;
            report.flattened++;
        }
    }

    private static int firstExecutableIndex(AbstractInsnNode[] arr, int start, int end) {
        for (int i = start; i < end; i++) {
            if (arr[i].getOpcode() >= 0) return i;
        }
        return -1;
    }

    private static int lastExecutableIndex(AbstractInsnNode[] arr, int start, int end) {
        for (int i = end - 1; i >= start; i--) {
            if (arr[i].getOpcode() >= 0) return i;
        }
        return -1;
    }

    private static boolean isTerminator(int op) {
        return (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) || op == Opcodes.ATHROW;
    }

    private static boolean hasSwitchOrJsr(MethodNode mn) {
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof TableSwitchInsnNode || i instanceof LookupSwitchInsnNode) return true;
            int op = i.getOpcode();
            if (op == Opcodes.JSR || op == Opcodes.RET) return true;
        }
        return false;
    }

    // ================================================================== Diverse Opaque Flow & Dead Try-Catch

    public static int addOpaqueFlowInClass(
            ClassNode cn, int round, SecureRandom rng, NameGenerator names,
            boolean antiDecomp, Set<String> generatedHelpers) {

        String flagName = names.nextFieldName(cn);
        int flagVal = (rng.nextInt(9000) + 1000) | 1;
        cn.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0),
                flagName, "I", null, flagVal));

        String exDesc = "(Ljava/lang/RuntimeException;)Ljava/lang/RuntimeException;";
        String exHelper = names.nextMethodName(cn, exDesc);
        boolean usedExHelper = false;
        int added = 0;

        for (MethodNode mn : cn.methods) {
            if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
            if (mn.name.equals("<init>") || mn.name.equals("<clinit>")) continue;
            if (generatedHelpers.contains(cn.name + "." + mn.name)) continue;
            if (mn.instructions.size() < 6 || mn.instructions.size() > BytecodeUtil.MAX_METHOD_INSNS) continue;

            // 1. Entry opaque predicate (rotating among 4 distinct algebraic invariants & 4 dead-block shapes)
            int variant = (round + added + rng.nextInt(4)) & 3;
            int deadShape = (added + rng.nextInt(4)) & 3;
            mn.instructions.insert(buildOpaqueTrap(cn.name, flagName, variant, deadShape));
            added++;

            // 2. Branch-interleaved opaque predicates before GOTO jumps (up to 2 per method)
            int branchInjected = 0;
            for (AbstractInsnNode insn : mn.instructions.toArray()) {
                if (branchInjected >= 2) break;
                if (insn instanceof JumpInsnNode && insn.getOpcode() == Opcodes.GOTO) {
                    mn.instructions.insertBefore(insn,
                            buildOpaqueTrap(cn.name, flagName, (variant + branchInjected + 1) & 3, (deadShape + branchInjected + 1) & 3));
                    branchInjected++;
                    added++;
                }
            }

            // 3. Dead try-catch wrapper around method body (first flow round only, bounded)
            if (round == 1 && mn.tryCatchBlocks.size() < 3 && mn.instructions.size() < 3000) {
                LabelNode tStart = new LabelNode();
                LabelNode tEnd = new LabelNode();
                LabelNode tHandler = new LabelNode();
                mn.instructions.insert(tStart);
                mn.instructions.add(tEnd);
                mn.instructions.add(tHandler);
                mn.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, exHelper, exDesc, false));
                mn.instructions.add(new InsnNode(Opcodes.ATHROW));
                mn.tryCatchBlocks.add(new TryCatchBlockNode(tStart, tEnd, tHandler, "java/lang/RuntimeException"));
                usedExHelper = true;
                added++;
            }
        }

        if (usedExHelper) {
            int acc = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE) : 0);
            MethodNode ex = new MethodNode(acc, exHelper, exDesc, null, null);
            ex.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            ex.instructions.add(new InsnNode(Opcodes.ARETURN));
            cn.methods.add(ex);
            generatedHelpers.add(cn.name + "." + exHelper);
        }
        return added;
    }

    private static InsnList buildOpaqueTrap(String owner, String flagName, int variant, int deadShape) {
        LabelNode realStart = new LabelNode();
        InsnList trap = new InsnList();
        switch (variant & 3) {
            case 0 -> {
                // (x * (x + 1)) & 1 == 0
                trap.add(new FieldInsnNode(Opcodes.GETSTATIC, owner, flagName, "I"));
                trap.add(new InsnNode(Opcodes.DUP));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IADD));
                trap.add(new InsnNode(Opcodes.IMUL));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IAND));
                trap.add(new JumpInsnNode(Opcodes.IFEQ, realStart));
            }
            case 1 -> {
                // ((x | 1) * (x | 1)) & 1 != 0
                trap.add(new FieldInsnNode(Opcodes.GETSTATIC, owner, flagName, "I"));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IOR));
                trap.add(new InsnNode(Opcodes.DUP));
                trap.add(new InsnNode(Opcodes.IMUL));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IAND));
                trap.add(new JumpInsnNode(Opcodes.IFNE, realStart));
            }
            case 2 -> {
                // ((x & 1) + ((x + 1) & 1)) == 1
                trap.add(new FieldInsnNode(Opcodes.GETSTATIC, owner, flagName, "I"));
                trap.add(new InsnNode(Opcodes.DUP));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IAND));
                trap.add(new InsnNode(Opcodes.SWAP));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IADD));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IAND));
                trap.add(new InsnNode(Opcodes.IADD));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new JumpInsnNode(Opcodes.IF_ICMPEQ, realStart));
            }
            default -> {
                // ((x ^ (x + 1)) & 1) == 1 (consecutive integers always differ in LSB)
                trap.add(new FieldInsnNode(Opcodes.GETSTATIC, owner, flagName, "I"));
                trap.add(new InsnNode(Opcodes.DUP));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IADD));
                trap.add(new InsnNode(Opcodes.IXOR));
                trap.add(new InsnNode(Opcodes.ICONST_1));
                trap.add(new InsnNode(Opcodes.IAND));
                trap.add(new JumpInsnNode(Opcodes.IFNE, realStart));
            }
        }

        // Diverse dead-block terminators with zero plaintext watermark strings
        switch (deadShape & 3) {
            case 0 -> {
                trap.add(new TypeInsnNode(Opcodes.NEW, "java/lang/IllegalStateException"));
                trap.add(new InsnNode(Opcodes.DUP));
                trap.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "()V", false));
                trap.add(new InsnNode(Opcodes.ATHROW));
            }
            case 1 -> {
                trap.add(new TypeInsnNode(Opcodes.NEW, "java/lang/ArithmeticException"));
                trap.add(new InsnNode(Opcodes.DUP));
                trap.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/ArithmeticException", "<init>", "()V", false));
                trap.add(new InsnNode(Opcodes.ATHROW));
            }
            case 2 -> {
                trap.add(new TypeInsnNode(Opcodes.NEW, "java/lang/AssertionError"));
                trap.add(new InsnNode(Opcodes.DUP));
                trap.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "()V", false));
                trap.add(new InsnNode(Opcodes.ATHROW));
            }
            default -> {
                trap.add(new InsnNode(Opcodes.ACONST_NULL));
                trap.add(new InsnNode(Opcodes.ATHROW));
            }
        }
        trap.add(realStart);
        return trap;
    }
}
