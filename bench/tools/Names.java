import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/**
 * Gives a mod compiled with Mojang names the names it has in a released jar: intermediary for Fabric, SRG members
 * for Forge. The tables come from the mapping files JarGlass itself downloads; nothing of them is stored here.
 */
final class Names extends Remapper {
    private static final class Table {
        final Map<String, String> classes = new HashMap<>();
        /** owner -> name+descriptor (methods) or name (fields) -> new name */
        final Map<String, Map<String, String>> members = new HashMap<>();
    }

    private static final class Node {
        String superName;
        List<String> interfaces = List.of();
        final Set<String> members = new HashSet<>();
        final Set<String> shadowed = new HashSet<>();
        String mixinTarget;
    }

    private final Table mojang; // Mojang -> obfuscated
    private final Table target; // obfuscated -> runtime
    private final boolean renameClasses;
    private final Map<String, Node> hierarchy = new HashMap<>();
    final Set<String> missing = new TreeSet<>();
    /** mixin class -> annotation text -> runtime text */
    final Map<String, Map<String, String>> refmap = new TreeMap<>();

    private Names(Table mojang, Table target, boolean renameClasses) {
        super(Opcodes.ASM9);
        this.mojang = mojang;
        this.target = target;
        this.renameClasses = renameClasses;
    }

