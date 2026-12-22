import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/** What the bytecode says a decompiled source has to contain. */
final class Reference {
    static final class Type {
        String name, superName, top;
        int access;
        /** Names as the source nests them: Outer.Inner; null for anonymous and local classes. */
        String path;
        boolean local, inner, record;
        List<String> interfaces = List.of();
        final Set<String> components = new HashSet<>();
        /** Methods a source has to show, by name. Constructors are kept apart. */
        final Map<String, Integer> methods = new LinkedHashMap<>();
        final List<Integer> constructors = new ArrayList<>();
        final Set<String> optional = new HashSet<>();
        final Set<String> uses = new HashSet<>();
        /** Texts somebody wrote: without the names javac stores for enum constants and serializable lambdas. */
        final Set<String> strings = new HashSet<>();
        byte[] bytes;
    }

    final Map<String, Type> types = new TreeMap<>();
    /** top-level class -> itself and everything nested in it */
    final Map<String, List<Type>> groups = new TreeMap<>();
    int unreadable;

    static Reference of(List<Path> jars) throws IOException {
        Reference r = new Reference();
        for (Path p : jars)
            Zips.read(p).forEach((n, b) -> {
                if (!n.endsWith(".class") || n.startsWith("META-INF/versions/") || n.endsWith("module-info.class") || n.endsWith("package-info.class")) return;
                try {
                    Type t = read(b);
                    r.types.putIfAbsent(t.name, t);
                } catch (RuntimeException broken) {
                    r.unreadable++;
                }
            });
        Map<String, String[]> outer = new HashMap<>(); // class -> {enclosing class, simple name or null}
        for (Type t : r.types.values()) nesting(t, outer);
        for (Type t : r.types.values()) {
            String path = "", at = t.name;
            for (int guard = 0; outer.containsKey(at) && r.types.containsKey(outer.get(at)[0]) && guard < 50; guard++) {
                String[] o = outer.get(at);
                if (o[1] == null) t.local = true;
                path = "." + o[1] + path;
                at = o[0];
            }
            t.top = at;
            t.path = t.local ? null : at.substring(at.lastIndexOf('/') + 1) + path;
            r.groups.computeIfAbsent(at, k -> new ArrayList<>()).add(t);
        }
        r.groups.values().removeIf(g -> g.stream().allMatch(t -> (t.access & Opcodes.ACC_SYNTHETIC) != 0));
        return r;
    }

