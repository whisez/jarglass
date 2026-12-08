package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression/behaviour tests for {@link FlowClean}: ZKM/Zelix-style flow cleanup run before decompilation
 * (fake exception handlers, opaque "protector flag" predicates) and, after string/number decryption,
 * cleanup of what decryption left behind (dead protector helpers, write-only pool fields). Every test
 * builds small, real, hand-written bytecode and checks that: (a) genuinely meaningful code and behaviour
 * survive untouched, and (b) the specific known-fake pattern is actually gone from the rewritten bytecode
 * — not merely that {@code apply}/{@code strip} returned without throwing.
 */
class FlowCleanTest {

    private static ClassNode parse(byte[] bytes) {
        ClassNode cn = new ClassNode();
        new ClassReader(bytes).accept(cn, ClassReader.SKIP_FRAMES);
        return cn;
    }

    private static MethodNode find(ClassNode cn, String name) {
        return cn.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    private static Object invokeStatic(String binaryName, byte[] bytes, String method, Class<?>... paramTypes) throws Exception {
        // FlowClean.write() deliberately emits with ClassWriter.COMPUTE_MAXS only, never COMPUTE_FRAMES: its
        // output is fed to decompilers (which read raw bytecode and never run a verifier), not loaded by a
        // JVM, so a dead-code cut that inserts a fresh GOTO can legitimately leave no StackMapTable entry for
        // it (see Deobf.java's "frames are not needed by decompilers" comment on the same design choice).
        // This test, unlike the real pipeline, *does* classload the result to prove behaviour is unchanged,
        // so it must re-frame first — exactly what any other real JVM-loading consumer would also have to do.
        ClassWriter reframe = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        new ClassReader(bytes).accept(reframe, ClassReader.SKIP_FRAMES);
        byte[] loadable = reframe.toByteArray();
        ClassLoader loader = new ClassLoader(FlowCleanTest.class.getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals(binaryName)) return defineClass(name, loadable, 0, loadable.length);
                throw new ClassNotFoundException(name);
            }
        };
        Class<?> cls = loader.loadClass(binaryName);
        Method m = cls.getMethod(method, paramTypes);
        return m.invoke(null);
    }

    private static boolean hasOpcode(MethodNode m, int opcode) {
        for (AbstractInsnNode in : m.instructions) if (in.getOpcode() == opcode) return true;
        return false;
    }

    // ------------------------------------------------------------------ pass 1: fake "catch (X e) { throw e; }" handler

    /**
     * {@code try { return 1; } catch (RuntimeException e) { throw e; }}, with the handler written at the
     * bytecode level as a direct, no-op rethrow (exception stays on the stack: {@code ATHROW} right at the
     * handler entry, the exact shape {@link FlowClean} looks for).
     */
    private static byte[] buildFakeHandlerClass() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "p/Thrower", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m", "()I", null, null);
        mv.visitCode();
        Label tryStart = new Label(), tryEnd = new Label(), handler = new Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/RuntimeException");
        mv.visitLabel(tryStart);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(tryEnd);
        mv.visitLabel(handler);
        mv.visitInsn(Opcodes.ATHROW); // catch (RuntimeException e) { throw e; } with e left on the stack
        mv.visitMaxs(4, 4);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void fakeRethrowHandler_isRemoved_andRealBehaviourIsUnchanged() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("p/Thrower.class", buildFakeHandlerClass());
        FlowClean.Stats stats = new FlowClean.Stats();

        FlowClean.apply(entries, stats);

        assertTrue(stats.fakeHandlers >= 1, "the no-op rethrow handler must be recognised as fake");
        byte[] rewritten = entries.get("p/Thrower.class");
        ClassNode cn = parse(rewritten);
        MethodNode m = find(cn, "m");
        assertTrue(m.tryCatchBlocks.isEmpty(), "the fake try/catch entry must be gone from the exception table");
        assertEquals(1, invokeStatic("p.Thrower", rewritten, "m"), "removing a handler that only rethrows must not change real behaviour");
    }

    // ------------------------------------------------------------------ pass 1: opaque protector-flag predicate

    /**
     * Five methods reading a never-written static array field (the protector's global "flag", always {@code
     * null} at runtime) into a local and testing it for null — the pattern {@link FlowClean} needs to see
     * repeated several times before it will treat the field as the protector's flag and fold the test.
     */
    private static byte[] buildOpaqueFlagClass() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "p/FlagHolder", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_STATIC, "a", "[Ljava/lang/String;", null, null).visitEnd();
        for (int i = 0; i < 5; i++) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "use" + i, "()Z", null, null);
            mv.visitCode();
            mv.visitFieldInsn(Opcodes.GETSTATIC, "p/FlagHolder", "a", "[Ljava/lang/String;");
            mv.visitVarInsn(Opcodes.ASTORE, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            Label notNull = new Label();
            mv.visitJumpInsn(Opcodes.IFNONNULL, notNull);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitInsn(Opcodes.IRETURN);
            mv.visitLabel(notNull);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IRETURN);
            mv.visitMaxs(4, 4);
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void opaqueFlagPredicate_isFolded_fieldReadAndBranchDisappearFromBytecode() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("p/FlagHolder.class", buildOpaqueFlagClass());
        FlowClean.Stats stats = new FlowClean.Stats();

        FlowClean.apply(entries, stats);

        assertTrue(stats.opaque >= 5, "every one of the 5 call sites testing the always-unset flag must be folded");
        byte[] rewritten = entries.get("p/FlagHolder.class");
        ClassNode cn = parse(rewritten);
        for (int i = 0; i < 5; i++) {
            MethodNode m = find(cn, "use" + i);
            assertFalse(hasOpcode(m, Opcodes.GETSTATIC), "use" + i + "(): the dead field read itself must be gone, not just the branch");
            assertFalse(hasOpcode(m, Opcodes.IFNONNULL), "use" + i + "(): the opaque predicate's conditional jump must be gone");
            assertEquals(false, invokeStatic("p.FlagHolder", rewritten, "use" + i),
                    "use" + i + "(): folding to the field's real (always-null) value must keep returning the correct result");
        }
    }

    // ------------------------------------------------------------------ pass 2: cleanup after decryption

    /**
     * A private static identity helper that decryption left with no caller (a typical protector helper),
     * and a private static pool field written by {@code <clinit>} but never read by anything — both must be
     * stripped, while an ordinary, still-used method is left alone.
     */
    private static byte[] buildStripCandidateClass() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "p/Leftover", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "pool", "[Ljava/lang/String;", null, null).visitEnd();

        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitInsn(Opcodes.ICONST_2);
        clinit.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        clinit.visitInsn(Opcodes.DUP);
        clinit.visitInsn(Opcodes.ICONST_0);
        clinit.visitLdcInsn("x");
        clinit.visitInsn(Opcodes.AASTORE);
        clinit.visitInsn(Opcodes.DUP);
        clinit.visitInsn(Opcodes.ICONST_1);
        clinit.visitLdcInsn("y");
        clinit.visitInsn(Opcodes.AASTORE);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, "p/Leftover", "pool", "[Ljava/lang/String;");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(4, 0);
        clinit.visitEnd();

        // a never-called, private static, pure identity helper: a typical protector helper left over after decryption
        MethodVisitor id = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "id", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        id.visitCode();
        id.visitVarInsn(Opcodes.ALOAD, 0);
        id.visitInsn(Opcodes.ARETURN);
        id.visitMaxs(1, 1);
        id.visitEnd();

        // ordinary, still-meaningful code: must never be touched
        MethodVisitor ok = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "ok", "()I", null, null);
        ok.visitCode();
        ok.visitIntInsn(Opcodes.BIPUSH, 42);
        ok.visitInsn(Opcodes.IRETURN);
        ok.visitMaxs(1, 0);
        ok.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void strip_removesDeadProtectorHelperAndWriteOnlyPoolField_butKeepsRealCodeWorking() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("p/Leftover.class", buildStripCandidateClass());
        FlowClean.Stats stats = new FlowClean.Stats();

        FlowClean.strip(entries, stats);

        assertTrue(stats.methodsRemoved >= 1, "the never-called identity helper must be removed");
        assertTrue(stats.fieldsRemoved >= 1, "the write-only pool field must be removed");
        byte[] rewritten = entries.get("p/Leftover.class");
        ClassNode cn = parse(rewritten);
        assertTrue(cn.methods.stream().noneMatch(m -> m.name.equals("id")), "the dead helper must actually be gone from the class");
        assertTrue(cn.fields.stream().noneMatch((FieldNode f) -> f.name.equals("pool")), "the dead pool field must actually be gone from the class");
        assertEquals(42, invokeStatic("p.Leftover", rewritten, "ok"), "real, still-used code must keep working exactly as before");
    }
}
