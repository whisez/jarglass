package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression/behaviour tests for {@link StringDecrypt}: whole-jar constant recovery that runs calls to
 * detected decryptors inside the {@link Emulator} sandbox and replaces them with the plain result.
 * Every test builds real, minimal bytecode by hand (no real obfuscator involved) that matches one of the
 * patterns {@code StringDecrypt} is built to recognise (an Allatori/ZKM-style XOR char cipher, and a
 * ZKM-style number-table cipher), runs {@link StringDecrypt#apply}, and then actually LOADS and EXECUTES
 * the rewritten class to check the real returned value — not merely that some folding happened.
 */
class StringDecryptTest {

    /** Loads a single rewritten class from bytes and returns the given static no-arg method's result. */
    private static Object invokeStatic(String binaryName, byte[] bytes, String method) throws Exception {
        ClassLoader loader = new ClassLoader(StringDecryptTest.class.getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals(binaryName)) return defineClass(name, bytes, 0, bytes.length);
                throw new ClassNotFoundException(name);
            }
        };
        Class<?> cls = loader.loadClass(binaryName);
        Method m = cls.getMethod(method);
        return m.invoke(null);
    }

    // ------------------------------------------------------------------ Allatori/ZKM-style XOR char cipher

    /**
     * {@code static String decrypt(String s, int key)}: a classic Allatori/ZKM-style string decryptor
     * (XOR each character with a key), built as hand-written bytecode:
     * <pre>
     * static String decrypt(String s, int key) {
     *     return new StringBuilder()
     *         .append((char) (s.charAt(0) ^ key))
     *         .append((char) (s.charAt(1) ^ key))
     *         .append((char) (s.charAt(2) ^ key))
     *         .toString();
     * }
     * static String get() { return decrypt("Ml$", 5); } // "Ml$" ^ 5 (per char) == "Hi!"
     * </pre>
     */
    private static byte[] buildXorCipherHolder() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "p/Holder", null, "java/lang/Object", null);

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "decrypt",
                "(Ljava/lang/String;I)Ljava/lang/String;", null, null);
        mv.visitCode();
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);
        for (int idx = 0; idx < 3; idx++) {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitInsn(Opcodes.ICONST_0 + idx);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "charAt", "(I)C", false);
            mv.visitVarInsn(Opcodes.ILOAD, 1);
            mv.visitInsn(Opcodes.IXOR);
            mv.visitInsn(Opcodes.I2C);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(C)Ljava/lang/StringBuilder;", false);
        }
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        MethodVisitor get = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "get", "()Ljava/lang/String;", null, null);
        get.visitCode();
        get.visitLdcInsn("Ml$");
        get.visitInsn(Opcodes.ICONST_5);
        get.visitMethodInsn(Opcodes.INVOKESTATIC, "p/Holder", "decrypt", "(Ljava/lang/String;I)Ljava/lang/String;", false);
        get.visitInsn(Opcodes.ARETURN);
        get.visitMaxs(0, 0);
        get.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void xorCharCipher_withConstantArguments_isActuallyDecryptedAndFolded() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("p/Holder.class", buildXorCipherHolder());
        Deobf.Stats stats = new Deobf.Stats();

        StringDecrypt.apply(entries, stats);

        assertTrue(stats.decrypted >= 1, "the decryptor call must have been recognised and folded to its plain result");
        byte[] rewritten = entries.get("p/Holder.class");
        assertNotNull(rewritten);
        Object result = invokeStatic("p.Holder", rewritten, "get");
        assertEquals("Hi!", result, "the rewritten class must actually return the correctly decrypted text at runtime");
    }

    // ------------------------------------------------------------------ ZKM-style number-table cipher

    /**
     * {@code static int decode(int key)}: a ZKM-style number cipher reading a static table at an
     * XOR-obfuscated index:
     * <pre>
     * static int[] TBL = {100, 200, 300, 400, 500};
     * static int decode(int key) { return TBL[key ^ 3]; }
     * static int get2() { return decode(1); } // TBL[1 ^ 3] == TBL[2] == 300
     * </pre>
     */
    private static byte[] buildNumberCipherHolder() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "p/Decoder", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_STATIC, "TBL", "[I", null, null).visitEnd();

        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitInsn(Opcodes.ICONST_5);
        clinit.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
        int[] values = {100, 200, 300, 400, 500};
        for (int i = 0; i < values.length; i++) {
            clinit.visitInsn(Opcodes.DUP);
            clinit.visitInsn(Opcodes.ICONST_0 + i);
            clinit.visitLdcInsn(values[i]);
            clinit.visitInsn(Opcodes.IASTORE);
        }
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, "p/Decoder", "TBL", "[I");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        MethodVisitor decode = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "decode", "(I)I", null, null);
        decode.visitCode();
        decode.visitFieldInsn(Opcodes.GETSTATIC, "p/Decoder", "TBL", "[I");
        decode.visitVarInsn(Opcodes.ILOAD, 0);
        decode.visitInsn(Opcodes.ICONST_3);
        decode.visitInsn(Opcodes.IXOR);
        decode.visitInsn(Opcodes.IALOAD);
        decode.visitInsn(Opcodes.IRETURN);
        decode.visitMaxs(0, 0);
        decode.visitEnd();

        MethodVisitor get2 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "get2", "()I", null, null);
        get2.visitCode();
        get2.visitInsn(Opcodes.ICONST_1);
        get2.visitMethodInsn(Opcodes.INVOKESTATIC, "p/Decoder", "decode", "(I)I", false);
        get2.visitInsn(Opcodes.IRETURN);
        get2.visitMaxs(0, 0);
        get2.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void zkmStyleNumberTableCipher_withConstantKey_isActuallyDecodedAndFolded() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("p/Decoder.class", buildNumberCipherHolder());
        Deobf.Stats stats = new Deobf.Stats();

        StringDecrypt.apply(entries, stats);

        assertTrue(stats.numbersFolded >= 1, "the keyed table lookup must have been recognised and folded to its plain value");
        byte[] rewritten = entries.get("p/Decoder.class");
        assertNotNull(rewritten);
        Object result = invokeStatic("p.Decoder", rewritten, "get2");
        assertEquals(300, result, "the rewritten class must actually return TBL[1 ^ 3] == 300 at runtime");
    }

    // ------------------------------------------------------------------ predicate sanity (documents what StringDecrypt looks for)

    @Test
    void decryptorLike_requiresBothXorAndCharWork() {
        byte[] bytes = buildXorCipherHolder();
        org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(cn, org.objectweb.asm.ClassReader.SKIP_FRAMES);
        org.objectweb.asm.tree.MethodNode decrypt = cn.methods.stream().filter(m -> m.name.equals("decrypt")).findFirst().orElseThrow();
        org.objectweb.asm.tree.MethodNode get = cn.methods.stream().filter(m -> m.name.equals("get")).findFirst().orElseThrow();
        assertTrue(StringDecrypt.decryptorLike(decrypt), "XOR + char work must be recognised as a decryptor-like method");
        assertFalse(StringDecrypt.decryptorLike(get), "a plain forwarding call (no XOR/char work of its own) must not be flagged");
    }

    @Test
    void numberCipher_requiresXorPlusStaticArrayRead() {
        byte[] bytes = buildNumberCipherHolder();
        org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(cn, org.objectweb.asm.ClassReader.SKIP_FRAMES);
        org.objectweb.asm.tree.MethodNode decode = cn.methods.stream().filter(m -> m.name.equals("decode")).findFirst().orElseThrow();
        org.objectweb.asm.tree.MethodNode get2 = cn.methods.stream().filter(m -> m.name.equals("get2")).findFirst().orElseThrow();
        assertTrue(StringDecrypt.numberCipher(decode), "XOR'd index into a static array must be recognised as a number cipher");
        assertFalse(StringDecrypt.numberCipher(get2), "a plain forwarding call must not be flagged as a number cipher itself");
    }
}
