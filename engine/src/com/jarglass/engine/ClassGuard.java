package com.jarglass.engine;

import org.objectweb.asm.Attribute;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

/**
 * Decides, before any decompiler sees it, whether a class file can be read at all. One damaged class makes a
 * decompiler give up on the whole archive, so damaged ones are set aside here and reported with their reason.
 */
final class ClassGuard {
    private ClassGuard() {}

    /** The newest class file version the bundled libraries know (Java 25). */
    private static final int NEWEST = Opcodes.V25;

    static boolean looksLikeClass(byte[] b) {
        return b != null && b.length > 10 && (b[0] & 0xff) == 0xCA && (b[1] & 0xff) == 0xFE && (b[2] & 0xff) == 0xBA && (b[3] & 0xff) == 0xBE;
    }

    /** A class from a newer Java is offered as the newest known version: the format itself hardly ever changes. */
    static byte[] knownVersion(byte[] b) {
        if (!looksLikeClass(b)) return b;
        int major = (b[6] & 0xff) << 8 | b[7] & 0xff;
        if (major <= NEWEST) return b;
        byte[] r = b.clone();
        r[4] = r[5] = 0;
        r[6] = (byte) (NEWEST >> 8);
        r[7] = (byte) NEWEST;
        return r;
    }

    /** Internal name written inside the class, or null when it cannot be read. */
    static String nameOf(byte[] b) {
        try {
            return looksLikeClass(b) ? new ClassReader(knownVersion(b)).getClassName() : null;
        } catch (RuntimeException | StackOverflowError e) {
            return null;
        }
    }

    /**
     * @return the class itself when it can be read to the end, a copy without its stack maps or debug data when only those
     *     are damaged, or null when it cannot be read
     */
    static byte[] readable(byte[] b) {
        if (!looksLikeClass(b)) return null;
        try {
            new ClassReader(b).accept(new ClassNode(), 0);
            return b;
        } catch (RuntimeException | StackOverflowError ignored) {}
        for (int skip : new int[]{ClassReader.SKIP_FRAMES, ClassReader.SKIP_DEBUG, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG}) {
            try {
                ClassWriter cw = new ClassWriter(0);
                new ClassReader(b).accept(cw, skip);
                return cw.toByteArray();
            } catch (RuntimeException | StackOverflowError ignored) {}
        }
        return null;
    }

    /** @return null when the class can be read, otherwise why not */
    static String problem(byte[] b) {
        if (b.length == 0) return "dosya boş";
        if (!looksLikeClass(b)) return "sınıf dosyası değil";
        if (readable(b) != null) return null;
        try {
            new ClassReader(b).accept(new ClassNode(), ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
            return "okunamıyor";
        } catch (StackOverflowError e) {
            return "iç içe geçmiş verisi yığını taşırıyor";
        } catch (IndexOutOfBoundsException e) {
            return "dosya yarım ya da bozuk";
        } catch (RuntimeException e) {
            return "okunamıyor (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")";
        }
    }

    /** A nested class whose outer class is not in the archive is otherwise skipped by every decompiler. */
    static byte[] detach(byte[] b) {
        ClassReader cr = new ClassReader(b);
        String self = cr.getClassName();
        ClassWriter cw = new ClassWriter(0);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override public void visitInnerClass(String name, String outer, String inner, int access) {
                if (!name.equals(self)) super.visitInnerClass(name, outer, inner, access);
            }
            @Override public void visitOuterClass(String owner, String name, String desc) {}
            @Override public void visitNestHost(String host) {}
            @Override public void visitAttribute(Attribute a) { super.visitAttribute(a); }
        }, 0);
        return cw.toByteArray();
    }
}
