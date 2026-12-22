package com.jarglass.engine;

import com.google.gson.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

import static org.junit.jupiter.api.Assertions.*;

/** rapor.html ve rapor.json: jar'dan gelen adlar düşman sayılır. */
class ReportFilesTest {
    @TempDir Path dir;
    private BuildFiles.Repository before;
    @BeforeEach void offline() { before = BuildFiles.repository; BuildFiles.repository = (u, a) -> null; }
    @AfterEach void restore() { BuildFiles.repository = before; }

    private static final String TAG = "<img src=x onerror=alert(1)>", BREAK = "\"'><script>alert(2)</script>", BIDI = "gpj\u202Eexe\u200B";

    private static byte[] cls(String name, String string) {
        ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        w.visit(52, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "s", "()Ljava/lang/String;", null, null);
        m.visitCode();
        m.visitLdcInsn(string);
        m.visitInsn(Opcodes.ARETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        w.visitEnd();
        return w.toByteArray();
    }

    private Path hostile() throws Exception {
        JsonObject mod = new JsonObject(), dep = new JsonObject();
        mod.addProperty("id", "m" + BREAK);
        mod.addProperty("name", TAG + BREAK + BIDI);
        mod.addProperty("version", "</title>" + TAG);
        JsonArray authors = new JsonArray();
        authors.add(BREAK);
        mod.add("authors", authors);
        dep.addProperty("minecraft", "</style>" + TAG);
        dep.addProperty("fabricloader", BREAK);
        dep.addProperty("x" + TAG, BREAK);
        mod.add("depends", dep);
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("fabric.mod.json", mod.toString().getBytes(StandardCharsets.UTF_8));
        e.put("p/Good.class", cls("p/Good", "</script>" + TAG));
        e.put("p/<svg onload=alert(3)>.class", cls("p/<svg onload=alert(3)>", "x"));
        e.put("p/<iframe src=javascript:alert(4)>.class", new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 52, 0});
        e.put("p/Uses.class", withField("p/Uses", "Lbad/<b>x/Type;"));
        return BuildFilesTest.decompile(dir, "a'&<b>.jar".replace("<b>", "b"), e);
    }

