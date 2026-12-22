package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * Calls hidden behind the protector's own {@code invokedynamic} bootstrap. The bootstrap decodes the real owner, name
 * and descriptor and asks {@code MethodHandles.Lookup} for them; it is interpreted in the sandbox up to that request,
 * and the plain call is put back in place of the instruction.
 */
final class HiddenCalls {
    private HiddenCalls() {}

    static final class Stats {
        int resolved, left;
        final Set<String> unresolvedOwners = new TreeSet<>();
    }

    private static final String HEAD = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;";

    static void apply(Map<String, byte[]> entries, Stats stats) {
        Map<String, ClassNode> classes = new HashMap<>();
        Map<String, String> entryOf = new HashMap<>();
        boolean any = false;
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                if (classes.putIfAbsent(cn.name, cn) != null) continue;
                entryOf.put(cn.name, e.getKey());
                for (MethodNode m : cn.methods) for (AbstractInsnNode in : m.instructions) any |= hidden(in);
            } catch (RuntimeException ignored) {}
        }
        if (!any) return;
        Emulator emu = new Emulator(classes);
        for (ClassNode cn : classes.values()) {
            int before = stats.resolved;
            Set<String> used = new HashSet<>();
            for (MethodNode m : cn.methods)
                for (AbstractInsnNode in : m.instructions.toArray()) {
                    if (!hidden(in)) continue;
                    InvokeDynamicInsnNode d = (InvokeDynamicInsnNode) in;
                    ClassNode home = classes.get(d.bsm.getOwner());
                    if (home == null) continue;
                    AbstractInsnNode call = null;
                    try {
                        Emulator.HandleFound f = emu.resolveBootstrap(d.bsm, cn.name, d.name, d.desc, d.bsmArgs);
                        if (f != null) call = plain(f, d.desc, classes);
                    } catch (RuntimeException ignored) {}
                    if (call == null) { stats.left++; stats.unresolvedOwners.add(cn.name); continue; }
                    m.instructions.set(in, call);
                    if (call instanceof MethodInsnNode mi) {
                        Type want = Type.getReturnType(d.desc), got = Type.getReturnType(mi.desc);
                        if (want.getSort() >= Type.ARRAY && !want.equals(got) && !want.getDescriptor().equals("Ljava/lang/Object;"))
                            m.instructions.insert(call, new TypeInsnNode(Opcodes.CHECKCAST, want.getInternalName()));
                    }
                    if (d.bsm.getOwner().equals(cn.name)) used.add(d.bsm.getName() + d.bsm.getDesc());
                    stats.resolved++;
                }
            if (stats.resolved == before) continue;
            // a bootstrap nothing refers to any more is only noise
            for (MethodNode m : cn.methods)
                for (AbstractInsnNode in : m.instructions)
                    if (in instanceof InvokeDynamicInsnNode d) used.remove(d.bsm.getName() + d.bsm.getDesc());
            cn.methods.removeIf(m -> (m.access & Opcodes.ACC_PRIVATE) != 0 && used.contains(m.name + m.desc));
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cn.accept(cw);
            entries.put(entryOf.get(cn.name), cw.toByteArray());
        }
    }

    private static boolean hidden(AbstractInsnNode in) {
        return in instanceof InvokeDynamicInsnNode d && d.bsm.getDesc().startsWith(HEAD) && !d.bsm.getOwner().startsWith("java/")
                && !d.bsm.getDesc().equals(FlowClean.METAFACTORY_DESC) && !d.bsm.getDesc().equals(FlowClean.ALT_METAFACTORY_DESC);
    }

    /** The instruction that does what the looked-up handle would do, or null when the call site does not fit it. */
    private static AbstractInsnNode plain(Emulator.HandleFound f, String site, Map<String, ClassNode> classes) {
        Type[] at = Type.getArgumentTypes(site);
        switch (f.find) {
            case "findStatic", "findVirtual", "findSpecial" -> {
                int own = f.find.equals("findStatic") ? 0 : 1;
                Type[] want = Type.getArgumentTypes(f.desc);
                if (at.length != want.length + own) return null;
                for (int i = 0; i < want.length; i++) if (slot(at[i + own]) != slot(want[i])) return null;
                if (slot(Type.getReturnType(site)) != slot(Type.getReturnType(f.desc))) return null;
                boolean itf = isInterface(f.owner, classes);
                int op = own == 0 ? Opcodes.INVOKESTATIC : f.find.equals("findSpecial") ? Opcodes.INVOKESPECIAL : itf ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL;
                return new MethodInsnNode(op, f.owner, f.name, f.desc, itf);
            }
            case "findStaticGetter" -> { return at.length == 0 ? new FieldInsnNode(Opcodes.GETSTATIC, f.owner, f.name, f.desc) : null; }
            case "findGetter" -> { return at.length == 1 ? new FieldInsnNode(Opcodes.GETFIELD, f.owner, f.name, f.desc) : null; }
            case "findStaticSetter" -> { return at.length == 1 ? new FieldInsnNode(Opcodes.PUTSTATIC, f.owner, f.name, f.desc) : null; }
            case "findSetter" -> { return at.length == 2 ? new FieldInsnNode(Opcodes.PUTFIELD, f.owner, f.name, f.desc) : null; }
            default -> { return null; }
        }
    }

    /** Values of the same kind of slot are interchangeable for the JVM: int-like, long, float, double, reference. */
    private static int slot(Type t) {
        return t.getSort() >= Type.BOOLEAN && t.getSort() <= Type.INT ? Type.INT : t.getSort() >= Type.ARRAY ? Type.OBJECT : t.getSort();
    }

    private static boolean isInterface(String owner, Map<String, ClassNode> classes) {
        ClassNode cn = classes.get(owner);
        if (cn != null) return (cn.access & Opcodes.ACC_INTERFACE) != 0;
        if (!owner.startsWith("java")) return false;
        try { // JDK classes only, and without initialising them
            return Class.forName(owner.replace('/', '.'), false, ClassLoader.getPlatformClassLoader()).isInterface();
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
