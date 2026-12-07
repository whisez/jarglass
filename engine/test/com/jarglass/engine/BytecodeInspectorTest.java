package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for a real bug found and fixed in this project: several JVM access-flag bits are reused
 * with unrelated meanings depending on whether they describe a class, a field or a method (most notably
 * 0x0020 — ACC_SUPER on a class, set on nearly every class ever compiled, but ACC_SYNCHRONIZED on a
 * method). The first implementation did not separate these, so every class in the inspector was labelled
 * "synchronized". This builds tiny real classes with ASM (not decompiler text) and checks the access label
 * BytecodeInspector actually reports for each.
 */
class BytecodeInspectorTest {

    private static byte[] buildPlainClass() {
        ClassWriter cw = new ClassWriter(0);
        // ACC_PUBLIC | ACC_SUPER — exactly the bit pattern that triggered the bug (ACC_SUPER == ACC_SYNCHRONIZED's value)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "p/Plain", null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildClassWithSynchronizedMethodAndVolatileField() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "p/HasSync", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_VOLATILE, "flag", "Z", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNCHRONIZED, "doIt", "()V", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void ordinaryClass_isNeverMislabelledSynchronized() {
        BytecodeInspector.Report r = BytecodeInspector.inspect(buildPlainClass());
        assertFalse(r.access.contains("synchronized"),
                "a class carries ACC_SUPER (same bit value as ACC_SYNCHRONIZED on a method) — it must never show as \"synchronized\"");
        assertTrue(r.access.contains("public"));
        assertTrue(r.access.contains("class"));
    }

    @Test
    void synchronizedMethod_isLabelledSynchronized_fieldAccessBitsNeverLeakIntoIt() {
        BytecodeInspector.Report r = BytecodeInspector.inspect(buildClassWithSynchronizedMethodAndVolatileField());
        BytecodeInspector.MethodInfo m = r.methods.stream().filter(x -> x.name.equals("doIt")).findFirst().orElseThrow();
        assertTrue(m.access.contains("synchronized"), "an actually-synchronized method must say so");
        assertFalse(m.access.contains("volatile"), "ACC_VOLATILE's bit value (0x40, same as ACC_BRIDGE on a method) must never show up on a method");
    }

    @Test
    void volatileField_isLabelledVolatile_methodAccessBitsNeverLeakIntoIt() {
        BytecodeInspector.Report r = BytecodeInspector.inspect(buildClassWithSynchronizedMethodAndVolatileField());
        BytecodeInspector.FieldInfo f = r.fields.get(0);
        assertEquals("flag", f.name);
        assertTrue(f.access.contains("volatile"), "an actually-volatile field must say so");
        assertFalse(f.access.contains("bridge"), "ACC_BRIDGE's bit value (0x40, same as ACC_VOLATILE on a field) must never show up on a field");
        assertFalse(f.access.contains("synchronized"), "ACC_SYNCHRONIZED's bit value (0x20) must never show up on a field");
    }
}
