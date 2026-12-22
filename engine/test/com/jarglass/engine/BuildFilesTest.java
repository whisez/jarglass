package com.jarglass.engine;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.*;

import static org.junit.jupiter.api.Assertions.*;

/** Üretilen Gradle projesi: sürümler mod dosyasından, bilinmeyen boş, jar'dan gelen metin betiğe sızamaz. */
class BuildFilesTest {
    @TempDir Path dir;
    private final List<String> asked = new ArrayList<>();
    private BuildFiles.Repository before;

    @BeforeEach void offline() { before = BuildFiles.repository; BuildFiles.repository = (url, accept) -> { asked.add(url); return null; }; }
    @AfterEach void restore() { BuildFiles.repository = before; }

    private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static byte[] zip(Map<String, byte[]> entries) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) { for (var e : entries.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); z.write(e.getValue()); } }
        return out.toByteArray();
    }

    static Map<String, byte[]> classes(Path dir, String release, String... nameAndSource) throws IOException {
        Path out = Files.createTempDirectory(dir, "c"), src = Files.createTempDirectory(dir, "s");
        List<String> args = new ArrayList<>(List.of("-proc:none", "-nowarn", "-Xlint:none", "--release", release, "-d", out.toString()));
        for (int i = 0; i < nameAndSource.length; i += 2) {
            Path f = src.resolve(nameAndSource[i] + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f, nameAndSource[i + 1]);
            args.add(f.toString());
        }
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, java.io.OutputStream.nullOutputStream(), java.io.OutputStream.nullOutputStream(), args.toArray(new String[0])));
        Map<String, byte[]> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(out)) { for (Path p : s.filter(Files::isRegularFile).toList()) m.put(out.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p)); }
        return m;
    }

    /** The whole engine on a jar, without mappings. */
    static Path decompile(Path dir, String name, Map<String, byte[]> entries) throws Exception {
        Path jar = dir.resolve(name), out = dir.resolve(name.replace(".jar", "-src"));
        Files.write(jar, zip(entries));
        DecompileJob.Config c = new DecompileJob.Config();
        c.input = jar.toString();
        c.output = out.toString();
        c.mapping = "none";
        c.zip = false;
        c.cacheDir = dir.resolve("cache").toString();
        new DecompileJob(c).run();
        return out;
    }

    private BuildFiles.Project project(Map<String, byte[]> entries) throws IOException {
        JarContents jar = JarContents.read("m.jar", zip(entries));
        DecompileJob.Unit u = new DecompileJob.Unit();
        u.label = "Ana JAR";
        u.jar = jar;
        u.analysis = Analyzer.analyze(jar, false);
        return BuildFiles.collect(dir.resolve("p"), List.of(u), null, "Mojang (resmi)", new DecompileJob.Config());
    }

    @Test
    void fabricVersionsComeFromTheMod() throws Exception {
        var p = project(Map.of("fabric.mod.json", b("{\"id\":\"m\",\"version\":\"1.0\",\"depends\":{\"minecraft\":\"~1.20.1\",\"fabricloader\":\">=0.15.11\",\"fabric-api\":\">=0.92.2+1.20.1\",\"cloth-config\":\">=11\"},\"accessWidener\":\"m.aw\"}"),
                "m.aw", b("accessWidener v2 named\n"), "META-INF/MANIFEST.MF", b("Manifest-Version: 1.0\nFabric-Loom-Version: 1.7.4\nFabric-Gradle-Version: 8.10\n\n")));
        assertEquals("fabric", p.kind);
        assertEquals(17, p.toolchain);
        String props = BuildFiles.properties(p), script = BuildFiles.script(p);
        for (String s : List.of("minecraft_version=1.20.1\n", "loader_version=0.15.11\n", "fabric_api_version=0.92.2+1.20.1\n", "loom_version=1.7.4\n")) assertTrue(props.contains(s), props);
        assertTrue(script.contains("accessWidenerPath = file('src/main/resources/m.aw')"), script);
        assertTrue(script.contains("//   cloth-config >=11"), script);
        assertEquals("8.10", BuildFiles.gradle(p));
        assertEquals(List.of(), p.unknownVersions());
        assertEquals(List.of(), asked, "her şey jar'da yazıyorken ağa çıkılmaz");
    }

    @Test
    void unknownVersionsStayEmptyAndStopTheBuild() throws Exception {
        var p = project(Map.of("fabric.mod.json", b("{\"id\":\"m\",\"depends\":{\"minecraft\":\"*\",\"fabric-api\":\"*\"}}")));
        assertEquals(Set.of("minecraft_version", "loader_version", "loom_version", "fabric_api_version"), new HashSet<>(p.unknownVersions()));
        String props = BuildFiles.properties(p);
        assertTrue(props.contains("minecraft_version=\n") && props.contains("# BİLİNMİYOR"), props);
        assertTrue(BuildFiles.settings(p).contains("throw new GradleException"));
        assertTrue(BuildFiles.script(p).contains("SÜRÜMÜ BİLİNMEYEN"));
        assertTrue(asked.stream().allMatch(u -> u.startsWith("https://maven.fabricmc.net/")), asked.toString());
    }

    @Test
    void forgeAndNeoForge() throws Exception {
        String toml = "modLoader=\"javafml\"\nloaderVersion=\"[47,)\"\n[[mods]]\nmodId=\"g\"\nversion=\"2.0\"\n[[dependencies.g]]\nmodId=\"%s\"\nversionRange=\"%s\"\n[[dependencies.g]]\nmodId=\"minecraft\"\nversionRange=\"%s\"\n[[dependencies.g]]\nmodId=\"jei\"\nmandatory=false\nversionRange=\"[15,)\"\n";
        var f = project(Map.of("META-INF/mods.toml", b(String.format(toml, "forge", "[47.2.0,)", "[1.20.1,1.21)")), "META-INF/accesstransformer.cfg", b("public net.minecraft.X f_1_\n")));
        assertEquals("forge", f.kind);
        assertEquals("47.2.0", f.versions.get("forge_version").value());
        assertEquals("1.20.1", f.versions.get("minecraft_version").value());
        assertTrue(BuildFiles.script(f).contains("accessTransformer = file('src/main/resources/META-INF/accesstransformer.cfg')"));
        assertTrue(BuildFiles.script(f).contains("jei [15,) (isteğe bağlı)"));
        var only = project(Map.of("META-INF/mods.toml", b(String.format(toml, "forge", "[47,)", "[1.20.1]"))));
        assertEquals(List.of("forge_version"), only.unknownVersions(), "yalnız ana sürüm yazıyorsa tam sürüm uydurulmaz");
        var n = project(Map.of("META-INF/neoforge.mods.toml", b(String.format(toml, "neoforge", "[21.1.77,)", "[1.21.1,1.22)"))));
        assertEquals("neoforge", n.kind);
        assertEquals(21, n.toolchain);
        assertTrue(BuildFiles.script(n).contains("id 'net.neoforged.moddev'") && BuildFiles.properties(n).contains("neoforge_version=21.1.77\n"));
        assertEquals(List.of(), asked, "Forge ve NeoForge için ağa çıkılmaz");
    }

    @Test
    void oldForgeUsesItsMcpNames() throws Exception {
        var p = project(Map.of("mcmod.info", b("[{\"modid\":\"old\",\"version\":\"1\",\"mcversion\":\"1.12.2\"}]")));
        assertEquals(List.of("forge_version", "mcp_version"), p.unknownVersions(), "1.12.2 için resmi eşleme yok, MCP sürümü sorulur");
        assertFalse(BuildFiles.script(p).contains("'official'"));
        p.mapping = "MCP stable_39-1.12 + snapshot_20180814-1.12";
        assertEquals("legacyforge", p.kind);
        assertTrue(BuildFiles.script(p).contains("mappings channel: 'stable', version: '39-1.12'"));
        assertEquals(8, p.toolchain);
    }

    @Test
    void textFromTheJarCannotBecomeCode() throws Exception {
        String evil = "1.0'\\n}; println 'EVIL'; //\\u000aprintln('EVIL')\\\\";
        var p = project(Map.of("fabric.mod.json", b("{\"id\":\"m'EVIL\",\"version\":\"" + evil + "\",\"depends\":{\"minecraft\":\">=1.20.1\\nEVIL\",\"fabricloader\":\"" + evil + "\",\"x\\nEVIL()\":\"\\nEVIL()\"},\"accessWidener\":\"a'+EVIL+'.aw\"}"),
                "a'+EVIL+'.aw", b(""), "META-INF/MANIFEST.MF", b("Manifest-Version: 1.0\nMain-Class: a'); EVIL('\nImplementation-Title: \\u0027);EVIL('\n\n")));
        for (String text : List.of(BuildFiles.script(p), BuildFiles.settings(p), BuildFiles.properties(p)))
            for (String line : text.split("\n")) {
                String code = line.replaceAll("'(?:\\\\.|[^'\\\\])*'", "''"); // without string literals
                int comment = line.startsWith("#") ? 0 : code.indexOf("//");
                assertFalse((comment < 0 ? code : code.substring(0, comment)).contains("EVIL"), line);
                assertFalse(line.replaceAll("\\\\\\\\", "").contains("\\u"), line);
            }
    }

    @Test
    void aPlainProjectCompilesWithItsNestedAndVersionedParts() throws Exception {
        Map<String, byte[]> lib = classes(dir, "8", "q/Lib", "package q; public class Lib { public static String hi() { return \"hi\"; } }");
        Path libJar = dir.resolve("lib.jar");
        Files.write(libJar, zip(lib));
        Map<String, byte[]> all = new TreeMap<>(classes(dir, "8", "p/Main", "package p; public class Main { static String v() { return \"8\"; } public static void main(String[] a) { System.out.println(v() + a.length); } }"));
        Path out = Files.createTempDirectory(dir, "use");
        Path src = dir.resolve("Uses.java");
        Files.writeString(src, "package p; public class Uses { String s = q.Lib.hi(); }");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, java.io.OutputStream.nullOutputStream(), java.io.OutputStream.nullOutputStream(), "--release", "8", "-cp", libJar.toString(), "-d", out.toString(), src.toString()));
        all.put("p/Uses.class", Files.readAllBytes(out.resolve("p/Uses.class")));
        for (var e : classes(dir, "11", "p/Main", "package p; public class Main { static String v() { return \"11\"; } public static void main(String[] a) { System.out.println(v() + a.length); } }").entrySet()) all.put("META-INF/versions/11/" + e.getKey(), e.getValue());
        all.put("META-INF/jars/lib-1.0.jar", Files.readAllBytes(libJar));
        all.put("META-INF/MANIFEST.MF", b("Manifest-Version: 1.0\nMain-Class: p.Main\nMulti-Release: true\n\n"));
        all.put("META-INF/OLD.SF", b("x"));
        all.put("data/x.txt", b("x"));
        Path root = decompile(dir, "app-1.jar", all);

        String script = Files.readString(root.resolve("build.gradle"));
        for (String s : List.of("options.release = 8", "options.release = 11", "mainClass = 'p.Main'", "implementation files('libs/lib-1.0.jar')", "into('META-INF/versions/11')", "attributes('Multi-Release': 'true')", "META-INF/*.SF"))
            assertTrue(script.contains(s), s + "\n" + script);
        assertArrayEquals(Files.readAllBytes(libJar), Files.readAllBytes(root.resolve("src/main/resources/META-INF/jars/lib-1.0.jar")), "iç içe jar özgün yerinde ve aynı");
        assertTrue(Files.exists(root.resolve("src/main/resources/data/x.txt")) && Files.exists(root.resolve("src/main/java/p/Main.java")));
        var report = com.google.gson.JsonParser.parseString(Files.readString(root.resolve("rapor.json"))).getAsJsonObject();
        var c = report.getAsJsonObject("project").getAsJsonObject("compile");
        assertTrue(c.get("skipped").isJsonNull() && c.get("errors").getAsInt() == 0, c.toString());
        assertEquals(3, c.get("files").getAsInt());
        assertEquals(List.of(), asked);
    }

    @Test
    void theCheckSeesWhatOneFileAloneHides() throws Exception {
        BuildFiles.Project p = new BuildFiles.Project();
        p.root = dir.resolve("broken");
        p.kind = "java";
        p.java = 17;
        Path src = p.root.resolve("src/main/java/p");
        Files.createDirectories(src);
        Files.writeString(src.resolve("A.java"), "package p; class A { void renamed() {} }");
        Files.writeString(src.resolve("B.java"), "package p; class B {\n void b(A a) { a.original(); } }");
        Files.writeString(src.resolve("C.java"), "package p; class C { com.missing.Thing t; }");
        ProjectCheck.Result r = ProjectCheck.run(p, dir.resolve("t"), 60_000);
        assertFalse(r.ok());
        assertTrue(r.failed.get("src/main/java/p/B.java").startsWith("satır 2:"), r.failed.toString());
        assertEquals(Set.of("com.missing"), r.missingPackages);
        p.kind = "fabric";
        assertNotNull(ProjectCheck.run(p, dir.resolve("t"), 60_000).skipped);
    }

    @Test
    void librariesFromPomAndFromUse() throws Exception {
        String pom = "<project><properties><v>2.11.0</v></properties><version>1</version><dependencies>"
                + "<dependency><groupId>com.google.code.gson</groupId><artifactId>gson</artifactId><version>${v}</version></dependency>"
                + "<dependency><groupId>a</groupId><artifactId>b</artifactId><version>${nowhere}</version><scope>provided</scope></dependency>"
                + "<dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4</version><scope>test</scope></dependency>"
                + "<dependency><groupId>x'y</groupId><artifactId>z</artifactId></dependency></dependencies></project>";
        assertEquals(List.of(new Dependencies.Library("com.google.code.gson:gson", "2.11.0", "implementation", "jar içindeki pom.xml", 0),
                new Dependencies.Library("a:b", null, "compileOnly", "jar içindeki pom.xml, ama sürümü orada yazmıyor", 0)), Dependencies.pom(b(pom)));
        assertEquals(List.of(), Dependencies.pom(b("<!DOCTYPE p [<!ENTITY e SYSTEM \"file:///c:/x\">]>" + pom)), "dış varlık tanımlayan pom okunmaz");

        org.objectweb.asm.ClassWriter w = new org.objectweb.asm.ClassWriter(0);
        w.visit(52, 1, "p/A", null, "java/lang/Object", null);
        w.visitField(1, "l", "Lorg/slf4j/Logger;", null, null).visitEnd();
        w.visitField(1, "u", "Lsun/misc/Unsafe;", null, null).visitEnd();
        w.visitField(1, "o", "Lcom/nobody/Thing;", null, null).visitEnd();
        w.visitEnd();
        Path jar = dir.resolve("a.jar");
        Files.write(jar, zip(Map.of("p/A.class", w.toByteArray())));
        JarContents jc = JarContents.read(jar);
        Dependencies.Result r = Dependencies.find(jar, Set.of(), List.of(), jc, Analyzer.analyze(jc, false), "java");
        assertEquals("org.slf4j:slf4j-api", r.libraries.get(0).coordinates());
        assertNull(r.libraries.get(0).version());
        assertEquals(Map.of("com.nobody", 1), r.unknownPackages);
        assertEquals(Set.of("sun.misc"), r.internal);
    }
}
