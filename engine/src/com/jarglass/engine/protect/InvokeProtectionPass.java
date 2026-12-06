package com.jarglass.engine.protect;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.lang.reflect.Modifier;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;

/**
 * {@code invokedynamic} call-hiding pass supporting {@code INVOKESTATIC}, {@code INVOKEVIRTUAL},
 * and {@code INVOKEINTERFACE}.
 * <p>
 * Each protected class gets:
 * <ul>
 *   <li>A collision-free obfuscated bootstrap method name from {@link NameGenerator} (no {@code $jg_bsm_*} prefix).</li>
 *   <li>One of 3 randomized string-decoding cipher variants with per-class random constants so no fixed BSM signature exists.</li>
 * </ul>
 */
public final class InvokeProtectionPass {
    private static final String BSM_DESC =
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;II)Ljava/lang/invoke/CallSite;";

    private InvokeProtectionPass() {}

    public static int obfuscateInvokesInClass(
            ClassNode cn,
            Map<String, ClassNode> classes,
            SecureRandom rng,
            NameGenerator names,
            boolean antiDecomp,
            Set<String> generatedHelpers) {

        String bsmName = names.nextMethodName(cn, BSM_DESC);
        int bsmMasterKey = rng.nextInt() | 1;
        int variant = rng.nextInt(3);
        int paramA = (rng.nextInt(127) | 1) + 16; // odd multiplier / rotate amount
        int paramB = (rng.nextInt(63) | 1);       // addend / xor salt
        int kOff1 = rng.nextInt(1024) + 17;
        int kOff2 = rng.nextInt(1024) + 1051;

        Handle bsmHandle = new Handle(Opcodes.H_INVOKESTATIC, cn.name, bsmName, BSM_DESC, false);
        int hidden = 0;

        for (MethodNode mn : cn.methods) {
            if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
            if (generatedHelpers.contains(cn.name + "." + mn.name)) continue;
            if (mn.instructions.size() > BytecodeUtil.MAX_METHOD_INSNS) continue;

            for (AbstractInsnNode insn : mn.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode mi)) continue;
                int op = mi.getOpcode();
                if (op != Opcodes.INVOKESTATIC && op != Opcodes.INVOKEVIRTUAL && op != Opcodes.INVOKEINTERFACE) {
                    continue;
                }
                if (mi.owner.startsWith("[")) continue;
                if (mi.name.startsWith("<")) continue;
                if (mi.owner.startsWith("java/lang/invoke/")) continue;
                if (generatedHelpers.contains(mi.owner + "." + mi.name)) continue;

                if (!isSafelyIndyAccessible(cn, mi, classes)) continue;

                int callKey = rng.nextInt();
                int kind = (op == Opcodes.INVOKESTATIC) ? 0 : 1; // findVirtual handles both virtual & interface calls
                String indyDesc = (op == Opcodes.INVOKESTATIC)
                        ? mi.desc
                        : "(L" + mi.owner + ";" + mi.desc.substring(1);

                String encOwner = encodeBsmStr(mi.owner.replace('/', '.'), bsmMasterKey ^ callKey, variant, paramA, paramB);
                String encName = encodeBsmStr(mi.name, (bsmMasterKey + kOff1) ^ callKey, variant, paramA, paramB);
                String encDesc = encodeBsmStr(mi.desc, (bsmMasterKey + kOff2) ^ callKey, variant, paramA, paramB);

                InvokeDynamicInsnNode indy = new InvokeDynamicInsnNode(
                        names.randomIdent(4 + rng.nextInt(3)), indyDesc, bsmHandle,
                        encOwner, encName, encDesc, kind, callKey);
                mn.instructions.insertBefore(mi, indy);
                mn.instructions.remove(mi);
                hidden++;
            }
        }

        if (hidden > 0) {
            MethodNode bsm = buildIndyBootstrap(bsmName, bsmMasterKey, kOff1, kOff2, variant, paramA, paramB, antiDecomp);
            cn.methods.add(bsm);
            generatedHelpers.add(cn.name + "." + bsmName);
        }
        return hidden;
    }

    private static boolean isSafelyIndyAccessible(ClassNode caller, MethodInsnNode mi, Map<String, ClassNode> classes) {
        if (mi.owner.equals(caller.name)) return true;
        ClassNode target = classes.get(mi.owner);
        if (target != null) {
            if ((target.access & Opcodes.ACC_PUBLIC) == 0) return false;
            for (MethodNode m : target.methods) {
                if (m.name.equals(mi.name) && m.desc.equals(mi.desc)) {
                    return (m.access & Opcodes.ACC_PUBLIC) != 0;
                }
            }
            return false;
        }
        if (mi.owner.startsWith("java/")) {
            try {
                Class<?> c = Class.forName(mi.owner.replace('/', '.'), false, InvokeProtectionPass.class.getClassLoader());
                if (!Modifier.isPublic(c.getModifiers())) return false;
                for (java.lang.reflect.Method m : c.getMethods()) {
                    if (m.getName().equals(mi.name) && Type.getMethodDescriptor(m).equals(mi.desc)) return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static String encodeBsmStr(String s, int key, int variant, int paramA, int paramB) {
        char[] c = s.toCharArray();
        int st = key;
        for (int i = 0; i < c.length; i++) {
            st = stepBsmState(st, i, variant, paramA, paramB);
            c[i] = (char) (c[i] ^ (st & 0xFFFF));
        }
        return new String(c);
    }

    private static int stepBsmState(int st, int j, int variant, int paramA, int paramB) {
        return switch (variant) {
            case 0 -> (st * paramA) ^ (j + paramB);
            case 1 -> Integer.rotateLeft(st, (paramA & 15) + 1) ^ (j * paramB + paramA);
            default -> ((st + paramA) ^ (st >>> 7)) + (j ^ paramB);
        };
    }

    private static MethodNode buildIndyBootstrap(
            String bsmName, int masterKey, int kOff1, int kOff2,
            int variant, int paramA, int paramB, boolean antiDecomp) {

        int access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        MethodNode mn = new MethodNode(access, bsmName, BSM_DESC, null, null);
        InsnList il = mn.instructions;

        // arr = new String[]{encOwner, encName, encDesc} -> local 8
        il.add(new InsnNode(Opcodes.ICONST_3));
        il.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/String"));
        il.add(new InsnNode(Opcodes.DUP)); il.add(new InsnNode(Opcodes.ICONST_0)); il.add(new VarInsnNode(Opcodes.ALOAD, 3)); il.add(new InsnNode(Opcodes.AASTORE));
        il.add(new InsnNode(Opcodes.DUP)); il.add(new InsnNode(Opcodes.ICONST_1)); il.add(new VarInsnNode(Opcodes.ALOAD, 4)); il.add(new InsnNode(Opcodes.AASTORE));
        il.add(new InsnNode(Opcodes.DUP)); il.add(new InsnNode(Opcodes.ICONST_2)); il.add(new VarInsnNode(Opcodes.ALOAD, 5)); il.add(new InsnNode(Opcodes.AASTORE));
        il.add(new VarInsnNode(Opcodes.ASTORE, 8));

        // keys = new int[]{masterKey ^ callKey, (masterKey + kOff1) ^ callKey, (masterKey + kOff2) ^ callKey} -> local 9
        il.add(new InsnNode(Opcodes.ICONST_3));
        il.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT));
        il.add(new InsnNode(Opcodes.DUP)); il.add(new InsnNode(Opcodes.ICONST_0)); il.add(BytecodeUtil.pushInt(masterKey)); il.add(new VarInsnNode(Opcodes.ILOAD, 7)); il.add(new InsnNode(Opcodes.IXOR)); il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new InsnNode(Opcodes.DUP)); il.add(new InsnNode(Opcodes.ICONST_1)); il.add(BytecodeUtil.pushInt(masterKey + kOff1)); il.add(new VarInsnNode(Opcodes.ILOAD, 7)); il.add(new InsnNode(Opcodes.IXOR)); il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new InsnNode(Opcodes.DUP)); il.add(new InsnNode(Opcodes.ICONST_2)); il.add(BytecodeUtil.pushInt(masterKey + kOff2)); il.add(new VarInsnNode(Opcodes.ILOAD, 7)); il.add(new InsnNode(Opcodes.IXOR)); il.add(new InsnNode(Opcodes.IASTORE));
        il.add(new VarInsnNode(Opcodes.ASTORE, 9));

        LabelNode outerLoop = new LabelNode();
        LabelNode outerEnd = new LabelNode();
        LabelNode innerLoop = new LabelNode();
        LabelNode innerEnd = new LabelNode();

        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 10));
        il.add(outerLoop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new InsnNode(Opcodes.ICONST_3));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, outerEnd));

        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new InsnNode(Opcodes.AALOAD));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "toCharArray", "()[C", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 11));

        il.add(new VarInsnNode(Opcodes.ALOAD, 9));
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new InsnNode(Opcodes.IALOAD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 12));

        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 13));
        il.add(innerLoop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 13));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new InsnNode(Opcodes.ARRAYLENGTH));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, innerEnd));

        // Variant-specific state step on local 12 (st) with local 13 (j)
        if (variant == 0) {
            il.add(new VarInsnNode(Opcodes.ILOAD, 12));
            il.add(BytecodeUtil.pushInt(paramA));
            il.add(new InsnNode(Opcodes.IMUL));
            il.add(new VarInsnNode(Opcodes.ILOAD, 13));
            il.add(BytecodeUtil.pushInt(paramB));
            il.add(new InsnNode(Opcodes.IADD));
            il.add(new InsnNode(Opcodes.IXOR));
            il.add(new VarInsnNode(Opcodes.ISTORE, 12));
        } else if (variant == 1) {
            il.add(new VarInsnNode(Opcodes.ILOAD, 12));
            il.add(BytecodeUtil.pushInt((paramA & 15) + 1));
            il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "rotateLeft", "(II)I", false));
            il.add(new VarInsnNode(Opcodes.ILOAD, 13));
            il.add(BytecodeUtil.pushInt(paramB));
            il.add(new InsnNode(Opcodes.IMUL));
            il.add(BytecodeUtil.pushInt(paramA));
            il.add(new InsnNode(Opcodes.IADD));
            il.add(new InsnNode(Opcodes.IXOR));
            il.add(new VarInsnNode(Opcodes.ISTORE, 12));
        } else {
            il.add(new VarInsnNode(Opcodes.ILOAD, 12));
            il.add(BytecodeUtil.pushInt(paramA));
            il.add(new InsnNode(Opcodes.IADD));
            il.add(new VarInsnNode(Opcodes.ILOAD, 12));
            il.add(BytecodeUtil.pushInt(7));
            il.add(new InsnNode(Opcodes.IUSHR));
            il.add(new InsnNode(Opcodes.IXOR));
            il.add(new VarInsnNode(Opcodes.ILOAD, 13));
            il.add(BytecodeUtil.pushInt(paramB));
            il.add(new InsnNode(Opcodes.IXOR));
            il.add(new InsnNode(Opcodes.IADD));
            il.add(new VarInsnNode(Opcodes.ISTORE, 12));
        }

        // c[j] = (char) (c[j] ^ (st & 0xFFFF))
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new VarInsnNode(Opcodes.ILOAD, 13));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new VarInsnNode(Opcodes.ILOAD, 13));
        il.add(new InsnNode(Opcodes.CALOAD));
        il.add(new VarInsnNode(Opcodes.ILOAD, 12));
        il.add(BytecodeUtil.pushInt(0xFFFF));
        il.add(new InsnNode(Opcodes.IAND));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new InsnNode(Opcodes.I2C));
        il.add(new InsnNode(Opcodes.CASTORE));

        il.add(new IincInsnNode(13, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, innerLoop));

        il.add(innerEnd);
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/String"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/String", "<init>", "([C)V", false));
        il.add(new InsnNode(Opcodes.AASTORE));

        il.add(new IincInsnNode(10, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, outerLoop));

        il.add(outerEnd);
        // owner = Class.forName(arr[0], false, lookup.lookupClass().getClassLoader()) -> 14
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new InsnNode(Opcodes.AALOAD));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "lookupClass", "()Ljava/lang/Class;", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Class", "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 14));

        // mt = MethodType.fromMethodDescriptorString(arr[2], cl) -> 15
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new InsnNode(Opcodes.ICONST_2));
        il.add(new InsnNode(Opcodes.AALOAD));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "lookupClass", "()Ljava/lang/Class;", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodType", "fromMethodDescriptorString", "(Ljava/lang/String;Ljava/lang/ClassLoader;)Ljava/lang/invoke/MethodType;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 15));

        LabelNode isVirtual = new LabelNode();
        LabelNode haveHandle = new LabelNode();
        il.add(new VarInsnNode(Opcodes.ILOAD, 6));
        il.add(new JumpInsnNode(Opcodes.IFNE, isVirtual));

        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 14));
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new InsnNode(Opcodes.AALOAD));
        il.add(new VarInsnNode(Opcodes.ALOAD, 15));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "findStatic",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", false));
        il.add(new JumpInsnNode(Opcodes.GOTO, haveHandle));

        il.add(isVirtual);
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 14));
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new InsnNode(Opcodes.AALOAD));
        il.add(new VarInsnNode(Opcodes.ALOAD, 15));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "findVirtual",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", false));

        il.add(haveHandle);
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "asType",
                "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 16));

        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/invoke/ConstantCallSite"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 16));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/invoke/ConstantCallSite", "<init>", "(Ljava/lang/invoke/MethodHandle;)V", false));
        il.add(new InsnNode(Opcodes.ARETURN));
        return mn;
    }
}
