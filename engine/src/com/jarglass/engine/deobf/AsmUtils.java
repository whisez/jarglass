package com.jarglass.engine.deobf;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.*;

import java.util.Map;
import java.util.Set;

/** Shared ASM bytecode helpers and isolated in-memory ClassLoaders for the deobfuscation pipeline. */
public final class AsmUtils {
    private AsmUtils() {}

    /** Isolated ClassLoader for defining single synthetic shadow classes (pure JDK dependencies only). */
    public static final class MemClassLoader extends ClassLoader {
        public MemClassLoader(ClassLoader parent) {
            super(parent);
        }

        public Class<?> define(String binaryName, byte[] bytes) {
            return defineClass(binaryName, bytes, 0, bytes.length);
        }
    }

    /**
     * Isolated ClassLoader backed directly by the in-memory JAR entries map.
     * Used by Stage 1 ({@link ZkmKeySolver}) to load only the pure-JDK ZKM key provider / map classes
     * without writing temporary files or touching external Minecraft/mod dependencies.
     */
    public static final class MapClassLoader extends ClassLoader {
        private final Map<String, byte[]> entries;

        public MapClassLoader(Map<String, byte[]> entries, ClassLoader parent) {
            super(parent);
            this.entries = entries;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            String path = name.replace('.', '/') + ".class";
            byte[] data = entries.get(path);
            if (data == null) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, data, 0, data.length);
        }
    }

    public static AbstractInsnNode prevReal(AbstractInsnNode insn) {
        AbstractInsnNode cur = (insn == null) ? null : insn.getPrevious();
        while (cur != null && cur.getOpcode() < 0) {
            cur = cur.getPrevious();
        }
        return cur;
    }

    public static AbstractInsnNode nextReal(AbstractInsnNode insn) {
        AbstractInsnNode cur = (insn == null) ? null : insn.getNext();
        while (cur != null && cur.getOpcode() < 0) {
            cur = cur.getNext();
        }
        return cur;
    }

    public static MethodNode findMethod(ClassNode cn, String name, String desc) {
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals(name) && mn.desc.equals(desc)) {
                return mn;
            }
        }
        return null;
    }

    public static Integer getIntConst(AbstractInsnNode insn) {
        if (insn == null) return null;
        int op = insn.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (insn instanceof IntInsnNode ii && (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH)) return ii.operand;
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer iv) return iv;
        return null;
    }

    public static AbstractInsnNode pushIntInsn(int v) {
        if (v >= -1 && v <= 5) return new InsnNode(Opcodes.ICONST_0 + v);
        if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) return new IntInsnNode(Opcodes.BIPUSH, v);
        if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) return new IntInsnNode(Opcodes.SIPUSH, v);
        return new LdcInsnNode(v);
    }

    public static Long getLongConst(AbstractInsnNode insn) {
        if (insn == null) return null;
        int op = insn.getOpcode();
        if (op == Opcodes.LCONST_0) return 0L;
        if (op == Opcodes.LCONST_1) return 1L;
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Long lv) return lv;
        return null;
    }

    public static AbstractInsnNode pushLongInsn(long v) {
        if (v == 0L) return new InsnNode(Opcodes.LCONST_0);
        if (v == 1L) return new InsnNode(Opcodes.LCONST_1);
        return new LdcInsnNode(v);
    }

    public static AbstractInsnNode defaultValInsn(Type t) {
        return switch (t.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> new InsnNode(Opcodes.ICONST_0);
            case Type.LONG -> new InsnNode(Opcodes.LCONST_0);
            case Type.FLOAT -> new InsnNode(Opcodes.FCONST_0);
            case Type.DOUBLE -> new InsnNode(Opcodes.DCONST_0);
            default -> new InsnNode(Opcodes.ACONST_NULL);
        };
    }

    public static boolean hasJumpTargetBetween(AbstractInsnNode a, AbstractInsnNode b) {
        AbstractInsnNode c = a.getNext();
        while (c != null && c != b) {
            if (c instanceof LabelNode) return true;
            c = c.getNext();
        }
        return false;
    }

    public static boolean hasLdcString(MethodNode mn, String val) {
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof LdcInsnNode l && val.equals(l.cst)) return true;
        }
        return false;
    }

    public static boolean hasLdcPrefix(MethodNode mn, String prefix) {
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof LdcInsnNode l && l.cst instanceof String s && s.startsWith(prefix)) return true;
        }
        return false;
    }

    public static boolean hasSwitchInsn(MethodNode mn) {
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof TableSwitchInsnNode || i instanceof LookupSwitchInsnNode) return true;
        }
        return false;
    }

    public static boolean hasPrimitiveClassField(MethodNode mn) {
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof FieldInsnNode f && f.name.equals("TYPE") && f.owner.startsWith("java/lang/")) return true;
        }
        return false;
    }

    /**
     * Whether {@code owner} is a safe API surface for ZKM Shadow-class decrypt/xor helper bytecode
     * to reference. This gates code that is NOT run through the fully sandboxed {@code Emulator}
     * (step-limited, no file/network/reflection) but instead copied into a synthetic class and
     * executed for real via {@link MemClassLoader} — so unlike the Emulator, a hole here is a real
     * sandbox escape, not just a wrong constant-folding decision.
     * <p>
     * The obvious trap is a blanket {@code owner.startsWith("java/lang/")}: that string prefix also
     * matches {@code java/lang/Runtime}, {@code java/lang/ProcessBuilder}, {@code java/lang/reflect/*}
     * and {@code java/lang/invoke/*} — real sandbox-escape primitives that a maliciously crafted
     * "decrypt helper" (one that merely matches the narrow descriptor+string-literal signature used
     * to identify these methods) could call to do arbitrary damage the moment someone decompiles a
     * hostile jar. Those are denied explicitly, ahead of the broader {@code java/lang/} allowance.
     */
    public static boolean isAllowedZkmOwner(String owner, String selfInternalName) {
        return isAllowedZkmOwner(owner, java.util.Set.of(selfInternalName));
    }

    /** As above, but trusting a whole SET of self-referential owners at once (see {@link #isMethodBodySafeToExecute(MethodNode, Set)}). */
    public static boolean isAllowedZkmOwner(String owner, Set<String> trustedOwners) {
        if (trustedOwners.contains(owner)) return true;
        if (owner.startsWith("[")) return true;
        if (isDangerousJavaLangOwner(owner)) return false;
        if (owner.startsWith("java/lang/")) return true;
        if (owner.startsWith("javax/crypto/")) return true;
        if (owner.startsWith("java/security/")) return true;
        if (owner.equals("java/util/HashMap") || owner.equals("java/util/Map")) return true;
        return false;
    }

    private static boolean isDangerousJavaLangOwner(String owner) {
        // Thread/ThreadGroup are NOT included here: Thread.currentThread()/getStackTrace() is a
        // legitimate, common need (stack-trace-keyed decryptors key their cipher on the caller) —
        // isMethodBodySafeToExecute() denies constructing a NEW Thread/ThreadGroup specifically
        // instead, which is the actually dangerous operation (background/unsupervised execution).
        return owner.equals("java/lang/Runtime") || owner.equals("java/lang/ProcessBuilder")
                || owner.equals("java/lang/Process") || owner.equals("java/lang/ProcessHandle")
                || owner.equals("java/lang/ClassLoader") || owner.equals("java/lang/Module")
                || owner.equals("java/lang/ModuleLayer") || owner.equals("java/lang/SecurityManager")
                || owner.equals("java/lang/Runtime$Version")
                || owner.startsWith("java/lang/reflect/") || owner.startsWith("java/lang/invoke/")
                || owner.startsWith("java/lang/instrument/") || owner.startsWith("java/lang/module/")
                || owner.startsWith("java/lang/management/");
    }

    /**
     * Strict "is every instruction in this method body safe to really execute" check — used right
     * before a ZKM Shadow helper method (DES/XOR decrypt, object-array init, UTF-8 decode) is copied
     * into the loadable shadow class in {@link com.jarglass.engine.deobf.ZkmTransformer}. Unlike
     * {@code isAllowedZkmOwner} alone (which only gates individual owners as callers already check
     * them), this rejects the method outright if it contains ANY reference outside the allowlist, or
     * an {@code invokedynamic} (an arbitrary bootstrap-method call), with no truncation / partial
     * acceptance: a real ZKM-generated decrypt helper never needs anything this rejects, so any
     * method that does is either not actually one of these helpers or has been tampered with.
     */
    public static boolean isMethodBodySafeToExecute(MethodNode mn, String selfInternalName) {
        return isMethodBodySafeToExecute(mn, java.util.Set.of(selfInternalName));
    }

    /** As above, but trusting a whole SET of self-referential owners (e.g. ZkmKeySolver's provider/iface/mapHolder triad, which legitimately reference each other). */
    public static boolean isMethodBodySafeToExecute(MethodNode mn, Set<String> trustedOwners) {
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof InvokeDynamicInsnNode) return false;
            if (insn instanceof MethodInsnNode mi && !isAllowedZkmOwner(mi.owner, trustedOwners)) return false;
            if (insn instanceof FieldInsnNode fi && !isAllowedZkmOwner(fi.owner, trustedOwners)) return false;
            if (insn instanceof TypeInsnNode ti) {
                if (ti.getOpcode() == Opcodes.NEW && (ti.desc.equals("java/lang/Thread") || ti.desc.equals("java/lang/ThreadGroup"))) {
                    return false; // read-only Thread introspection is allowed; spawning a new one is not
                }
                if (!isAllowedZkmOwner(ti.desc, trustedOwners)) return false;
            }
            if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type t && t.getSort() == Type.OBJECT
                    && !isAllowedZkmOwner(t.getInternalName(), trustedOwners)) return false;
            if (insn instanceof MultiANewArrayInsnNode man) {
                Type elem = Type.getType(man.desc);
                while (elem.getSort() == Type.ARRAY) elem = elem.getElementType();
                if (elem.getSort() == Type.OBJECT && !isAllowedZkmOwner(elem.getInternalName(), trustedOwners)) return false;
            }
        }
        return true;
    }

    public static boolean isZkmFieldDesc(String desc) {
        return desc.equals("J") || desc.equals("[J") || desc.equals("[Ljava/lang/Integer;")
                || desc.equals("[Ljava/lang/Long;")
                || desc.equals("Ljava/util/Map;") || desc.equals("[Ljava/lang/Object;")
                || desc.equals("[Ljava/lang/String;") || desc.equals("Ljava/lang/String;")
                || desc.equals("I") || desc.equals("Z");
    }

    public static MethodNode remapMethod(MethodNode src, String oldOwner, SimpleRemapper remapper) {
        ClassNode tmpIn = new ClassNode();
        tmpIn.version = Opcodes.V17;
        tmpIn.name = oldOwner;
        tmpIn.superName = "java/lang/Object";
        tmpIn.methods.add(src);

        ClassNode tmpOut = new ClassNode();
        ClassRemapper cr = new ClassRemapper(tmpOut, remapper);
        tmpIn.accept(cr);
        return tmpOut.methods.get(0);
    }

    /**
     * Exact net operand stack slot delta for a bytecode instruction.
     * Returns {@link Integer#MIN_VALUE} for unknown or control-flow-altering opcodes.
     */
    public static int stackDelta(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op == Opcodes.NOP || op == Opcodes.SWAP || op == Opcodes.IINC) return 0;
        if (op >= Opcodes.ACONST_NULL && op <= Opcodes.SIPUSH) {
            return (op == Opcodes.LCONST_0 || op == Opcodes.LCONST_1
                    || op == Opcodes.DCONST_0 || op == Opcodes.DCONST_1) ? 2 : 1;
        }
        if (insn instanceof LdcInsnNode ldc) {
            return (ldc.cst instanceof Long || ldc.cst instanceof Double) ? 2 : 1;
        }
        if (op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) {
            return (op == Opcodes.LLOAD || op == Opcodes.DLOAD) ? 2 : 1;
        }
        if (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE) {
            return (op == Opcodes.LSTORE || op == Opcodes.DSTORE) ? -2 : -1;
        }
        if (op == Opcodes.POP) return -1;
        if (op == Opcodes.POP2) return -2;
        if (op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2) return 1;
        if (op == Opcodes.DUP2 || op == Opcodes.DUP2_X1 || op == Opcodes.DUP2_X2) return 2;
        if (op == Opcodes.NEW) return 1;
        if (op == Opcodes.NEWARRAY || op == Opcodes.ANEWARRAY || op == Opcodes.ARRAYLENGTH
                || op == Opcodes.CHECKCAST || op == Opcodes.INSTANCEOF || op == Opcodes.INEG || op == Opcodes.FNEG
                || op == Opcodes.LNEG || op == Opcodes.DNEG || op == Opcodes.I2B || op == Opcodes.I2C || op == Opcodes.I2S
                || op == Opcodes.I2F || op == Opcodes.F2I || op == Opcodes.L2D || op == Opcodes.D2L) return 0;
        if (op == Opcodes.I2L || op == Opcodes.I2D || op == Opcodes.F2L || op == Opcodes.F2D) return 1;
        if (op == Opcodes.L2I || op == Opcodes.L2F || op == Opcodes.D2I || op == Opcodes.D2F) return -1;
        if (op == Opcodes.IALOAD || op == Opcodes.FALOAD || op == Opcodes.AALOAD || op == Opcodes.BALOAD
                || op == Opcodes.CALOAD || op == Opcodes.SALOAD) return -1;
        if (op == Opcodes.LALOAD || op == Opcodes.DALOAD) return 0;
        if (op == Opcodes.IASTORE || op == Opcodes.FASTORE || op == Opcodes.AASTORE || op == Opcodes.BASTORE
                || op == Opcodes.CASTORE || op == Opcodes.SASTORE) return -3;
        if (op == Opcodes.LASTORE || op == Opcodes.DASTORE) return -4;
        if (op == Opcodes.IADD || op == Opcodes.ISUB || op == Opcodes.IMUL || op == Opcodes.IDIV || op == Opcodes.IREM
                || op == Opcodes.ISHL || op == Opcodes.ISHR || op == Opcodes.IUSHR || op == Opcodes.IAND || op == Opcodes.IOR || op == Opcodes.IXOR
                || op == Opcodes.FADD || op == Opcodes.FSUB || op == Opcodes.FMUL || op == Opcodes.FDIV || op == Opcodes.FREM
                || op == Opcodes.FCMPL || op == Opcodes.FCMPG) return -1;
        if (op == Opcodes.LADD || op == Opcodes.LSUB || op == Opcodes.LMUL || op == Opcodes.LDIV || op == Opcodes.LREM
                || op == Opcodes.LAND || op == Opcodes.LOR || op == Opcodes.LXOR
                || op == Opcodes.DADD || op == Opcodes.DSUB || op == Opcodes.DMUL || op == Opcodes.DDIV || op == Opcodes.DREM) return -2;
        if (op == Opcodes.LSHL || op == Opcodes.LSHR || op == Opcodes.LUSHR) return -1;
        if (op == Opcodes.LCMP || op == Opcodes.DCMPL || op == Opcodes.DCMPG) return -3;
        if (insn instanceof FieldInsnNode fi) {
            int sz = (fi.desc.equals("J") || fi.desc.equals("D")) ? 2 : 1;
            return switch (op) {
                case Opcodes.GETSTATIC -> sz;
                case Opcodes.PUTSTATIC -> -sz;
                case Opcodes.GETFIELD -> sz - 1;
                case Opcodes.PUTFIELD -> -sz - 1;
                default -> Integer.MIN_VALUE;
            };
        }
        if (insn instanceof MethodInsnNode mi) {
            int argsAndRet = Type.getArgumentsAndReturnSizes(mi.desc);
            int argSlots = (argsAndRet >> 2) - (op == Opcodes.INVOKESTATIC ? 1 : 0);
            int retSlots = argsAndRet & 3;
            return retSlots - argSlots;
        }
        if (insn instanceof InvokeDynamicInsnNode indy) {
            int argsAndRet = Type.getArgumentsAndReturnSizes(indy.desc);
            int argSlots = (argsAndRet >> 2) - 1;
            int retSlots = argsAndRet & 3;
            return retSlots - argSlots;
        }
        return Integer.MIN_VALUE;
    }
}
