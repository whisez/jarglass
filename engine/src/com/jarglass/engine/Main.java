package com.jarglass.engine;

import com.jarglass.cancel.ParentWatch;
import com.jarglass.engine.deobf.DeobfPipeline;
import com.jarglass.engine.protect.JarProtector;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CLI entry.
 *   analyze   <jar>
 *   decompile <base64-json-config>
 *   versions  <cacheDir>
 */
public final class Main {
    /** Windows hands arguments over in the system code page, which cannot hold every file name: those come encoded. */
    static String argument(String a) {
        return a.startsWith("b64:") ? new String(Base64.getDecoder().decode(a.substring(4)), StandardCharsets.UTF_8) : a;
    }

    /** The message of an error in words the user can act on. */
    static String explain(Throwable t) {
        if (t instanceof StackOverflowError) return "Kod işlenemeyecek kadar iç içe geçmiş (yığın taştı)";
        if (t instanceof OutOfMemoryError) return "Bellek yetmedi (" + t.getMessage() + ")";
        if (t instanceof java.nio.file.NoSuchFileException || t instanceof java.io.FileNotFoundException) return "Dosya bulunamadı: " + t.getMessage();
        if (t instanceof java.nio.file.AccessDeniedException) return "Erişim engellendi: " + t.getMessage();
        return t.getMessage() != null ? t.getMessage() : t.toString();
    }

