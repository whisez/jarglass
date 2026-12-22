package com.jarglass.engine;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/** Testler için elle yazılan ZIP: başlıklardaki her alan ayrı ayrı bozulabilir. */
final class RawZip {
    static final class Entry {
        final String name;
        final byte[] data;
        boolean stored;
        int localFlags, centralFlags, offsetShift;
        long claimedSize = -1;
        Entry(String name, byte[] data) { this.name = name; this.data = data; }
        Entry stored() { stored = true; return this; }
        Entry encrypted() { localFlags = centralFlags = 1; return this; }
        Entry claims(long size) { claimedSize = size; return this; }
        Entry shifted(int by) { offsetShift = by; return this; }
    }

    final List<Entry> entries = new ArrayList<>();
    int count = -1;
    long tableOffset = -1;
    byte[] prefix = new byte[0];

    Entry add(String name, byte[] data) { Entry e = new Entry(name, data); entries.add(e); return e; }
    Entry add(String name, String text) { return add(name, text.getBytes(StandardCharsets.UTF_8)); }

    private static ByteBuffer le(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }

    byte[] build() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), table = new ByteArrayOutputStream();
        out.writeBytes(prefix);
        for (Entry e : entries) {
            byte[] n = e.name.getBytes(StandardCharsets.UTF_8), body = e.stored ? e.data : deflate(e.data);
            CRC32 crc = new CRC32();
            crc.update(e.data);
            int at = out.size() + e.offsetShift, size = (int) (e.claimedSize >= 0 ? e.claimedSize : e.data.length), method = e.stored ? 0 : 8;
            out.writeBytes(le(30).putInt(0x04034b50).putShort((short) 20).putShort((short) e.localFlags).putShort((short) method).putInt(0)
                    .putInt((int) crc.getValue()).putInt(body.length).putInt(size).putShort((short) n.length).putShort((short) 0).array());
            out.writeBytes(n);
            out.writeBytes(body);
            table.writeBytes(le(46).putInt(0x02014b50).putShort((short) 20).putShort((short) 20).putShort((short) e.centralFlags).putShort((short) method).putInt(0)
                    .putInt((int) crc.getValue()).putInt(body.length).putInt(size).putShort((short) n.length).putShort((short) 0).putShort((short) 0)
                    .putShort((short) 0).putShort((short) 0).putInt(0).putInt(at).array());
            table.writeBytes(n);
        }
        int start = out.size(), c = count >= 0 ? count : entries.size();
        out.writeBytes(table.toByteArray());
        out.writeBytes(le(22).putInt(0x06054b50).putInt(0).putShort((short) c).putShort((short) c).putInt(table.size())
                .putInt((int) (tableOffset >= 0 ? tableOffset : start)).putShort((short) 0).array());
        return out.toByteArray();
    }

    static byte[] deflate(byte[] b) {
        Deflater d = new Deflater(9, true);
        d.setInput(b);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] t = new byte[8192];
        while (!d.finished()) o.write(t, 0, d.deflate(t));
        d.end();
        return o.toByteArray();
    }

    /** Derlenebilir küçük sınıf: tek metodu verilen metni döndürür. */
    static byte[] type(String name, String text) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, name, null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "text", "()Ljava/lang/String;", null, null);
        m.visitCode();
        m.visitLdcInsn(text);
        m.visitInsn(Opcodes.ARETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