    private static void nesting(Type t, Map<String, String[]> out) {
        new ClassReader(t.bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitOuterClass(String owner, String m, String d) { out.put(t.name, new String[]{owner, null}); }

            @Override
            public void visitInnerClass(String name, String outer, String inner, int access) {
                if (!name.equals(t.name)) return;
                if (outer != null && inner != null) out.put(name, new String[]{outer, inner});
                else out.computeIfAbsent(name, k -> name.indexOf('$') > 0 ? new String[]{name.substring(0, name.lastIndexOf('$')), null} : null);
                t.inner = (access & Opcodes.ACC_STATIC) == 0;
                t.access |= access & Opcodes.ACC_SYNTHETIC;
            }
        }, ClassReader.SKIP_CODE);
    }

    private static Type read(byte[] b) {
        Type t = new Type();
        t.bytes = b;
        ClassVisitor facts = new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int v, int access, String name, String s, String superName, String[] interfaces) {
                t.name = name;
                t.access = access;
                t.superName = superName;
                t.interfaces = interfaces == null ? List.of() : List.of(interfaces);
                t.record = "java/lang/Record".equals(superName);
            }

            @Override
            public RecordComponentVisitor visitRecordComponent(String n, String d, String s) {
                t.components.add(n);
                return null;
            }

            @Override
            public FieldVisitor visitField(int a, String n, String d, String s, Object v) {
                if (v instanceof String c) t.strings.add(c);
                if ((a & Opcodes.ACC_ENUM) != 0) constants.add(n);
                return null;
            }

            private final Set<String> constants = new HashSet<>();

            @Override
            public void visitEnd() { t.strings.removeAll(constants); }

            @Override
            public MethodVisitor visitMethod(int access, String name, String d, String s, String[] e) {
                boolean hidden = (access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0;
                boolean isEnum = (t.access & Opcodes.ACC_ENUM) != 0;
                int params = org.objectweb.asm.Type.getArgumentCount(d);
                if (!hidden && name.equals("<init>")) t.constructors.add(isEnum ? Math.max(0, params - 2) : params);
                else if (!hidden && !name.equals("<clinit>") && !(isEnum && (name.equals("values") && params == 0 || name.equals("valueOf") && d.startsWith("(Ljava/lang/String;)")))) {
                    t.methods.merge(name, 1, Integer::sum);
                    if (t.components.contains(name) && params == 0) t.optional.add(name);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLdcInsn(Object v) { if (v instanceof String c && !name.equals("$deserializeLambda$")) t.strings.add(c); }

                    @Override
                    public void visitInvokeDynamicInsn(String n, String desc, Handle bsm, Object... args) {
                        if (bsm.getOwner().equals("java/lang/runtime/ObjectMethods")) t.optional.add(name);
                    }
                };
            }
        };
        ClassReader cr = new ClassReader(b);
        cr.accept(new ClassRemapper(facts, new Remapper(Opcodes.ASM9) {
            @Override
            public String map(String n) {
                t.uses.add(n);
                return n;
            }
        }), ClassReader.SKIP_FRAMES);
        return t;
    }

    // ------------------------------------------------------------------ what a compiler can see

    private static Set<String> platform;

    /** Classes of exported packages of the running JDK. */
    static synchronized Set<String> platform() throws IOException {
        if (platform != null) return platform;
        platform = new HashSet<>();
        for (ModuleReference m : ModuleFinder.ofSystem().findAll()) {
            Set<String> open = new HashSet<>();
            for (ModuleDescriptor.Exports e : m.descriptor().exports()) if (!e.isQualified()) open.add(e.source().replace('.', '/'));
            try (var reader = m.open(); var names = reader.list()) {
                names.filter(n -> n.endsWith(".class") && n.lastIndexOf('/') > 0 && open.contains(n.substring(0, n.lastIndexOf('/')))).forEach(n -> platform.add(n.substring(0, n.length() - 6)));
            }
        }
        return platform;
    }

    /**
     * The class with fresh stack map frames. The engine drops them, a decompiler does not need them, but a JVM does.
     * Only classes of the JDK are looked up by reflection, never those of the jar.
     */
    static byte[] runnable(Type t, Map<String, Type> known) {
        try {
            ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String a, String b) {
                    List<String> up = above(a, known);
                    for (String s : above(b, known)) if (up.contains(s)) return s;
                    return "java/lang/Object";
                }
            };
            new ClassReader(t.bytes).accept(w, ClassReader.SKIP_FRAMES);
            return w.toByteArray();
        } catch (RuntimeException invalid) {
            return t.bytes;
        }
    }

    private static List<String> above(String name, Map<String, Type> known) {
        List<String> r = new ArrayList<>();
        for (String n = name; n != null && r.size() < 100; ) {
            r.add(n);
            Type t = known.get(n);
            if (t != null) {
                n = (t.access & Opcodes.ACC_INTERFACE) != 0 ? "java/lang/Object" : t.superName;
                continue;
            }
            try {
                Class<?> c = Class.forName(n.replace('/', '.'), false, ClassLoader.getPlatformClassLoader()), s = c.getSuperclass();
                n = s != null ? s.getName().replace('.', '/') : c.isInterface() ? "java/lang/Object" : null;
            } catch (ClassNotFoundException e) {
                n = "java/lang/Object";
            }
        }
        return r;
    }

    /** Types the group needs, supertypes included, that are nowhere on the class path. */
    static Set<String> missing(List<Type> group, Map<String, Type> known) throws IOException {
        Set<String> r = new HashSet<>(), seen = new HashSet<>();
        List<String> open = new ArrayList<>();
        for (Type t : group) open.addAll(t.uses);
        for (int i = 0; i < open.size(); i++) {
            String n = open.get(i);
            if (n.startsWith("[") || !seen.add(n)) continue;
            Type t = known.get(n);
            if (t != null) {
                if (t.superName != null) open.add(t.superName);
                open.addAll(t.interfaces);
            } else if (!platform().contains(n)) r.add(n);
        }
        return r;
    }
}
