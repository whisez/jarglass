import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * What a shrinker's default settings do to a jar: one-letter names, flattened packages (with a class and a package
 * of the same name), no generics, no inner class records, no debug data, everything public.
 */
final class Obf extends Remapper {
    private final Map<String, ClassNode> nodes = new TreeMap<>();
    private final Map<String, String> classes = new HashMap<>();
    private final Map<String, String> fields = new HashMap<>(); // owner.name descriptor -> new name
    private final Map<String, Integer> fieldsUsed = new HashMap<>();
    private final Map<String, String> methods = new HashMap<>(); // name+descriptor -> new name
    private final Set<String> keep = new HashSet<>();

    private Obf() { super(Opcodes.ASM9); }

    static Map<String, byte[]> apply(Map<String, byte[]> in, String mainClass) {
        Obf o = new Obf();
        in.values().forEach(b -> {
            ClassNode n = new ClassNode();
            new ClassReader(b).accept(n, 0);
            o.nodes.put(n.name, n);
        });
        o.names(mainClass);
        Map<String, byte[]> r = new TreeMap<>();
        for (ClassNode n : o.nodes.values()) {
            strip(n);
            ClassWriter cw = new ClassWriter(0);
            n.accept(new ClassRemapper(cw, o));
            r.put(o.map(n.name) + ".class", cw.toByteArray());
        }
        return r;
    }

    private void names(String mainClass) {
        int i = 0;
        for (String c : nodes.keySet()) {
            if (c.equals(mainClass)) continue;
            classes.put(c, (i % 2 == 0 ? "a/" : "a/a/") + letter(i / 2));
            i++;
        }
        keep.add("main([Ljava/lang/String;)V");
        for (ClassNode n : nodes.values()) {
            Set<String> inherited = new HashSet<>();
            library(n.name, inherited, new HashSet<>());
            for (MethodNode m : n.methods) {
                boolean special = m.name.startsWith("<") || (n.access & Opcodes.ACC_ENUM) != 0 && (m.name.equals("values") || m.name.equals("valueOf"));
                if (special || (m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0 && inherited.contains(m.name + m.desc)) keep.add(m.name + m.desc);
            }
        }
        Map<String, Integer> perArguments = new HashMap<>();
        for (ClassNode n : nodes.values()) {
            fields(n);
            for (MethodNode m : n.methods) {
                String key = m.name + m.desc;
                if (keep.contains(key) || methods.containsKey(key)) continue;
                String arguments = m.desc.substring(0, m.desc.indexOf(')'));
                methods.put(key, letter(perArguments.merge(arguments, 1, Integer::sum) - 1));
            }
        }
    }

    /** Numbering goes on where the superclass stopped, so that no field hides an inherited one. */
    private int fields(ClassNode n) {
        Integer done = fieldsUsed.get(n.name);
        if (done != null) return done;
        int next = nodes.containsKey(n.superName) ? fields(nodes.get(n.superName)) : 0;
        for (FieldNode f : n.fields) fields.put(n.name + "." + f.name + " " + f.desc, letter(next++));
        fieldsUsed.put(n.name, next);
        return next;
    }

    /** a..z, aa, ab, ... */
    private static String letter(int i) {
        return i < 26 ? String.valueOf((char) ('a' + i)) : letter(i / 26 - 1) + (char) ('a' + i % 26);
    }

    /** Methods the class inherits from the JDK: their names must survive. */
    private void library(String type, Set<String> out, Set<String> seen) {
        if (type == null || !seen.add(type)) return;
        ClassNode n = nodes.get(type);
        if (n != null) {
            library(n.superName, out, seen);
            for (String i : n.interfaces) library(i, out, seen);
            return;
        }
        try {
            Class<?> c = Class.forName(type.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            List<Class<?>> open = new ArrayList<>(List.of(c));
            for (int i = 0; i < open.size(); i++) {
                Class<?> x = open.get(i);
                for (var m : x.getDeclaredMethods()) out.add(m.getName() + Type.getMethodDescriptor(m));
                if (x.getSuperclass() != null) open.add(x.getSuperclass());
                open.addAll(List.of(x.getInterfaces()));
            }
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int open(int access) {
        return (access & Opcodes.ACC_PRIVATE) != 0 ? access : access & ~Opcodes.ACC_PROTECTED | Opcodes.ACC_PUBLIC;
    }

    private static void strip(ClassNode n) {
        n.sourceFile = n.sourceDebug = n.signature = n.outerClass = n.outerMethod = n.outerMethodDesc = n.nestHostClass = null;
        n.nestMembers = null;
        n.innerClasses.clear();
        n.invisibleAnnotations = null;
        n.access = open(n.access);
        for (FieldNode f : n.fields) {
            f.signature = null;
            f.invisibleAnnotations = null;
            f.access = open(f.access);
        }
        for (MethodNode m : n.methods) {
            m.signature = null;
            m.parameters = null;
            m.localVariables = null;
            m.invisibleAnnotations = null;
            if (!m.name.equals("<clinit>")) m.access = open(m.access);
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; ) {
                AbstractInsnNode next = i.getNext();
                if (i instanceof LineNumberNode) m.instructions.remove(i);
                i = next;
            }
        }
    }

    @Override
    public String map(String name) { return classes.getOrDefault(name, name); }

    @Override
    public String mapMethodName(String owner, String name, String descriptor) {
        return owner.startsWith("[") || !declares(owner, name + descriptor, new HashSet<>()) ? name : methods.getOrDefault(name + descriptor, name);
    }

    private boolean declares(String owner, String key, Set<String> seen) {
        ClassNode n = nodes.get(owner);
        if (n == null || !seen.add(owner)) return false;
        for (MethodNode m : n.methods) if ((m.name + m.desc).equals(key)) return true;
        if (declares(n.superName, key, seen)) return true;
        for (String i : n.interfaces) if (declares(i, key, seen)) return true;
        return false;
    }

    @Override
    public String mapFieldName(String owner, String name, String descriptor) {
        for (ClassNode n = nodes.get(owner); n != null; n = nodes.get(n.superName)) {
            String r = fields.get(n.name + "." + name + " " + descriptor);
            if (r != null) return r;
            for (String i : n.interfaces) {
                String s = nodes.containsKey(i) ? mapFieldName(i, name, descriptor) : name;
                if (!s.equals(name)) return s;
            }
        }
        return name;
    }

    @Override
    public String mapInvokeDynamicMethodName(String name, String descriptor) { return byName(Type.getReturnType(descriptor).getInternalName(), name); }

    @Override
    public String mapAnnotationAttributeName(String descriptor, String name) { return byName(Type.getType(descriptor).getInternalName(), name); }

    private String byName(String owner, String name) {
        ClassNode n = nodes.get(owner);
        if (n == null) return name;
        for (MethodNode m : n.methods) if (m.name.equals(name) && (m.access & Opcodes.ACC_ABSTRACT) != 0) return methods.getOrDefault(m.name + m.desc, name);
        for (String i : n.interfaces) {
            String r = byName(i, name);
            if (!r.equals(name)) return r;
        }
        return name;
    }
}
