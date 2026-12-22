package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.ClassNode;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Hangi sınıfın decompiler'lara verilebileceğine karar veren kapı. */
class ClassGuardTest {
    @Test
    void damagedClasses_getAReason_neverAnException() {
        byte[] good = RawZip.type("p/A", "metin");
        assertNull(ClassGuard.problem(good));
        assertSame(good, ClassGuard.readable(good));
        assertEquals("dosya boş", ClassGuard.problem(new byte[0]));
        assertEquals("sınıf dosyası değil", ClassGuard.problem("class A {}....".getBytes()));
        assertEquals("dosya yarım ya da bozuk", ClassGuard.problem(Arrays.copyOf(good, good.length * 6 / 10)));
        Random r = new Random(1);
        for (int i = 0; i < 5000; i++) {
            byte[] b = good.clone();
            for (int k = 0; k < 3; k++) b[4 + r.nextInt(b.length - 4)] = (byte) r.nextInt();
            byte[] use = ClassGuard.readable(ClassGuard.knownVersion(b));
            ClassGuard.nameOf(b);
            if (use == null) assertNotNull(ClassGuard.problem(ClassGuard.knownVersion(b)));
            else new ClassReader(use).accept(new ClassNode(), 0); // kabul edilen gerçekten okunur
        }
    }

    @Test
    void deeplyNestedData_doesNotOverflowTheEngine() throws Exception {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "p/Derin", null, "java/lang/Object", null);
        AnnotationVisitor a = cw.visitAnnotation("Lp/X;", true);
        for (int i = 0; i < 200_000; i++) {
            AnnotationVisitor in = a.visitArray("v");
            a.visitEnd();
            a = in;
        }
        a.visitEnd();
        cw.visitEnd();
        byte[] b = cw.toByteArray();
        String[] why = new String[1];
        Thread t = new Thread(null, () -> why[0] = ClassGuard.problem(b) + "|" + ClassScan.of(b).valid, "kucuk-yigin", 256 << 10);
        t.start();
        t.join();
        assertTrue(why[0] != null && why[0].endsWith("|false") && !why[0].startsWith("null"), why[0]);
    }

    @Test
    void damagedDebugData_isDropped_theCodeStays() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "p/D", null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "f", "(I)I", null, null);
        Label s = new Label(), e = new Label();
        m.visitCode();
        m.visitLabel(s);
        m.visitVarInsn(Opcodes.ILOAD, 0);
        m.visitInsn(Opcodes.IRETURN);
        m.visitLabel(e);
        m.visitLocalVariable("deger", "I", null, s, e, 0);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        byte[] b = cw.toByteArray();
        // LocalVariableTable: attribute sonundaki kayıt = start, length, name, desc, index; adı olmayan sabite yolla
        int at = -1;
        for (int i = b.length - 12; i > 0 && at < 0; i--) if (b[i] == 0 && b[i + 1] == 1 && b[i + 2] == 0 && b[i + 3] == 0 && b[i + 4] == 0 && b[i + 5] == 2) at = i + 6;
        assertTrue(at > 0);
        b[at] = (byte) 0x7f;
        assertThrows(RuntimeException.class, () -> new ClassReader(b).accept(new ClassNode(), 0));
        byte[] fixed = ClassGuard.readable(b);
        assertNotNull(fixed);
        ClassNode n = new ClassNode();
        new ClassReader(fixed).accept(n, 0);
        assertEquals("f", n.methods.get(0).name);
        assertTrue(n.methods.get(0).instructions.size() >= 2);
    }

    @Test
    void classFromTheFuture_isReadAsTheNewestKnown() {
        byte[] b = RawZip.type("p/G", "g");
        b[7] = 99;
        assertNull(ClassGuard.problem(ClassGuard.knownVersion(b)));
        assertEquals("p/G", ClassGuard.nameOf(b));
    }
}
