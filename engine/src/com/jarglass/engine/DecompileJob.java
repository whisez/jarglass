package com.jarglass.engine;

import com.jarglass.engine.deobf.DeobfPipeline;
import org.jetbrains.java.decompiler.api.Decompiler;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Full pipeline: analyse → mappings → remap → Vineflower → CFR rescue → resources → report → zip. */
public final class DecompileJob {

    public static final class Config {
        public String input;
        public String output;
        public String mapping = "auto";   // auto | mojang | yarn | mcp | none
        public String mcVersion;          // optional override
        public boolean nested = true;
        public boolean cfrFallback = true;
        public boolean zip = true;
        public boolean kotlin = false;
        public boolean renameObfuscated = false;
        public int threads = 0;
        public int repairMinutes = 20;   // time budget for the repair stage
        public boolean skipLibraries = false; // do not write sources for well-known bundled libraries
        public boolean deobfuscate = true;    // static deobfuscation passes (string pools, split initialisers, opaque predicates)
        public String cacheDir;
        public List<String> deobfPasses;      // pass ids in the order to run them; null = all, default order
        public int stallSeconds = 150;        // a decompiler that shows no progress for this long is abandoned
    }

    private static final class Unit {
        String label;
        String archivePath;      // path inside the parent jar, null for main
        JarContents jar;
        Analyzer.Result analysis;
        Path srcDir, resDir;
        Path remappedJar;
        SafePaths srcPaths;
        final Map<String, Path> saved = new ConcurrentHashMap<>(); // internal name -> file
        final List<String> cfrReplaced = new ArrayList<>();   // classes repaired by any donor
        final List<String> wholeClass = new ArrayList<>();
        final List<String> stillFailing = new ArrayList<>();
        int legacyMethods, cfrMethods, procyonMethods, jdMethods;
        int astPathMethods, lexerPathMethods; // provenance: which MethodSplicer path located/applied each repair
        final List<String> missing = new ArrayList<>();
        CompileRepair.Report compile;   // null when the compiler was not asked
        int classes;
        int topLevel;
        Set<String> classNames;
        final Set<String> failingNames = ConcurrentHashMap.newKeySet();
        final Set<String> renamerBroken = ConcurrentHashMap.newKeySet();
        // top-level class groups whose bytecode has local variable names (LVT) / has code but no LVT
        final Set<String> lvtGroups = new HashSet<>();
        final Set<String> noLvtGroups = new HashSet<>();
        final Set<String> allGroups = new HashSet<>();
        final Set<String> skipGroups = new HashSet<>();     // library groups not written (context only)
        final Map<String, Integer> skippedLibs = new LinkedHashMap<>();
        Set<String> expectedTop;   // top-level class names after remapping

        Set<String> expected() {
            return expectedTop != null ? expectedTop : analysis.topLevelNames;
        }
    }

    private final Config cfg;
    private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger warnSent = new AtomicInteger();
    private final AtomicInteger decompiledCount = new AtomicInteger();
    private final AtomicInteger processedCount = new AtomicInteger();
    private final DeobfPasses.Totals totals = new DeobfPasses.Totals();
    private final Deobf.Stats deobfStats = totals.strings;
    private final FlowClean.Stats flowStats = totals.flow;
    private final DeobfPipeline.Report pipelineReport = totals.pipeline;
    private long decompileTotal = 1;
    private int writeTotal; // top-level classes that will be written
    private long repairDeadline;
    private int repairBudgetMinutes = 20;
    private final Set<String> unmapped = ConcurrentHashMap.newKeySet();
    private int totalTopLevel;
    private Mappings mappings;
    private String mappingInfo = "Yok";
    private String mappingProblem;
    private String mcVersionUsed;
    private MappingProvider provider;
    private String embeddedInfo;
    private Path tmp;
    private int nestedCount;
    static final String NAME_TABLE = "AD_TABLOSU.tsv";
    private ObfNames.Result obfNames;
    private TextNames textNames;
    /** Classes that cannot be read at all -> reason. */
    private final Map<String, String> damaged = new TreeMap<>();

    public DecompileJob(Config cfg) {
        this.cfg = cfg;
    }

    public void run() throws Exception {
        long started = System.currentTimeMillis();
        Path input = Paths.get(cfg.input).toAbsolutePath().normalize();
        if (!Files.isRegularFile(input)) throw new IOException("Dosya bulunamadı: " + input);

        Out.stage("read", "JAR okunuyor");
        JarContents mainJar = JarContents.read(input);
        guard("Ana JAR", mainJar);
        Analyzer.Result analysis = Analyzer.analyze(mainJar, true);
        analysis.path = input.toString();
        Out.info(analysis.loaderLabel + " · " + analysis.classes + " sınıf · " + analysis.resources + " kaynak · isimler: " + analysis.namespaceLabel);

        List<SourceRename.Op> manual = manualRenames(input);
        Path outRoot = prepareOutput(input);
        Out.info("Çıktı klasörü: " + outRoot);
        tmp = Files.createTempDirectory("jarglass-");
        // a killed process cannot clean up after itself: the UI removes exactly these two when the job is cancelled
        Map<String, Object> places = new LinkedHashMap<>();
        places.put("path", outRoot.toString());
        places.put("tmp", tmp.toString());
        Out.emit("output", places);
        try {
            // ---- collect units
            List<Unit> units = new ArrayList<>();
            Unit main = newUnit("Ana JAR", null, mainJar, analysis, outRoot.resolve("src/main/java"), outRoot.resolve("src/main/resources"));
            units.add(main);
            addVersionedUnits(units, main, outRoot);
            if (cfg.nested) collectNested(units, mainJar, outRoot.resolve("nested"), 1);

            // ---- names
            loadMappings(namingSource(units));
            matchEmbeddedMinecraft(mainJar, analysis);
            prepareSourceFixes(units);
            if (cfg.deobfuscate) applySmartNames(mainJar);
            for (Unit u : units) totalTopLevel += u.topLevel;
            Out.info(units.size() > 1 ? (units.size() + " arşiv işlenecek (" + (units.size() - 1) + " iç içe/sürümlü)") : "Tek arşiv işlenecek");

            // ---- remap
            remapAll(units);

            // ---- decompile
            Out.stage("decompile", "Vineflower ile kaynak koda çevriliyor");
            decompileTotal = 0;
            for (Unit u : units) {
                decompileTotal += Math.max(0, u.classes - u.skipGroups.size()) + u.topLevel;
                writeTotal += u.topLevel;
            }
            for (Unit u : units) decompileUnit(u, units);
            // the budget grows with the jar: a small protected jar should not sit for 20 minutes on hopeless methods
            repairBudgetMinutes = (int) Math.max(1, Math.min(cfg.repairMinutes, 1 + decompileTotal / 400));
            repairDeadline = System.currentTimeMillis() + repairBudgetMinutes * 60_000L;

            // ---- CFR rescue
            if (cfg.cfrFallback) {
                Out.stage("fallback", "Hatalı metotlar onarılıyor (Vineflower 1.10 · CFR · Procyon)");
                for (Unit u : units) rescue(u, units);
                Out.stage("fallback", "Java derleyicisiyle denetleniyor");
                for (Unit u : units) compileRepair(u, units);
            } else {
                for (Unit u : units) collectFailures(u);
            }

            // ---- resources
            Out.stage("resources", "Kaynak dosyalar kopyalanıyor");
            int resCount = 0;
            if (mappings != null) {
                List<String> tops = new ArrayList<>();
                for (Unit u : units) tops.addAll(u.analysis.topLevelNames);
                textNames = new TextNames(mappings, tops);
            }
            for (Unit u : units) resCount += copyResources(u);

            // ---- report + zip
            Out.stage("finish", "Rapor ve arşiv hazırlanıyor");
            int cfrTotal = units.stream().mapToInt(x -> x.cfrReplaced.size()).sum();
            int methodsFixed = units.stream().mapToInt(x -> x.legacyMethods + x.cfrMethods + x.procyonMethods + x.jdMethods).sum();
            int failTotal = units.stream().mapToInt(x -> x.stillFailing.size()).sum();
            int missingTotal = units.stream().mapToInt(x -> x.missing.size()).sum();
            long dur = System.currentTimeMillis() - started;
            writeBuildFiles(outRoot, analysis, mainJar, units);
            if (obfNames != null && !obfNames.rows.isEmpty()) Files.writeString(outRoot.resolve(NAME_TABLE), ObfNames.table(obfNames.rows, mappings), StandardCharsets.UTF_8);
            writeReport(outRoot, analysis, units, resCount, dur);
            writeAiHelpFile(outRoot, units);
            writeQualityReport(outRoot, units);

            List<OutputIndex.Archive> archives = new ArrayList<>();
            for (Unit u : units)
                if (u.remappedJar != null && !u.saved.isEmpty()) archives.add(new OutputIndex.Archive(u.label, u.srcDir, u.remappedJar, u.saved));
            OutputIndex.finish(outRoot, input, archives);
            keepManualRenames(outRoot, manual);

            String zipPath = null;
            if (cfg.zip) {
                Path zip = outRoot.resolveSibling(outRoot.getFileName() + ".zip");
                Path part = zip.resolveSibling(zip.getFileName() + ".part");
                zipDir(outRoot, part);
                Files.move(part, zip, StandardCopyOption.REPLACE_EXISTING);
                zipPath = zip.toString();
            }

            Map<String, Object> done = new LinkedHashMap<>();
            done.put("output", outRoot.toString());
            done.put("zip", zipPath);
            done.put("classes", totalTopLevel);
            done.put("decompiled", decompiledCount.get());
            done.put("cfrReplaced", cfrTotal);
            done.put("methodsRepaired", methodsFixed);
            done.put("failed", failTotal);
            done.put("missing", missingTotal);
            done.put("damaged", damaged.size());
            done.put("resources", resCount);
            done.put("mapping", mappingInfo);
            done.put("mappingProblem", mappingProblem);
            done.put("renamesKept", manualKept);
            done.put("mcVersion", mcVersionUsed);
            done.put("unmapped", unmapped.size());
            done.put("warnings", warnings.size());
            done.put("units", units.size());
            done.put("skippedLibraries", units.stream().mapToInt(x -> x.skipGroups.size()).sum());
            done.put("embedded", embeddedInfo);
            done.put("durationMs", dur);
            done.put("mainSrc", main.srcDir.toString());
            Map<String, Object> cmp = new LinkedHashMap<>();
            for (Unit u : units) if (u.compile != null && u.compile.skipped == null) {
                cmp.merge("files", u.compile.files, (x, y) -> (Integer) x + (Integer) y);
                cmp.merge("clean", u.compile.clean, (x, y) -> (Integer) x + (Integer) y);
                cmp.merge("before", u.compile.cleanBefore, (x, y) -> (Integer) x + (Integer) y);
                cmp.merge("compared", u.compile.compared, (x, y) -> (Integer) x + (Integer) y);
                cmp.merge("different", u.compile.different, (x, y) -> (Integer) x + (Integer) y);
                cmp.merge("unknown", u.compile.unknown, (x, y) -> (Integer) x + (Integer) y);
            }
            if (!cmp.isEmpty()) done.put("compile", cmp);
            done.put("deobfPasses", totals.passes.values().stream().map(DeobfPasses.Outcome::toMap).toList());
            done.put("closedVaults", totals.closedVaults);
            done.put("hiddenCallsLeft", totals.calls.left);
            if (pipelineReport.hasActivity()) done.put("deobfPipeline", pipelineReport.toMap());
            if (!pipelineReport.securityFindings.isEmpty()) {
                done.put("securityFindings", pipelineReport.securityFindings.stream().limit(100).map(f -> f.toMap()).toList());
            }
            List<Map<String, Object>> unitList = new ArrayList<>();
            for (Unit u : units) {
                if (u.saved.isEmpty()) continue;
                Map<String, Object> um = new LinkedHashMap<>();
                um.put("label", u.label);
                um.put("files", u.saved.size());
                um.put("src", u.srcDir.toString());
                um.put("repaired", u.cfrReplaced.size());
                um.put("partial", u.stillFailing.size());
                unitList.add(um);
            }
            done.put("unitList", unitList);
            Out.emit("done", done);
        } finally {
            deleteTree(tmp);
        }
    }

    // ------------------------------------------------------------------ output

    private Path prepareOutput(Path input) throws IOException {
        Path out;
        if (cfg.output != null && !cfg.output.isBlank()) {
            out = Paths.get(cfg.output).toAbsolutePath().normalize();
        } else {
            String base = input.getFileName().toString().replaceAll("(?i)\\.(jar|zip|litemod)$", "");
            out = input.resolveSibling(base + "-src");
        }
        if (Files.exists(out) && !isEmptyDir(out)) {
            if (Files.exists(out.resolve(".jarglass"))) {
                Out.info("Önceki çıktı temizleniyor");
                deleteTree(out);
                Files.deleteIfExists(out.resolveSibling(out.getFileName() + ".zip"));
            } else {
                String base = out.getFileName().toString();
                int n = 2;
                while (Files.exists(out.resolveSibling(base + "-" + n))) n++;
                out = out.resolveSibling(base + "-" + n);
            }
        }
        Files.createDirectories(out);
        OutputIndex.begin(out, input);
        return out;
    }

    private int manualKept;

