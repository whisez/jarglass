package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Testlerin kendi örneklerini derleyen, ProGuard gibi küçülten ve bütün işten geçiren yardımcılar. */
final class Samples {
    private Samples() {}

    static Map<String, byte[]> compile(Path dir, String tag, int release, Map<String, String> sources, Path... classpath) throws IOException {
        Path out = dir.resolve(tag);
        List<String> args = new ArrayList<>(List.of("-proc:none", "-nowarn", "--release", "" + release, "-d", out.toString()));
        if (classpath.length > 0) args.addAll(List.of("-cp", String.join(java.io.File.pathSeparator, Stream.of(classpath).map(Path::toString).toList())));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = dir.resolve(tag + "-src").resolve(e.getKey() + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(new String[0])), err::toString);
        return tree(out);
    }

    static Map<String, byte[]> tree(Path root) throws IOException {
        Map<String, byte[]> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) m.put(root.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
        }
        return m;
    }

    static Path jar(Path file, Map<String, byte[]> entries) throws IOException {
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(file))) {
            for (var e : entries.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); z.write(e.getValue()); }
        }
        return file;
    }

    static byte[] text(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    /** Renames like a shrinker ("p/A" and "p/A.member" -> new name) and drops what one drops: debug data, generics, nesting. */
    static Map<String, byte[]> shrink(Map<String, byte[]> classes, Map<String, String> names, boolean keepSourceFile) {
        Remapper r = new Remapper(Opcodes.ASM9) {
            @Override public String map(String n) { return names.getOrDefault(n, n); }
            private String member(String owner, String n, String d) { return names.getOrDefault(owner + "." + n + d, names.getOrDefault(owner + "." + n, names.getOrDefault("*." + n, n))); }
            @Override public String mapMethodName(String o, String n, String d) { return n.startsWith("<") ? n : member(o, n, d); }
            @Override public String mapFieldName(String o, String n, String d) { return member(o, n, d); }
            @Override public String mapInvokeDynamicMethodName(String n, String d) { return names.getOrDefault("*." + n, n); }
            @Override public String mapInvokeDynamicMethodName(String n, String d, Handle b, Object... a) { return names.getOrDefault("*." + n, n); }
        };
        Map<String, byte[]> out = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            ClassReader cr = new ClassReader(e.getValue());
            ClassWriter cw = new ClassWriter(0);
            cr.accept(new ClassVisitor(Opcodes.ASM9, new ClassRemapper(cw, r)) {
                @Override public void visit(int v, int a, String n, String s, String sup, String[] i) { super.visit(v, a, n, null, sup, i); }
                @Override public void visitSource(String s, String d) { if (keepSourceFile) super.visitSource(s, null); }
                @Override public void visitInnerClass(String n, String o, String i, int a) {}
                @Override public void visitOuterClass(String o, String n, String d) {}
                @Override public void visitNestHost(String h) {}
                @Override public void visitNestMember(String m) {}
                @Override public FieldVisitor visitField(int a, String n, String d, String s, Object v) { return super.visitField(a, n, d, null, v); }
                @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] x) {
                    return new MethodVisitor(Opcodes.ASM9, super.visitMethod(a, n, d, null, x)) {
                        @Override public void visitLocalVariable(String n, String d, String s, Label b, Label e, int i) {}
                        @Override public void visitLineNumber(int l, Label b) {}
                    };
                }
            }, 0);
            out.put(names.getOrDefault(cr.getClassName(), cr.getClassName()) + ".class", cw.toByteArray());
        }
        return out;
    }

    static DecompileJob.Config config(Path dir, Path jar) {
        DecompileJob.Config c = new DecompileJob.Config();
        c.input = jar.toString();
        c.output = dir.resolve("cikti").toString();
        c.cacheDir = dir.resolve("cache").toString();
        c.zip = false;
        c.threads = 2;
        return c;
    }

    static Path run(DecompileJob.Config c) throws Exception {
        new DecompileJob(c).run();
        return Path.of(c.output);
    }

    static String source(Path out, String cls) throws IOException { return Files.readString(out.resolve("src/main/java").resolve(cls + ".java")); }

    /** Compiles every source of an output and calls the static text() of one of its classes. */
    static String recompiledText(Path dir, Path out, String main) throws Exception {
        Map<String, String> src = new TreeMap<>();
        tree(out.resolve("src/main/java")).forEach((n, b) -> src.put(n.substring(0, n.length() - 5), new String(b, StandardCharsets.UTF_8)));
        String tag = "yeniden" + System.nanoTime();
        compile(dir, tag, 17, src);
        return text(dir.resolve(tag), main);
    }

    static String text(Path classes, String main) throws Exception {
        try (URLClassLoader l = new URLClassLoader(new java.net.URL[]{classes.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            return String.valueOf(l.loadClass(main.replace('/', '.')).getMethod("text").invoke(null));
        }
    }

    /** A Minecraft version that does not exist, with tiny mapping files, so nothing has to be fetched. */
    static void cache(Path cache, String version) throws IOException {
        String url = "https://localhost.invalid/";
        write(cache.resolve("mojang/version_manifest_v2.json"), "{\"versions\":[{\"id\":\"" + version + "\",\"type\":\"release\",\"url\":\"" + url + "v.json\"}]}");
        write(cache.resolve("mojang/" + version + "/version.json"), "{\"downloads\":{\"client_mappings\":{\"url\":\"" + url + "client.txt\"}}}");
        write(cache.resolve("mojang/" + version + "/client.txt"), """
                net.minecraft.world.Beast -> aaa:
                    int health -> a
                    void tick() -> b
                    boolean bite(net.minecraft.world.Beast,int) -> c
                net.minecraft.world.Beast$Mood -> aaa$a:
                    int level -> a
                """);
        Files.createDirectories(cache.resolve("fabric"));
        jar(cache.resolve("fabric/intermediary-" + version + "-v2.jar"), Map.of("mappings/mappings.tiny", text("""
                tiny\t2\t0\tofficial\tintermediary
                c\taaa\tnet/minecraft/class_100
                \tf\tI\ta\tfield_101
                \tm\t()V\tb\tmethod_102
                \tm\t(Laaa;I)Z\tc\tmethod_103
                c\taaa$a\tnet/minecraft/class_100$class_104
                \tf\tI\ta\tfield_105
                """)));
        Files.createDirectories(cache.resolve("forge"));
        jar(cache.resolve("forge/mcp_config-" + version + ".zip"), Map.of("config/joined.tsrg", text("""
                tsrg2 obf srg id
                aaa net/minecraft/world/Beast 1
                \ta f_101_ 2
                \tb ()V m_102_ 3
                \tc (Laaa;I)Z m_103_ 4
                """)));
    }

    private static void write(Path p, String s) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, s);
    }
}
