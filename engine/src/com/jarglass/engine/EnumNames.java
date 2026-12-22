package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * {@code static final X a = new X("LOW", 0)}: a shrinker renames the field but not the text, and the text is what
 * {@code name()} and {@code valueOf()} go by. In source the field name decides both, so the constant must be called LOW.
 */
final class EnumNames {
    private EnumNames() {}

    /** @return how many constants got their name back; they are added to {@code map} */
    static int apply(Map<String, byte[]> entries, Mappings map) {
        int count = 0;
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try {
                ClassReader cr = new ClassReader(e.getValue());
                if ("java/lang/Enum".equals(cr.getSuperName())) count += one(cr, map);
            } catch (RuntimeException unreadable) { /* written as it is */ }
        }
        if (count > 0) map.clearCaches();
        return count;
    }

    private static int one(ClassReader cr, Mappings map) {
        ClassNode cn = new ClassNode();
        cr.accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        String self = "L" + cn.name + ";";
        Map<String, String> real = new LinkedHashMap<>();  // field -> text
        for (MethodNode m : cn.methods) {
            if (!m.name.equals("<clinit>")) continue;
            String made = null, text = null;               // class being constructed and its first argument
            for (AbstractInsnNode i : m.instructions) {
                if (i.getOpcode() == Opcodes.NEW && made == null) {
                    AbstractInsnNode a = next(i), b = a == null ? null : next(a), c = b == null ? null : next(b);
                    if (a != null && a.getOpcode() == Opcodes.DUP && b instanceof LdcInsnNode l && l.cst instanceof String s && number(c)) { made = ((TypeInsnNode) i).desc; text = s; }
                } else if (i.getOpcode() == Opcodes.PUTSTATIC) {
                    FieldInsnNode f = (FieldInsnNode) i;
                    AbstractInsnNode p = i.getPrevious();
                    while (p != null && p.getOpcode() < 0) p = p.getPrevious();
                    if (text != null && f.owner.equals(cn.name) && f.desc.equals(self) && p instanceof MethodInsnNode k && k.name.equals("<init>") && k.owner.equals(made)
                            && Mappings.ident(text).equals(text)) real.putIfAbsent(f.name, text);
                    made = text = null;
                }
            }
        }
        Set<String> taken = new HashSet<>();
        for (FieldNode f : cn.fields) if (!(f.desc.equals(self) && real.containsKey(f.name))) taken.add(map.resolveField(cn.name, f.name, f.desc));
        int n = 0;
        for (Map.Entry<String, String> r : real.entrySet()) {
            String name = r.getValue(), key = cn.name + " " + r.getKey() + " " + self;
            if (!taken.add(name) || name.equals(r.getKey()) || name.equals(map.ownerFields.get(key))) continue;
            map.ownerFields.put(key, name);
            n++;
        }
        if (n > 0) {
            if (map.pool == null) map.pool = new HashMap<>();
            if (!map.pool.containsKey(cn.name)) map.pool.put(cn.name, ClassInfo.read(cr.b));
        }
        return n;
    }

    private static AbstractInsnNode next(AbstractInsnNode i) {
        do i = i.getNext(); while (i != null && i.getOpcode() < 0);
        return i;
    }

    private static boolean number(AbstractInsnNode i) {
        return i != null && (i.getOpcode() >= Opcodes.ICONST_M1 && i.getOpcode() <= Opcodes.ICONST_5 || i instanceof IntInsnNode || i instanceof LdcInsnNode l && l.cst instanceof Integer);
    }
}
