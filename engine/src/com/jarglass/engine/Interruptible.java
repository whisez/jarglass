package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Makes a hung decompiler really stoppable. Java has no way to stop a thread any more ({@code Thread.stop} only throws
 * since Java 20), and the decompilers never look at the interrupt flag inside their loops. So the build puts one call
 * into every loop of their classes: once a thread is interrupted, its next turn of any loop throws. The flag stays set,
 * so a catch-all inside the decompiler cannot swallow the cancellation for longer than one more turn.
 */
public final class Interruptible {
    private Interruptible() {}

    private static final String CHECKPOINT = "com/jarglass/cancel/Checkpoint";

    /** Only calls without arguments or result are added, so stack maps and stack sizes stay valid as they are. */
    static byte[] weave(byte[] b) {
        ClassReader cr = new ClassReader(b);
        ClassWriter cw = new ClassWriter(0);
        boolean[] changed = {false};
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, desc, sig, ex)) {
                    private final Set<Label> passed = new HashSet<>();

                    private void check() {
                        changed[0] = true;
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, CHECKPOINT, "check", "()V", false);
                    }

                    @Override public void visitLabel(Label l) { passed.add(l); super.visitLabel(l); }

                    @Override public void visitJumpInsn(int op, Label l) {
                        if (passed.contains(l)) check();
                        super.visitJumpInsn(op, l);
                    }

                    @Override public void visitTableSwitchInsn(int min, int max, Label d, Label... ls) {
                        if (passed.contains(d) || Stream.of(ls).anyMatch(passed::contains)) check();
                        super.visitTableSwitchInsn(min, max, d, ls);
                    }

                    @Override public void visitLookupSwitchInsn(Label d, int[] keys, Label[] ls) {
                        if (passed.contains(d) || Stream.of(ls).anyMatch(passed::contains)) check();
                        super.visitLookupSwitchInsn(d, keys, ls);
                    }

                    @Override public void visitMethodInsn(int op, String owner, String n, String d, boolean itf) {
                        // Vineflower's own per-method limit ends in Thread.stop()
                        if (owner.equals("java/lang/Thread") && n.equals("stop") && d.equals("()V")) { n = "interrupt"; changed[0] = true; }
                        super.visitMethodInsn(op, owner, n, d, itf);
                    }
                };
            }
        }, 0);
        return changed[0] ? cw.toByteArray() : b;
    }

    /** Build step: Interruptible &lt;class folder&gt; &lt;package folder below it&gt;... ("-x" in front leaves a folder out) */
    public static void main(String[] args) throws IOException {
        Path root = Path.of(args[0]);
        int woven = 0, kept = 0;
        List<String> names = List.of(args).subList(1, args.length);
        List<Path> skip = names.stream().filter(n -> n.startsWith("-x")).map(n -> root.resolve(n.substring(2))).toList();
        for (String pkg : names) {
            if (pkg.startsWith("-x")) continue;
            List<Path> files;
            try (Stream<Path> s = Files.walk(root.resolve(pkg))) {
                files = s.filter(p -> p.toString().endsWith(".class") && skip.stream().noneMatch(p::startsWith)).toList();
            }
            for (Path p : files) {
                byte[] b = Files.readAllBytes(p), r;
                try {
                    r = weave(b);
                } catch (org.objectweb.asm.MethodTooLargeException tooLarge) {
                    kept++;
                    continue;
                }
                if (r != b) { Files.write(p, r); woven++; }
            }
        }
        System.out.println("Durdurulabilir yapılan sınıf: " + woven + (kept > 0 ? " (sığmayan: " + kept + ")" : ""));
    }
}
