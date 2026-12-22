import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Builds the frozen test jars from bench/fixtures. Usage:
 * Fixtures &lt;bench folder&gt; &lt;mapping cache&gt; &lt;engine.jar&gt; [--kotlin &lt;Gradle lib folder&gt;] [--koru]
 */
public final class Fixtures {
    private static Path bench, src, jars, refs;

    public static void main(String[] a) throws Exception {
        bench = Path.of(a[0]).toAbsolutePath();
        Path cache = Path.of(a[1]), engine = Path.of(a[2]);
        List<String> rest = Arrays.asList(a).subList(3, a.length);
        src = bench.resolve("fixtures");
        jars = Files.createDirectories(bench.resolve("jars"));
        refs = Files.createDirectories(jars.resolve("ref"));

        Map<String, byte[]> plain = Compiler.compile(sources("plain"), List.of(), "-g", "--release", "8");
        save("duz", app(plain, "sample.plain.Main"));
        save("modern", app(Compiler.compile(sources("modern"), List.of(), "-g", "--release", "21"), "sample.modern.Main"));
        save("adsiz", app(Obf.apply(plain, "sample/plain/Main"), "sample.plain.Main"));
        if (rest.contains("--kotlin")) save("kotlin", app(kotlin(Path.of(rest.get(rest.indexOf("--kotlin") + 1))), "sample.kotlin.MainKt"));
        fabric(cache);
        forge(cache);
        broken(plain);
        Map<String, byte[]> marks = Compiler.compile(Compiler.outlines(List.of(text("stubs/errorprone.txt")), "8"), List.of(), "--release", "8");
        save(refs.resolve("errorprone.jar"), Zips.jar(marks), marks.size());
        for (String[] p : new String[][]{{"korumali", ",\"packVault\":false,\"antiTamper\":false,\"verifyIntegrity\":false"}, {"kasa", ""}})
            if (rest.contains("--koru") || !Files.exists(jars.resolve(p[0] + ".jar"))) protect(engine, p[0], p[1]);
    }

    private static Map<String, String> sources(String folder) throws IOException {
        Map<String, String> r = new TreeMap<>();
        Zips.folder(src.resolve(folder)).forEach((k, v) -> { if (k.endsWith(".java")) r.put(k, new String(v, StandardCharsets.UTF_8)); });
        return r;
    }

    private static String text(String file) throws IOException { return Files.readString(src.resolve(file)); }