    public static void main(String[] args) {
        // Turkish (and other) locales break case-insensitive ASCII handling ("META-INF" -> "meta-ınf").
        java.util.Locale.setDefault(java.util.Locale.ROOT);
        Out.init();
        ParentWatch.start();
        for (int i = 0; i < args.length; i++) args[i] = argument(args[i]);
        if (args.length < 1) {
            System.err.println("usage: analyze <jar> | inventory <jar> | decompile <base64 json> | versions <cacheDir>");
            System.exit(2);
        }
        int code = 0;
        try {
            switch (args[0]) {
                case "analyze" -> {
                    Path p = Paths.get(args[1]).toAbsolutePath();
                    JarContents jar = JarContents.read(p);
                    for (String n : jar.notes) Out.warn(n);
                    Analyzer.Result r = Analyzer.analyze(jar, true);
                    r.path = p.toString();
                    Out.emitObject("analysis", r);
                }
                case "inventory" -> {
                    Path p = Paths.get(args[1]).toAbsolutePath();
                    JarContents jar = JarContents.read(p);
                    JarInventory.Report r = JarInventory.build(jar);
                    Out.emitObject("inventory", r);
                }
                case "bytecode" -> {
                    Path p = Paths.get(args[1]).toAbsolutePath();
                    String className = args[2]; // internal name, '/'-separated, no ".class"
                    JarContents jar = JarContents.read(p);
                    byte[] bytes = jar.entries.get(className + ".class");
                    if (bytes == null) {
                        for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
                            if (!JarContents.isNestedJar(e.getKey())) continue;
                            try {
                                JarContents nested = JarContents.read(e.getKey(), e.getValue());
                                byte[] nb = nested.entries.get(className + ".class");
                                if (nb != null) { bytes = nb; break; }
                            } catch (Exception ignored) {}
                        }
                    }
                    if (bytes == null) throw new IllegalArgumentException("Sınıf bulunamadı: " + className);
                    BytecodeInspector.Report r = BytecodeInspector.inspect(bytes);
                    Out.emitObject("bytecode", r);
                }
                case "source-bytecode" -> {
                    // source-bytecode <output root> <unit> <class>...
                    Path jar = OutputIndex.jar(Paths.get(args[1]).toAbsolutePath(), Integer.parseInt(args[2]));
                    try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile())) {
                        List<BytecodeInspector.Report> reports = new ArrayList<>();
                        for (int i = 3; i < args.length; i++) {
                            java.util.zip.ZipEntry e = zf.getEntry(args[i] + ".class");
                            if (e == null) throw new IllegalArgumentException("Sınıf bulunamadı: " + args[i]);
                            BytecodeInspector.Report r = BytecodeInspector.inspect(zf.getInputStream(e).readAllBytes());
                            r.fullListing = null; // the methods carry the same text
                            reports.add(r);
                        }
                        Out.emit("bytecode", new LinkedHashMap<>(Map.of("classes", reports)));
                    }
                }
                case "source-engine" -> {
                    // source-engine <output root> <unit> <top-level class> <engine>
                    long t0 = System.currentTimeMillis();
                    String src = OutputIndex.decompileWith(OutputIndex.jar(Paths.get(args[1]).toAbsolutePath(), Integer.parseInt(args[2])), args[3], args[4]);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("source", src);
                    m.put("ms", System.currentTimeMillis() - t0);
                    Out.emit("source", m);
                }
                case "usages" -> // usages <output root> <owner> <class|method|field> <name> [desc]
                    Out.emit("usages", OutputIndex.usages(Paths.get(args[1]).toAbsolutePath(), args[2], args[3], args.length > 4 ? args[4] : "", args.length > 5 ? args[5] : ""));
                case "rename" -> {
                    // rename <output root> <base64 json: kind, cls, name, desc, to, sure>
                    com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(new String(Base64.getDecoder().decode(args[2]), StandardCharsets.UTF_8)).getAsJsonObject();
                    SourceRename.Op op = new SourceRename.Op(o.get("kind").getAsString(), o.get("cls").getAsString(), o.get("name").getAsString(), o.get("desc").getAsString(), o.get("to").getAsString());
                    try {
                        Out.emit("renamed", SourceRename.apply(Paths.get(args[1]).toAbsolutePath().normalize(), op, o.get("sure").getAsBoolean()));
                    } catch (SourceRename.Doubt d) {
                        Out.emit("renamed", new LinkedHashMap<>(Map.of("doubt", d.getMessage())));
                    }
                }
                case "rename-undo" -> Out.emit("renamed", SourceRename.undo(Paths.get(args[1]).toAbsolutePath().normalize()));
                case "mod-info" -> // mod-info <output root>
                    Out.emit("mod-info", OutputIndex.modInfo(Paths.get(args[1]).toAbsolutePath().normalize()));
                case "diff" -> Out.emitObject("diff", JarDiff.compare(JarContents.read(Paths.get(args[1])).entries, JarContents.read(Paths.get(args[2])).entries));
                case "diff-class" -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= 2; i++) {
                        String top = args[3];
                        m.put(i == 1 ? "before" : "after", OutputIndex.decompileWith(Paths.get(args[i]).toAbsolutePath(), top, "cfr"));
                    }
                    Out.emit("diff-class", m);
                }
                case "benchmark" -> {
                    BenchmarkLab.Report r = BenchmarkLab.run();
                    Out.emitObject("benchmark", r);
                }
                case "scan" -> {
                    long t0 = System.currentTimeMillis();
                    Path p = Paths.get(args[1]).toAbsolutePath();
                    JarContents jar = JarContents.read(p);
                    Analyzer.Result a = Analyzer.analyze(jar, false);
                    DeobfPasses.Totals totals = new DeobfPasses.Totals();
                    String vault = DeobfPasses.closedVault(jar.entries);
                    if (vault != null) totals.closedVaults.add(vault);
                    DeobfPasses.run(jar.entries, null, totals);
                    DeobfPipeline.Report rep = totals.pipeline;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("file", p.getFileName().toString());
                    m.put("path", p.toString());
                    m.put("modName", a.modName);
                    m.put("loader", a.loaderLabel);
                    m.put("durationMs", System.currentTimeMillis() - t0);
                    m.putAll(totals.toMap());
                    m.put("pipeline", rep.toMap());
                    m.put("securityFindings", rep.securityFindings.stream().limit(250).map(f -> f.toMap()).toList());
                    Out.emit("scan", m);
                }
                case "decompile" -> {
                    String json = new String(Base64.getDecoder().decode(args[1]), StandardCharsets.UTF_8);
                    DecompileJob.Config cfg = Out.GSON.fromJson(json, DecompileJob.Config.class);
                    Watchdog.guardProcess(Thread.currentThread(), 15 * 60_000L);
                    new DecompileJob(cfg).run();
                }
                case "protect" -> {
                    String json = new String(Base64.getDecoder().decode(args[1]), StandardCharsets.UTF_8);
                    JarProtector.Config cfg = Out.GSON.fromJson(json, JarProtector.Config.class);
                    JarProtector.Result pr = JarProtector.protect(cfg);
                    Out.emitObject("protect_done", pr);
                }
                case "versions" -> {
                    Path cache = args.length > 1 ? Paths.get(args[1]) : Paths.get(System.getProperty("user.home"), ".jarglass", "cache");
                    List<String> list = new MappingProvider(cache).releaseVersions();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("list", list);
                    Out.emit("versions", m);
                }
                case "mapping" -> {
                    // mapping <cacheDir> <version> <sourceNs> <target1>[,<target2>]
                    Path cache = Paths.get(args[1]);
                    String version = args[2];
                    String sourceNs = args[3];
                    String[] targets = args[4].split(",");
                    MappingProvider mp = new MappingProvider(cache);
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("version", version);
                    out.put("sourceNs", sourceNs);
                    List<Map<String, Object>> results = new ArrayList<>();
                    for (String target : targets) results.add(MappingPreview.build(mp, sourceNs, target, version));
                    if (results.size() == 2) out.put("comparison", MappingPreview.compare(results.get(0), results.get(1)));
                    for (Map<String, Object> r : results) r.remove("_classes"); // internal only, used above for the comparison
                    out.put("results", results);
                    Out.emit("mapping", out);
                }
                case "match" -> {
                    // diagnostics: match <jar> <mcVersion> <cacheDir> <dumpFile>
                    DecompileJob.Config cfg = new DecompileJob.Config();
                    cfg.input = args[1];
                    cfg.mcVersion = args[2];
                    cfg.cacheDir = args[3];
                    new DecompileJob(cfg).matchOnly(Paths.get(args[4]));
                }
                default -> throw new IllegalArgumentException("Bilinmeyen komut: " + args[0]);
            }
        } catch (Throwable t) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("msg", explain(t));
            m.put("detail", t.toString());
            Out.emit("error", m);
            t.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }
}
