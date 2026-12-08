package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression/behaviour tests for {@link Devirt}, the devirtualizer for Radon's VM ("me.itzsomebody.vm"):
 * it reads the gzipped "radon.vm" resource as a stream of abstract VM instructions and translates a
 * virtualized method's {@code new VM(new VMContext(...)).execute()} body back into plain JVM bytecode.
 * Everything here is hand-built, minimal "fixture" bytecode (not a real Radon-protected jar): a VM class
 * carrying just enough of a handler table for {@link Devirt} to recognise it, and a tiny VM program
 * (push 5; push 3; add; return) encoded in {@code Devirt}'s own binary instruction format.
 */
class DevirtTest {

    private static final int HANDLER_COUNT = 44; // Devirt requires >= 40 distinct opcode -> handler-class entries

    private static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(Opcodes.ICONST_0 + v);
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) mv.visitIntInsn(Opcodes.BIPUSH, v);
        else mv.visitIntInsn(Opcodes.SIPUSH, v);
    }

    /**
     * {@code p/vm/VM}'s {@code <clinit>}: {@code HANDLERS[i] = new <HandlerClass>();} for every opcode,
     * the exact pattern {@link Devirt} scans for to build its opcode -> handler-name table. Opcode 0 maps
     * to "IntPush", 1 to "Add", 2 to "Kill" (used by the test program below); opcode 3 is "StaticCall",
     * required by Devirt's own sanity check that this really is a Radon VM class; the rest are filler.
     */
    private static byte[] buildVmClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "p/vm/VM", null, "java/lang/Object", null);
        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        pushInt(clinit, HANDLER_COUNT);
        clinit.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        clinit.visitVarInsn(Opcodes.ASTORE, 0);
        for (int i = 0; i < HANDLER_COUNT; i++) {
            String handlerName = switch (i) {
                case 0 -> "IntPush";
                case 1 -> "Add";
                case 2 -> "Kill";
                case 3 -> "StaticCall";
                default -> "Filler";
            };
            String handlerType = "p/vm/h/" + handlerName;
            clinit.visitVarInsn(Opcodes.ALOAD, 0);
            pushInt(clinit, i);
            clinit.visitTypeInsn(Opcodes.NEW, handlerType);
            clinit.visitInsn(Opcodes.DUP);
            clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, handlerType, "<init>", "()V", false);
            clinit.visitInsn(Opcodes.AASTORE);
        }
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /**
     * A virtualized call site: {@code new VM(new VMContext(maxStack, registers, offset)).execute()}, the
     * exact shape {@link Devirt} looks for. {@code offset} selects which program in the "radon.vm"
     * resource holds the method's real code.
     */
    private static byte[] buildHolderClass(String className, int offset) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, className, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()I", null, null);
        mv.visitCode();
        mv.visitTypeInsn(Opcodes.NEW, "p/vm/VM");
        mv.visitInsn(Opcodes.DUP);
        mv.visitTypeInsn(Opcodes.NEW, "p/vm/VMContext");
        mv.visitInsn(Opcodes.DUP);
        pushInt(mv, 4);      // maxStack
        pushInt(mv, 2);      // registers
        pushInt(mv, offset); // offset into the radon.vm program table
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "p/vm/VMContext", "<init>", "(III)V", false);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "p/vm/VM", "<init>", "(Lp/vm/VMContext;)V", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "p/vm/VM", "execute", "()Ljava/lang/Object;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** One VM program (offset 0): {@code IntPush 5; IntPush 3; Add; Kill} ("return 5 + 3"). */
    private static byte[] buildRadonVmResource() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos); DataOutputStream dos = new DataOutputStream(gz)) {
            dos.writeShort(1);  // one program
            dos.writeInt(4);    // 4 instructions
            dos.writeByte(0); dos.writeByte(1); dos.writeByte(0); dos.writeInt(5); // IntPush 5
            dos.writeByte(0); dos.writeByte(1); dos.writeByte(0); dos.writeInt(3); // IntPush 3
            dos.writeByte(1); dos.writeByte(0); // Add
            dos.writeByte(2); dos.writeByte(0); // Kill
        }
        return baos.toByteArray();
    }

    private static Object invokeStatic(String binaryName, byte[] bytes, String method) throws Exception {
        ClassLoader loader = new ClassLoader(DevirtTest.class.getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals(binaryName)) return defineClass(name, bytes, 0, bytes.length);
                throw new ClassNotFoundException(name);
            }
        };
        Class<?> cls = loader.loadClass(binaryName);
        Method m = cls.getMethod(method);
        return m.invoke(null);
    }

    @Test
    void simpleVmProgram_constPushAddReturn_isTranslatedAndRunsCorrectly() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("radon.vm", buildRadonVmResource());
        entries.put("p/vm/VM.class", buildVmClass());
        entries.put("p/Holder.class", buildHolderClass("p/Holder", 0));
        Devirt.Stats stats = new Devirt.Stats();

        Devirt.apply(entries, stats);

        assertEquals(1, stats.methods, "the one virtualized method must have been translated");
        assertEquals(0, stats.failed, "nothing should have failed translation in this simple program");
        byte[] rewritten = entries.get("p/Holder.class");
        assertNotNull(rewritten);
        Object result = invokeStatic("p.Holder", rewritten, "run");
        assertEquals(8, result, "the translated real JVM bytecode must actually compute 5 + 3 == 8 at runtime");
    }

    @Test
    void methodWhoseOffsetHasNoMatchingProgram_isLeftCompletelyUnchanged() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("radon.vm", buildRadonVmResource());
        entries.put("p/vm/VM.class", buildVmClass());
        byte[] original = buildHolderClass("p/HolderBad", 99); // no program at offset 99 (only offset 0 exists)
        entries.put("p/HolderBad.class", original);
        Devirt.Stats stats = new Devirt.Stats();

        Devirt.apply(entries, stats);

        assertEquals(0, stats.methods, "a method whose VM offset cannot be resolved must never be reported as translated");
        assertEquals(1, stats.failed);
        assertArrayEquals(original, entries.get("p/HolderBad.class"),
                "when translation is impossible, the original bytecode must be left exactly as it was, not partially rewritten");
    }
}