    private static Map<String, byte[]> app(Map<String, byte[]> classes, String main) {
        Map<String, byte[]> r = new TreeMap<>(classes);
        r.put("META-INF/MANIFEST.MF", ("Manifest-Version: 1.0\r\nMain-Class: " + main + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static void save(String name, Map<String, byte[]> files) throws IOException { save(jars.resolve(name + ".jar"), Zips.jar(files), files.keySet().stream().filter(n -> n.endsWith(".class")).count()); }

    private static void save(Path file, byte[] data, long classes) throws IOException {
        Files.write(file, data);
        System.out.printf("%-22s %7.1f KB  %d sınıf%n", bench.relativize(file), data.length / 1024.0, classes);
    }

    private static int run(List<String> cmd) throws Exception {
        return new ProcessBuilder(cmd).inheritIO().start().waitFor();
    }

    private static String java() { return Path.of(System.getProperty("java.home"), "bin", "java").toString(); }

    /** The Kotlin compiler that every Gradle distribution carries; it is not part of this repository. */
    private static Map<String, byte[]> kotlin(Path lib) throws Exception {
        List<String> cp = new ArrayList<>();
        String stdlib = null;
        try (var s = Files.list(lib)) {
            for (Path p : (Iterable<Path>) s.sorted()::iterator) {
                String n = p.getFileName().toString();
                if (n.matches("kotlin-stdlib-[\\d.]+\\.jar")) stdlib = p.toString();
                // the decompiled sources are compiled against these two
                if (n.matches("(kotlin-stdlib|annotations)-[\\d.]+\\.jar")) Files.copy(p, Files.createDirectories(bench.resolve("lib")).resolve(n), StandardCopyOption.REPLACE_EXISTING);
                if (n.matches("(kotlin-(stdlib|compiler-embeddable|script-runtime|reflect|daemon-embeddable)|annotations|kotlinx-coroutines-core-jvm)-.*\\.jar")) cp.add(p.toString());
            }
        }
        Path out = Files.createTempDirectory("bench-kotlin");
        List<String> cmd = new ArrayList<>(List.of(java(), "-cp", String.join(System.getProperty("path.separator"), cp), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib", "-no-reflect", "-nowarn", "-jvm-target", "17", "-module-name", "sample", "-cp", stdlib, "-d", out.toString()));
        for (String s : Zips.folder(src.resolve("kotlin")).keySet()) cmd.add(src.resolve("kotlin").resolve(s).toString());
        if (run(cmd) != 0) throw new IllegalStateException("Kotlin derlenemedi");
        return Zips.folder(out);
    }

    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private static void fabric(Path cache) throws Exception {
        Map<String, byte[]> outline = Compiler.compile(Compiler.outlines(List.of(text("stubs/minecraft.txt"), text("stubs/libraries.txt"), text("stubs/fabric.txt")), "21"), List.of(), "--release", "21", "-parameters");
        Path api = refs.resolve("fabric-api.jar"), lib = refs.resolve("rubylib.jar");
        save(api, Zips.jar(outline), outline.size());
        Map<String, byte[]> library = Compiler.compile(sources("fabric-lib"), List.of(), "-g", "--release", "21");
        save(lib, Zips.jar(library), library.size());
        Map<String, byte[]> mod = Compiler.compile(sources("fabric"), List.of(api, lib), "-g", "--release", "21");
        save(refs.resolve("fabric.jar"), Zips.jar(mod), mod.size());

        Names names = Names.intermediary(cache, "1.21.1");
        Map<String, byte[]> r = names.apply(mod, outline);
        r.putAll(Zips.folder(src.resolve("fabric-res")));
        r.put("rubymod-refmap.json", utf8(names.refmapJson()));
        r.put("rubymod.accesswidener", utf8(names.accessWidener(new String(r.get("rubymod.accesswidener"), StandardCharsets.UTF_8))));
        library.put("fabric.mod.json", Files.readAllBytes(src.resolve("fabric-lib/fabric.mod.json")));
        r.put("META-INF/jars/rubylib-1.0.0.jar", Zips.jar(library));
        r.put("META-INF/MANIFEST.MF", utf8("Manifest-Version: 1.0\r\nFabric-Mapping-Namespace: intermediary\r\nFabric-Minecraft-Version: 1.21.1\r\n\r\n"));
        save("fabric", r);

        // the same mod the way Fabric API is shipped: the outer jar has no class at all, everything is in the jar inside
        Map<String, byte[]> pack = new TreeMap<>();
        pack.put("fabric.mod.json", utf8("{\n  \"schemaVersion\": 1,\n  \"id\": \"rubypack\",\n  \"version\": \"1.0.0\",\n  \"name\": \"Ruby Pack\",\n"
                + "  \"depends\": { \"minecraft\": \"~1.21.1\" },\n  \"jars\": [ { \"file\": \"META-INF/jars/rubymod-1.0.0.jar\" } ]\n}\n"));
        pack.put("META-INF/jars/rubymod-1.0.0.jar", Files.readAllBytes(jars.resolve("fabric.jar")));
        pack.put("META-INF/MANIFEST.MF", utf8("Manifest-Version: 1.0\r\n\r\n"));
        save("icice", pack);
    }

    private static void forge(Path cache) throws Exception {
        Map<String, byte[]> outline = Compiler.compile(Compiler.outlines(List.of(text("stubs/minecraft.txt"), text("stubs/libraries.txt"), text("stubs/forge.txt")), "20"), List.of(), "--release", "17", "-parameters");
        Path api = refs.resolve("forge-api.jar"), lib = refs.resolve("forgelib.jar");
        save(api, Zips.jar(outline), outline.size());
        Map<String, byte[]> library = Compiler.compile(sources("forge-lib"), List.of(), "-g", "--release", "17");
        save(lib, Zips.jar(library), library.size());
        Map<String, byte[]> mod = Compiler.compile(sources("forge"), List.of(api, lib), "-g", "--release", "17");
        save(refs.resolve("forge.jar"), Zips.jar(mod), mod.size());

        Names names = Names.srg(cache, "1.20.1");
        Map<String, byte[]> r = names.apply(mod, outline);
        r.putAll(Zips.folder(src.resolve("forge-res")));
        r.put("META-INF/accesstransformer.cfg", utf8(names.accessTransformer(new String(r.get("META-INF/accesstransformer.cfg"), StandardCharsets.UTF_8))));
        r.put("META-INF/jarjar/metadata.json", r.remove("META-INF/jarjar.json"));
        r.put("META-INF/jarjar/forgelib-1.0.jar", Zips.jar(library));
        r.put("META-INF/MANIFEST.MF", utf8("Manifest-Version: 1.0\r\nSpecification-Title: gearmod\r\nImplementation-Version: 2.0.1\r\n\r\n"));
        save("forge", r);
    }

    private static void broken(Map<String, byte[]> plain) throws Exception {
        Broken b = new Broken();
        byte[] jar = b.build(plain);
        save(jars.resolve("bozuk.jar"), jar, plain.size() + b.canaries.size());
        StringBuilder sb = new StringBuilder();
        b.canaries.forEach((k, v) -> sb.append(k).append('\t').append(v).append('\n'));
        Files.writeString(jars.resolve("bozuk.txt"), sb.toString());

        // the same jar as "duz", cut off at 60 percent: the directory at the end is gone
        byte[] whole = Files.readAllBytes(jars.resolve("duz.jar"));
        byte[] cut = Arrays.copyOf(whole, whole.length * 6 / 10);
        save(jars.resolve("kesik.jar"), cut, 0);
        Map<String, byte[]> left = new TreeMap<>();
        for (int at = 0; at + 30 <= cut.length && u4(cut, at) == 0x04034b50; ) {
            int size = u4(cut, at + 18), name = u2(cut, at + 26), extra = u2(cut, at + 28);
            int end = at + 30 + name + extra + size;
            if (end > cut.length) break;
            String n = new String(cut, at + 30, name, StandardCharsets.UTF_8);
            if (n.endsWith(".class")) left.put(n, plain.get(n));
            at = end;
        }
        save(refs.resolve("kesik.jar"), Zips.jar(left), left.size());
    }

    private static int u2(byte[] b, int at) { return b[at] & 0xFF | (b[at + 1] & 0xFF) << 8; }

    private static int u4(byte[] b, int at) { return u2(b, at) | u2(b, at + 2) << 16; }

    /**
     * JarGlass's own protector on "duz". By default every class is inside one encrypted file with only a loader visible, and the
     * program stops when a class was changed; both would hide from a measurement what happens to all the other layers.
     * Hence two jars: "kasa" with everything, "korumali" without those two.
     * The output differs every time, so each jar is made once and then kept.
     */
    private static void protect(Path engine, String name, String options) throws Exception {
        String json = "{\"input\":\"" + slashes(jars.resolve("duz.jar")) + "\",\"output\":\"" + slashes(jars.resolve(name + ".jar")) + "\"" + options + "}";
        if (run(List.of(java(), "-jar", engine.toString(), "protect", Base64.getEncoder().encodeToString(utf8(json)))) != 0) throw new IllegalStateException("koruma başarısız");
    }

    private static String slashes(Path p) { return p.toString().replace('\\', '/'); }
}
