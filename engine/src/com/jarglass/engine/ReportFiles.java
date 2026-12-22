package com.jarglass.engine;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.jarglass.engine.DecompileJob.Unit;
import com.jarglass.engine.deobf.DeobfPipeline;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Everything that is written about a finished job: rapor.html (one file, works offline), rapor.json (for programs),
 * DECOMPILE_REPORT.md, KALITE_RAPORU.md and AI_YARDIM.md. Names and texts in here come from the examined jar and may be
 * hostile: they pass through {@link #visible}, and in HTML through {@link #esc}. The page runs one script of our own,
 * pinned by its hash; its content security policy allows nothing else and no network.
 */
final class ReportFiles {
    static final String HTML = "rapor.html", JSON = "rapor.json", SCHEMA = "jarglass.report";
    /** Raised when a field changes its meaning or goes away; new fields do not count. */
    static final int SCHEMA_VERSION = 1;
    /** Rows a table of the page shows; rapor.json has them all. */
    static final int ROWS = 2000;

    /** The written project and what came of compiling it ({@code check} is null when that was not asked for). */
    record Build(BuildFiles.Project project, ProjectCheck.Result check) {}

    /** One class of the output. */
    record ClassRow(String name, String archive, String file, String status, String note) {}

    private final Path root;
    private final Analyzer.Result a;
    private final List<Unit> units;
    private final DeobfPasses.Totals totals;
    private final DeobfPipeline.Report pipelineReport;
    private final Map<String, String> damaged;
    private final Set<String> unmapped;
    private final List<String> warnings;
    private final DecompileJob.Config cfg;
    private final List<SourceValidationEngine.UnitReport> reports = new ArrayList<>();
    Build build;
    String mapping, minecraft;
    ObfNames.Result obfuscated;
    int classes, written, resources;
    long durationMs;

    ReportFiles(Path root, Analyzer.Result a, List<Unit> units, DeobfPasses.Totals totals, Map<String, String> damaged, Set<String> unmapped, List<String> warnings, DecompileJob.Config cfg) {
        this.root = root;
        this.a = a;
        this.units = units;
        this.totals = totals;
        this.pipelineReport = totals.pipeline;
        this.damaged = damaged;
        this.unmapped = unmapped;
        this.warnings = warnings;
        this.cfg = cfg;
    }

    void writeAll() throws IOException {
        for (Unit u : units) {
            if (u.saved.isEmpty()) continue;
            int fixed = u.legacyMethods + u.cfrMethods + u.procyonMethods + u.jdMethods;
            reports.add(SourceValidationEngine.validateUnit(u.label, u.saved, u.expected().size(), u.missing.size(), fixed));
            reports.get(reports.size() - 1).closedVault = totals.closedVaults.stream().anyMatch(v -> v.startsWith(u.label + ": "));
        }
        writeReport();
        writeAiHelpFile();
        writeQualityReport();
        Map<String, Object> data = data();
        try (Writer w = Files.newBufferedWriter(root.resolve(JSON), StandardCharsets.UTF_8)) {
            PRETTY.toJson(data, w);
        }
        Files.writeString(root.resolve(HTML), html(data), StandardCharsets.UTF_8);
    }

    private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();

    // ------------------------------------------------------------------ hostile text

    /** Control, direction and invisible characters written out, so that a name cannot hide or reorder anything. */
    static String visible(String s) {
        if (s == null) return "";
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean bad = c < 32 || c >= 127 && c < 160 || c == 0x2028 || c == 0x2029 || Character.getType(c) == Character.FORMAT
                    || Character.isSurrogate(c) && !(Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)) || Character.isLowSurrogate(c) && i > 0 && Character.isHighSurrogate(s.charAt(i - 1)));
            if (bad && sb == null) sb = new StringBuilder(s.length() + 16).append(s, 0, i);
            if (sb == null) continue;
            if (!bad) sb.append(c);
            else if (c == '\n' || c == '\r' || c == '\t') sb.append(' ');
            else sb.append(String.format(Locale.ROOT, "\\u%04X", (int) c));
        }
        return sb == null ? s : sb.toString();
    }

    /** Text for HTML content and for attribute values in double quotes. */
    static String esc(String s) {
        String v = visible(s);
        StringBuilder sb = new StringBuilder(v.length() + 16);
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                case '`' -> sb.append("&#96;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Text outside of code marks in a Markdown file. */
    private static String plain(String s) {
        return visible(s).replace("<", "&lt;").replace("|", "\\|");
    }

    private static final Pattern NO_PACKAGE = Pattern.compile("(?:package|class file for) ([\\w.$]+) (?:does not exist|not found)");

    /** The package a compiler message misses, or null when it complains about something else. */
    static String missingPackage(String error) {
        Matcher m = NO_PACKAGE.matcher(error == null ? "" : error);
        return m.find() ? m.group(1) : null;
    }

    // ------------------------------------------------------------------ data

    static final Map<String, String> STATUS = new LinkedHashMap<>();
    static {
        STATUS.put("compiled", "Derlendi");
        STATUS.put("different", "Derlendi, farklı görünüyor");
        STATUS.put("compileError", "Derleme hatası");
        STATUS.put("missingLibrary", "Kitaplık eksik, ölçülemedi");
        STATUS.put("partial", "Kısmi");
        STATUS.put("syntaxError", "Sözdizimi bozuk");
        STATUS.put("notChecked", "Derleyiciye sorulmadı");
        STATUS.put("missing", "Çıkarılamadı");
        STATUS.put("damaged", "Bozuk sınıf");
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private List<ClassRow> rows() {
        List<ClassRow> out = new ArrayList<>();
        Map<String, SourceValidationEngine.ClassReport> syntax = new HashMap<>();
        for (SourceValidationEngine.UnitReport ur : reports) for (SourceValidationEngine.ClassReport c : ur.classes) syntax.put(ur.label + "\n" + c.name, c);
        for (Unit u : units) {
            CompileRepair.Report rep = u.compile != null && u.compile.skipped == null ? u.compile : null;
            Set<String> partial = new HashSet<>(u.stillFailing), external = rep != null && rep.unknown > 0 ? externalUsers(u) : Set.of();
            for (Map.Entry<String, Path> e : new TreeMap<>(u.saved).entrySet()) {
                String n = e.getKey(), file = root.relativize(e.getValue()).toString().replace('\\', '/'), status, note = "";
                SourceValidationEngine.ClassReport s = syntax.get(u.label + "\n" + n);
                String error = rep == null ? null : rep.firstError.get(n);
                if (partial.contains(n)) { status = "partial"; note = "en az bir metot bytecode olarak yorumda duruyor"; }
                else if (s != null && s.status == SourceValidationEngine.Status.SYNTAX_INVALID) { status = "syntaxError"; note = s.problems.isEmpty() ? "" : s.problems.get(0); }
                else if (rep == null || !file.endsWith(".java") || n.endsWith("-info")) status = "notChecked";
                else if (error != null) { status = missingPackage(error) != null ? "missingLibrary" : "compileError"; note = error; }
                else if (rep.odd.containsKey(n)) { status = "different"; note = rep.odd.get(n); }
                else if (external.contains(n)) status = "missingLibrary";
                else status = "compiled";
                out.add(new ClassRow(n.replace('/', '.'), u.label, file, status, note));
            }
            for (String n : u.missing) out.add(new ClassRow(n.replace('/', '.'), u.label, null, "missing", "hiçbir decompiler kaynak üretemedi"));
        }
        for (Map.Entry<String, String> d : damaged.entrySet()) out.add(new ClassRow(d.getKey(), null, null, "damaged", d.getValue()));
        return out;
    }

    /** Classes of an archive that need something neither the archives nor the JDK have: those the compiler could not judge. */
    private Set<String> externalUsers(Unit u) {
        try {
            List<Path> others = new ArrayList<>();
            for (Unit o : units) if (o != u && o.remappedJar != null && Files.exists(o.remappedJar)) others.add(o.remappedJar);
            return Dependencies.find(u.remappedJar, u.skipGroups, others, u.jar, u.analysis, "java").users;
        } catch (IOException | RuntimeException e) {
            return Set.of();
        }
    }

    private Map<String, Object> data() {
        List<ClassRow> rows = rows();
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String s : STATUS.keySet()) {
            long n = rows.stream().filter(r -> r.status.equals(s)).count();
            if (n > 0) counts.put(s, n);
        }
        int files = 0, clean = 0, before = 0, unknown = 0, compared = 0, different = 0, edits = 0, methods = 0, whole = 0;
        List<Object> archives = new ArrayList<>(), choices = new ArrayList<>(), errors = new ArrayList<>(), odd = new ArrayList<>();
        for (Unit u : units) {
            CompileRepair.Report c = u.compile;
            Map<String, Object> cm = null;
            if (c != null) {
                cm = c.skipped != null ? map("skipped", c.skipped) : map("skipped", null, "files", c.files, "clean", c.clean, "cleanBeforeRepair", c.cleanBefore, "notMeasured", c.unknown,
                        "methodsCompared", c.compared, "methodsDifferent", c.different, "methodsDifferentBeforeRepair", c.differentBefore, "edits", c.edits, "methodsReplaced", c.methods, "filesReplaced", c.wholeFiles);
                files += c.files; clean += c.clean; before += c.cleanBefore; unknown += c.unknown; compared += c.compared; different += c.different; edits += c.edits; methods += c.methods; whole += c.wholeFiles;
                c.choices.forEach((n, why) -> choices.add(map("class", n.replace('/', '.'), "archive", u.label, "reasons", new ArrayList<>(why))));
                c.firstError.forEach((n, e) -> errors.add(map("class", n.replace('/', '.'), "archive", u.label, "error", e, "missingPackage", missingPackage(e))));
                c.odd.forEach((n, m) -> odd.add(map("class", n.replace('/', '.'), "archive", u.label, "methods", m)));
            }
            archives.add(map("label", u.label, "path", u.archivePath, "sources", root.relativize(u.srcDir).toString().replace('\\', '/'), "files", u.saved.size(), "partial", u.stillFailing.size(), "missing", u.missing.size(),
                    "methodsRepaired", map("Vineflower 1.10", u.legacyMethods, "CFR", u.cfrMethods, "Procyon", u.procyonMethods, "JD-Core", u.jdMethods), "wholeClassFromOther", new ArrayList<>(u.wholeClass), "compile", cm));
        }
        Map<String, Object> d = map("schema", SCHEMA, "schemaVersion", SCHEMA_VERSION, "generatedAt", OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString());
        d.put("input", map("file", a.file, "size", a.size, "type", a.loaderLabel, "loader", a.loader, "modId", a.modId, "name", a.modName, "version", a.modVersion, "authors", a.authors,
                "java", a.javaVersion, "minecraft", minecraft != null ? minecraft : a.mcVersion, "minecraftAsWritten", a.mcVersionRaw, "names", a.namespaceLabel, "mapping", mapping));
        d.put("summary", map("classes", classes, "written", written, "resources", resources, "archives", units.size(), "partial", units.stream().mapToInt(u -> u.stillFailing.size()).sum(),
                "missing", units.stream().mapToInt(u -> u.missing.size()).sum(), "damaged", damaged.size(), "unmappedNames", unmapped.size(), "warnings", warnings.size(), "durationMs", durationMs,
                "statuses", counts, "compile", map("files", files, "clean", clean, "cleanBeforeRepair", before, "notMeasured", unknown, "methodsCompared", compared, "methodsDifferent", different,
                        "edits", edits, "methodsReplaced", methods, "filesReplaced", whole)));
        d.put("project", project());
        d.put("archives", archives);
        d.put("classes", rows.stream().map(r -> map("name", r.name, "archive", r.archive, "file", r.file, "status", r.status, "note", r.note.isEmpty() ? null : r.note)).toList());
        d.put("engineChoices", choices);
        d.put("compileErrors", errors);
        d.put("differentMethods", odd);
        d.put("damagedClasses", new TreeMap<>(damaged));
        Map<String, Object> deobf = map("ran", cfg.deobfuscate, "passes", totals.passes.values().stream().map(DeobfPasses.Outcome::toMap).toList(), "closedVaults", new ArrayList<>(totals.closedVaults),
                "stringsDecrypted", totals.strings.decrypted, "numbersFolded", totals.strings.numbersFolded, "hiddenCallsResolved", totals.calls.resolved, "hiddenCallsLeft", totals.calls.left,
                "vmMethodsRestored", totals.vm.methods, "vmMethodsFailed", totals.vm.failed, "fakeTryCatchRemoved", totals.flow.fakeHandlers, "opaqueBranchesRemoved", totals.flow.opaque);
        if (pipelineReport.hasActivity()) deobf.put("pipeline", pipelineReport.toMap());
        d.put("deobfuscation", deobf);
        d.put("unmapped", new ArrayList<>(new TreeSet<>(unmapped)));
        synchronized (warnings) { d.put("warnings", new ArrayList<>(warnings)); }
        return d;
    }

    private Map<String, Object> project() {
        if (build == null) return null;
        BuildFiles.Project p = build.project;
        Map<String, Object> versions = new LinkedHashMap<>();
        p.versions.forEach((k, v) -> versions.put(k, map("value", v.value(), "source", v.from())));
        ProjectCheck.Result c = build.check;
        return map("kind", p.kind, "java", p.java, "gameJava", p.toolchain == 0 ? null : p.toolchain, "versions", versions, "unknownVersions", p.unknownVersions(),
                "libraries", p.dependencies.libraries.stream().map(l -> map("name", l.coordinates(), "version", l.version(), "scope", l.scope(), "source", l.from(), "usedByClasses", l.classes())).toList(),
                "unknownPackages", p.dependencies.unknownPackages, "otherMods", p.meta.mods.stream().map(m -> map("id", m.id(), "range", m.range(), "required", m.required())).toList(),
                "bundledJars", p.libs.stream().map(l -> root.relativize(l.jar).toString().replace('\\', '/')).toList(), "text", projectText(),
                "compile", c == null ? null : map("skipped", c.skipped, "files", c.files, "errors", c.errors, "failedFiles", c.failed, "missingPackages", c.missingPackages, "ms", c.ms));
    }

    /** What is known about building the project, in one or two sentences. */
    String projectText() {
        if (build == null) return "Gradle dosyaları yazılamadı.";
        ProjectCheck.Result c = build.check;
        List<String> unknown = build.project.unknownVersions();
        String s = c == null ? "Onarım kapalı olduğu için proje derlenmeden bırakıldı."
                : c.skipped != null ? "Proje bütün olarak derlenmedi: " + c.skipped + "."
                : c.ok() ? c.files + " dosya, build.gradle'daki Java " + build.project.java + " ayarıyla birlikte derlendi, hata çıkmadı (javac ile; Gradle çalıştırılmadı)."
                : c.files + " dosya birlikte derlendi, " + c.failed.size() + " dosyada toplam " + c.errors + " hata çıktı."
                        + (c.incomplete() ? " Bir kısmı jar'da olmayan kitaplıklardan geliyor (" + String.join(", ", c.missingPackages.stream().limit(6).toList()) + (c.missingPackages.size() > 6 ? ", …" : "") + "); onlar inince sayı değişir." : "");
        return s + (unknown.isEmpty() ? "" : " Elle doldurulması gereken sürümler: " + String.join(", ", unknown) + ".");
    }

    // ------------------------------------------------------------------ html

    @SuppressWarnings("unchecked")
    private String html(Map<String, Object> d) {
        Map<String, Object> sum = (Map<String, Object>) d.get("summary"), cmp = (Map<String, Object>) sum.get("compile");
        Map<String, Object> counts = (Map<String, Object>) sum.get("statuses");
        List<Map<String, Object>> rows = new ArrayList<>((List<Map<String, Object>>) d.get("classes"));
        List<String> order = List.of("damaged", "missing", "syntaxError", "partial", "compileError", "different", "missingLibrary", "notChecked", "compiled");
        rows.sort(Comparator.comparingInt(r -> order.indexOf((String) r.get("status"))));

        StringBuilder b = new StringBuilder(1 << 16);
        String title = a.modName == null || a.modName.isBlank() ? a.file : a.modName;
        b.append("<!DOCTYPE html>\n<html lang=\"tr\">\n<head>\n<meta charset=\"utf-8\">\n")
                .append("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src '").append(hash(CSS)).append("'; script-src '").append(hash(JS)).append("'; base-uri 'none'; form-action 'none'\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<meta name=\"referrer\" content=\"no-referrer\">\n<title>").append(esc(title)).append(" · JarGlass raporu</title>\n<style>").append(CSS).append("</style>\n</head>\n<body>\n");
        b.append("<header><div class=\"top\"><div><h1>").append(esc(title)).append("</h1><p class=\"sub\">").append(esc(a.file)).append("</p></div>")
                .append("<button id=\"theme\" type=\"button\">Açık / koyu</button></div>\n<dl class=\"facts\">");
        fact(b, "Tür", a.loaderLabel);
        fact(b, "Mod", a.modId);
        fact(b, "Sürüm", a.modVersion);
        fact(b, "Minecraft", minecraft != null ? minecraft : a.mcVersionRaw);
        fact(b, "Java", a.javaVersion);
        fact(b, "İsimler", mapping);
        fact(b, "Çıkarıldı", LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")));
        fact(b, "Süre", seconds(durationMs));
        b.append("</dl></header>\n<main>\n");

        if (!totals.closedVaults.isEmpty()) {
            b.append("<section class=\"box err\"><h2>Asıl sınıflar açılamadı</h2><p>Kod şifreli bir kasada duruyor; anahtarı koruma kodu çalışınca oluşuyor ve JarGlass jar kodunu çalıştırmaz. Aşağıdaki sayılar yalnız açıcı sınıfları anlatır.</p><ul>");
            for (String v : totals.closedVaults) b.append("<li><code>").append(esc(v)).append("</code></li>");
            b.append("</ul></section>\n");
        }

        int files = (Integer) cmp.get("files"), unknown = (Integer) cmp.get("notMeasured");
        b.append("<section aria-label=\"Özet\" class=\"tiles\">");
        tile(b, num(written), "kaynak dosyası", num(classes) + " üst düzey sınıf");
        tile(b, files == 0 ? "–" : num(cmp.get("clean")) + " / " + num(files), "tek başına derlenen dosya", files == 0 ? "derleyiciye sorulmadı" : unknown > 0 ? num(unknown) + " dosya ölçülemedi" : "onarımdan önce " + num(cmp.get("cleanBeforeRepair")));
        int compared = (Integer) cmp.get("methodsCompared"), different = (Integer) cmp.get("methodsDifferent");
        tile(b, compared == 0 ? "–" : num(compared - different) + " / " + num(compared), "asıl bytecode'dan farkı görülmeyen metot", "yalnız derlenen dosyalarda");
        tile(b, num(sum.get("partial")), "kısmi sınıf", "bir metodu çözülemedi");
        tile(b, num((Integer) sum.get("missing") + damaged.size()), "kaynağı olmayan sınıf", num(sum.get("missing")) + " çıkarılamadı, " + num(damaged.size()) + " bozuk");
        b.append("</section>\n");

        boolean good = build != null && build.check != null && build.check.ok() && build.project.unknownVersions().isEmpty() && totals.closedVaults.isEmpty();
        boolean bad = build == null || build.check != null && build.check.skipped == null && !build.check.ok();
        b.append("<section class=\"box ").append(good ? "ok" : bad ? "err" : "warn").append("\"><h2>Proje derlemesi</h2><p>").append(esc(projectText())).append("</p>");
        if (build != null) {
            BuildFiles.Project p = build.project;
            if (!p.versions.isEmpty()) {
                table(b, "Sürüm", "Değer", "Nereden");
                p.versions.forEach((k, v) -> b.append("<tr><td><code>").append(esc(k)).append("</code></td><td>").append(v.known() ? esc(v.value()) : "<strong class=\"c-err\">bilinmiyor</strong>").append("</td><td>").append(esc(v.from())).append("</td></tr>"));
                b.append("</tbody></table></div>");
            }
            if (!p.dependencies.libraries.isEmpty()) {
                b.append("<h3>Kitaplıklar</h3>");
                table(b, "Ad", "Sürüm", "Nereden");
                for (Dependencies.Library l : p.dependencies.libraries)
                    b.append("<tr><td><code>").append(esc(l.coordinates())).append("</code></td><td>").append(l.version() != null ? esc(l.version()) : "<strong class=\"c-err\">bilinmiyor</strong>").append("</td><td>").append(esc(l.from())).append("</td></tr>");
                b.append("</tbody></table></div>");
            }
            if (!p.dependencies.unknownPackages.isEmpty()) {
                b.append("<h3>Kitaplığı bulunamayan paketler</h3><p>");
                p.dependencies.unknownPackages.keySet().stream().limit(40).forEach(k -> b.append("<code>").append(esc(k)).append("</code> "));
                if (p.dependencies.unknownPackages.size() > 40) b.append("… ve ").append(p.dependencies.unknownPackages.size() - 40).append(" paket daha");
                b.append("</p>");
            }
            if (build.check != null && !build.check.failed.isEmpty())
                pairs(b, "Birlikte derlerken hata veren dosyalar", "Dosya", "İlk hata", new ArrayList<>(build.check.failed.entrySet()));
        }
        b.append("</section>\n");

        // ---- classes
        b.append("<section><h2>Sınıflar</h2>");
        if (rows.isEmpty()) b.append("<p>Sınıf yok.</p>");
        else {
            // widths are classes, not style attributes: the policy forbids those
            b.append("<svg class=\"bar\" viewBox=\"0 0 1000 14\" preserveAspectRatio=\"none\" role=\"img\" aria-label=\"Sınıf durumları\">");
            double x = 0;
            for (String s : STATUS.keySet()) {
                if (!counts.containsKey(s)) continue;
                double w = ((Long) counts.get(s)) * 1000.0 / rows.size();
                b.append(String.format(Locale.ROOT, "<rect class=\"s-%s\" x=\"%.2f\" y=\"0\" width=\"%.2f\" height=\"14\"/>", s, x, Math.max(1.5, w - 2)));
                x += w;
            }
            b.append("</svg>\n<div class=\"filters\"><input id=\"q\" type=\"search\" placeholder=\"Sınıf ara\" aria-label=\"Sınıf ara\"><button type=\"button\" class=\"chip on\" data-s=\"\">Hepsi <b>").append(num(rows.size())).append("</b></button>");
            for (String s : STATUS.keySet()) if (counts.containsKey(s))
                b.append("<button type=\"button\" class=\"chip\" data-s=\"").append(s).append("\"><i class=\"s-").append(s).append("\"></i>").append(STATUS.get(s)).append(" <b>").append(num(counts.get(s))).append("</b></button>");
            b.append("</div>\n");
            boolean many = units.stream().filter(u -> !u.saved.isEmpty()).count() > 1;
            b.append("<div class=\"tbl tall\"><table id=\"classes\"><thead><tr><th>Sınıf</th><th>Durum</th><th>Not</th></tr></thead><tbody>\n");
            for (Map<String, Object> r : rows.subList(0, Math.min(ROWS, rows.size()))) {
                b.append("<tr data-s=\"").append(r.get("status")).append("\"><td><code>").append(esc((String) r.get("name"))).append("</code>");
                if (many && r.get("archive") != null) b.append("<small>").append(esc((String) r.get("archive"))).append("</small>");
                b.append("</td><td class=\"st\"><i class=\"s-").append(r.get("status")).append("\"></i>").append(STATUS.get((String) r.get("status"))).append("</td><td>").append(r.get("note") == null ? "" : esc(cut((String) r.get("note")))).append("</td></tr>\n");
            }
            b.append("</tbody></table></div><p class=\"note\" id=\"none\" hidden>Eşleşen sınıf yok.</p>");
            more(b, rows.size());
            if (unknown > 0) b.append("<p class=\"note\">Kitaplığı bu bilgisayarda olmayan dosyayı derleyici yargılayamaz; o sınıfların kaynağı doğru da yanlış da olabilir.</p>");
        }
        b.append("</section>\n");

        // ---- engines
        List<Map.Entry<String, String>> why = new ArrayList<>();
        for (Unit u : units) if (u.compile != null) u.compile.choices.forEach((n, l) -> why.add(Map.entry(n.replace('/', '.'), String.join("; ", l))));
        int swapped = units.stream().mapToInt(u -> u.legacyMethods + u.cfrMethods + u.procyonMethods + u.jdMethods).sum();
        b.append("<section><h2>Hangi motor, neden</h2><p>Varsayılan motor Vineflower 1.12. ").append(!cfg.cfrFallback ? "Onarım kapalıydı, başka motor denenmedi."
                : (swapped > 0 ? "Vineflower'ın çözemediği " + num(swapped) + " metot başka motordan alındı (" + engines() + "). " : "")
                + (why.isEmpty() ? "Derleyici denetiminde motor değiştirmek gerekmedi." : "Derleyici denetiminde aşağıdaki sınıflarda değişiklik yapıldı; değişiklik yalnız derleyicinin şikâyeti ya da asıl bytecode'dan fark azalıyorsa kaldı.")).append("</p>");
        if (!why.isEmpty()) pairs(b, null, "Sınıf", "Ne yapıldı, neden", why);
        b.append("</section>\n");

        List<Map.Entry<String, String>> errors = new ArrayList<>(), libs = new ArrayList<>(), odd = new ArrayList<>();
        for (Unit u : units) if (u.compile != null) {
            u.compile.firstError.forEach((n, e) -> (missingPackage(e) == null ? errors : libs).add(Map.entry(n.replace('/', '.'), e)));
            u.compile.odd.forEach((n, e) -> odd.add(Map.entry(n.replace('/', '.'), e)));
        }
        if (!errors.isEmpty()) section(b, "Derleyicinin hata bulduğu sınıflar", "Dosya tek başına, asıl sınıflara karşı derlendi. Yalnız ilk hata yazılıyor.", "Sınıf", "İlk hata", errors);
        if (!libs.isEmpty()) section(b, "İlk hatası eksik bir kitaplık olan sınıflar", "Kitaplık eklenmeden kaynağın doğru olup olmadığı söylenemez.", "Sınıf", "İlk hata", libs);
        if (!odd.isEmpty()) section(b, "Asıl bytecode'dan farklı görünen metotlar", "Bu dosyalar derlendi, ama yeniden derlenen kodun çağrı, sabit ya da akış sırası asıl sınıfla aynı değil. Fark zararsız da olabilir; elle bakın.", "Sınıf", "Metot ve ilk fark", odd);

        // ---- deobfuscation
        b.append("<section><h2>Deobfuscation adımları</h2>");
        if (totals.passes.isEmpty()) b.append("<p>").append(cfg.deobfuscate ? "Hiçbir adım çalışmadı." : "Kapalıydı.").append("</p>");
        else {
            table(b, "Adım", "Değişen sınıf", "Geri alınan", "Süre");
            for (DeobfPasses.Outcome o : totals.passes.values())
                b.append("<tr><td>").append(esc(o.label)).append("</td><td>").append(num(o.changed)).append("</td><td>").append(num(o.undone)).append(o.error != null ? " <span class=\"c-err\">adım hata verdi: " + esc(cut(o.error)) + "</span>" : "").append("</td><td>").append(seconds(o.ms)).append("</td></tr>");
            b.append("</tbody></table></div>");
            List<String> did = new ArrayList<>();
            if (totals.strings.decrypted > 0) did.add(num(totals.strings.decrypted) + " şifreli metin açıldı");
            if (totals.strings.numbersFolded > 0) did.add(num(totals.strings.numbersFolded) + " gizli sayı sadeleştirildi");
            if (totals.calls.resolved + totals.calls.left > 0) did.add(num(totals.calls.resolved) + " gizli çağrı geri kondu, " + num(totals.calls.left) + " çözülemedi");
            if (totals.vm.methods + totals.vm.failed > 0) did.add(num(totals.vm.methods) + " sanal makine metodu çevrildi, " + num(totals.vm.failed) + " çevrilemedi");
            if (totals.flow.fakeHandlers + totals.flow.opaque > 0) did.add(num(totals.flow.fakeHandlers) + " sahte try/catch ve " + num(totals.flow.opaque) + " sahte koşul kaldırıldı");
            if (!did.isEmpty()) b.append("<p>").append(esc(String.join("; ", did))).append(".</p>");
        }
        b.append("</section>\n");
        if (!damaged.isEmpty()) section(b, "Bozuk sınıflar", "Jar içinde okunamaz durumda; kaynağı yok.", "Sınıf", "Neden", new ArrayList<>(damaged.entrySet()));
        if (!pipelineReport.securityFindings.isEmpty()) {
            List<Map.Entry<String, String>> f = new ArrayList<>();
            pipelineReport.securityFindings.forEach(x -> f.add(Map.entry(x.location, x.severity + " · " + x.category + ": " + x.detail)));
            section(b, "Güvenlik taraması", "Kodun yapabildiği dikkat çekici işler. Bulgu, jar'ın zararlı olduğunu göstermez.", "Yer", "Bulgu", f);
        }
        if (!unmapped.isEmpty()) lines(b, "Eşlenemeyen isimler", new ArrayList<>(new TreeSet<>(unmapped)));
        List<String> said;
        synchronized (warnings) { said = new ArrayList<>(warnings); }
        if (!said.isEmpty()) lines(b, "Uyarılar", said);
        b.append("</main>\n<footer>Bütün veriler: <code>").append(JSON).append("</code> · Bu sayfa internete bağlanmaz.</footer>\n<script>").append(JS).append("</script>\n</body>\n</html>\n");
        return b.toString();
    }

    private String engines() {
        Map<String, Integer> n = new LinkedHashMap<>();
        for (Unit u : units) { n.merge("Vineflower 1.10", u.legacyMethods, Integer::sum); n.merge("CFR", u.cfrMethods, Integer::sum); n.merge("Procyon", u.procyonMethods, Integer::sum); n.merge("JD-Core", u.jdMethods, Integer::sum); }
        List<String> l = new ArrayList<>();
        n.forEach((k, v) -> { if (v > 0) l.add(k + " " + v); });
        return String.join(", ", l);
    }

    private static String num(Object n) { return String.format(Locale.GERMANY, "%,d", ((Number) n).longValue()); }
    private static String seconds(long ms) { return String.format(Locale.GERMANY, "%.1f sn", ms / 1000.0); }
    private static String cut(String s) { return s.length() > 600 ? s.substring(0, 600) + "…" : s; }

    private static void fact(StringBuilder b, String k, String v) {
        if (v != null && !v.isBlank()) b.append("<div><dt>").append(k).append("</dt><dd>").append(esc(cut(v))).append("</dd></div>");
    }
    private static void tile(StringBuilder b, String n, String what, String more) {
        b.append("<div class=\"tile\"><b>").append(n).append("</b><span>").append(esc(what)).append("</span><small>").append(esc(more)).append("</small></div>");
    }
    private static void table(StringBuilder b, String... head) {
        b.append("<div class=\"tbl\"><table><thead><tr>");
        for (String h : head) b.append("<th>").append(h).append("</th>");
        b.append("</tr></thead><tbody>");
    }
    private static void section(StringBuilder b, String title, String about, String key, String value, List<Map.Entry<String, String>> rows) {
        b.append("<section><h2>").append(title).append(" <span class=\"n\">").append(num(rows.size())).append("</span></h2><p>").append(about).append("</p>");
        pairs(b, null, key, value, rows);
        b.append("</section>\n");
    }
    private static void pairs(StringBuilder b, String title, String key, String value, List<Map.Entry<String, String>> rows) {
        if (title != null) b.append("<h3>").append(title).append(" <span class=\"n\">").append(num(rows.size())).append("</span></h3>");
        b.append("<div class=\"tbl tall\"><table><thead><tr><th>").append(key).append("</th><th>").append(value).append("</th></tr></thead><tbody>\n");
        for (Map.Entry<String, String> r : rows.subList(0, Math.min(ROWS, rows.size())))
            b.append("<tr><td><code>").append(esc(r.getKey())).append("</code></td><td>").append(esc(cut(r.getValue()))).append("</td></tr>\n");
        b.append("</tbody></table></div>");
        more(b, rows.size());
    }
    private static void lines(StringBuilder b, String title, List<String> l) {
        b.append("<section><details><summary><h2>").append(title).append(" <span class=\"n\">").append(num(l.size())).append("</span></h2></summary><ul class=\"mono\">");
        for (String s : l.subList(0, Math.min(ROWS, l.size()))) b.append("<li>").append(esc(cut(s))).append("</li>");
        b.append("</ul>");
        more(b, l.size());
        b.append("</details></section>\n");
    }
    private static void more(StringBuilder b, int all) {
        if (all > ROWS) b.append("<p class=\"note\">İlk ").append(num(ROWS)).append(" satır gösteriliyor; ").append(num(all)).append(" satırın hepsi ").append(JSON).append(" dosyasında.</p>");
    }

    static String hash(String s) {
        try {
            return "sha256-" + Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // the colours of renderer/tokens.css
    static final String CSS = """

            :root{color-scheme:dark;--bg:#0b0e14;--panel:#161b26;--raise:#1d2331;--line:rgba(255,255,255,.12);--text:#eef2f9;--text-2:#c5cede;--text-3:#9ca7bb;--accent:#8fd0f7;--ok:#6fe3c4;--warn:#f6c65b;--err:#ff94a4;--idle:#7c879c;--info:#6cb7ea}
            @media(prefers-color-scheme:light){:root:not(.dark){color-scheme:light;--bg:#e8ecf2;--panel:#fff;--raise:#eef2f7;--line:rgba(20,32,54,.15);--text:#131923;--text-2:#36425a;--text-3:#526078;--accent:#0b5480;--ok:#0b6650;--warn:#7d5200;--err:#a91d36;--idle:#66728a;--info:#1f6fa8}}
            :root.light{color-scheme:light;--bg:#e8ecf2;--panel:#fff;--raise:#eef2f7;--line:rgba(20,32,54,.15);--text:#131923;--text-2:#36425a;--text-3:#526078;--accent:#0b5480;--ok:#0b6650;--warn:#7d5200;--err:#a91d36;--idle:#66728a;--info:#1f6fa8}
            *{box-sizing:border-box}
            body{margin:0;background:var(--bg);color:var(--text);font:14px/1.55 "Segoe UI Variable Text","Segoe UI",system-ui,sans-serif}
            header,main,footer{max-width:1120px;margin:0 auto;padding:0 24px}
            header{padding-top:32px}
            .top{display:flex;gap:16px;align-items:flex-start;justify-content:space-between}
            h1{margin:0;font:600 26px/1.25 "Segoe UI Variable Display","Segoe UI",system-ui,sans-serif;overflow-wrap:anywhere}
            h2{margin:0 0 8px;font-size:17px;font-weight:600}
            h3{margin:18px 0 6px;font-size:14px;font-weight:600}
            p{margin:0 0 10px;color:var(--text-2);max-width:78ch}
            .sub{color:var(--text-3);overflow-wrap:anywhere}
            .facts{display:flex;flex-wrap:wrap;gap:8px 28px;margin:14px 0 24px}
            dt{font-size:12px;color:var(--text-3)}
            dd{margin:0;overflow-wrap:anywhere}
            section{background:var(--panel);border:1px solid var(--line);border-radius:16px;padding:18px 20px;margin:0 0 16px}
            .tiles{display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:12px;background:none;border:0;padding:0}
            .tile{background:var(--panel);border:1px solid var(--line);border-radius:11px;padding:14px 16px;display:flex;flex-direction:column}
            .tile b{font-size:22px;font-weight:600;font-variant-numeric:tabular-nums}
            .tile span{color:var(--text-2)}
            small{display:block;font-size:12px;color:var(--text-3)}
            .box.ok h2{color:var(--ok)}
            .box.warn h2{color:var(--warn)}
            .box.err h2,.c-err{color:var(--err)}
            .n{color:var(--text-3);font-weight:400}
            code,.mono{font-family:"Cascadia Code","Cascadia Mono",Consolas,monospace;font-size:12.5px;overflow-wrap:anywhere}
            .tbl{overflow-x:auto;border:1px solid var(--line);border-radius:11px;margin:8px 0}
            .tall{max-height:560px;overflow:auto}
            table{border-collapse:collapse;width:100%}
            th,td{text-align:left;vertical-align:top;padding:7px 12px;border-top:1px solid var(--line);overflow-wrap:anywhere}
            th{position:sticky;top:0;background:var(--raise);border-top:0;font-size:12px;font-weight:600;color:var(--text-2);white-space:nowrap}
            td:first-child{min-width:220px}
            td{color:var(--text-2)}
            td code{color:var(--text)}
            .st{white-space:nowrap}
            .bar{display:block;width:100%;height:14px;margin:4px 0 14px}
            .filters{display:flex;flex-wrap:wrap;gap:8px;margin-bottom:4px}
            input,button{font:inherit;color:var(--text);background:var(--raise);border:1px solid var(--line);border-radius:8px;padding:5px 11px}
            input{min-width:220px}
            input::placeholder{color:var(--text-3)}
            button{cursor:pointer;white-space:nowrap}
            button:hover{border-color:var(--text-3)}
            :focus-visible{outline:2px solid var(--accent);outline-offset:2px}
            .chip.on{border-color:var(--accent);color:var(--accent)}
            .chip b{font-variant-numeric:tabular-nums}
            i[class^=s-]{display:inline-block;width:9px;height:9px;border-radius:3px;margin-right:7px;vertical-align:1px}
            .s-compiled{background:var(--ok);fill:var(--ok)}
            .s-different{background:var(--info);fill:var(--info)}
            .s-missingLibrary,.s-notChecked{background:var(--idle);fill:var(--idle)}
            .s-partial{background:var(--warn);fill:var(--warn)}
            .s-compileError,.s-syntaxError,.s-missing,.s-damaged{background:var(--err);fill:var(--err)}
            .note{font-size:12.5px;color:var(--text-3)}
            ul{margin:6px 0;padding-left:20px;color:var(--text-2)}
            ul.mono{list-style:none;padding:0}
            ul.mono li{padding:4px 0;border-top:1px solid var(--line)}
            summary{cursor:pointer}
            summary h2{display:inline;margin:0}
            [hidden]{display:none!important}
            footer{padding-bottom:32px;color:var(--text-3);font-size:12.5px}
            @media(max-width:640px){header,main,footer{padding-left:12px;padding-right:12px}td:first-child{min-width:140px}#classes{min-width:620px}}
            @media print{.filters,#theme{display:none}.tall{max-height:none}body{background:#fff}}
            """;

    static final String JS = """

            (function(){
            var root=document.documentElement,rows=[].slice.call(document.querySelectorAll('#classes tbody tr')),q=document.getElementById('q'),status='';
            document.getElementById('theme').addEventListener('click',function(){
            var light=root.classList.contains('light')||(!root.classList.contains('dark')&&matchMedia('(prefers-color-scheme: light)').matches);
            root.classList.remove('light','dark');root.classList.add(light?'dark':'light');});
            if(!q)return;
            function apply(){var t=q.value.toLowerCase(),n=0;rows.forEach(function(r){var on=(!status||r.getAttribute('data-s')===status)&&(!t||r.cells[0].textContent.toLowerCase().indexOf(t)>=0);r.hidden=!on;if(on)n++;});
            document.getElementById('none').hidden=n>0;}
            q.addEventListener('input',apply);
            [].forEach.call(document.querySelectorAll('.chip'),function(c){c.addEventListener('click',function(){status=c.getAttribute('data-s');
            [].forEach.call(document.querySelectorAll('.chip'),function(o){o.classList.toggle('on',o===c);});apply();});});
            })();
            """;

    // ------------------------------------------------------------------ markdown

    private void writeReport() throws IOException {
        StringBuilder r = new StringBuilder();
        r.append("# ").append(plain(a.modName)).append(" — kaynak kod\n\n");
        r.append("JarGlass ile ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))).append(" tarihinde çıkarıldı.\n\n");
        r.append("| Özellik | Değer |\n|---|---|\n");
        row(r, "Dosya", a.file);
        row(r, "Tür", a.loaderLabel);
        row(r, "Mod ID", a.modId);
        row(r, "Sürüm", a.modVersion);
        row(r, "Minecraft", minecraft != null ? minecraft : a.mcVersionRaw);
        row(r, "Yazarlar", a.authors.isEmpty() ? null : String.join(", ", a.authors));
        row(r, "Java", a.javaVersion);
        row(r, "İsim şeması", a.namespaceLabel);
        row(r, "Eşleme", mapping);
        if (obfuscated != null && !obfuscated.rows.isEmpty())
            row(r, "Karartılmış adlar", obfuscated.classes + " sınıf, " + obfuscated.methods + " metot, " + obfuscated.fields + " alan yeniden adlandırıldı (" + obfuscated.hinted + " tanesi koddaki ipucundan; tablo: " + DecompileJob.NAME_TABLE + ")");
        Map<String, Integer> skipped = new LinkedHashMap<>();
        for (Unit u : units) u.skippedLibs.forEach((k, v) -> skipped.merge(k, v, Integer::sum));
        if (!skipped.isEmpty()) {
            StringBuilder sk = new StringBuilder();
            skipped.forEach((k, v) -> sk.append(sk.length() > 0 ? ", " : "").append(k).append(" (").append(v).append(')'));
            row(r, "Atlanan kütüphaneler", sk.toString());
        }
        row(r, "Sınıf (üst düzey)", String.valueOf(classes));
        row(r, "Yazılan kaynak dosyası", String.valueOf(written));
        row(r, "Kaynak dosyası (resources)", String.valueOf(resources));
        row(r, "Süre", String.format(Locale.ROOT, "%.1f sn", durationMs / 1000.0));
        if (pipelineReport.hasActivity()) {
            r.append("\n## ZKM · Allatori · Unicode adlar: ayrıntı\n\n");
            r.append("| Metrik | Değer |\n|---|---|\n");
            row(r, "ZKM Sınıf Anahtarları", pipelineReport.zkmKeysSolved + " / " + pipelineReport.zkmKeysTotal
                    + " (kalan: " + pipelineReport.zkmKeysRemaining + ", tur: " + pipelineReport.zkmKeyRounds + ")");
            row(r, "Yorumlayıcıda açılan çözücü sınıf", pipelineReport.shadowLoaded + " (açılamayan: " + pipelineReport.shadowFailed + "; jar kodu çalıştırılmaz)");
            row(r, "invokedynamic Çözümü", pipelineReport.totalIndyResolved() + " çözüldü (member: " + pipelineReport.indyMemberResolved
                    + ", int: " + pipelineReport.indyIntResolved + ", long: " + pipelineReport.indyLongResolved
                    + ", String: " + pipelineReport.indyStrResolved + ", kalan: " + pipelineReport.indyRemaining + ")");
            row(r, "1. Aşama & Enum String[] Inline", String.valueOf(pipelineReport.stage1StringsInlined));
            row(r, "Sahte try-catch & Ölü Kod", pipelineReport.fakeTryCatchRemoved + " handler, " + pipelineReport.deadInsnsRemoved + " ölü talimat");
            if (pipelineReport.allatoriDecrypted + pipelineReport.allatoriFailed > 0) row(r, "Allatori String XOR", pipelineReport.allatoriDecrypted + " / " + (pipelineReport.allatoriDecrypted + pipelineReport.allatoriFailed)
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
                            .append(" | `").append(visible(f.location).replace("`", "'").replace("|", "\\|")).append("` | `")
                            .append(visible(f.detail).replace("|", "\\|").replace("`", "'")).append("` |\n");
                }
            }
        }
        if (!totals.closedVaults.isEmpty()) list(r, "Açılamayan şifreli kasalar", totals.closedVaults);
        if (totals.passes.values().stream().anyMatch(o -> o.changed + o.undone > 0 || o.error != null)) {
            r.append("\n## Deobfuscation adımları\n\n| Adım | Değişen sınıf | Geri alınan | Süre |\n|---|---|---|---|\n");
            for (DeobfPasses.Outcome o : totals.passes.values())
                r.append("| ").append(o.label).append(" | ").append(o.changed).append(" | ").append(o.undone).append(o.error != null ? " (adım hata verdi, bütünü geri alındı)" : "")
                        .append(" | ").append(String.format(Locale.ROOT, "%.1f sn", o.ms / 1000.0)).append(" |\n");
        }
        r.append("\n## Proje derlemesi\n\n").append(projectText()).append("\n");
        if (build != null && !build.project.versions.isEmpty()) {
            r.append("\n| Sürüm | Değer | Nereden |\n|---|---|---|\n");
            build.project.versions.forEach((k, v) -> r.append("| ").append(k).append(" | ").append(v.known() ? v.value() : "BİLİNMİYOR").append(" | ").append(plain(v.from())).append(" |\n"));
        }
        if (build != null && build.check != null && !build.check.failed.isEmpty())
            list(r, "Proje bütün olarak derlenirken hata veren dosyalar", build.check.failed.entrySet().stream().map(e -> e.getKey() + " — " + e.getValue()).toList());
        r.append("\n## Arşivler\n\n");
        for (Unit u : units) {
            r.append("- **").append(plain(u.label)).append("** — ").append(u.saved.size()).append(" dosya → `")
                    .append(root.relativize(u.srcDir).toString().replace('\\', '/')).append("`");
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
            if (u.compile != null && !u.compile.firstError.isEmpty()) {
                List<String> own = new ArrayList<>(), library = new ArrayList<>();
                u.compile.firstError.forEach((n, e) -> (missingPackage(e) == null ? own : library).add(n + " — " + e));
                if (!own.isEmpty()) list(r, u.label + " — derleyicinin hâlâ hata bulduğu sınıflar", own);
                if (!library.isEmpty()) list(r, u.label + " — ilk hatası eksik bir kitaplık olan sınıflar (kaynağın doğru olup olmadığı bilinmiyor)", library);
            }
            if (!u.cfrReplaced.isEmpty()) list(r, u.label + " — ikinci decompiler ile onarılan sınıflar", u.cfrReplaced);
            if (!u.wholeClass.isEmpty()) list(r, u.label + " — tamamen ikinci decompiler ile çıkarılan sınıflar", u.wholeClass);
            if (!u.stillFailing.isEmpty()) list(r, u.label + " — hiçbir decompiler'ın tam çözemediği metot içeren sınıflar (bytecode yorumda)", u.stillFailing);
            if (!u.missing.isEmpty()) list(r, u.label + " — çıkarılamayan sınıflar", u.missing);
        }
        if (!damaged.isEmpty()) list(r, "Bozuk olduğu için okunamayan sınıflar", new ArrayList<>(damaged.entrySet().stream().map(e -> e.getKey() + " — " + e.getValue()).toList()));
        if (!unmapped.isEmpty()) list(r, "Eşlenemeyen isimler", new ArrayList<>(new TreeSet<>(unmapped)));
        if (!warnings.isEmpty()) list(r, "Uyarılar", warnings);
        Files.writeString(root.resolve("DECOMPILE_REPORT.md"), r.toString(), StandardCharsets.UTF_8);
    }

    private static final Pattern METHOD_SIG_LINE = Pattern.compile(
            "^\\s*(?!(if|for|while|switch|try|catch|else|synchronized)\\b)[\\w.$<>\\[\\],? ]+\\([^;{]*\\)\\s*(throws\\s+[\\w.$,\\s]+)?\\s*\\{\\s*$");

    /**
     * Collects everything no decompiler could fully resolve (methods left as bytecode, classes that
     * could not be extracted at all) plus the deobfuscation engine's own unresolved counts, into a single
     * file meant to be pasted into an AI assistant for help finishing the job by hand.
     */
    private void writeAiHelpFile() throws IOException {
        int failTotal = units.stream().mapToInt(u -> u.stillFailing.size()).sum();
        int missingTotal = units.stream().mapToInt(u -> u.missing.size()).sum();
        boolean deobfGaps = pipelineReport.hasActivity()
                && (pipelineReport.zkmKeysRemaining > 0 || pipelineReport.indyRemaining > 0 || pipelineReport.allatoriFailed > 0);
        if (failTotal == 0 && missingTotal == 0 && !deobfGaps) return;

        StringBuilder r = new StringBuilder();
        r.append("# JarGlass ile çözülemeyenler — AI yardımı için\n\n");
        r.append("Bu dosya, ").append(cfg.cfrFallback ? "denenen decompiler'ların (Vineflower, CFR, Procyon, JD-Core) hiçbirinin" : "Vineflower'ın").append(" tam çözemediği kısımları içerir. ")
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
            r.append("## ").append(plain(u.label)).append('\n');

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
                r.append("\n### `").append(visible(name.replace('/', '.')).replace('`', '\'')).append("` — ").append(blocks.size()).append(" metot bytecode olarak bırakıldı\n\n");
                for (String b : blocks) {
                    r.append("````java\n").append(b.replace("````", "'```")).append("\n````\n\n");
                }
            }
            if (!u.missing.isEmpty()) {
                r.append("\n### Hiç çıkarılamayan sınıflar (kaynak yok, sadece isim)\n\n");
                for (String n : u.missing) r.append("- `").append(visible(n.replace("/", ".")).replace('`', '\'')).append("`\n");
                r.append('\n');
            }
        }

        Files.writeString(root.resolve("AI_YARDIM.md"), r.toString(), StandardCharsets.UTF_8);
    }

    /**
     * Runs {@link SourceValidationEngine} over every saved source file and writes an explainable, per-class
     * quality report. Read-only: validation never changes a single output file. Never reports a fake 100% —
     * every ratio is computed from real counts gathered during this run.
     */
    private void writeQualityReport() throws IOException {
        if (reports.isEmpty()) return;

        StringBuilder r = new StringBuilder();
        r.append("# JarGlass Kalite Raporu\n\n");
        r.append("Bu rapor gerçek bir Java ayrıştırıcısıyla (JavaParser) üretilen, açıklanabilir bir kalite ölçümüdür. ")
                .append("Skor yalnız üç bileşenden oluşur: sınıf kurtarma (%40), çözülen metot (%40), sözdizimi geçerliliği (%20). ")
                .append("Derleme sonucu skora girmez: 100, kodun derlendiği ya da doğru olduğu anlamına gelmez.\n\n")
                .append("**Not:** \"Derlenen dosya\" her dosyanın asıl sınıflara karşı, tek başına Java derleyicisinden (javac) geçtiğini gösterir; bütün projenin derlenip derlenmediği DECOMPILE_REPORT.md içindedir. ")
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

        if (!totals.closedVaults.isEmpty()) r.append("**Uyarı:** asıl sınıflar açılamayan şifreli bir kasada. Aşağıdaki sayılar yalnız jar'da görünen açıcı sınıflar içindir, asıl programı anlatmaz.\n\n");
        r.append("## Genel skor: ").append(overall).append(" / 100\n\n");
        r.append("| Bileşen | Değer |\n|---|---|\n");
        row(r, "Sınıf kurtarma", (totalExpected - totalMissing) + " / " + totalExpected + " (eksik: " + totalMissing + ")");
        row(r, "Onarılması gereken metotlardan onarılan", totalFixed + totalRemaining == 0 ? "gereken yoktu" : totalFixed + " / " + (totalFixed + totalRemaining) + " (çözülemeyen: " + totalRemaining + ")");
        int cf = 0, cc = 0, cb = 0, cu = 0;
        for (Unit u : units) if (u.compile != null && u.compile.skipped == null) { cf += u.compile.files; cc += u.compile.clean; cb += u.compile.cleanBefore; cu += u.compile.unknown; }
        if (cf > 0) row(r, "Derlenen dosya", cc + " / " + cf + " (onarımdan önce: " + cb + (cu > 0 ? "; " + cu + " dosya eksik kütüphane ya da süre yüzünden ölçülemedi" : "") + ")");
        int mc = 0, md = 0;
        for (Unit u : units) if (u.compile != null) { mc += u.compile.compared; md += u.compile.different; }
        if (mc > 0) row(r, "Asıl bytecode'dan farkı görülmeyen metot", (mc - md) + " / " + mc + " (yalnız derlenen dosyalar; çağrı, sabit ve akış sırası karşılaştırıldı, kod çalıştırılmadı)");
        row(r, "Sözdizimi geçerli dosya", (totalClasses - totalInvalid) + " / " + totalClasses);
        int astRepairs = units.stream().mapToInt(u -> u.astPathMethods).sum();
        int lexerRepairs = units.stream().mapToInt(u -> u.lexerPathMethods).sum();
        if (astRepairs + lexerRepairs > 0)
            row(r, "Onarım yolu", astRepairs + " metot AST (JavaParser) ile, " + lexerRepairs
                    + " metot satır-tabanlı yedek yol ile (donor çıktısı geçerli Java olmadığında)");
        if (totalDup > 0) row(r, "Şüpheli yinelenen metot imzası", String.valueOf(totalDup) + " — splice/derleyici hatasına işaret edebilir, elle kontrol edin");

        for (SourceValidationEngine.UnitReport ur : reports) {
            r.append("\n## ").append(plain(ur.label)).append(" — skor: ").append(ur.score()).append(" / 100\n\n");
            r.append("| Bileşen | Oran |\n|---|---|\n");
            row(r, "Sınıf kurtarma", pct(ur.classRecoveryRatio()));
            row(r, "Çözülen metot", pct(ur.methodRecoveryRatio()));
            row(r, "Sözdizimi geçerliliği", pct(ur.syntaxValidRatio()));
            List<SourceValidationEngine.ClassReport> invalid = ur.classes.stream()
                    .filter(c -> c.status == SourceValidationEngine.Status.SYNTAX_INVALID).toList();
            if (!invalid.isEmpty()) {
                r.append("\n### Sözdizimi doğrulanamayan sınıflar (").append(invalid.size()).append(")\n\n");
                r.append("| Sınıf | Durum | İlk hata |\n|---|---|---|\n");
                for (var c : invalid) {
                    String first = c.problems.isEmpty() ? "" : visible(c.problems.get(0)).replace("`", "'").replace("|", "\\|");
                    r.append("| `").append(visible(c.name.replace('/', '.')).replace('`', '\'').replace("|", "\\|")).append("` | ").append(c.status)
                            .append(" | `").append(first.length() > 140 ? first.substring(0, 140) + "…" : first).append("` |\n");
                }
            }
            List<SourceValidationEngine.ClassReport> dup = ur.classes.stream().filter(c -> c.duplicateMethods > 0).toList();
            if (!dup.isEmpty()) {
                r.append("\n### Yinelenen metot imzası taşıyan sınıflar (").append(dup.size()).append(")\n\n");
                for (var c : dup) r.append("- `").append(visible(c.name.replace('/', '.')).replace('`', '\'')).append("` — ").append(c.duplicateMethods).append(" yineleme\n");
            }
        }
        Files.writeString(root.resolve("KALITE_RAPORU.md"), r.toString(), StandardCharsets.UTF_8);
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
        r.append("| ").append(k).append(" | ").append(plain(v)).append(" |\n");
    }

    private static void list(StringBuilder r, String title, List<String> items) {
        r.append("\n## ").append(plain(title)).append(" (").append(items.size()).append(")\n\n");
        int i = 0;
        synchronized (items) {
            for (String s : items) {
                if (i++ >= 500) { r.append("- … ve ").append(items.size() - 500).append(" tane daha\n"); break; }
                r.append("- `").append(visible(s).replace("`", "'")).append("`\n");
            }
        }
    }
}
