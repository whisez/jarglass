package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.util.Textifier;
import org.objectweb.asm.util.TraceMethodVisitor;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.*;

/** What changed between two versions of a jar. Debug data (line numbers, local names) is ignored. */
final class JarDiff {
    private JarDiff() {}

    static final class ClassChange {
        String name;
        List<String> methodsAdded = new ArrayList<>(), methodsRemoved = new ArrayList<>(), methodsChanged = new ArrayList<>();
        List<String> fieldsAdded = new ArrayList<>(), fieldsRemoved = new ArrayList<>(), fieldsChanged = new ArrayList<>();
        boolean header; // access, super type or interfaces
        private boolean any() {
            return header || !(methodsAdded.isEmpty() && methodsRemoved.isEmpty() && methodsChanged.isEmpty()
                    && fieldsAdded.isEmpty() && fieldsRemoved.isEmpty() && fieldsChanged.isEmpty());
        }
    }

    static final class Report {
        List<String> added = new ArrayList<>(), removed = new ArrayList<>(), unreadable = new ArrayList<>();
        List<ClassChange> changed = new ArrayList<>();
        List<String> resAdded = new ArrayList<>(), resRemoved = new ArrayList<>(), resChanged = new ArrayList<>();
        int same, debugOnly;
    }

    static Report compare(Map<String, byte[]> a, Map<String, byte[]> b) {
        Report r = new Report();
        TreeSet<String> all = new TreeSet<>(a.keySet());
        all.addAll(b.keySet());
        for (String n : all) {
            byte[] x = a.get(n), y = b.get(n);
            boolean cls = n.endsWith(".class");
            String shown = cls ? n.substring(0, n.length() - 6) : n;
            if (x == null) (cls ? r.added : r.resAdded).add(shown);
            else if (y == null) (cls ? r.removed : r.resRemoved).add(shown);
            else if (Arrays.equals(x, y)) { if (cls) r.same++; }
            else if (!cls) r.resChanged.add(shown);
            else {
                try {
                    ClassChange c = compareClass(read(x), read(y));
                    c.name = shown;
                    if (c.any()) r.changed.add(c); else r.debugOnly++;
                } catch (RuntimeException broken) {
                    r.unreadable.add(shown);
                }
            }
        }
        return r;
    }

    private static ClassNode read(byte[] b) {
        ClassNode cn = new ClassNode();
        new ClassReader(b).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return cn;
    }

    private static ClassChange compareClass(ClassNode a, ClassNode b) {
        ClassChange c = new ClassChange();
        c.header = a.access != b.access || !Objects.equals(a.superName, b.superName) || !Objects.equals(a.interfaces, b.interfaces);
        Map<String, String> ma = methods(a), mb = methods(b);
        split(ma, mb, c.methodsAdded, c.methodsRemoved, c.methodsChanged);
        Map<String, String> fa = fields(a), fb = fields(b);
        split(fa, fb, c.fieldsAdded, c.fieldsRemoved, c.fieldsChanged);
        return c;
    }

    private static void split(Map<String, String> a, Map<String, String> b, List<String> added, List<String> removed, List<String> changed) {
        for (String k : b.keySet()) if (!a.containsKey(k)) added.add(k);
        for (Map.Entry<String, String> e : a.entrySet()) {
            String other = b.get(e.getKey());
            if (other == null) removed.add(e.getKey());
            else if (!other.equals(e.getValue())) changed.add(e.getKey());
        }
    }

    private static Map<String, String> methods(ClassNode cn) {
        Map<String, String> m = new LinkedHashMap<>();
        for (MethodNode mn : cn.methods) {
            Textifier t = new Textifier(Opcodes.ASM9) {};
            mn.accept(new TraceMethodVisitor(t));
            StringWriter sw = new StringWriter();
            t.print(new PrintWriter(sw, true));
            m.put(mn.name + mn.desc, mn.access + "\n" + mn.exceptions + "\n" + sw);
        }
        return m;
    }

    private static Map<String, String> fields(ClassNode cn) {
        Map<String, String> m = new LinkedHashMap<>();
        for (FieldNode f : cn.fields) m.put(f.name + " : " + f.desc, f.access + " " + f.value);
        return m;
    }
}