    static Names intermediary(Path cache, String version) throws IOException {
        Table t = new Table();
        try (ZipFile z = new ZipFile(cache.resolve("fabric/intermediary-" + version + "-v2.jar").toFile())) {
            String owner = null;
            for (String line : new String(z.getInputStream(z.getEntry("mappings/mappings.tiny")).readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String[] c = line.split("\t", -1);
                if (c[0].equals("c")) t.classes.put(owner = c[1], c[2]);
                else if (c.length > 4 && c[1].equals("f")) t.members.computeIfAbsent(owner, k -> new HashMap<>()).put(c[3], c[4]);
                else if (c.length > 4 && c[1].equals("m")) t.members.computeIfAbsent(owner, k -> new HashMap<>()).put(c[3] + c[2], c[4]);
            }
        }
        return new Names(proguard(cache.resolve("mojang/" + version + "/client.txt")), t, true);
    }

    static Names srg(Path cache, String version) throws IOException {
        Table t = new Table();
        try (ZipFile z = new ZipFile(cache.resolve("forge/mcp_config-" + version + ".zip").toFile())) {
            String owner = null;
            for (String line : new String(z.getInputStream(z.getEntry("config/joined.tsrg")).readAllBytes(), StandardCharsets.UTF_8).split("\r?\n")) {
                if (line.startsWith("tsrg2") || line.startsWith("\t\t")) continue;
                String[] c = line.strip().split(" ");
                if (!line.startsWith("\t")) t.classes.put(owner = c[0], c[1]);
                else if (c[1].startsWith("(")) t.members.computeIfAbsent(owner, k -> new HashMap<>()).put(c[0] + c[1], c[2]);
                else t.members.computeIfAbsent(owner, k -> new HashMap<>()).put(c[0], c[1]);
            }
        }
        return new Names(proguard(cache.resolve("mojang/" + version + "/client.txt")), t, false);
    }

    private static Table proguard(Path file) throws IOException {
        Table t = new Table();
        List<String> lines = Files.readAllLines(file);
        for (String l : lines)
            if (!l.startsWith(" ") && !l.startsWith("#")) t.classes.put(l.substring(0, l.indexOf(" -> ")).replace('.', '/'), l.substring(l.indexOf(" -> ") + 4, l.length() - 1).replace('.', '/'));
        Map<String, String> m = null;
        for (String l : lines) {
            if (l.startsWith("#")) continue;
            if (!l.startsWith(" ")) {
                m = t.members.computeIfAbsent(l.substring(0, l.indexOf(" -> ")).replace('.', '/'), k -> new HashMap<>());
                continue;
            }
            String s = l.strip(), to = s.substring(s.indexOf(" -> ") + 4);
            s = s.substring(0, s.indexOf(" -> "));
            int open = s.indexOf('('), space = s.lastIndexOf(' ', open < 0 ? s.length() : open);
            String type = s.substring(s.lastIndexOf(':', space) + 1, space), name = s.substring(space + 1, open < 0 ? s.length() : open);
            if (open < 0) m.put(name, to);
            else {
                StringBuilder d = new StringBuilder("(");
                String args = s.substring(open + 1, s.indexOf(')'));
                if (!args.isEmpty()) for (String a : args.split(",")) d.append(descriptor(a));
                m.put(name + d.append(')').append(descriptor(type)), to);
            }
        }
        return t;
    }

    private static String descriptor(String type) {
        int dims = 0;
        while (type.endsWith("[]")) {
            type = type.substring(0, type.length() - 2);
            dims++;
        }
        String d = switch (type) {
            case "void" -> "V"; case "int" -> "I"; case "boolean" -> "Z"; case "float" -> "F"; case "double" -> "D";
            case "long" -> "J"; case "byte" -> "B"; case "short" -> "S"; case "char" -> "C";
            default -> "L" + type.replace('.', '/') + ";";
        };
        return "[".repeat(dims) + d;
    }

    // ------------------------------------------------------------------ lookup

    void learn(Map<String, byte[]> classes) {
        for (byte[] b : classes.values()) {
            ClassReader cr = new ClassReader(b);
            Node n = new Node();
            n.superName = cr.getSuperName();
            n.interfaces = List.of(cr.getInterfaces());
            hierarchy.put(cr.getClassName(), n);
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String d, boolean v) {
                    if (!d.endsWith("/Mixin;")) return null;
                    return new AnnotationVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitArray(String name) { return this; }

                        @Override
                        public void visit(String name, Object value) { if (value instanceof Type t) n.mixinTarget = t.getInternalName(); }
                    };
                }

                private AnnotationVisitor shadow(String d, String key) {
                    if (d.endsWith("/Shadow;")) n.shadowed.add(key);
                    return null;
                }

                @Override
                public FieldVisitor visitField(int a, String name, String d, String s, Object v) {
                    n.members.add(name);
                    return new FieldVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String desc, boolean vis) { return shadow(desc, name); }
                    };
                }

                @Override
                public MethodVisitor visitMethod(int a, String name, String d, String s, String[] e) {
                    n.members.add(name + d);
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String desc, boolean vis) { return shadow(desc, name + d); }
                    };
                }
            }, ClassReader.SKIP_CODE);
        }
    }

    private String toObf(String descriptor) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < descriptor.length(); i++) {
            char c = descriptor.charAt(i);
            sb.append(c);
            if (c != 'L') continue;
            int end = descriptor.indexOf(';', i);
            String n = descriptor.substring(i + 1, end);
            sb.append(mojang.classes.getOrDefault(n, n)).append(';');
            i = end;
        }
        return sb.toString();
    }

    /** @param key a field name or a method name followed by its descriptor */
    private String find(String owner, String key, Set<String> seen) {
        if (owner == null || !seen.add(owner)) return null;
        String obfOwner = mojang.classes.get(owner);
        if (obfOwner != null) {
            String obf = mojang.members.getOrDefault(owner, Map.of()).get(key);
            if (obf != null) {
                int p = key.indexOf('(');
                String k = p < 0 ? obf : obf + toObf(key.substring(p));
                String r = target.members.getOrDefault(obfOwner, Map.of()).get(k);
                if (r != null) return r;
                if (key.startsWith(p < 0 ? obf : obf + "(") && obf.length() > 2) return obf; // the game keeps this name
            }
        }
        Node n = hierarchy.get(owner);
        if (n == null) return null;
        String r = n.shadowed.contains(key) ? find(n.mixinTarget, key, seen) : null;
        if (r == null) r = find(n.superName, key, seen);
        for (int i = 0; r == null && i < n.interfaces.size(); i++) r = find(n.interfaces.get(i), key, seen);
        return r;
    }

    /** The class that declares the member, looking upwards from the given one. */
    private String declaring(String owner, String key) {
        for (String c = owner; c != null; c = hierarchy.containsKey(c) ? hierarchy.get(c).superName : null)
            if (hierarchy.containsKey(c) && hierarchy.get(c).members.contains(key)) return c;
        return owner;
    }

    private String member(String owner, String key, String plain) {
        String r = find(owner, key, new LinkedHashSet<>());
        if (r != null) return r;
        if (mojang.classes.containsKey(owner) && hierarchy.containsKey(owner) && !plain.startsWith("<") && !owner.contains("$SwitchMap")
                && !plain.equals("values") && !plain.equals("valueOf") && !plain.equals("ordinal") && !plain.equals("name") && !objectMethod(plain))
            missing.add(owner + "." + key);
        return plain;
    }

    private static boolean objectMethod(String n) {
        return List.of("equals", "hashCode", "toString", "getClass", "close", "getString", "compareTo").contains(n);
    }

    @Override
    public String map(String name) {
        if (!renameClasses) return name;
        String obf = mojang.classes.get(name);
        return obf == null ? name : target.classes.getOrDefault(obf, name);
    }

    @Override
    public String mapMethodName(String owner, String name, String descriptor) {
        return owner.startsWith("[") ? name : member(owner, name + descriptor, name);
    }

    @Override
    public String mapFieldName(String owner, String name, String descriptor) { return member(owner, name, name); }

    /** The interface method behind a lambda; its interface is the return type of the call site. */
    @Override
    public String mapInvokeDynamicMethodName(String name, String descriptor) {
        String owner = Type.getReturnType(descriptor).getInternalName();
        Set<String> all = new LinkedHashSet<>(List.of(owner));
        Node n = hierarchy.get(owner);
        if (n != null) all.addAll(n.interfaces);
        for (String o : all)
            for (String key : mojang.members.getOrDefault(o, Map.of()).keySet())
                if (key.startsWith(name + "(")) {
                    String r = find(o, key, new LinkedHashSet<>());
                    if (r != null) return r;
                }
        return name;
    }

    // ------------------------------------------------------------------ mixins

    /** "name" or "Lowner;name(desc)ret" as the mixin annotations write it, in runtime names. */
    private String selector(String text, String owner) {
        String name = text, descriptor = null;
        if (text.startsWith("L") && text.indexOf(';') > 0) {
            owner = text.substring(1, text.indexOf(';'));
            name = text.substring(text.indexOf(';') + 1);
        }
        if (name.indexOf('(') > 0) {
            descriptor = name.substring(name.indexOf('('));
            name = name.substring(0, name.indexOf('('));
        }
        String key = null;
        for (String c = owner; c != null && key == null; c = hierarchy.containsKey(c) ? hierarchy.get(c).superName : null) {
            if (!hierarchy.containsKey(c)) break;
            for (String m : hierarchy.get(c).members)
                if (m.equals(name) || (descriptor == null ? m.startsWith(name + "(") : m.equals(name + descriptor))) key = m;
        }
        if (key == null) throw new IllegalStateException("mixin hedefi bulunamadı: " + owner + " " + text);
        int p = key.indexOf('(');
        String now = member(owner, key, name);
        return "L" + map(declaring(owner, key)) + ";" + now + (p < 0 ? ":" + fieldType(owner, name) : mapMethodDesc(key.substring(p)));
    }

    private final Map<String, String> fieldTypes = new HashMap<>();

    private String fieldType(String owner, String name) {
        String t = fieldTypes.get(declaring(owner, name) + "." + name);
        if (t == null) throw new IllegalStateException("alan türü bilinmiyor: " + owner + "." + name);
        return mapDesc(t);
    }

    private void fieldTypes(Map<String, byte[]> classes) {
        for (byte[] b : classes.values()) {
            String owner = new ClassReader(b).getClassName();
            new ClassReader(b).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public FieldVisitor visitField(int a, String n, String d, String s, Object v) {
                    fieldTypes.put(owner + "." + n, d);
                    return null;
                }
            }, ClassReader.SKIP_CODE);
        }
    }

    private void collect(byte[] b) {
        ClassReader cr = new ClassReader(b);
        String owner = cr.getClassName(), mixin = hierarchy.get(owner).mixinTarget;
        if (mixin == null) return;
        Map<String, String> out = refmap.computeIfAbsent(owner, k -> new TreeMap<>());
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean vis) {
                        boolean accessor = desc.endsWith("/Accessor;");
                        return desc.startsWith("Lorg/spongepowered/") ? reader(accessor) : null;
                    }
                };
            }

            private AnnotationVisitor reader(boolean accessor) {
                return new AnnotationVisitor(Opcodes.ASM9) {
                    boolean methods;

                    @Override
                    public void visit(String name, Object v) {
                        if (methods || "target".equals(name) || accessor && "value".equals(name)) {
                            String full = selector((String) v, mixin);
                            out.put((String) v, accessor ? full.substring(full.indexOf(';') + 1) : full);
                        }
                    }

                    @Override
                    public AnnotationVisitor visitAnnotation(String name, String d) { return reader(false); }

                    @Override
                    public AnnotationVisitor visitArray(String name) {
                        AnnotationVisitor av = reader(false);
                        if ("method".equals(name)) return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String n, Object v) { out.put((String) v, selector((String) v, mixin)); }
                        };
                        return av;
                    }
                };
            }
        }, ClassReader.SKIP_CODE);
    }

    // ------------------------------------------------------------------ whole mod

    /** @param outline the Minecraft outline the mod was compiled against */
    Map<String, byte[]> apply(Map<String, byte[]> mod, Map<String, byte[]> outline) {
        learn(outline);
        learn(mod);
        fieldTypes(outline);
        Map<String, byte[]> r = new TreeMap<>();
        mod.forEach((n, b) -> {
            collect(b);
            ClassWriter cw = new ClassWriter(0);
            new ClassReader(b).accept(new ClassRemapper(cw, this), 0);
            r.put(n, cw.toByteArray());
        });
        if (!missing.isEmpty()) throw new IllegalStateException("eşlemede karşılığı olmayan üyeler:\n" + String.join("\n", missing));
        return r;
    }

    String refmapJson() {
        List<String> classes = new ArrayList<>();
        refmap.forEach((c, m) -> {
            if (m.isEmpty()) return;
            List<String> e = new ArrayList<>();
            m.forEach((k, v) -> e.add("      \"" + k + "\": \"" + v + "\""));
            classes.add("    \"" + c + "\": {\n" + String.join(",\n", e) + "\n    }");
        });
        String body = "{\n" + String.join(",\n", classes) + "\n  }";
        return "{\n  \"mappings\": " + body + ",\n  \"data\": { \"named:intermediary\": " + body + " }\n}\n";
    }

    /** Access widener lines ("accessible field owner name descriptor") in runtime names. */
    String accessWidener(String text) {
        StringBuilder sb = new StringBuilder();
        for (String l : text.split("\r?\n")) {
            String[] w = l.split(" ");
            if (w[0].equals("accessWidener")) sb.append("accessWidener v2 intermediary");
            else if (w[1].equals("class")) sb.append(w[0]).append(" class ").append(map(w[2]));
            else sb.append(w[0]).append(' ').append(w[1]).append(' ').append(map(w[2])).append(' ')
                        .append(member(w[2], w[1].equals("field") ? w[3] : w[3] + w[4], w[3])).append(' ').append(w[1].equals("field") ? mapDesc(w[4]) : mapMethodDesc(w[4]));
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Access transformer lines ("public owner member # comment"). */
    String accessTransformer(String text) {
        StringBuilder sb = new StringBuilder();
        for (String l : text.split("\r?\n")) {
            String[] w = l.split(" ");
            sb.append(w[0]).append(' ').append(w[1]).append(' ').append(member(w[1].replace('.', '/'), w[2], w[2])).append(" # ").append(w[2]).append('\n');
        }
        return sb.toString();
    }
}
