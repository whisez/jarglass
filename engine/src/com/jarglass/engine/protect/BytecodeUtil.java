package com.jarglass.engine.protect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Shared ASM bytecode utilities for the JarGlass protection passes.
 */
final class BytecodeUtil {
    static final int MAX_METHOD_INSNS = 5500;

    private BytecodeUtil() {}

    static boolean isEligibleClass(ClassNode cn) {
        if ((cn.access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ANNOTATION)) != 0) return false;
        return cn.version >= Opcodes.V1_7;
    }

    static MethodNode getOrCreateClinit(ClassNode cn) {
        for (MethodNode m : cn.methods) {
            if (m.name.equals("<clinit>") && m.desc.equals("()V")) return m;
        }
        MethodNode clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.instructions.add(new InsnNode(Opcodes.RETURN));
        cn.methods.add(clinit);
        return clinit;
    }

    static void prependToClinit(ClassNode cn, InsnList prefix) {
        MethodNode clinit = getOrCreateClinit(cn);
        clinit.instructions.insert(prefix);
    }

    static int computeMaxLocal(MethodNode mn) {
        int max = (Type.getArgumentsAndReturnSizes(mn.desc) >> 2);
        if ((mn.access & Opcodes.ACC_STATIC) != 0) {
            max = Math.max(0, max - 1);
        }
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof VarInsnNode vi) {
                int sz = (vi.getOpcode() == Opcodes.LLOAD || vi.getOpcode() == Opcodes.DLOAD
                        || vi.getOpcode() == Opcodes.LSTORE || vi.getOpcode() == Opcodes.DSTORE) ? 2 : 1;
                max = Math.max(max, vi.var + sz);
            } else if (i instanceof IincInsnNode ii) {
                max = Math.max(max, ii.var + 1);
            }
        }
        return max;
    }

    static String findManifestMainClass(Map<String, byte[]> resources) {
        for (Map.Entry<String, byte[]> e : resources.entrySet()) {
            if (e.getKey().equalsIgnoreCase("META-INF/MANIFEST.MF")) {
                String txt = new String(e.getValue(), StandardCharsets.UTF_8);
                for (String line : txt.split("\\r?\\n")) {
                    if (line.regionMatches(true, 0, "Main-Class:", 0, 11)) {
                        return line.substring(11).trim().replace('.', '/');
                    }
                }
            }
        }
        return null;
    }

    static boolean hasMainMethod(ClassNode cn) {
        for (MethodNode m : cn.methods) {
            if ((m.access & Opcodes.ACC_PUBLIC) != 0 && (m.access & Opcodes.ACC_STATIC) != 0
                    && m.name.equals("main") && m.desc.equals("([Ljava/lang/String;)V")) {
                return true;
            }
        }
        return false;
    }

    static Frame<BasicValue>[] analyzeSafe(String owner, MethodNode mn) {
        try {
            return new Analyzer<>(new BasicInterpreter()).analyze(owner, mn);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Integer getIntConst(AbstractInsnNode insn) {
        if (insn == null) return null;
        int op = insn.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (insn instanceof IntInsnNode ii && (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH)) return ii.operand;
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer iv) return iv;
        return null;
    }

    static Long getLongConst(AbstractInsnNode insn) {
        if (insn == null) return null;
        int op = insn.getOpcode();
        if (op == Opcodes.LCONST_0) return 0L;
        if (op == Opcodes.LCONST_1) return 1L;
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Long lv) return lv;
        return null;
    }

    static Float getFloatConst(AbstractInsnNode insn) {
        if (insn == null) return null;
        int op = insn.getOpcode();
        if (op == Opcodes.FCONST_0) return 0.0f;
        if (op == Opcodes.FCONST_1) return 1.0f;
        if (op == Opcodes.FCONST_2) return 2.0f;
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Float fv) return fv;
        return null;
    }

    static Double getDoubleConst(AbstractInsnNode insn) {
        if (insn == null) return null;
        int op = insn.getOpcode();
        if (op == Opcodes.DCONST_0) return 0.0d;
        if (op == Opcodes.DCONST_1) return 1.0d;
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Double dv) return dv;
        return null;
    }

    static AbstractInsnNode pushInt(int v) {
        if (v >= -1 && v <= 5) return new InsnNode(Opcodes.ICONST_0 + v);
        if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) return new IntInsnNode(Opcodes.BIPUSH, v);
        if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) return new IntInsnNode(Opcodes.SIPUSH, v);
        return new LdcInsnNode(v);
    }
}
