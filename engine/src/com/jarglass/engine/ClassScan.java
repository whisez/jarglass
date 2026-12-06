package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Fast, allocation-light inspection of a class file. */
public final class ClassScan {
    public String name;          // internal name, e.g. com/foo/Bar
    public boolean nested;       // inner / anonymous / local class
    public int major;
    public List<String> utf8 = new ArrayList<>();
    public boolean valid;

    public static ClassScan of(byte[] b) {
        ClassScan s = new ClassScan();
        try {
            readConstantPool(b, s);
            ClassReader cr = new ClassReader(b);
            s.name = cr.getClassName();
            String self = s.name;
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visitInnerClass(String name, String outerName, String innerName, int access) {
                    if (self.equals(name)) s.nested = true;
                }

                @Override
                public void visitOuterClass(String owner, String name, String descriptor) {
                    s.nested = true;
                }

                @Override
                public void visitNestHost(String nestHost) {
                    if (!self.equals(nestHost)) s.nested = true;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            s.valid = true;
        } catch (Throwable t) {
            s.valid = false;
        }
        return s;
    }

    private static void readConstantPool(byte[] b, ClassScan s) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
        if (in.readInt() != 0xCAFEBABE) throw new IOException("bad magic");
        in.readUnsignedShort();
        s.major = in.readUnsignedShort();
        int count = in.readUnsignedShort();
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> s.utf8.add(in.readUTF());
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                case 5, 6 -> { in.skipBytes(8); i++; }
                case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                case 15 -> in.skipBytes(3);
                default -> throw new IOException("bad cp tag " + tag);
            }
        }
    }

    public static String javaVersion(int major) {
        if (major <= 0) return "?";
        if (major <= 48) return "1." + (major - 44);
        return String.valueOf(major - 44);
    }
}