    private static byte[] withField(String name, String desc) {
        ClassWriter w = new ClassWriter(0);
        w.visit(52, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        w.visitField(Opcodes.ACC_PUBLIC, "f", desc, null, null).visitEnd();
        w.visitEnd();
        return w.toByteArray();
    }

    @Test
    void namesFromTheJarStayText() throws Exception {
        Path root = hostile();
        String html = Files.readString(root.resolve("rapor.html"));
        // the page is ours tag by tag: nothing outside this list, no handlers, no addresses
        Set<String> tags = Set.of("html", "head", "meta", "title", "style", "body", "header", "div", "h1", "h2", "h3", "p", "button", "dl", "dt", "dd", "main", "section", "ul", "li", "b", "i", "span", "small", "strong", "code",
                "table", "thead", "tbody", "tr", "th", "td", "svg", "rect", "input", "details", "summary", "footer", "script");
        Set<String> attributes = Set.of("lang", "charset", "http-equiv", "content", "name", "class", "id", "type", "aria-label", "data-s", "viewbox", "preserveaspectratio", "role", "x", "y", "width", "height", "placeholder", "hidden");
        String body = html.replace(ReportFiles.JS, "").replace(ReportFiles.CSS, "");
        Matcher t = Pattern.compile("<([^!/][^\\s>/]*)([^>]*)>").matcher(body);
        int seen = 0;
        while (t.find()) {
            seen++;
            assertTrue(tags.contains(t.group(1).toLowerCase(Locale.ROOT)), t.group());
            Matcher a = Pattern.compile("([\\w-]+)(?:=\"[^\"]*\")?").matcher(t.group(2));
            while (a.find()) assertTrue(attributes.contains(a.group(1).toLowerCase(Locale.ROOT)), t.group());
        }
        assertTrue(seen > 100);
        assertEquals(1, body.split("<script", -1).length - 1);
        assertFalse(html.contains(TAG) || html.contains("<script>alert") || html.contains("\u202E") || html.contains("\u200B"));
        assertTrue(html.contains("&lt;img src=x onerror=alert(1)&gt;") && html.contains("gpj\\u202Eexe\\u200B"), "ad görünür kalır");
        assertTrue(html.contains("script-src '" + ReportFiles.hash(ReportFiles.JS) + "'") && html.contains("default-src 'none'"));
        // src and href are not in the list above, so only style, script and plain addresses are left to look at
        assertFalse(Pattern.compile("url\\(|@import|fetch\\(|innerHTML").matcher(ReportFiles.CSS + ReportFiles.JS).find() || html.contains("http://") || html.contains("https://"), "sayfa hiçbir yere bağlanmaz");
        for (String md : List.of("DECOMPILE_REPORT.md", "KALITE_RAPORU.md"))
            for (String line : Files.readAllLines(root.resolve(md))) assertFalse(line.replaceAll("`[^`]*`", "").contains("<"), md + ": " + line);
    }

    @Test
    void jsonHasAVersionAndEverythingAReaderNeeds() throws Exception {
        JsonObject o = JsonParser.parseString(Files.readString(hostile().resolve("rapor.json"))).getAsJsonObject();
        assertEquals("jarglass.report", o.get("schema").getAsString());
        assertEquals(1, o.get("schemaVersion").getAsInt());
        assertEquals(TAG + BREAK + BIDI, o.getAsJsonObject("input").get("name").getAsString(), "JSON'da ad olduğu gibi durur");
        for (String k : List.of("summary", "project", "archives", "classes", "engineChoices", "compileErrors", "differentMethods", "damagedClasses", "deobfuscation", "unmapped", "warnings")) assertTrue(o.has(k), k);
        assertEquals(1, o.getAsJsonObject("damagedClasses").size());
        assertEquals(DeobfPasses.ids().size(), o.getAsJsonObject("deobfuscation").getAsJsonArray("passes").size());
        assertTrue(o.getAsJsonObject("project").getAsJsonArray("unknownVersions").toString().contains("minecraft_version"));
        long sum = 0;
        for (var e : o.getAsJsonObject("summary").getAsJsonObject("statuses").entrySet()) { assertTrue(ReportFiles.STATUS.containsKey(e.getKey())); sum += e.getValue().getAsLong(); }
        assertEquals(o.getAsJsonArray("classes").size(), sum);
        for (JsonElement c : o.getAsJsonArray("classes")) if (c.getAsJsonObject().get("name").getAsString().equals("p.Uses")) assertEquals("missingLibrary", c.getAsJsonObject().get("status").getAsString());
    }

    @Test
    void statusesFollowTheCompiler() throws Exception {
        DecompileJob.Unit u = new DecompileJob.Unit();
        u.label = "Ana JAR";
        u.srcDir = dir.resolve("src/main/java");
        u.analysis = new Analyzer.Result();
        u.analysis.modName = "x";
        u.analysis.file = "x.jar";
        for (String n : List.of("Ok", "Odd", "Err", "Lib", "Half")) {
            Path f = u.srcDir.resolve(n + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f, "class " + n + " {\n}\n");
            u.saved.put(n, f);
            u.analysis.topLevelNames.add(n);
        }
        u.missing.add("Gone");
        u.stillFailing.add("Half");
        u.compile = new CompileRepair.Report();
        u.compile.files = 5;
        u.compile.clean = 2;
        u.compile.compared = 10;
        u.compile.different = 1;
        u.compile.differentBefore = 3;
        u.compile.odd.put("Odd", "m (eksik: çağrı)");
        u.compile.firstError.put("Err", "satır 3: incompatible types");
        u.compile.firstError.put("Lib", "satır 1: package kotlin does not exist");
        u.compile.choices.put("Ok", List.of("1 metot CFR çıktısından alındı: derleyici hatası 1 → 0"));
        DeobfPasses.Totals t = new DeobfPasses.Totals();
        t.closedVaults.add("Ana JAR: <kasa>");
        ReportFiles r = new ReportFiles(dir, u.analysis, List.of(u), t, Map.of("Bad.class", "dosya boş"), Set.of("class_1"), Collections.synchronizedList(new ArrayList<>(List.of("uyarı"))), new DecompileJob.Config());
        r.writeAll();
        JsonObject o = JsonParser.parseString(Files.readString(dir.resolve("rapor.json"))).getAsJsonObject();
        Map<String, String> s = new TreeMap<>();
        for (JsonElement c : o.getAsJsonArray("classes")) s.put(c.getAsJsonObject().get("name").getAsString(), c.getAsJsonObject().get("status").getAsString());
        assertEquals(Map.of("Ok", "compiled", "Odd", "different", "Err", "compileError", "Lib", "missingLibrary", "Half", "partial", "Gone", "missing", "Bad.class", "damaged"), s);
        JsonObject c = o.getAsJsonObject("summary").getAsJsonObject("compile");
        assertEquals(List.of(10, 1), List.of(c.get("methodsCompared").getAsInt(), c.get("methodsDifferent").getAsInt()));
        assertEquals(3, o.getAsJsonArray("archives").get(0).getAsJsonObject().getAsJsonObject("compile").get("methodsDifferentBeforeRepair").getAsInt());
        String html = Files.readString(dir.resolve("rapor.html"));
        for (String x : List.of("1 metot CFR çıktısından alındı", "m (eksik: çağrı)", "satır 3: incompatible types", "Ana JAR: &lt;kasa&gt;", "Bad.class", "class_1")) assertTrue(html.contains(x), x);
        assertTrue(Files.readString(dir.resolve("KALITE_RAPORU.md")).contains("asıl programı anlatmaz"));
    }

    @Test
    void escaping() {
        assertEquals("&lt;a href=&quot;x&quot; b=&#39;&#96;&#39;&gt;&amp;", ReportFiles.esc("<a href=\"x\" b='`'>&"));
        assertEquals("a b\\u0000\\u202E\uD83D\uDE00\\uD83D", ReportFiles.visible("a\nb\0\u202E\uD83D\uDE00\uD83D"));
        assertEquals("net.minecraft.core", ReportFiles.missingPackage("satır 3: package net.minecraft.core does not exist"));
        assertNull(ReportFiles.missingPackage("satır 3: incompatible types"));
    }
}