    /** Names the user gave by hand in the output that is about to be replaced. */
    private List<SourceRename.Op> manualRenames(Path input) {
        Path out = cfg.output != null && !cfg.output.isBlank() ? Paths.get(cfg.output).toAbsolutePath().normalize()
                : input.resolveSibling(input.getFileName().toString().replaceAll("(?i)\\.(jar|zip|litemod)$", "") + "-src");
        return Files.exists(out.resolve(OutputIndex.MARKER)) ? SourceRename.remembered(out) : List.of();
    }

    private void keepManualRenames(Path root, List<SourceRename.Op> ops) {
        List<String> lost = new ArrayList<>();
        for (SourceRename.Op op : ops)
            try { SourceRename.apply(root, op, true); manualKept++; }
            catch (IOException | RuntimeException e) { lost.add((op.kind().equals("class") ? op.cls().replace('/', '.') : op.name()) + " → " + op.to()); }
        if (manualKept > 0) Out.ok("Elle verilmiş " + manualKept + " ad yeniden uygulandı");
        if (!lost.isEmpty()) warn("Elle verilmiş " + lost.size() + " ad bu çıktıya uygulanamadı: " + String.join(", ", lost.subList(0, Math.min(8, lost.size()))));
    }

    private static boolean isEmptyDir(Path p) throws IOException {
        if (!Files.isDirectory(p)) return false;
        try (var s = Files.list(p)) { return s.findAny().isEmpty(); }
    }

    // ------------------------------------------------------------------ mappings

    /** package (as written by the decompiler) -> compilable package, for text resources such as fabric.mod.json */
    private final Map<String, String> packageRenames = new LinkedHashMap<>();

    /**
     * Makes the produced source compilable on any OS: Java keywords / illegal characters in package, class and member
     * names (e.g. {@code ntf.native}) and packages that differ only by letter case (Nursultan vs nursultan, which
     * Windows merges into one folder) are renamed consistently in code and resources.
     */
    private void prepareSourceFixes(List<Unit> units) {
        Mappings probe = mappings != null ? mappings : new Mappings("Yok", "intermediary");
        Map<String, Integer> pkgCount = new TreeMap<>();
        boolean invalid = false;
        for (Unit u : units)
            for (String n : u.jar.entries.keySet()) {
                if (!JarContents.isClass(n)) continue;
                String mapped = probe.mapClassRaw(n.substring(0, n.length() - 6));
                int slash = mapped.lastIndexOf('/');
                pkgCount.merge(slash < 0 ? "" : mapped.substring(0, slash), 1, Integer::sum);
                if (Mappings.needsFix(mapped)) invalid = true;
            }
        for (Unit u : units) {
            Set<String> tops = new TreeSet<>();
            SortedSet<String> nested = new TreeSet<>();
            for (String n : u.analysis.topLevelNames) tops.add(probe.mapClassRaw(n));
            for (String n : u.jar.entries.keySet()) {
                String mapped = !JarContents.isClass(n) || n.indexOf('$') < 0 ? "" : probe.mapClassRaw(n.substring(0, n.length() - 6));
                if (mapped.indexOf('$', mapped.lastIndexOf('/') + 2) > 0 && !tops.contains(mapped)) nested.add(mapped);
            }
            fixFileNames(probe, tops, pkgCount.keySet(), nested);
        }
        if (!probe.classFixes.isEmpty()) {
            invalid = true;
            Out.info("Aynı dosyaya ya da bir paket adına denk gelen, Windows'ta yasak veya çok uzun " + probe.classFixes.size() + " sınıf adı değiştirildi (ör. "
                    + probe.classFixes.entrySet().stream().limit(3).map(e -> shortName(e.getKey()) + " → " + shortName(e.getValue())).toList() + ")");
        }
        Map<String, List<String>> byLower = new HashMap<>();
        for (String pkg : pkgCount.keySet()) byLower.computeIfAbsent(pkg.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(pkg);
        for (List<String> same : byLower.values()) {
            if (same.size() < 2) continue;
            same.sort((a, b) -> pkgCount.get(b) - pkgCount.get(a)); // the biggest keeps its name
            for (int i = 1; i < same.size(); i++) probe.packageFixes.put(same.get(i), same.get(i) + "_" + (i + 1));
        }
        if (!invalid && probe.packageFixes.isEmpty()) return;
        if (mappings == null) mappings = probe;
        for (String pkg : pkgCount.keySet()) {
            if (pkg.isEmpty()) continue;
            String fixed = probe.fixClass(pkg + "/X");
            fixed = fixed.substring(0, fixed.length() - 2);
            if (!fixed.equals(pkg)) packageRenames.put(pkg, fixed);
        }
        if (!packageRenames.isEmpty())
            Out.info("Derlenebilir kaynak için " + packageRenames.size() + " paket yeniden adlandırıldı (ör. "
                    + packageRenames.entrySet().stream().limit(3).map(e -> e.getKey().replace('/', '.') + " → " + e.getValue().replace('/', '.')).toList() + ")");
        else Out.info("Geçersiz Java isimleri düzeltilecek (anahtar kelimeler, izin verilmeyen karakterler)");
    }

    private static String shortName(String s) {
        String t = s.substring(s.lastIndexOf('/') + 1);
        return t.length() > 40 ? t.substring(0, 40) + "…" : t;
    }

    /**
     * A class needs a file of its own: "a" and "A" are one file on Windows, "CON" cannot exist there, 200 letters do
     * not fit in a path, and Java does not accept a class called like a package next to it.
     */
    static void fixFileNames(Mappings m, Set<String> tops, Set<String> packages) { fixFileNames(m, tops, packages, new TreeSet<>()); }

    /** @param nested classes written inside another one, sorted: an outer class is fixed before what is in it */
    static void fixFileNames(Mappings m, Set<String> tops, Set<String> packages, SortedSet<String> nested) {
        Set<String> takenPackages = new HashSet<>();
        for (String p : packages)
            for (int i = p.length(); i > 0; i = p.lastIndexOf('/', i - 1)) takenPackages.add(p.substring(0, i));
        // Java reads "a" in "a.b.C" as the class before the package when a class called "a" is in sight
        Set<String> roots = new HashSet<>(Set.of("java", "javax", "net", "com", "org"));
        for (String p : packages) if (!p.isEmpty()) roots.add(p.substring(0, (p + "/").indexOf('/')));
        Set<String> used = new HashSet<>();
        for (String t : tops) used.add(t.toLowerCase(Locale.ROOT));
        Set<String> seen = new HashSet<>();
        for (String t : tops) {
            String simple = t.substring(t.lastIndexOf('/') + 1), base = t;
            if (simple.equals("package-info") || simple.equals("module-info")) continue;
            if (simple.length() > 100) base = t.substring(0, t.length() - simple.length()) + simple.substring(0, 80) + "_" + Integer.toHexString(simple.hashCode());
            else if (!SafePaths.segment(simple).equals(simple) && SafePaths.segment(simple).equals("_" + simple)) base = t + "_";
            else if (takenPackages.contains(t) || roots.contains(simple)) base = t + "_";
            boolean clash = !seen.add(t.toLowerCase(Locale.ROOT));
            if (!clash && base.equals(t)) continue;
            String name = base;
            for (int n = 2; used.contains(name.toLowerCase(Locale.ROOT)) || takenPackages.contains(name); n++) name = base + "_" + n;
            used.add(name.toLowerCase(Locale.ROOT));
            m.classFixes.put(t, name);
        }
        for (String n : nested) {
            int d = n.lastIndexOf('$');
            String simple = n.substring(d + 1), outer = m.fixClass(n.substring(0, d));
            boolean within = Arrays.asList(outer.substring(outer.lastIndexOf('/') + 1).split("\\$")).contains(simple); // "A" inside "A"
            if (simple.isEmpty() || !within && !roots.contains(simple)) continue;
            String name = outer + "$" + simple + "_";
            while (nested.contains(name)) name += "_";
            m.classFixes.put(n, name);
            m.clearCaches();
        }
    }

    /** Fabric API and similar bundles keep all their code in nested jars: the names to translate are only visible there. */
    private Analyzer.Result namingSource(List<Unit> units) {
        Analyzer.Result main = units.get(0).analysis;
        if (!main.namespace.equals("none") && !main.namespace.equals("named")) return main;
        for (Unit u : units) {
            Analyzer.Result a = u.analysis;
            if (a.namespace.equals("none") || a.namespace.equals("named")) continue;
            if (a.mcVersion == null) { a.mcVersion = main.mcVersion; a.mcVersionRaw = main.mcVersionRaw; }
            if (a.mcVersion == null)
                for (Unit o : units) if (o.analysis.mcVersion != null) { a.mcVersion = o.analysis.mcVersion; a.mcVersionRaw = o.analysis.mcVersionRaw; break; }
            Out.info("Minecraft isimleri iç içe JAR'da bulundu (" + u.label + ") → " + a.namespaceLabel);
            return a;
        }
        return main;
    }

    /** Sets damaged classes aside and gives classes from a newer Java a version the decompilers know. */
    private void guard(String label, JarContents jar) {
        for (String n : jar.notes) warn(label + ": " + n);
        List<String> bad = new ArrayList<>();
        int newer = 0;
        Set<String> names = new HashSet<>();
        for (Iterator<Map.Entry<String, byte[]>> it = jar.entries.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, byte[]> e = it.next();
            if (!e.getKey().endsWith(".class")) continue;
            byte[] b = ClassGuard.knownVersion(e.getValue());
            if (b != e.getValue()) { newer++; e.setValue(b); }
            String why = ClassGuard.problem(b);
            if (why == null) { names.add(e.getKey()); continue; }
            it.remove();
            damaged.put((label.equals("Ana JAR") ? "" : label + "!") + e.getKey(), why);
            bad.add(e.getKey() + " (" + why + ")");
        }
        if (newer > 0) warn(label + ": " + newer + " sınıf bilinenden yeni bir Java sürümüyle derlenmiş; bilinen en yeni sürüm gibi okunuyor");
        if (!bad.isEmpty()) warn(label + ": " + bad.size() + " bozuk sınıf ayrıldı, diğerleri işleniyor (" + String.join(", ", bad.subList(0, Math.min(4, bad.size()))) + (bad.size() > 4 ? ", …" : "") + ")");
        // nested classes whose outer class is missing would be dropped silently
        int orphans = 0;
        for (String n : names) {
            if (n.startsWith("META-INF/versions/")) continue;
            String cn = n.substring(0, n.length() - 6);
            int d = cn.lastIndexOf('$');
            if (d <= cn.lastIndexOf('/') + 1) continue;
            boolean outer = false;
            for (; d > cn.lastIndexOf('/') + 1; d = cn.lastIndexOf('$', d - 1)) if (names.contains(cn.substring(0, d) + ".class")) { outer = true; break; }
            if (outer) continue;
            try {
                jar.entries.put(n, ClassGuard.detach(jar.entries.get(n)));
                orphans++;
            } catch (RuntimeException ignored) {}
        }
        if (orphans > 0) warn(label + ": dış sınıfı eksik " + orphans + " iç sınıf kendi dosyasına yazılıyor");
    }

    /** Names obfuscated fields after what they hold (setting labels, cast types). */
    private void applySmartNames(JarContents jar) {
        try {
            if (mappings == null) mappings = new Mappings("Yok", "intermediary");
            Map<String, byte[]> own = new HashMap<>();
            for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
                if (!JarContents.isClass(e.getKey())) continue;
                if (Libraries.match(e.getKey(), Libraries.KNOWN.keySet()) != null) continue;
                own.put(e.getKey(), e.getValue());
            }
            if (mappings.pool == null) {
                Map<String, ClassInfo> pool = new HashMap<>();
                for (Map.Entry<String, byte[]> e : jar.entries.entrySet())
                    if (JarContents.isClass(e.getKey())) try { ClassInfo ci = ClassInfo.read(e.getValue()); pool.put(ci.name, ci); } catch (Exception ignored) {}
                mappings.pool = pool;
            }
            Map<String, String> names = SmartNames.suggest(own, mappings);
            int added = 0;
            for (Map.Entry<String, String> e : names.entrySet()) if (mappings.ownerFields.putIfAbsent(e.getKey(), e.getValue()) == null) added++;
            mappings.clearCaches();
            if (added > 0) Out.ok("Akıllı isimlendirme: " + added + " karartılmış alana kullanımından isim verildi");
        } catch (Exception e) {
            warn("Akıllı isimlendirme yapılamadı: " + e.getMessage());
        }
    }

    private MappingProvider provider() {
        if (provider == null) {
            Path cache = cfg.cacheDir != null ? Paths.get(cfg.cacheDir) : Paths.get(System.getProperty("user.home"), ".jarglass", "cache");
            provider = new MappingProvider(cache);
        }
        return provider;
    }

    /**
     * Some clients ship their own renamed copy of Minecraft (e.g. {@code minecraft/class07299}). Those classes are
     * matched against the official game jar so they — and every reference to them — get real Mojang names.
     */
    /** Diagnostics: runs only analysis + mappings + embedded matching and dumps the class table. */
    public void matchOnly(Path dump) throws Exception {
        JarContents jar = JarContents.read(Paths.get(cfg.input));
        Analyzer.Result a = Analyzer.analyze(jar, false);
        loadMappings(a);
        matchEmbeddedMinecraft(jar, a);
        StringBuilder sb = new StringBuilder();
        if (mappings != null) {
            for (Map.Entry<String, String> e : new TreeMap<>(mappings.classes).entrySet())
                if (!e.getKey().startsWith("net/minecraft/class_")) sb.append(e.getKey()).append(" -> ").append(e.getValue()).append('\n');
            sb.append("# test: minecraft/class07299 -> ").append(mappings.mapClass("minecraft/class07299")).append('\n');
        }
        Files.writeString(dump, sb.toString());
    }

