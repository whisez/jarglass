package com.jarglass.engine.protect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.security.SecureRandom;
import java.util.*;

/**
 * Modular, anti-constant-folding number obfuscation pass ({@code int}, {@code long}, {@code float}, {@code double}).
 * <p>
 * Eliminates plaintext {@code new int[]{k0, k1, ...}} key arrays in {@code <clinit>}: each class derives its
 * runtime key table in {@code <clinit>} via a per-class PRNG loop seeded from {@code Class.getName().hashCode() ^ seed},
 * stored under a collision-free obfuscated field name from {@link NameGenerator}.
 */
public final class NumberProtectionPass {
    public static final int KEY_POOL_SIZE = 16;

    public record KeyPool(String fieldName, int[] keys, int policyVariant) {}

    private NumberProtectionPass() {}

    public static KeyPool createDynamicKeyPool(
            ClassNode cn, SecureRandom rng, NameGenerator names, boolean antiDecomp) {

        String fieldName = names.nextFieldName(cn);
        int seedSalt = rng.nextInt();
        int mult = (rng.nextInt() | 1);
        int add = (rng.nextInt() | 1);
        int shift = 7 + rng.nextInt(13); // 7..19
        int policyVariant = rng.nextInt(3);

        // Compute exact runtime key array deterministically:
        //   int s = cn.binaryName.hashCode() ^ seedSalt;
        //   for (int i = 0; i < KEY_POOL_SIZE; i++) {
        //       s = (s * mult) + add;
        //       s ^= (s >>> shift);
        //       keys[i] = s | 1;
        //   }
        int[] keys = new int[KEY_POOL_SIZE];
        int s = cn.name.replace('/', '.').hashCode() ^ seedSalt;
        for (int i = 0; i < KEY_POOL_SIZE; i++) {
            s = (s * mult) + add;
            s ^= (s >>> shift);
            keys[i] = s | 1;
        }

        int access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        cn.fields.add(new FieldNode(access, fieldName, "[I", null, null));

        MethodNode clinit = BytecodeUtil.getOrCreateClinit(cn);
        int baseLocal = Math.max(clinit.maxLocals, BytecodeUtil.computeMaxLocal(clinit)) + 1;
        int arrVar = baseLocal;
        int stVar = baseLocal + 1;
        int iVar = baseLocal + 2;

        LabelNode loop = new LabelNode();
        LabelNode done = new LabelNode();

        InsnList init = new InsnList();
        // arr = new int[KEY_POOL_SIZE]
        init.add(BytecodeUtil.pushInt(KEY_POOL_SIZE));
        init.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT));
        init.add(new VarInsnNode(Opcodes.ASTORE, arrVar));

        // s = <Class>.class.getName().hashCode() ^ seedSalt
        init.add(new LdcInsnNode(Type.getObjectType(cn.name)));
        init.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;", false));
        init.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "hashCode", "()I", false));
        init.add(BytecodeUtil.pushInt(seedSalt));
        init.add(new InsnNode(Opcodes.IXOR));
        init.add(new VarInsnNode(Opcodes.ISTORE, stVar));

        // i = 0
        init.add(new InsnNode(Opcodes.ICONST_0));
        init.add(new VarInsnNode(Opcodes.ISTORE, iVar));

        init.add(loop);
        init.add(new VarInsnNode(Opcodes.ILOAD, iVar));
        init.add(BytecodeUtil.pushInt(KEY_POOL_SIZE));
        init.add(new JumpInsnNode(Opcodes.IF_ICMPGE, done));

        // s = s * mult + add
        init.add(new VarInsnNode(Opcodes.ILOAD, stVar));
        init.add(BytecodeUtil.pushInt(mult));
        init.add(new InsnNode(Opcodes.IMUL));
        init.add(BytecodeUtil.pushInt(add));
        init.add(new InsnNode(Opcodes.IADD));
        // s ^= (s >>> shift)
        init.add(new InsnNode(Opcodes.DUP));
        init.add(BytecodeUtil.pushInt(shift));
        init.add(new InsnNode(Opcodes.IUSHR));
        init.add(new InsnNode(Opcodes.IXOR));
        init.add(new VarInsnNode(Opcodes.ISTORE, stVar));

        // arr[i] = s | 1
        init.add(new VarInsnNode(Opcodes.ALOAD, arrVar));
        init.add(new VarInsnNode(Opcodes.ILOAD, iVar));
        init.add(new VarInsnNode(Opcodes.ILOAD, stVar));
        init.add(new InsnNode(Opcodes.ICONST_1));
        init.add(new InsnNode(Opcodes.IOR));
        init.add(new InsnNode(Opcodes.IASTORE));

        init.add(new IincInsnNode(iVar, 1));
        init.add(new JumpInsnNode(Opcodes.GOTO, loop));

        init.add(done);
        init.add(new VarInsnNode(Opcodes.ALOAD, arrVar));
        init.add(new FieldInsnNode(Opcodes.PUTSTATIC, cn.name, fieldName, "[I"));

        clinit.instructions.insert(init);
        clinit.maxLocals = Math.max(clinit.maxLocals, iVar + 1);
        return new KeyPool(fieldName, keys, policyVariant);
    }

    public static int obfuscateNumbersInClass(
            ClassNode cn, KeyPool kp, int round, SecureRandom rng, Set<String> generatedHelpers) {

        int count = 0;
        for (MethodNode mn : cn.methods) {
            if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
            if (mn.name.equals("<clinit>")) continue;
            if (generatedHelpers.contains(cn.name + "." + mn.name)) continue;
            if (mn.instructions.size() > BytecodeUtil.MAX_METHOD_INSNS) continue;

            for (AbstractInsnNode insn : mn.instructions.toArray()) {
                Integer iv = BytecodeUtil.getIntConst(insn);
                if (iv != null) {
                    if (round > 1 && rng.nextInt(3) != 0) continue;
                    int slot = rng.nextInt(KEY_POOL_SIZE);
                    int slot2 = (slot + 1 + rng.nextInt(KEY_POOL_SIZE - 1)) % KEY_POOL_SIZE;
                    int k1 = kp.keys[slot];
                    int k2 = kp.keys[slot2];
                    InsnList rep = new InsnList();
                    int mode = (round + slot + kp.policyVariant) % 4;
                    if (mode == 0) {
                        // (iv ^ k1) ^ pool[slot]
                        rep.add(BytecodeUtil.pushInt(iv ^ k1));
                        emitPoolLoad(rep, cn.name, kp.fieldName, slot);
                        rep.add(new InsnNode(Opcodes.IXOR));
                    } else if (mode == 1) {
                        // (iv - k1) + pool[slot]
                        rep.add(BytecodeUtil.pushInt(iv - k1));
                        emitPoolLoad(rep, cn.name, kp.fieldName, slot);
                        rep.add(new InsnNode(Opcodes.IADD));
                    } else if (mode == 2) {
                        // -(-(iv ^ k1)) ^ pool[slot]
                        rep.add(BytecodeUtil.pushInt(-(iv ^ k1)));
                        rep.add(new InsnNode(Opcodes.INEG));
                        emitPoolLoad(rep, cn.name, kp.fieldName, slot);
                        rep.add(new InsnNode(Opcodes.IXOR));
                    } else {
                        // Dual-slot: ((iv ^ k1) - k2) + pool[slot2] ^ pool[slot1]
                        rep.add(BytecodeUtil.pushInt((iv ^ k1) - k2));
                        emitPoolLoad(rep, cn.name, kp.fieldName, slot2);
                        rep.add(new InsnNode(Opcodes.IADD));
                        emitPoolLoad(rep, cn.name, kp.fieldName, slot);
                        rep.add(new InsnNode(Opcodes.IXOR));
                    }
                    mn.instructions.insertBefore(insn, rep);
                    mn.instructions.remove(insn);
                    count++;
                    continue;
                }

                Long lv = BytecodeUtil.getLongConst(insn);
                if (lv != null && round == 1) {
                    int sHi = rng.nextInt(KEY_POOL_SIZE);
                    int sLo = (sHi + 3) % KEY_POOL_SIZE;
                    long mask = (((long) kp.keys[sHi]) << 32) | (kp.keys[sLo] & 0xFFFFFFFFL);
                    InsnList rep = new InsnList();
                    rep.add(new LdcInsnNode(lv ^ mask));
                    emitPoolLoad(rep, cn.name, kp.fieldName, sHi);
                    rep.add(new InsnNode(Opcodes.I2L));
                    rep.add(BytecodeUtil.pushInt(32));
                    rep.add(new InsnNode(Opcodes.LSHL));
                    emitPoolLoad(rep, cn.name, kp.fieldName, sLo);
                    rep.add(new InsnNode(Opcodes.I2L));
                    rep.add(new LdcInsnNode(0xFFFFFFFFL));
                    rep.add(new InsnNode(Opcodes.LAND));
                    rep.add(new InsnNode(Opcodes.LOR));
                    rep.add(new InsnNode(Opcodes.LXOR));
                    mn.instructions.insertBefore(insn, rep);
                    mn.instructions.remove(insn);
                    count++;
                    continue;
                }

                Float fv = BytecodeUtil.getFloatConst(insn);
                if (fv != null && round == 1) {
                    int bits = Float.floatToRawIntBits(fv);
                    int slot = rng.nextInt(KEY_POOL_SIZE);
                    int k = kp.keys[slot];
                    InsnList rep = new InsnList();
                    rep.add(BytecodeUtil.pushInt(bits ^ k));
                    emitPoolLoad(rep, cn.name, kp.fieldName, slot);
                    rep.add(new InsnNode(Opcodes.IXOR));
                    rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false));
                    mn.instructions.insertBefore(insn, rep);
                    mn.instructions.remove(insn);
                    count++;
                    continue;
                }

                Double dv = BytecodeUtil.getDoubleConst(insn);
                if (dv != null && round == 1) {
                    long bits = Double.doubleToRawLongBits(dv);
                    int sHi = rng.nextInt(KEY_POOL_SIZE);
                    int sLo = (sHi + 5) % KEY_POOL_SIZE;
                    long mask = (((long) kp.keys[sHi]) << 32) | (kp.keys[sLo] & 0xFFFFFFFFL);
                    InsnList rep = new InsnList();
                    rep.add(new LdcInsnNode(bits ^ mask));
                    emitPoolLoad(rep, cn.name, kp.fieldName, sHi);
                    rep.add(new InsnNode(Opcodes.I2L));
                    rep.add(BytecodeUtil.pushInt(32));
                    rep.add(new InsnNode(Opcodes.LSHL));
                    emitPoolLoad(rep, cn.name, kp.fieldName, sLo);
                    rep.add(new InsnNode(Opcodes.I2L));
                    rep.add(new LdcInsnNode(0xFFFFFFFFL));
                    rep.add(new InsnNode(Opcodes.LAND));
                    rep.add(new InsnNode(Opcodes.LOR));
                    rep.add(new InsnNode(Opcodes.LXOR));
                    rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false));
                    mn.instructions.insertBefore(insn, rep);
                    mn.instructions.remove(insn);
                    count++;
                }
            }
        }
        return count;
    }

    private static void emitPoolLoad(InsnList il, String owner, String fieldName, int slot) {
        il.add(new FieldInsnNode(Opcodes.GETSTATIC, owner, fieldName, "[I"));
        il.add(BytecodeUtil.pushInt(slot));
        il.add(new InsnNode(Opcodes.IALOAD));
    }
}