    private void matchEmbeddedMinecraft(JarContents jar, Analyzer.Result a) {
        if ("none".equals(cfg.mapping) || !MinecraftMatcher.detect(jar)) return;
        Out.stage("mappings", "Gömülü Minecraft sınıfları eşleştiriliyor");
        Out.info("Jar içinde yeniden adlandırılmış bir Minecraft kopyası bulundu; orijinal oyunla eşleştiriliyor");
        try {
            MappingProvider mp = provider();
            String version = mcVersionUsed != null ? mcVersionUsed
                    : mp.resolveVersion(cfg.mcVersion != null && !cfg.mcVersion.isBlank() ? cfg.mcVersion : a.mcVersion, "intermediary");
            mcVersionUsed = version;
            MappingProvider.ObfTables inter = mp.intermediaryTables(version);
            MappingProvider.ObfTables moj = mp.mojangTables(version);
            Path client = mp.vanillaClient(version);
            Map<String, ClassInfo> jarInfo = new HashMap<>();
            for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
                if (!JarContents.isClass(e.getKey())) continue;
                try {
                    ClassInfo ci = ClassInfo.read(e.getValue());
                    jarInfo.put(ci.name, ci);
                } catch (Exception ignored) {}
            }
            Map<String, ClassInfo> van = new HashMap<>();
            Map<String, byte[]> vanBytes = new HashMap<>();
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(client.toFile())) {
                for (java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                    java.util.zip.ZipEntry e = en.nextElement();
                    if (!e.getName().endsWith(".class")) continue;
                    try (java.io.InputStream in = zf.getInputStream(e)) {
                        byte[] b = in.readAllBytes();
                        ClassInfo ci = ClassInfo.read(b);
                        van.put(ci.name, ci);
                        vanBytes.put(ci.name, b);
                    } catch (Exception ignored) {}
                }
            }
            MinecraftMatcher.Result r = new MinecraftMatcher(jarInfo, van, inter, moj,
                    n -> jar.entries.get(n + ".class"), vanBytes::get).run();
            if (r.matched == 0) {
                Out.warn("Gömülü Minecraft sınıfları eşleştirilemedi");
                return;
            }
            if (mappings == null) mappings = new Mappings("Mojang (resmi) " + version, "intermediary");
            mappings.classes.putAll(r.classes);
            mappings.ownerMethods.putAll(r.methods);
            mappings.ownerFields.putAll(r.fields);
            mappings.pool = jarInfo;
            embeddedInfo = r.matched + "/" + r.candidates + " sınıf, " + r.methods.size() + " metot, " + r.fields.size() + " alan";
            mappingInfo = mappings.label + " + gömülü Minecraft (" + embeddedInfo + ")";
            Out.ok("Gömülü Minecraft eşleşti: " + r.matched + " / " + r.candidates + " sınıf (intermediary: " + r.byIntermediary
                    + ", metin: " + r.byStrings + ", graf: " + r.byGraph + ", yapı: " + r.byShape + "), "
                    + r.methods.size() + " metot, " + r.fields.size() + " alan");
        } catch (Exception e) {
            warn("Gömülü Minecraft eşleştirmesi yapılamadı: " + e.getMessage());
        }
    }

    private void loadMappings(Analyzer.Result a) {
        String ns = a.namespace;
        if (!(ns.equals("intermediary") || ns.equals("srg") || ns.equals("mcp"))) {
            mappingInfo = ns.equals("named") ? "Gerekmedi (isimler zaten okunabilir)" : "Gerekmedi";
            return;
        }
        if ("none".equals(cfg.mapping)) {
            mappingInfo = "Kapalı (ham " + a.namespaceLabel + " isimleri)";
            return;
        }
        Out.stage("mappings", "İsim eşlemeleri hazırlanıyor");
        try {
            MappingProvider mp = provider();
            String hint = cfg.mcVersion != null && !cfg.mcVersion.isBlank() ? cfg.mcVersion : a.mcVersion;
            String version = mp.resolveVersion(hint, ns);
            mcVersionUsed = version;
            String target = chooseTarget(cfg.mapping, ns, version, mp);
            Out.info("Minecraft " + version + " · " + a.namespaceLabel + " → " + targetLabel(target));
            try {
                mappings = mp.load(ns, target, version);
            } catch (IOException first) {
                String alt = ns.equals("intermediary") ? (target.equals("yarn") ? "mojang" : "yarn") : ns.equals("mcp") ? (target.equals("mcp") ? "mojang" : "mcp") : null;
                if (alt == null) throw first;
                Out.warn(targetLabel(target) + " alınamadı (" + first.getMessage() + "), " + targetLabel(alt) + " deneniyor");
                mappings = mp.load(ns, alt, version);
            }
            mappingInfo = mappings.label;
            Out.ok("Eşleme hazır: " + mappings.label + " (" + mappings.classes.size() + " sınıf, " + mappings.methods.size() + " metot, " + mappings.fields.size() + " alan)");
        } catch (Exception e) {
            mappings = null;
            mappingInfo = "Yok (alınamadı)";
            mappingProblem = MappingHelp.explain(e, mcVersionUsed != null ? mcVersionUsed : a.mcVersion, ns);
            warn(mappingProblem);
        }
    }

    private static String chooseTarget(String req, String ns, String version, MappingProvider mp) {
        boolean mojangOk = MappingProvider.compareVer(version, "1.14.4") >= 0 && mp.hasMojangMappings(version);
        String r = req == null ? "auto" : req;
        switch (ns) {
            case "intermediary":
                if (r.equals("yarn")) return "yarn";
                if (r.equals("mojang") || r.equals("auto")) return mojangOk ? "mojang" : "yarn";
                return mojangOk ? "mojang" : "yarn";
            case "srg":
                return "mojang";
            default: // legacy searge
                if (r.equals("mojang") && mojangOk) return "mojang";
                return "mcp";
        }
    }

    private static String targetLabel(String t) {
        return switch (t) {
            case "mojang" -> "Mojang (resmi)";
            case "yarn" -> "Yarn";
            case "mcp" -> "MCP";
            default -> t;
        };
    }

    // ------------------------------------------------------------------ units

    private Unit newUnit(String label, String archivePath, JarContents jar, Analyzer.Result a, Path src, Path res) {
        Unit u = new Unit();
        u.label = label;
        u.archivePath = archivePath;
        u.jar = jar;
        u.analysis = a;
        u.srcDir = src;
        u.resDir = res;
        u.srcPaths = new SafePaths(src);
        u.classes = a.classes;
        u.topLevel = a.topLevelClasses;
        return u;
    }

    private void addVersionedUnits(List<Unit> units, Unit main, Path outRoot) throws IOException {
        Map<String, JarContents> byVersion = new TreeMap<>();
        Pattern p = Pattern.compile("^META-INF/versions/(\\d+)/(.+\\.class)$");
        Map<String, Map<String, byte[]>> tmpMap = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : main.jar.entries.entrySet()) {
            Matcher m = p.matcher(e.getKey());
            if (m.matches()) tmpMap.computeIfAbsent(m.group(1), k -> new LinkedHashMap<>()).put(m.group(2), e.getValue());
        }
        for (Map.Entry<String, Map<String, byte[]>> v : tmpMap.entrySet()) {
            JarContents jc = JarContents.read("java" + v.getKey(), zipBytes(v.getValue()));
            Analyzer.Result a = Analyzer.analyze(jc, false);
            byVersion.put(v.getKey(), jc);
            units.add(newUnit("Java " + v.getKey() + " sürüm sınıfları", "META-INF/versions/" + v.getKey(), jc, a,
                    outRoot.resolve("src/main/java" + v.getKey()), null));
        }
    }

    private void collectNested(List<Unit> units, JarContents parent, Path base, int depth) {
        if (depth > 4) return;
        for (Map.Entry<String, byte[]> e : parent.entries.entrySet()) {
            if (!JarContents.isNestedJar(e.getKey())) continue;
            String name = e.getKey().substring(e.getKey().lastIndexOf('/') + 1);
            try {
                if (++nestedCount > 2000) { warn("2000'den fazla iç içe JAR var; gerisi atlandı"); return; }
                JarContents nj = JarContents.read(name, e.getValue());
                guard(name, nj);
                Analyzer.Result a = Analyzer.analyze(nj, false);
                String folder = SafePaths.segment(name.replaceAll("(?i)\\.jar$", ""));
                Path root = base.resolve(folder);
                Unit u = newUnit(name, e.getKey(), nj, a, root.resolve("src/main/java"), root.resolve("src/main/resources"));
                units.add(u);
                collectNested(units, nj, root.resolve("nested"), depth + 1);
            } catch (Exception ex) {
                warn("İç içe JAR açılamadı: " + name + " (" + ex.getMessage() + ")");
            }
        }
    }

    // ------------------------------------------------------------------ remap

    private void remapAll(List<Unit> units) throws IOException {
        int total = units.stream().mapToInt(u -> u.classes).sum();
        Out.stage("remap", mappings != null ? "Minecraft isimleri çözülüyor" : "Sınıflar hazırlanıyor");
        int done = 0;
        int idx = 0;
        namePool(units);
        for (Unit u : units) compilerNames(u);
        if (!cfg.renameObfuscated) shadowedPackages(units);
        if (cfg.renameObfuscated) {
            for (Unit u : units) { deobfuscate(u); compilerNames(u); } // decrypted texts give better names, and names reach across archives
            nameObfuscated(units);
        }
        for (Unit u : units) {
            if (!cfg.renameObfuscated) { deobfuscate(u); compilerNames(u); }
            JarRemapper remapper = mappings != null ? new JarRemapper(mappings, u.analysis.refmap) : null;
            Path out = tmp.resolve("u" + (idx++) + ".jar");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
                zos.setLevel(1);
                Set<String> written = new HashSet<>();
                for (Map.Entry<String, byte[]> e : u.jar.entries.entrySet()) {
                    String original = e.getKey();
                    if (!JarContents.isClass(original)) continue;
                    // renamed classes are stored under their new name: decompilers derive the source path from it
                    String n = original;
                    if (mappings != null) {
                        String cn = original.substring(0, original.length() - 6);
                        String mapped = mappings.mapClass(cn);
                        if (!mapped.equals(cn)) n = mapped + ".class";
                    }
                    byte[] b = e.getValue();
                    if (mappings != null && (mappings.renamed || !mappings.nameless.isEmpty())) try {
                        b = remapper.remap(b); // first: bridges and access constructors are recognised by their final names
                    } catch (RuntimeException unreadable) { /* tried again below */ }
                    boolean named = b != e.getValue();
                    try {
                        b = Hygiene.fix(b);
                    } catch (Throwable t) {
                        // keep as is
                    }
                    b = Bridges.fix(b);
                    recordLvt(u, n, b);
                    if (remapper != null) {
                        try {
                            if (!named) b = remapper.remap(b);
                            collectUnmapped(b);
                        } catch (Throwable t) {
                            String cn = original.substring(0, original.length() - 6);
                            if (Mappings.needsFix(cn) && String.valueOf(t.getMessage()).contains("too large")) {
                                // a protector watermark/junk class (illegal name, oversized constants): it can be
                                // neither renamed nor written as Java, and nothing real references it
                                warn("Çöp sınıf atlandı (geçersiz ad, yeniden yazılamıyor): " + cn + " — " + t.getMessage());
                                Out.progress("remap", ++done, total, n);
                                continue;
                            }
                            warn("Yeniden adlandırılamadı: " + n + " (" + t + ")");
                        }
                    }
                    if (!written.add(n)) continue;
                    zos.putNextEntry(new ZipEntry(n));
                    zos.write(b);
                    zos.closeEntry();
                    Out.progress("remap", ++done, total, n);
                }
            }
            u.remappedJar = out;
            // Release raw .class byte[] arrays immediately now that remappedJar is on disk
            // (keep only non-class resource entries for writeResources) so giant 100+ MB JARs
            // don't pin hundreds of MB of heap during Vineflower decompilation!
            u.jar.entries.keySet().removeIf(JarContents::isClass);
            u.noLvtGroups.removeAll(u.lvtGroups);
            if (mappings != null) {
                Set<String> renamed = new LinkedHashSet<>();
                for (String n : u.analysis.topLevelNames)
                    if (!mappings.nameless.containsKey(n)) renamed.add(mappings.mapClass(n));
                    else { u.topLevel--; totalTopLevel--; } // written inside the class it belongs to
                u.expectedTop = renamed;
            }
            if (cfg.skipLibraries && u.archivePath == null) markLibraries(u);
        }
        System.gc();
        Out.progress("remap", total, total, null);
        if (enumConstants + namelessClasses > 0)
            Out.ok("Derleyici izleri: " + enumConstants + " enum sabitine asıl adı geri verildi, " + namelessClasses + " adsız sınıf (enum gövdesi, switch tablosu) ait olduğu sınıfın içine kondu");
        if (pipelineReport.hasActivity()) {
            Out.ok(String.format(Locale.ROOT,
                    "Bytecode Deobfuscation Motoru: ZKM anahtar %d/%d (%d tur), Shadow %d (hata: %d), invokedynamic %d çözüldü (kalan: %d), "
                            + "Aşama-1/Enum metin %d, sahte try/catch %d, Allatori %d/%d (%.2f%%), sabit katlama %d, ölü <clinit> %d+%d, "
                            + "Unicode yeniden adlandırma %d sınıf / %d metot / %d alan",
                    pipelineReport.zkmKeysSolved, pipelineReport.zkmKeysTotal, pipelineReport.zkmKeyRounds,
                    pipelineReport.shadowLoaded, pipelineReport.shadowFailed,
                    pipelineReport.totalIndyResolved(), pipelineReport.indyRemaining,
                    pipelineReport.stage1StringsInlined, pipelineReport.fakeTryCatchRemoved,
                    pipelineReport.allatoriDecrypted, pipelineReport.allatoriDecrypted + pipelineReport.allatoriFailed,
                    pipelineReport.allatoriSuccessRate(), pipelineReport.constantsFolded,
                    pipelineReport.deadClinitsRemoved, pipelineReport.deadDesBlocksBypassed,
                    pipelineReport.unicodeClassesRenamed, pipelineReport.unicodeMethodsRenamed, pipelineReport.unicodeFieldsRenamed));
        }
        if (totals.vm.methods + totals.vm.failed > 0)
            Out.ok("Sanal makine koruması (Radon VM) çözüldü: " + totals.vm.methods + " metot gerçek bytecode'a döndürüldü"
                    + (totals.vm.failed > 0 ? ", " + totals.vm.failed + " metot çevrilemedi" : ""));
        if (totals.calls.resolved + totals.calls.left > 0)
            (totals.calls.left > 0 ? (java.util.function.Consumer<String>) this::warn : (java.util.function.Consumer<String>) Out::ok)
                    .accept("Gizlenmiş çağrılar: " + totals.calls.resolved + " çağrı geri kondu" + (totals.calls.left > 0 ? ", " + totals.calls.left + " çağrı çözülemedi" : ""));
        for (DeobfPasses.Outcome o : totals.passes.values())
            if (o.undone > 0) warn(o.label + ": " + o.undone + " sınıfta sonuç doğrulanamadı, bu sınıflar adımdan önceki haline döndürüldü");
        if (flowStats.fakeHandlers + flowStats.opaque + flowStats.methodsRemoved + flowStats.fieldsRemoved + flowStats.lambdas > 0)
            Out.ok("Akış temizliği: " + flowStats.fakeHandlers + " sahte try/catch, " + flowStats.opaque + " sahte koşul, "
                    + flowStats.methodsRemoved + " koruma yardımcısı, " + flowStats.fieldsRemoved + " artık alan ("
                    + flowStats.clinitInsns + " static başlatıcı komutu) kaldırıldı" + (flowStats.lambdas > 0 ? ", " + flowStats.lambdas + " gizlenmiş lambda geri kazanıldı" : ""));
        if (deobfStats.decrypted + deobfStats.numbersFolded > 0)
            Out.ok("Koruma çözüldü: " + deobfStats.decrypted + " şifreli metin açıldı, " + deobfStats.numbersFolded + " gizlenmiş sayı sadeleştirildi");
        if (deobfStats.clinitInlined + deobfStats.poolStrings + deobfStats.branchesFolded + deobfStats.deadInsns > 0)
            Out.ok("Deobfuscation: " + deobfStats.poolStrings + " metin havuzdan geri kondu, " + deobfStats.clinitInlined
                    + " bölünmüş static başlatıcı birleştirildi, " + deobfStats.branchesFolded + " sabit koşul katlandı, "
                    + deobfStats.deadInsns + " ölü komut silindi");
        if (mappings != null) {
            if (unmapped.isEmpty()) { if (mcVersionUsed != null) Out.ok("Tüm Minecraft isimleri çözüldü"); }
            else Out.warn(unmapped.size() + " isim eşlenemedi (ör. " + String.join(", ", unmapped.stream().limit(4).toList()) + ")");
        }
    }

    /** Members are looked up through super types, also those in another archive. */
    private void namePool(List<Unit> units) {
        if (mappings == null) mappings = new Mappings("Yok", "intermediary");
        if (mappings.pool == null) mappings.pool = new HashMap<>();
        for (Unit u : units) for (Map.Entry<String, byte[]> e : u.jar.entries.entrySet())
            if (JarContents.isClass(e.getKey()) && !mappings.pool.containsKey(e.getKey().substring(0, e.getKey().length() - 6)))
                try { ClassInfo c = ClassInfo.read(e.getValue()); mappings.pool.putIfAbsent(c.name, c); } catch (RuntimeException unreadable) { /* written as it is */ }
    }

    private void shadowedPackages(List<Unit> units) {
        int n = PackageShadow.fields(units.stream().map(u -> u.jar.entries).toList(), mappings);
        if (n > 0) Out.info("Paket adıyla karışan " + n + " alan yeniden adlandırıldı (ör. a → a_): Java 'a.b' yazınca paketi değil alanı görür");
    }

    private int enumConstants, namelessClasses;

    /** What javac and the program itself fix: enum constants are called like their name(), nameless classes have no name. */
    private void compilerNames(Unit u) {
        namePool(List.of(u)); // a deobfuscation step may have renamed classes
        enumConstants += EnumNames.apply(u.jar.entries, mappings);
        namelessClasses += Nameless.apply(u.jar.entries, mappings);
    }

    private void deobfuscate(Unit u) {
        if (cfg.deobfuscate && !(cfg.skipLibraries && u.archivePath != null)) {
            String vault = DeobfPasses.closedVault(u.jar.entries);
            if (vault != null) {
                totals.closedVaults.add(u.label + ": " + vault);
                warn(u.label + ": asıl sınıflar şifreli bir kasanın içinde (" + vault + ") ve açılamadı. Anahtar koruma kodu çalışınca oluşuyor; JarGlass jar kodunu çalıştırmaz. Çıktıda yalnız açıcı sınıflar var");
            }
            Map<String, String> classRenames = DeobfPasses.run(u.jar.entries, cfg.deobfPasses, totals);
            if (!classRenames.isEmpty()) {
                Set<String> updatedTop = new LinkedHashSet<>();
                for (String n : u.analysis.topLevelNames) updatedTop.add(classRenames.getOrDefault(n, n));
                u.analysis.topLevelNames.clear();
                u.analysis.topLevelNames.addAll(updatedTop);
                u.classNames = null;
            }
            Out.stage("remap", mappings != null ? "Minecraft isimleri çözülüyor" : "Sınıflar hazırlanıyor");
        }
    }

    /** Readable names for what an obfuscator named; see {@link ObfNames}. */
    private void nameObfuscated(List<Unit> units) {
        Out.stage("remap", "Karartılmış adlara okunur ad veriliyor");
        try {
            Mappings m = mappings != null ? mappings : new Mappings("Yok", "intermediary");
            obfNames = ObfNames.apply(units.stream().map(u -> u.jar.entries).toList(), m);
            if (obfNames.rows.isEmpty()) { Out.info("Yeniden adlandırılacak karartılmış ad bulunmadı"); return; }
            m.renamed = true;
            mappings = m;
            Out.ok("Karartılmış adlar: " + obfNames.classes + " sınıf, " + obfNames.methods + " metot, " + obfNames.fields + " alan yeniden adlandırıldı; "
                    + obfNames.hinted + " ad koddaki bir ipucundan geldi, gerisi sıra adı (tablo: " + NAME_TABLE + ")");
        } catch (RuntimeException e) {
            warn("Karartılmış adlar değiştirilemedi: " + e);
        }
    }

    private void markLibraries(Unit u) {
        Set<String> prefixes = Libraries.skippable(u.analysis.ownEntries);
        for (String g : u.allGroups) {
            String p = Libraries.match(g, prefixes);
            if (p == null) continue;
            u.skipGroups.add(g);
            u.skippedLibs.merge(Libraries.KNOWN.get(p), 1, Integer::sum);
        }
        if (u.skipGroups.isEmpty()) return;
        int skippedTop = 0;
        for (String n : u.analysis.topLevelNames) if (u.skipGroups.contains(groupOf(n))) skippedTop++;
        u.topLevel -= skippedTop;
        totalTopLevel -= skippedTop;
        Out.info(u.label + ": " + u.skipGroups.size() + " kütüphane sınıfı atlanıyor (" + String.join(", ", u.skippedLibs.keySet().stream().limit(6).toList())
                + (u.skippedLibs.size() > 6 ? ", …" : "") + ") — yalnızca bağlam olarak kullanılacak");
    }

    static String groupOf(String internalName) {
        int d = internalName.indexOf('$');
        return d > 0 ? internalName.substring(0, d) : internalName;
    }

    private static void recordLvt(Unit u, String entry, byte[] b) {
        String cname = entry.substring(0, entry.length() - 6);
        int dollar = cname.indexOf('$');
        String group = dollar > 0 ? cname.substring(0, dollar) : cname;
        u.allGroups.add(group);
        ClassScan cs = ClassScan.of(b);
        if (!cs.utf8.contains("Code")) return;
        if (cs.utf8.contains("LocalVariableTable")) u.lvtGroups.add(group);
        else u.noLvtGroups.add(group);
    }

    private void collectUnmapped(byte[] b) {
        ClassScan s = ClassScan.of(b);
        for (String u : s.utf8) {
            if (u.length() > 40) {
                if (u.contains("net/minecraft/class_")) {
                    Matcher m = Analyzer.P_INTER_CLASS.matcher(u);
                    while (m.find()) unmapped.add(m.group());
                }
                continue;
            }
            if (mappings.isRuntimeMethod(u) || mappings.isRuntimeField(u)) unmapped.add(u);
            else if (u.startsWith("net/minecraft/class_")) unmapped.add(u);
        }
    }

    // ------------------------------------------------------------------ decompile

    /**
     * Other archives usable as decompilation context. Archives that define any of the same classes are
     * excluded: duplicate definitions (multi-release overrides, shaded copies) confuse the decompiler.
     */
    private static List<Path> libsFor(Unit u, List<Unit> all) {
        Set<String> mine = classNames(u);
        List<Path> libs = new ArrayList<>();
        for (Unit o : all) {
            if (o == u || o.remappedJar == null || o.classes == 0) continue;
            boolean overlap = false;
            for (String n : classNames(o)) if (mine.contains(n)) { overlap = true; break; }
            if (!overlap) libs.add(o.remappedJar);
        }
        return libs;
    }

    private static Set<String> classNames(Unit u) {
        if (u.classNames == null) {
            Set<String> s = new HashSet<>();
            for (String n : u.jar.entries.keySet()) if (JarContents.isClass(n)) s.add(n);
            u.classNames = s;
        }
        return u.classNames;
    }

    private void decompileUnit(Unit u, List<Unit> all) {
        if (u.classes == 0) return;
        Out.info("Decompile: " + u.label + " (" + u.classes + " sınıf)");
        List<File> libs = new ArrayList<>();
        for (Path lp : libsFor(u, all)) libs.add(lp.toFile());
        Path work = tmp.resolve("dec-" + Integer.toHexString(System.identityHashCode(u)));
        try {
            Files.createDirectories(u.srcDir);
            Set<String> renameSet = new HashSet<>(u.noLvtGroups);
            renameSet.removeAll(u.skipGroups);
            Set<String> plainSet = new HashSet<>(u.allGroups);
            plainSet.removeAll(u.noLvtGroups);
            plainSet.removeAll(u.skipGroups);
            if (!u.skipGroups.isEmpty()) {
                if (!renameSet.isEmpty())
                    Out.info(u.label + ": " + renameSet.size() + " sınıfta yerel isim yok → akıllı isimlendirme, " + plainSet.size() + " sınıf orijinal isimlerle");
                Path a = work.resolve("own-plain.jar"), actx = work.resolve("own-plain-ctx.jar");
                if (!plainSet.isEmpty() && JarSubset.split(u.remappedJar, plainSet, a, actx) > 0)
                    runVineflower(a, with(libs, actx), null, new Saver(u, true), new Logger(u.label, true));
                Path bj = work.resolve("own-tiny.jar"), bctx = work.resolve("own-tiny-ctx.jar");
                if (!renameSet.isEmpty() && JarSubset.split(u.remappedJar, renameSet, bj, bctx) > 0)
                    runVineflower(bj, with(libs, bctx), "tiny", new Saver(u, true), new Logger(u.label, true));
            } else if (u.noLvtGroups.isEmpty()) {
                runVineflower(u.remappedJar, libs, null, new Saver(u, true), new Logger(u.label, true));
            } else if (u.lvtGroups.isEmpty()) {
                Out.info(u.label + ": yerel değişken isimleri yok → türlerden akıllı isimlendirme");
                runVineflower(u.remappedJar, libs, "tiny", new Saver(u, true), new Logger(u.label, true));
            } else {
                // mixed jar (e.g. obfuscated client + bundled libraries): classes that still carry their real local
                // variable names keep them, only the stripped ones get type-derived names
                Out.info(u.label + ": " + u.noLvtGroups.size() + " sınıfta yerel isim yok → akıllı isimlendirme, "
                        + (u.allGroups.size() - u.noLvtGroups.size()) + " sınıf orijinal isimlerle");
                Set<String> keepNames = new HashSet<>(u.allGroups);
                keepNames.removeAll(u.noLvtGroups);
                Path a = work.resolve("lvt.jar"), actx = work.resolve("lvt-ctx.jar");
                if (JarSubset.split(u.remappedJar, keepNames, a, actx) > 0)
                    runVineflower(a, with(libs, actx), null, new Saver(u, true), new Logger(u.label, true));
                Path bj = work.resolve("nolvt.jar"), bctx = work.resolve("nolvt-ctx.jar");
                if (JarSubset.split(u.remappedJar, u.noLvtGroups, bj, bctx) > 0)
                    runVineflower(bj, with(libs, bctx), "tiny", new Saver(u, true), new Logger(u.label, true));
            }
        } catch (Throwable t) {
            warn("Vineflower " + u.label + " üzerinde durdu: " + reason(t));
            isolate(u, libs, work);
        }
        // Vineflower's "tiny" variable renamer throws on parameters it cannot type and the whole method is lost.
        // Those classes are decompiled again with the robust "jad" naming.
        if (!u.renamerBroken.isEmpty()) {
            List<String> redo = new ArrayList<>(u.renamerBroken);
            u.renamerBroken.clear();
            Out.info(u.label + ": " + redo.size() + " sınıf güvenli isimlendirmeyle yeniden çözülüyor");
            try {
                Path subset = work.resolve("redo.jar"), context = work.resolve("redo-ctx.jar");
                if (JarSubset.split(u.remappedJar, redo, subset, context) > 0)
                    runVineflower(subset, with(libs, context), "jad", new Saver(u, false), new Logger(u.label, false));
            } catch (Throwable t) {
                warn("Yeniden isimlendirme geçişi başarısız: " + t);
            }
        }
        System.gc();
        decompileProgress(null);
    }

    private static String reason(Throwable t) {
        return t instanceof StackOverflowError ? "iç içe geçmiş kod yığını taşırdı" : t instanceof java.util.concurrent.TimeoutException ? t.getMessage() : t.toString();
    }

    /** One class stopped the whole run: the classes that are still missing are tried in ever smaller groups, so only the culprit is lost. */
    private void isolate(Unit u, List<File> libs, Path work) {
        List<String> left = new ArrayList<>();
        for (String g : u.allGroups) if (!u.skipGroups.contains(g) && !u.saved.containsKey(g)) left.add(g);
        if (left.isEmpty()) return;
        Collections.sort(left);
        Out.info(u.label + ": yazılamayan " + left.size() + " sınıf küçük gruplar halinde yeniden deneniyor");
        Deque<List<String>> todo = new ArrayDeque<>();
        todo.add(left);
        long deadline = System.currentTimeMillis() + 60_000L + left.size() * 400L;
        for (int run = 0; !todo.isEmpty() && run < 60 && System.currentTimeMillis() < deadline; run++) {
            List<String> part = todo.poll();
            try {
                Path subset = work.resolve("part" + run + ".jar"), context = work.resolve("part" + run + "-ctx.jar");
                if (JarSubset.split(u.remappedJar, part, subset, context) > 0)
                    runVineflower(subset, with(libs, context), u.noLvtGroups.isEmpty() ? null : "tiny", new Saver(u, true), new Logger(u.label, false));
            } catch (Throwable t) {
                part = part.stream().filter(n -> !u.saved.containsKey(n)).toList();
                if (part.size() < 2) { if (!part.isEmpty()) warn("Vineflower şu sınıfta takıldı: " + part.get(0) + " (" + reason(t) + ")"); continue; }
                todo.add(part.subList(0, part.size() / 2));
                todo.add(part.subList(part.size() / 2, part.size()));
            }
        }
    }

    private static List<File> with(List<File> libs, Path extra) {
        List<File> l = new ArrayList<>(libs);
        l.add(extra.toFile());
        return l;
    }

    /** Last sign of life of the running Vineflower. */
    private volatile long lastActivity;

    /**
     * Runs Vineflower on a thread of its own and lets go of it when it shows no sign of life for too long: its own
     * per-method limit only works between two steps, a loop inside one step would otherwise hold the job forever.
     */
    private void runVineflower(Path input, List<File> libs, String renamer, Saver saver, IFernflowerLogger logger) throws Exception {
        Throwable[] failure = new Throwable[1];
        Thread t = new Thread(null, () -> {
            try {
                vineflower(input, libs, renamer, saver, logger);
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "vineflower", 256L << 20);
        t.setDaemon(true);
        lastActivity = System.currentTimeMillis();
        t.start();
        long limit = Math.max(20, cfg.stallSeconds) * 1000L;
        while (true) {
            t.join(400);
            if (!t.isAlive()) break;
            if (System.currentTimeMillis() - lastActivity < limit) continue;
            saver.closed = true; // whatever it still writes no longer counts
            t.interrupt();
            throw new java.util.concurrent.TimeoutException(limit / 1000 + " sn boyunca ilerleme olmadı, bırakıldı");
        }
        if (failure[0] instanceof Exception e) throw e;
        if (failure[0] instanceof Error e) throw e;
    }

    private void vineflower(Path input, List<File> libs, String renamer, IResultSaver saver, IFernflowerLogger logger) {
        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        long jarSize = 0L;
        try { jarSize = Files.size(input); } catch (IOException ignored) {}
        int defaultThreads = jarSize > 40_000_000L ? Math.min(3, cpus)
                : jarSize > 15_000_000L ? Math.min(5, cpus)
                : Math.min(8, cpus);
        int threads = cfg.threads > 0 ? cfg.threads : defaultThreads;
        Decompiler.Builder b = new Decompiler.Builder().inputs(input.toFile()).output(saver).logger(logger);
        if (!libs.isEmpty()) b.libraries(libs.toArray(new File[0]));
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("decompile-generics", "1");
        o.put("decompile-inner", "1");
        o.put("decompile-enums", "1");
        o.put("decompile-assert", "1");
        o.put("decompile-finally", "1");
        o.put("decompile-switch-expressions", "1");
        o.put("remove-synthetic", "1");
        o.put("remove-bridge", "1");
        o.put("remove-getclass", "1");
        o.put("remove-empty-try-catch", "1");
        o.put("hide-empty-super", "1");
        o.put("hide-default-constructor", "1");
        o.put("use-lvt-names", "1");
        o.put("use-method-parameters", "1");
        o.put("pattern-matching", "1");
        o.put("ternary-constant-simplification", "1");
        o.put("try-loop-fix", "1");
        o.put("override-annotation", "1");
        o.put("inline-simple-lambdas", "1");
        o.put("verify-anonymous-classes", "1");
        o.put("ignore-invalid-bytecode", "1");
        o.put("include-runtime", "current");
        o.put("skip-extra-files", "1");
        o.put("indent-string", "    ");
        o.put("new-line-separator", "1");
        o.put("log-level", "warn");
        o.put("max-time-per-method", "30");
        o.put("thread-count", String.valueOf(threads));
        o.put("decompiler-comments", "1");
        // exception text is needed to recognise renamer crashes; it is stripped from the output afterwards
        o.put("dump-exception-on-error", "1");
        o.put("dump-bytecode-on-error", "1");
        o.put("kt-enable", cfg.kotlin ? "1" : "0");
        o.put("rename-members", "0"); // ObfNames has done it: one set of names for every decompiler and the symbol index
        if (renamer != null) {
            o.put("variable-renaming", renamer);
            o.put("rename-parameters", "1");
        }
        o.forEach(b::option);
        b.build().decompile();
    }

    private void decompileProgress(String current) {
        long done = (long) processedCount.get() + decompiledCount.get();
        Out.progress("decompile", Math.min(done, decompileTotal), Math.max(1, decompileTotal), current, decompiledCount.get(), writeTotal);
    }

    static boolean noLvt(Unit u) {
        return u.analysis.codeClasses > 0 && u.analysis.lvtClasses * 2 < u.analysis.codeClasses;
    }

    private static final Pattern DUMP_LINE = Pattern.compile(
            "(?m)^[ \\t]*// (?:Please report this to the Vineflower issue tracker.*|(?:[\\w$]+\\.)+[\\w$]*(?:Exception|Error)\\b.*|Caused by: .*|  +at .*|  +\\.\\.\\. \\d+ more)\\R");

    /** Removes the Java stack traces Vineflower writes into failed methods (bytecode stays). */
    static String stripDumps(String src) {
        if (System.getenv("JARGLASS_KEEP_DUMPS") != null) return src;
        return src.indexOf(MethodSplicer.VF_FAIL) < 0 ? src : DUMP_LINE.matcher(src).replaceAll("");
    }

    private final class Saver implements IResultSaver {
        private final Unit u;
        private final boolean count;
        volatile boolean closed;

        Saver(Unit u, boolean count) {
            this.u = u;
            this.count = count;
        }

        private void write(String qualifiedName, String entryName, String content) {
            lastActivity = System.currentTimeMillis();
            if (content == null || closed) return;
            String rel = entryName;
            if (rel == null || rel.isEmpty()) rel = qualifiedName + ".java";
            if (rel.endsWith(".class")) rel = rel.substring(0, rel.length() - 6) + ".java";
            String key = qualifiedName != null ? qualifiedName : rel.replaceAll("\\.(java|kt)$", "");
            content = Hygiene.source(content);
            if (MethodSplicer.hardFailed(content)) {
                if (content.contains("org.vineflower.variablerenaming")) u.renamerBroken.add(key);
                u.failingNames.add(key);
                content = stripDumps(content);
            } else {
                u.failingNames.remove(key);
            }
            try {
                Path p = u.srcPaths.resolve(rel);
                Files.createDirectories(p.getParent());
                Files.writeString(p, content, StandardCharsets.UTF_8);
                u.saved.put(key, p);
                if (count) {
                    decompiledCount.incrementAndGet();
                    decompileProgress(key);
                }
            } catch (Exception e) {
                warn("Yazılamadı: " + rel + " (" + e.getMessage() + ")");
            }
        }

        @Override public void saveFolder(String path) {}
        @Override public void copyFile(String source, String path, String entryName) {}
        @Override public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) { write(qualifiedName, entryName, content); }
        @Override public void createArchive(String path, String archiveName, Manifest manifest) {}
        @Override public void saveDirEntry(String path, String archiveName, String entryName) {}
        @Override public void copyEntry(String source, String path, String archiveName, String entry) {}
        @Override public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) { write(qualifiedName, entryName, content); }
        @Override public void closeArchive(String path, String archiveName) {}
    }

    private final class Logger extends IFernflowerLogger {
        private final String label;
        private final boolean count;

        Logger(String label, boolean count) {
            this.label = label;
            this.count = count;
        }

        // called once per class while Vineflower is still analysing (before anything is written)
        @Override public void startMethod(String name) { lastActivity = System.currentTimeMillis(); }
        @Override public void startReadingClass(String name) { lastActivity = System.currentTimeMillis(); }
        @Override public void startProcessingClass(String name) { lastActivity = System.currentTimeMillis(); }
        @Override public void startWriteClass(String name) { lastActivity = System.currentTimeMillis(); }

        @Override
        public void startClass(String className) {
            lastActivity = System.currentTimeMillis();
            if (count) {
                processedCount.incrementAndGet();
                decompileProgress(className);
            }
        }

        // Decompiler-internal diagnostics go to the report only; failed methods are repaired and summarised later.
        @Override
        public void writeMessage(String message, Severity severity) {
            if (severity == Severity.WARN || severity == Severity.ERROR) warnings.add("[" + label + "] " + message);
        }

        @Override
        public void writeMessage(String message, Severity severity, Throwable t) {
            if (severity == Severity.WARN || severity == Severity.ERROR)
                warnings.add("[" + label + "] " + message + (t != null ? " — " + t : ""));
        }
    }

    // ------------------------------------------------------------------ CFR rescue

    private void collectFailures(Unit u) {
        u.stillFailing.addAll(u.failingNames);
        for (String n : u.expected()) if (!u.saved.containsKey(n) && !u.skipGroups.contains(groupOf(n))) u.missing.add(n);
    }

    /**
     * Repairs classes Vineflower could not fully decompile. Every failed method is transplanted from a donor
     * decompiler (Vineflower 1.10 first, then CFR) while everything that already decompiled stays untouched.
     */
    private void rescue(Unit u, List<Unit> all) {
        if (u.classes == 0) return;
        Map<String, String> failing = new LinkedHashMap<>(); // internal name -> current source
        for (String name : u.failingNames) {
            Path p = u.saved.get(name);
            if (p == null || !p.toString().endsWith(".java")) continue;
            try {
                String src = Files.readString(p);
                if (MethodSplicer.countVfFailures(src) > 0) failing.put(name, src);
            } catch (IOException ignored) {}
        }
        Set<String> missing = new LinkedHashSet<>();
        for (String n : u.expected())
            if (!u.saved.containsKey(n) && !n.endsWith("module-info") && !u.skipGroups.contains(groupOf(n))) missing.add(n);
        if (failing.isEmpty() && missing.isEmpty()) return;

        int failedMethods = failing.values().stream().mapToInt(MethodSplicer::countVfFailures).sum();
        Out.info(u.label + ": " + failing.size() + " sınıfta " + failedMethods + " metot onarılacak"
                + (missing.isEmpty() ? "" : ", " + missing.size() + " eksik sınıf"));
        List<Path> libs = libsFor(u, all);
        int threads = cfg.threads > 0 ? cfg.threads : Math.max(1, Runtime.getRuntime().availableProcessors());
        Set<String> repaired = new LinkedHashSet<>();

        // --- donor 1: Vineflower 1.10
        Path legacy = LegacyVineflower.locate();
        if (legacy != null) {
            Out.repair(0, 0, 0, "Vineflower 1.10");
            Set<String> targets = new LinkedHashSet<>(failing.keySet());
            targets.addAll(missing);
            Map<String, String> donor = LegacyVineflower.decompile(legacy, u.remappedJar, targets, libs,
                    tmp.resolve("legacy-" + Integer.toHexString(System.identityHashCode(u))), threads, noLvt(u), repairDeadline);
            for (String name : targets) {
                String d = donor.get(name + ".java");
                if (d == null) continue;
                if (missing.contains(name)) {
                    if (MethodSplicer.countVfFailures(d) == 0 && SourceValidationEngine.parsesCleanly(d) && writeSource(u, name, d)) {
                        missing.remove(name);
                        repaired.add(name);
                        u.wholeClass.add(name + " (Vineflower 1.10)");
                    }
                    continue;
                }
                String base = failing.get(name);
                MethodSplicer.Result r = MethodSplicer.splice(base, d, "Vineflower 1.10");
                String result = r.text;
                if (r.replaced == 0 && MethodSplicer.countVfFailures(d) < MethodSplicer.countVfFailures(base)) result = d;
                // never swap in a "repair" that is itself not valid Java — leave the original (still marked
                // failing, reported honestly) for the next donor in the chain to try instead
                if (!result.equals(base) && SourceValidationEngine.parsesCleanly(result) && writeSource(u, name, result)) {
                    u.legacyMethods += MethodSplicer.countVfFailures(base) - MethodSplicer.countVfFailures(result);
                    if (result == r.text) trackPath(u, r);
                    repaired.add(name);
                    if (MethodSplicer.countVfFailures(result) == 0) failing.remove(name);
                    else failing.put(name, result);
                }
            }
        }

        // --- donor 2: CFR
        Out.repair(1, 0, 0, "CFR");
        Set<String> targets = new LinkedHashSet<>(failing.keySet());
        targets.addAll(missing);
        if (!targets.isEmpty()) {
            Map<String, String> donor = CfrFallback.decompileParallel(u.remappedJar, targets, libs, threads, repairDeadline);
            for (String name : targets) {
                String d = donor.get(name + ".java");
                if (d == null) continue;
                if (missing.contains(name)) {
                    if (writeSource(u, name, d)) {
                        missing.remove(name);
                        repaired.add(name);
                        u.wholeClass.add(name + " (CFR)");
                        if (MethodSplicer.hardFailed(d) || !SourceValidationEngine.parsesCleanly(d)) u.stillFailing.add(name);
                    }
                    continue;
                }
                String base = failing.get(name);
                MethodSplicer.Result r = MethodSplicer.splice(base, d, "CFR");
                if (r.replaced > 0 && SourceValidationEngine.parsesCleanly(r.text) && writeSource(u, name, r.text)) {
                    u.cfrMethods += r.replaced;
                    trackPath(u, r);
                    repaired.add(name);
                    if (r.remainingFailures == 0) failing.remove(name);
                    else failing.put(name, r.text);
                }
            }
        }
        // --- donor 3: Procyon
        Out.repair(2, 0, 0, "Procyon");
        targets = new LinkedHashSet<>(failing.keySet());
        targets.addAll(missing);
        if (!targets.isEmpty()) {
            Map<String, String> donor = ProcyonFallback.decompile(u.remappedJar, targets, libs, threads, repairDeadline);
            for (String name : targets) {
                String d = donor.get(name + ".java");
                if (d == null) continue;
                if (missing.contains(name)) {
                    if (!MethodSplicer.hardFailed(d) && SourceValidationEngine.parsesCleanly(d) && writeSource(u, name, d)) {
                        missing.remove(name);
                        repaired.add(name);
                        u.wholeClass.add(name + " (Procyon)");
                    }
                    continue;
                }
                String base = failing.get(name);
                MethodSplicer.Result r = MethodSplicer.splice(base, d, "Procyon");
                if (r.replaced > 0 && SourceValidationEngine.parsesCleanly(r.text) && writeSource(u, name, r.text)) {
                    u.procyonMethods += r.replaced;
                    trackPath(u, r);
                    repaired.add(name);
                    if (r.remainingFailures == 0) failing.remove(name);
                    else failing.put(name, r.text);
                }
            }
        }
        // --- donor 4: the same classes with their exception tables removed (protector-mangled try ranges are the
        // usual reason all three fail); the method then lacks its catch blocks, which the comment says
        if (!failing.isEmpty() && System.currentTimeMillis() < repairDeadline) {
            try {
                Path stripped = tmp.resolve("notry-" + Integer.toHexString(System.identityHashCode(u)) + ".jar");
                if (stripTryCatch(u.remappedJar, failing.keySet(), stripped)) {
                    List<Path> ctx = new ArrayList<>(libs);
                    ctx.add(u.remappedJar);
                    Map<String, String> donor = CfrFallback.decompileParallel(stripped, failing.keySet(), ctx, threads, repairDeadline);
                    for (String name : new ArrayList<>(failing.keySet())) {
                        String d = donor.get(name + ".java");
                        if (d == null) continue;
                        String base = failing.get(name);
                        MethodSplicer.Result r = MethodSplicer.splice(base, d, "CFR (try/catch tablosu kaldırılarak — catch blokları eksik olabilir)");
                        if (r.replaced > 0 && SourceValidationEngine.parsesCleanly(r.text) && writeSource(u, name, r.text)) {
                            u.cfrMethods += r.replaced;
                            trackPath(u, r);
                            repaired.add(name);
                            if (r.remainingFailures == 0) failing.remove(name);
                            else failing.put(name, r.text);
                        }
                    }
                }
            } catch (Exception e) {
                warn("Sadeleştirilmiş onarım atlandı: " + e.getMessage());
            }
        }
        // --- donor 5: JD-Core, a different decompiler family as the last resort
        if (!failing.isEmpty() && System.currentTimeMillis() < repairDeadline) {
            try {
                Map<String, String> donor = JdCoreFallback.decompile(u.remappedJar, failing.keySet(), libs, threads, repairDeadline);
                for (String name : new ArrayList<>(failing.keySet())) {
                    String d = donor.get(name + ".java");
                    if (d == null) continue;
                    String base = failing.get(name);
                    MethodSplicer.Result r = MethodSplicer.splice(base, d, "JD-Core");
                    if (r.replaced > 0 && SourceValidationEngine.parsesCleanly(r.text) && writeSource(u, name, r.text)) {
                        u.jdMethods += r.replaced;
                        trackPath(u, r);
                        repaired.add(name);
                        if (r.remainingFailures == 0) failing.remove(name);
                        else failing.put(name, r.text);
                    }
                }
            } catch (Throwable e) {
                warn("JD-Core onarımı atlandı: " + e);
            }
        }
        Out.repair(3, 0, 0, "javac");
        if (System.currentTimeMillis() > repairDeadline) warn("Onarım süre sınırına (" + repairBudgetMinutes + " dk) ulaştı; kalan metotlar bytecode olarak bırakıldı");
        u.cfrReplaced.addAll(repaired);
        u.stillFailing.addAll(failing.keySet());
        u.missing.addAll(missing);
        int fixed = u.legacyMethods + u.cfrMethods + u.procyonMethods + u.jdMethods;
        if (fixed > 0 || !u.wholeClass.isEmpty())
            Out.ok(u.label + ": " + fixed + " metot onarıldı (Vineflower 1.10: " + u.legacyMethods + ", CFR: " + u.cfrMethods
                    + ", Procyon: " + u.procyonMethods + (u.jdMethods > 0 ? ", JD-Core: " + u.jdMethods : "") + ")"
                    + (u.wholeClass.isEmpty() ? "" : ", " + u.wholeClass.size() + " eksik sınıf kurtarıldı"));
        if (!failing.isEmpty()) {
            int left = failing.values().stream().mapToInt(MethodSplicer::countVfFailures).sum();
            Out.warn(u.label + ": " + left + " metot hiçbir decompiler ile çözülemedi (bytecode yorum olarak eklendi)");
        }
    }

    /** Lets javac judge the sources and takes rejected methods from another decompiler where that one is accepted. */
    private void compileRepair(Unit u, List<Unit> all) {
        if (u.saved.isEmpty() || u.remappedJar == null || cfg.kotlin) return;
        List<Path> libs = libsFor(u, all);
        List<Path> cp = new ArrayList<>(List.of(u.remappedJar));
        cp.addAll(libs);
        int threads = cfg.threads > 0 ? cfg.threads : Math.max(1, Runtime.getRuntime().availableProcessors());
        long deadline = System.currentTimeMillis() + Math.min(cfg.repairMinutes * 60_000L, 40_000L + u.saved.size() * 60L);
        Map<String, CompileRepair.Donor> donors = new LinkedHashMap<>();
        donors.put("CFR", (names, end) -> CfrFallback.decompileParallel(u.remappedJar, names, libs, threads, end));
        donors.put("Procyon", (names, end) -> ProcyonFallback.decompile(u.remappedJar, names, libs, threads, end));
        Path legacy = LegacyVineflower.locate();
        if (legacy != null) donors.put("Vineflower 1.10", (names, end) -> LegacyVineflower.decompile(legacy, u.remappedJar, names, libs,
                tmp.resolve("legacy2-" + Integer.toHexString(System.identityHashCode(u))), threads, noLvt(u), end));
        donors.put("JD-Core", (names, end) -> JdCoreFallback.decompile(u.remappedJar, names, libs, threads, end));
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(u.remappedJar.toFile())) {
            u.compile = new CompileRepair(cp, n -> {
                java.util.zip.ZipEntry e = zf.getEntry(n + ".class");
                if (e == null) return null;
                try (InputStream in = zf.getInputStream(e)) { return in.readAllBytes(); } catch (IOException x) { return null; }
            }, threads, deadline).run(u.saved, donors, 20_000);
        } catch (Throwable t) {
            warn(u.label + ": derleyici denetimi yapılamadı: " + t);
            return;
        }
        CompileRepair.Report r = u.compile;
        if (r.skipped != null) { Out.info(u.label + ": derleyici denetimi atlandı (" + r.skipped + ")"); return; }
        Out.ok(u.label + ": derlenen dosya " + r.cleanBefore + " → " + r.clean + " / " + r.files + (r.unknown > 0 ? " (" + r.unknown + " dosya eksik kütüphane yüzünden ölçülemedi)" : "")
                + " · " + r.edits + " küçük düzeltme, " + r.methods + " metot ve " + r.wholeFiles + " dosya başka decompiler'dan alındı · asıl koddan farklı metot " + r.differentBefore + " → " + r.different + " / " + r.compared);
        u.stillFailing.removeIf(n -> { try { return MethodSplicer.countVfFailures(Files.readString(u.saved.get(n))) == 0; } catch (Exception e) { return false; } });
    }

    /** Records which MethodSplicer path (JavaParser AST, or the line-based lexer fallback) applied a repair. */
    private static void trackPath(Unit u, MethodSplicer.Result r) {
        if (r.replaced <= 0) return;
        if (r.usedAst) u.astPathMethods += r.replaced;
        else u.lexerPathMethods += r.replaced;
    }

    /** Copies the given classes (and their nested classes) out of {@code jar} with every exception table removed. */
    private static boolean stripTryCatch(Path jar, Collection<String> names, Path out) throws IOException {
        Set<String> tops = new HashSet<>(names);
        int written = 0;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            for (java.util.Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!n.endsWith(".class")) continue;
                String cls = n.substring(0, n.length() - 6);
                if (!JarSubset.belongs(cls, tops)) continue;
                byte[] b;
                try (InputStream in = zf.getInputStream(e)) {
                    b = in.readAllBytes();
                }
                try {
                    org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode();
                    new org.objectweb.asm.ClassReader(b).accept(cn, org.objectweb.asm.ClassReader.SKIP_FRAMES);
                    for (org.objectweb.asm.tree.MethodNode m : cn.methods) {
                        if (m.tryCatchBlocks == null || m.tryCatchBlocks.isEmpty()) continue;
                        m.tryCatchBlocks.clear();
                        FlowClean.removeUnreachable(m);
                    }
                    org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
                    cn.accept(cw);
                    b = cw.toByteArray();
                } catch (Throwable ignored) {}
                zos.putNextEntry(new ZipEntry(n));
                zos.write(b);
                zos.closeEntry();
                written++;
            }
        }
        return written > 0;
    }

    private boolean writeSource(Unit u, String name, String src) {
        try {
            Path p = u.saved.get(name);
            boolean isNew = p == null;
            if (p == null) p = u.srcPaths.resolve(name + ".java");
            Files.createDirectories(p.getParent());
            try {
                src = Hygiene.source(src); // donor output gets the same source fixes as Vineflower's
            } catch (RuntimeException ignored) {}
            Files.writeString(p, src, StandardCharsets.UTF_8);
            u.saved.put(name, p);
            if (isNew) decompiledCount.incrementAndGet();
            return true;
        } catch (IOException e) {
            warn("Yazılamadı: " + name + " (" + e.getMessage() + ")");
            return false;
        }
    }

    // ------------------------------------------------------------------ resources

    private int copyResources(Unit u) {
        if (u.resDir == null) return 0;
        SafePaths res = new SafePaths(u.resDir);
        int count = 0;
        List<Map.Entry<String, byte[]>> items = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : u.jar.entries.entrySet()) {
            String n = e.getKey();
            if (n.endsWith(".class")) continue;
            if (cfg.nested && JarContents.isNestedJar(n)) continue;
            items.add(e);
        }
        int i = 0;
        for (Map.Entry<String, byte[]> e : items) {
            String n = e.getKey();
            try {
                Path p = res.resolve(textNames != null ? textNames.entry(n) : n);
                Files.createDirectories(p.getParent());
                byte[] data = e.getValue();
                if (textNames != null) data = textNames.translate(n, data);
                if (!packageRenames.isEmpty()) data = renamePackagesInText(n, data);
                Files.write(p, data);
                count++;
            } catch (Exception ex) {
                warn("Kaynak yazılamadı: " + n + " (" + ex.getMessage() + ")");
            }
            Out.progress("resources", ++i, items.size(), n);
        }
        return count;
    }

    private void writeBuildFiles(Path outRoot, Analyzer.Result analysis, JarContents mainJar, List<Unit> units) {
        try {
            List<BuildFiles.Lib> libs = new ArrayList<>();
            Map<String, Integer> skipped = new LinkedHashMap<>();
            Unit main = units.get(0);
            main.skippedLibs.forEach((k, v) -> skipped.merge(k, v, Integer::sum));
            if (!main.skipGroups.isEmpty()) {
                Path lj = outRoot.resolve("libs/bundled-libraries.jar");
                int n = BuildFiles.writeLibraryJar(main.remappedJar, main.skipGroups, lj);
                if (n > 0) libs.add(new BuildFiles.Lib("atlanan gömülü kütüphaneler, " + n + " sınıf", lj));
            }
            for (Unit u : units) {
                if (u == main || u.archivePath == null || u.archivePath.startsWith("META-INF/versions/") || u.remappedJar == null) continue;
                Path lj = outRoot.resolve("libs").resolve(SafePaths.segment(u.label.replaceAll("(?i)\\.jar$", "")) + ".jar");
                Files.createDirectories(lj.getParent());
                Files.copy(u.remappedJar, lj, StandardCopyOption.REPLACE_EXISTING);
                libs.add(new BuildFiles.Lib("iç içe JAR " + u.label + " (kaynağı nested/ altında)", lj));
            }
            BuildFiles.write(outRoot, analysis, mcVersionUsed, mappingInfo, skipped, libs, BuildFiles.pomVersions(mainJar));
            Out.info("Gradle projesi hazırlandı (build.gradle" + (libs.isEmpty() ? "" : ", libs/ altında " + libs.size() + " jar") + ")");
        } catch (Exception e) {
            warn("Gradle dosyaları yazılamadı: " + e.getMessage());
        }
    }

    private byte[] renamePackagesInText(String name, byte[] data) {
        String l = name.toLowerCase(Locale.ROOT);
        if (!(l.endsWith(".json") || l.endsWith(".toml") || l.endsWith(".cfg") || l.endsWith(".mf") || l.endsWith(".properties")
                || l.endsWith(".accesswidener") || l.startsWith("meta-inf/services/"))) return data;
        String text = new String(data, StandardCharsets.UTF_8), orig = text;
        for (Map.Entry<String, String> e : packageRenames.entrySet()) {
            for (char sep : new char[]{'.', '/'}) {
                String from = e.getKey().replace('/', sep), to = e.getValue().replace('/', sep);
                // only class / package paths ("pkg.Cls", "pkg/Cls"), never bare words such as a mod id
                text = text.replaceAll("(?<![\\w$./])" + Pattern.quote(from) + "(?=[./$][\\w$])", Matcher.quoteReplacement(to));
                // mixin configs: "package": "pkg"
                text = text.replaceAll("(\"package\"\\s*:\\s*\")" + Pattern.quote(from) + "\"", "$1" + Matcher.quoteReplacement(to) + "\"");
            }
        }
        return text.equals(orig) ? data : text.getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ report

    private void writeReport(Path outRoot, Analyzer.Result a, List<Unit> units, int resCount, long dur) throws IOException {
        StringBuilder r = new StringBuilder();
        r.append("# ").append(a.modName).append(" — kaynak kod\n\n");
        r.append("JarGlass ile ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))).append(" tarihinde çıkarıldı.\n\n");
        r.append("| Özellik | Değer |\n|---|---|\n");
        row(r, "Dosya", a.file);
        row(r, "Tür", a.loaderLabel);
        row(r, "Mod ID", a.modId);
        row(r, "Sürüm", a.modVersion);
        row(r, "Minecraft", mcVersionUsed != null ? mcVersionUsed : a.mcVersionRaw);
        row(r, "Yazarlar", a.authors.isEmpty() ? null : String.join(", ", a.authors));
        row(r, "Java", a.javaVersion);
        row(r, "İsim şeması", a.namespaceLabel);
        row(r, "Eşleme", mappingInfo);
        if (obfNames != null && !obfNames.rows.isEmpty())
            row(r, "Karartılmış adlar", obfNames.classes + " sınıf, " + obfNames.methods + " metot, " + obfNames.fields + " alan yeniden adlandırıldı (" + obfNames.hinted + " tanesi koddaki ipucundan; tablo: " + NAME_TABLE + ")");
        Map<String, Integer> skipped = new LinkedHashMap<>();
        for (Unit u : units) u.skippedLibs.forEach((k, v) -> skipped.merge(k, v, Integer::sum));
        if (!skipped.isEmpty()) {
            StringBuilder sk = new StringBuilder();
            skipped.forEach((k, v) -> sk.append(sk.length() > 0 ? ", " : "").append(k).append(" (").append(v).append(')'));
            row(r, "Atlanan kütüphaneler", sk.toString());
        }
        row(r, "Sınıf (üst düzey)", String.valueOf(totalTopLevel));
        row(r, "Yazılan kaynak dosyası", String.valueOf(decompiledCount.get()));
        row(r, "Kaynak dosyası (resources)", String.valueOf(resCount));
        row(r, "Süre", String.format(Locale.ROOT, "%.1f sn", dur / 1000.0));
        if (pipelineReport.hasActivity()) {
            r.append("\n## Deobfuscation Engine (9 Aşamalı Pipeline & Self-Test)\n\n");
            r.append("| Metrik | Değer |\n|---|---|\n");
            row(r, "ZKM Sınıf Anahtarları", pipelineReport.zkmKeysSolved + " / " + pipelineReport.zkmKeysTotal
                    + " (kalan: " + pipelineReport.zkmKeysRemaining + ", tur: " + pipelineReport.zkmKeyRounds + ")");
            row(r, "Shadow-Class Yükleme", pipelineReport.shadowLoaded + " başarılı (hata: " + pipelineReport.shadowFailed + ")");
            row(r, "invokedynamic Çözümü", pipelineReport.totalIndyResolved() + " çözüldü (member: " + pipelineReport.indyMemberResolved
                    + ", int: " + pipelineReport.indyIntResolved + ", long: " + pipelineReport.indyLongResolved
                    + ", String: " + pipelineReport.indyStrResolved + ", kalan: " + pipelineReport.indyRemaining + ")");
            row(r, "1. Aşama & Enum String[] Inline", String.valueOf(pipelineReport.stage1StringsInlined));
            row(r, "Sahte try-catch & Ölü Kod", pipelineReport.fakeTryCatchRemoved + " handler, " + pipelineReport.deadInsnsRemoved + " ölü talimat");
            row(r, "Allatori String XOR", pipelineReport.allatoriDecrypted + " / " + (pipelineReport.allatoriDecrypted + pipelineReport.allatoriFailed)
                    + String.format(Locale.ROOT, " (%.2f%%)", pipelineReport.allatoriSuccessRate())
                    + " · " + pipelineReport.allatoriMethodsRemoved + " çözücü silindi");
            row(r, "Sabit Aritmetik Katlama", String.valueOf(pipelineReport.constantsFolded));
            row(r, "Ölü ZKM Temizliği", pipelineReport.zkmMethodsCleaned + " metot, " + pipelineReport.deadKeyInitsRemoved
                    + " anahtar init, " + pipelineReport.deadClinitsRemoved + " <clinit> silindi, "
                    + pipelineReport.deadDesBlocksBypassed + " DES blok atlandı, " + pipelineReport.deadFieldsRemoved + " ölü alan");
            row(r, "Unicode Yeniden Adlandırma", pipelineReport.unicodeClassesRenamed + " sınıf, "
                    + pipelineReport.unicodeMethodsRenamed + " metot, " + pipelineReport.unicodeFieldsRenamed + " alan");
            if (!pipelineReport.securityFindings.isEmpty()) {
                r.append("\n## Güvenlik ve Davranış Taraması (" + pipelineReport.securityFindings.size() + " bulgu)\n\n");
                r.append("| Önem | Kategori | Konum | Detay |\n|---|---|---|---|\n");
                int shown = 0;
                for (var f : pipelineReport.securityFindings) {
                    if (shown++ >= 80) break;
                    r.append("| ").append(f.severity).append(" | ").append(f.category)
                            .append(" | `").append(f.location.replace("|", "\\|")).append("` | `")
                            .append(f.detail.replace("|", "\\|").replace("`", "'")).append("` |\n");
                }
            }
        }
        if (!totals.closedVaults.isEmpty()) list(r, "Açılamayan şifreli kasalar", totals.closedVaults);
        if (totals.passes.values().stream().anyMatch(o -> o.changed + o.undone > 0 || o.error != null)) {
            r.append("\n## Deobfuscation adımları\n\n| Adım | Değişen sınıf | Geri alınan | Süre |\n|---|---|---|---|\n");
            for (DeobfPasses.Outcome o : totals.passes.values())
                r.append("| ").append(o.label).append(" | ").append(o.changed).append(" | ").append(o.undone).append(o.error != null ? " (adım hata verdi)" : "")
                        .append(" | ").append(String.format(Locale.ROOT, "%.1f sn", o.ms / 1000.0)).append(" |\n");
        }
        r.append("\n## Arşivler\n\n");
        for (Unit u : units) {
            r.append("- **").append(u.label).append("** — ").append(u.saved.size()).append(" dosya → `")
                    .append(outRoot.relativize(u.srcDir).toString().replace('\\', '/')).append("`");
            if (!u.cfrReplaced.isEmpty()) r.append(" · onarılan sınıf: ").append(u.cfrReplaced.size())
                    .append(" (Vineflower 1.10 ile ").append(u.legacyMethods).append(", CFR ile ").append(u.cfrMethods).append(", Procyon ile ").append(u.procyonMethods).append(", JD-Core ile ").append(u.jdMethods).append(" metot)");
            if (!u.stillFailing.isEmpty()) r.append(" · kısmi: ").append(u.stillFailing.size());
            if (!u.missing.isEmpty()) r.append(" · çıkarılamayan: ").append(u.missing.size());
            r.append('\n');
        }
        for (Unit u : units) {
            if (u.compile != null && !u.compile.choices.isEmpty())
                list(r, u.label + " — başka decompiler'ın seçildiği ya da düzeltilen yerler", u.compile.choices.entrySet().stream().map(e -> e.getKey() + " — " + String.join("; ", e.getValue())).toList());
            if (u.compile != null && !u.compile.odd.isEmpty())
                list(r, u.label + " — derlenen ama asıl bytecode'dan farklı görünen metotlar (elle bakın)", u.compile.odd.entrySet().stream().map(e -> e.getKey() + " — " + e.getValue().replace('`', '\'')).toList());
            if (u.compile != null && !u.compile.firstError.isEmpty())
                list(r, u.label + " — derleyicinin hâlâ hata bulduğu sınıflar", u.compile.firstError.entrySet().stream().map(e -> e.getKey() + " — " + e.getValue()).toList());
            if (!u.cfrReplaced.isEmpty()) list(r, u.label + " — ikinci decompiler ile onarılan sınıflar", u.cfrReplaced);
            if (!u.wholeClass.isEmpty()) list(r, u.label + " — tamamen ikinci decompiler ile çıkarılan sınıflar", u.wholeClass);
            if (!u.stillFailing.isEmpty()) list(r, u.label + " — hiçbir decompiler'ın tam çözemediği metot içeren sınıflar (bytecode yorumda)", u.stillFailing);
            if (!u.missing.isEmpty()) list(r, u.label + " — çıkarılamayan sınıflar", u.missing);
        }
        if (!damaged.isEmpty()) list(r, "Bozuk olduğu için okunamayan sınıflar", new ArrayList<>(damaged.entrySet().stream().map(e -> e.getKey() + " — " + e.getValue()).toList()));
        if (!unmapped.isEmpty()) list(r, "Eşlenemeyen isimler", new ArrayList<>(new TreeSet<>(unmapped)));
        if (!warnings.isEmpty()) list(r, "Uyarılar", warnings);
        Files.writeString(outRoot.resolve("DECOMPILE_REPORT.md"), r.toString(), StandardCharsets.UTF_8);
    }

    private static final Pattern METHOD_SIG_LINE = Pattern.compile(
            "^\\s*(?!(if|for|while|switch|try|catch|else|synchronized)\\b)[\\w.$<>\\[\\],? ]+\\([^;{]*\\)\\s*(throws\\s+[\\w.$,\\s]+)?\\s*\\{\\s*$");

    /**
     * Collects everything no decompiler could fully resolve (methods left as bytecode, classes that
     * could not be extracted at all) plus the deobfuscation engine's own unresolved counts, into a single
     * file meant to be pasted into an AI assistant for help finishing the job by hand.
     */
    private void writeAiHelpFile(Path outRoot, List<Unit> units) throws IOException {
        int failTotal = units.stream().mapToInt(u -> u.stillFailing.size()).sum();
        int missingTotal = units.stream().mapToInt(u -> u.missing.size()).sum();
        boolean deobfGaps = pipelineReport.hasActivity()
                && (pipelineReport.zkmKeysRemaining > 0 || pipelineReport.indyRemaining > 0 || pipelineReport.allatoriFailed > 0);
        if (failTotal == 0 && missingTotal == 0 && !deobfGaps) return;

        StringBuilder r = new StringBuilder();
        r.append("# JarGlass ile çözülemeyenler — AI yardımı için\n\n");
        r.append("Bu dosya, JarGlass'ın (5 decompiler ve deobfuscation motoruyla) tam çözemediği kısımları içerir. ")
                .append("Bu dosyanın tamamını bir AI sohbet asistanına yapıştırıp aşağıdaki metotları/sınıfları ")
                .append("elle (bytecode'dan) Java koduna çevirmesini veya şifreleme/anahtar çözümü için yardım etmesini isteyebilirsiniz.\n\n");

        if (pipelineReport.hasActivity()) {
            r.append("## Deobfuscation motorunun çözemedikleri\n\n");
            r.append("| Kategori | Durum |\n|---|---|\n");
            if (pipelineReport.zkmKeysRemaining > 0)
                row(r, "ZKM sınıf anahtarları", pipelineReport.zkmKeysRemaining + " sınıf anahtarı çözülemedi (" + pipelineReport.zkmKeysSolved + "/" + pipelineReport.zkmKeysTotal + " çözüldü) — bu sınıflardaki string/sayı sabitleri şifreli kalmış olabilir.");
            if (pipelineReport.indyRemaining > 0)
                row(r, "invokedynamic", pipelineReport.indyRemaining + " invokedynamic çağrısı çözülemedi — kaynakta eksik/hatalı lambda veya metot referansı olarak görünebilir.");
            if (pipelineReport.allatoriFailed > 0)
                row(r, "Allatori string şifrelemesi", pipelineReport.allatoriFailed + " string çözülemedi — kaynakta şifreli (anlamsız) metin olarak kalmıştır.");
            r.append('\n');
        }

        for (Unit u : units) {
            if (u.stillFailing.isEmpty() && u.missing.isEmpty()) continue;
            r.append("## ").append(u.label).append('\n');

            for (String name : u.stillFailing) {
                Path p = u.saved.get(name);
                if (p == null) continue;
                List<String> blocks;
                try {
                    blocks = extractFailedMethodBlocks(Files.readString(p, StandardCharsets.UTF_8));
                } catch (IOException e) {
                    continue;
                }
                if (blocks.isEmpty()) continue;
                r.append("\n### `").append(name.replace('/', '.')).append("` — ").append(blocks.size()).append(" metot bytecode olarak bırakıldı\n\n");
                for (String b : blocks) {
                    r.append("```java\n").append(b).append("\n```\n\n");
                }
            }
            if (!u.missing.isEmpty()) {
                r.append("\n### Hiç çıkarılamayan sınıflar (kaynak yok, sadece isim)\n\n");
                for (String n : u.missing) r.append("- `").append(n.replace("/", ".")).append("`\n");
                r.append('\n');
            }
        }

        Files.writeString(outRoot.resolve("AI_YARDIM.md"), r.toString(), StandardCharsets.UTF_8);
    }

    /**
     * Runs {@link SourceValidationEngine} over every saved source file and writes an explainable, per-class
     * quality report. Read-only: validation never changes a single output file. Never reports a fake 100% —
     * every ratio is computed from real counts gathered during this run.
     */
    private void writeQualityReport(Path outRoot, List<Unit> units) throws IOException {
        List<SourceValidationEngine.UnitReport> reports = new ArrayList<>();
        for (Unit u : units) {
            if (u.saved.isEmpty()) continue;
            int fixed = u.legacyMethods + u.cfrMethods + u.procyonMethods + u.jdMethods;
            reports.add(SourceValidationEngine.validateUnit(u.label, u.saved, u.expected().size(), u.missing.size(), fixed));
        }
        if (reports.isEmpty()) return;

        StringBuilder r = new StringBuilder();
        r.append("# JarGlass Kalite Raporu\n\n");
        r.append("Bu rapor gerçek bir Java ayrıştırıcısıyla (JavaParser) üretilen, açıklanabilir bir kalite ölçümüdür. ")
                .append("Skor hiçbir zaman gerçek dışı %100 göstermez; her bileşen bu çalıştırmada ölçülen gerçek sayılardan hesaplanır.\n\n")
                .append("**Not:** \"Derlenen dosya\" her dosyanın asıl sınıflara karşı Java derleyicisinden (javac) geçtiğini gösterir. ")
                .append("Derlenmek, kodun asıl sınıfla aynı davrandığını kanıtlamaz; böyle bir iddia yapılmaz.\n\n");

        int totalExpected = 0, totalMissing = 0, totalFixed = 0, totalRemaining = 0, totalInvalid = 0, totalDup = 0, totalClasses = 0;
        double weightedScore = 0;
        for (SourceValidationEngine.UnitReport ur : reports) {
            totalExpected += ur.classesExpected;
            totalMissing += ur.classesMissing;
            totalFixed += ur.methodsFixed;
            totalRemaining += ur.methodsRemaining;
            totalInvalid += ur.invalidCount();
            totalDup += ur.duplicateTotal();
            totalClasses += ur.classes.size();
            weightedScore += ur.score() * Math.max(1, ur.classesExpected);
        }
        int overall = totalExpected > 0 ? (int) Math.round(weightedScore / totalExpected) : (reports.isEmpty() ? 0 : reports.get(0).score());

        r.append("## Genel skor: ").append(overall).append(" / 100\n\n");
        r.append("| Bileşen | Değer |\n|---|---|\n");
        row(r, "Sınıf kurtarma", (totalExpected - totalMissing) + " / " + totalExpected + " (eksik: " + totalMissing + ")");
        row(r, "Metot kurtarma (donor ile onarılan)", totalFixed + " / " + (totalFixed + totalRemaining) + " (çözülemeyen: " + totalRemaining + ")");
        int cf = 0, cc = 0, cb = 0, cu = 0;
        for (Unit u : units) if (u.compile != null && u.compile.skipped == null) { cf += u.compile.files; cc += u.compile.clean; cb += u.compile.cleanBefore; cu += u.compile.unknown; }
        if (cf > 0) row(r, "Derlenen dosya", cc + " / " + cf + " (onarımdan önce: " + cb + (cu > 0 ? "; " + cu + " dosya eksik kütüphane yüzünden ölçülemedi" : "") + ")");
        int mc = 0, md = 0;
        for (Unit u : units) if (u.compile != null) { mc += u.compile.compared; md += u.compile.different; }
        if (mc > 0) row(r, "Asıl bytecode ile aynı işi yapan metot", (mc - md) + " / " + mc + " (çağrı, sabit ve akış sırası karşılaştırıldı)");
        row(r, "Sözdizimi geçerli dosya", (totalClasses - totalInvalid) + " / " + totalClasses);
        int astRepairs = units.stream().mapToInt(u -> u.astPathMethods).sum();
        int lexerRepairs = units.stream().mapToInt(u -> u.lexerPathMethods).sum();
        if (astRepairs + lexerRepairs > 0)
            row(r, "Onarım yolu", astRepairs + " metot AST (JavaParser) ile, " + lexerRepairs
                    + " metot satır-tabanlı yedek yol ile (donor çıktısı geçerli Java olmadığında)");
        if (totalDup > 0) row(r, "Şüpheli yinelenen metot imzası", String.valueOf(totalDup) + " — splice/derleyici hatasına işaret edebilir, elle kontrol edin");

        for (SourceValidationEngine.UnitReport ur : reports) {
            r.append("\n## ").append(ur.label).append(" — skor: ").append(ur.score()).append(" / 100\n\n");
            r.append("| Bileşen | Oran |\n|---|---|\n");
            row(r, "Sınıf kurtarma", pct(ur.classRecoveryRatio()));
            row(r, "Metot kurtarma", pct(ur.methodRecoveryRatio()));
            row(r, "Sözdizimi geçerliliği", pct(ur.syntaxValidRatio()));
            List<SourceValidationEngine.ClassReport> invalid = ur.classes.stream()
                    .filter(c -> c.status == SourceValidationEngine.Status.SYNTAX_INVALID).toList();
            if (!invalid.isEmpty()) {
                r.append("\n### Sözdizimi doğrulanamayan sınıflar (").append(invalid.size()).append(")\n\n");
                r.append("| Sınıf | Durum | İlk hata |\n|---|---|---|\n");
                for (var c : invalid) {
                    String first = c.problems.isEmpty() ? "" : c.problems.get(0).replace("|", "\\|");
                    r.append("| `").append(c.name.replace('/', '.')).append("` | ").append(c.status)
                            .append(" | `").append(first.length() > 140 ? first.substring(0, 140) + "…" : first).append("` |\n");
                }
            }
            List<SourceValidationEngine.ClassReport> dup = ur.classes.stream().filter(c -> c.duplicateMethods > 0).toList();
            if (!dup.isEmpty()) {
                r.append("\n### Yinelenen metot imzası taşıyan sınıflar (").append(dup.size()).append(")\n\n");
                for (var c : dup) r.append("- `").append(c.name.replace('/', '.')).append("` — ").append(c.duplicateMethods).append(" yineleme\n");
            }
        }
        Files.writeString(outRoot.resolve("KALITE_RAPORU.md"), r.toString(), StandardCharsets.UTF_8);
    }

    private static String pct(double ratio) {
        return String.format(Locale.ROOT, "%%%.1f", ratio * 100);
    }

    /** Pulls out each method whose body still contains the Vineflower "couldn't decompile" bytecode dump. */
    private static List<String> extractFailedMethodBlocks(String source) {
        List<String> out = new ArrayList<>();
        String[] lines = source.split("\n", -1);
        Set<Integer> used = new HashSet<>();
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].contains(MethodSplicer.VF_FAIL) || used.contains(i)) continue;
            int start = i;
            while (start > 0 && !METHOD_SIG_LINE.matcher(lines[start]).find()) start--;
            if (!METHOD_SIG_LINE.matcher(lines[start]).find()) continue; // no enclosing signature found; skip
            int depth = 0, end = start;
            for (; end < lines.length; end++) {
                for (char c : lines[end].toCharArray()) {
                    if (c == '{') depth++;
                    else if (c == '}') { depth--; if (depth == 0) break; }
                }
                if (depth == 0 && end > start) break;
            }
            end = Math.min(end, lines.length - 1);
            if (end - start > 400) continue; // too large to be a useful single snippet
            for (int k = start; k <= end; k++) used.add(k);
            out.add(String.join("\n", Arrays.asList(lines).subList(start, end + 1)));
        }
        return out;
    }

    private static void row(StringBuilder r, String k, String v) {
        if (v == null || v.isBlank()) return;
        r.append("| ").append(k).append(" | ").append(v.replace("|", "\\|").replace("\n", " ")).append(" |\n");
    }

    private static void list(StringBuilder r, String title, List<String> items) {
        r.append("\n## ").append(title).append(" (").append(items.size()).append(")\n\n");
        int i = 0;
        synchronized (items) {
            for (String s : items) {
                if (i++ >= 500) { r.append("- … ve ").append(items.size() - 500).append(" tane daha\n"); break; }
                r.append("- `").append(s.replace("`", "'")).append("`\n");
            }
        }
    }

    private void warn(String msg) {
        warnings.add(msg);
        if (warnSent.incrementAndGet() <= 60) Out.warn(msg);
    }

    // ------------------------------------------------------------------ io helpers

    private static byte[] zipBytes(Map<String, byte[]> entries) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static void zipDir(Path dir, Path zip) throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                return d.equals(dir.resolve(OutputIndex.DIR)) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!file.getFileName().toString().equals(OutputIndex.MARKER)) files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        String top = dir.getFileName().toString();
        try (OutputStream os = new java.io.BufferedOutputStream(Files.newOutputStream(zip), 1 << 16); ZipOutputStream z = new ZipOutputStream(os)) {
            z.setLevel(3);
            int i = 0;
            for (Path f : files) {
                z.putNextEntry(new ZipEntry(top + "/" + dir.relativize(f).toString().replace('\\', '/')));
                Files.copy(f, z);
                z.closeEntry();
                Out.progress("finish", ++i, files.size(), null);
            }
        }
    }

    static void deleteTree(Path p) {
        if (p == null || !Files.exists(p)) return;
        try {
            Files.walkFileTree(p, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {}
    }
}
