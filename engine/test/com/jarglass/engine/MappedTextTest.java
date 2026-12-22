package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Minecraft adlarının kod dışındaki yerlerde de çevrilmesi. Eşleme dosyaları testin uydurduğu küçük dosyalardır. */
class MappedTextTest {
    @TempDir Path dir;

    private static final String MIXIN = """
            package org.spongepowered.asm.mixin;
            public @interface Mixin { Class<?>[] value() default {}; String[] targets() default {}; }""";
    private static final String INJECT = "package org.spongepowered.asm.mixin.injection; public @interface Inject { String[] method(); At[] at(); }";
    private static final String AT = "package org.spongepowered.asm.mixin.injection; public @interface At { String value(); String target() default \"\"; }";

    private Path api(String owner) throws Exception {
        Path out = dir.resolve("api");
        Samples.compile(dir, "api", 17, Map.of("org/spongepowered/asm/mixin/Mixin", MIXIN, "org/spongepowered/asm/mixin/injection/Inject", INJECT, "org/spongepowered/asm/mixin/injection/At", AT,
                owner.equals("i") ? "net/minecraft/class_100" : "net/minecraft/world/Beast",
                owner.equals("i") ? "package net.minecraft; public class class_100 { public int field_101; public void method_102() {} public boolean method_103(class_100 a, int b) { return true; } public static class class_104 { public int field_105; } }"
                        : "package net.minecraft.world; public class Beast { public int f_101_; public void m_102_() {} public boolean m_103_(Beast a, int b) { return true; } }"));
        return out;
    }

    @Test
    void fabric_codeMixinRefmapWidenerAndMetadata() throws Exception {
        Path api = api("i");
        Map<String, byte[]> e = new TreeMap<>(Samples.compile(dir, "mod", 17, Map.of(
                "m/Start", "package m; import net.minecraft.*; public class Start { class_100.class_104 mood; public void onInitialize() { class_100 b = new class_100(); b.method_102(); b.field_101 = b.method_103(b, 2) ? 1 : 0; } }",
                "m/mixin/BeastMixin", "package m.mixin; import org.spongepowered.asm.mixin.*; import org.spongepowered.asm.mixin.injection.*; @Mixin(net.minecraft.class_100.class) public class BeastMixin { @Inject(method = \"tick\", at = @At(value = \"INVOKE\", target = \"bite\")) private void m$method_102() {} }"), api));
        e.put("fabric.mod.json", Samples.text("{\"id\":\"m\",\"entrypoints\":{\"main\":[\"m.Start\"]},\"mixins\":[\"m.mixins.json\"],\"accessWidener\":\"m.accesswidener\",\"depends\":{\"minecraft\":\"9.9.1\",\"fabricloader\":\">=0.15\"}}"));
        e.put("m.mixins.json", Samples.text("{\"package\":\"m.mixin\",\"mixins\":[\"BeastMixin\"],\"refmap\":\"m-refmap.json\"}"));
        e.put("m-refmap.json", Samples.text("{\"mappings\":{\"m/mixin/BeastMixin\":{\"tick\":\"Lnet/minecraft/class_100;method_102()V\",\"bite\":\"Lnet/minecraft/class_100;method_103(Lnet/minecraft/class_100;I)Z\"}}}"));
        e.put("m.accesswidener", Samples.text("accessWidener\tv2\tintermediary\naccessible\tclass\tnet/minecraft/class_100$class_104\nmutable\tfield\tnet/minecraft/class_100\tfield_101\tI\naccessible\tmethod\tnet/minecraft/class_100\tmethod_103\t(Lnet/minecraft/class_100;I)Z\n"));
        e.put("assets/m/lang.json", Samples.text("{\"class_100\":\"net/minecraft/class_100\"}"));
        Samples.cache(dir.resolve("cache"), "9.9.1");
        Path out = Samples.run(Samples.config(dir, Samples.jar(dir.resolve("m.jar"), e)));
        String start = Samples.source(out, "m/Start"), mixin = Samples.source(out, "m/mixin/BeastMixin");
        assertTrue(start.contains("net.minecraft.world.Beast") && start.contains(".tick()") && start.contains(".health =") && start.contains(".bite(") && start.contains("Mood"), start);
        assertTrue(mixin.contains("@Mixin(Beast.class)") || mixin.contains("Beast.class"), mixin);
        assertTrue(mixin.contains("\"tick\"") && mixin.contains("bite") && mixin.contains("m$tick"), mixin);
        Path res = out.resolve("src/main/resources");
        assertEquals("accessWidener\tv2\tnamed\naccessible\tclass\tnet/minecraft/world/Beast$Mood\nmutable\tfield\tnet/minecraft/world/Beast\thealth\tI\naccessible\tmethod\tnet/minecraft/world/Beast\tbite\t(Lnet/minecraft/world/Beast;I)Z\n",
                Files.readString(res.resolve("m.accesswidener")));
        String refmap = Files.readString(res.resolve("m-refmap.json"));
        assertTrue(refmap.contains("Lnet/minecraft/world/Beast;tick()V") && !refmap.contains("class_100") && !refmap.contains("method_1"), refmap);
        assertTrue(Files.readString(res.resolve("assets/m/lang.json")).contains("class_100"), "assets oyun verisidir, dokunulmaz");
        try (var s = Files.walk(out.resolve("src"))) {
            for (Path p : s.filter(x -> x.toString().matches(".*\\.(java|json|accesswidener)") && !x.toString().contains("assets")).toList())
                assertFalse(Files.readString(p).matches("(?s).*\\b(?:class|method|field)_\\d+.*"), p.toString());
        }
    }

    @Test
    void forge_srgNamesInCodeAndAccessTransformer() throws Exception {
        Path api = api("s");
        Map<String, byte[]> e = new TreeMap<>(Samples.compile(dir, "mod", 17, Map.of("f/Gear", "package f; import net.minecraft.world.Beast; public class Gear { int use(Beast b) { b.m_102_(); return b.f_101_; } }"), api));
        e.put("META-INF/mods.toml", Samples.text("[[mods]]\nmodId=\"gear\"\n[[dependencies.gear]]\nmodId=\"minecraft\"\nmandatory=true\nversionRange=\"[9.9.1]\"\n"));
        e.put("META-INF/accesstransformer.cfg", Samples.text("# comment\npublic net.minecraft.world.Beast f_101_ # health\nprotected net.minecraft.world.Beast m_103_(Lnet/minecraft/world/Beast;I)Z\n"));
        Samples.cache(dir.resolve("cache"), "9.9.1");
        Path out = Samples.run(Samples.config(dir, Samples.jar(dir.resolve("g.jar"), e)));
        String gear = Samples.source(out, "f/Gear");
        // Mojang eşlemesi 1.14.4 ve sonrasında var; 9.9.1 onlardan sayılır
        assertTrue(gear.contains(".tick()") && gear.contains(".health"), gear);
        assertEquals("# comment\npublic net.minecraft.world.Beast f_101_ # health   # public net.minecraft.world.Beast health\nprotected net.minecraft.world.Beast m_103_(Lnet/minecraft/world/Beast;I)Z   # protected net.minecraft.world.Beast bite(Lnet/minecraft/world/Beast;I)Z\n",
                Files.readString(out.resolve("src/main/resources/META-INF/accesstransformer.cfg")));
    }

    private static TextNames names() {
        Mappings m = new Mappings("t", "mcp");
        m.classes.put("a/b", "a/Engine");
        m.classes.put("a/m/c", "a/m/BeastMixin");
        m.classes.put("s", "unnamed/Start");
        m.methods.put("func_1_a", "tick");
        m.fields.put("field_2_b", "health");
        m.packageFixes.put("x/native", "x/native_");
        return new TextNames(m, List.of("a/b", "a/m/c", "s", "x/native/K"));
    }

    private static String tr(String name, String text) { return new String(names().translate(name, Samples.text(text)), java.nio.charset.StandardCharsets.UTF_8); }

    @Test
    void ownClasses_inEveryKindOfMetadata() {
        assertEquals("{\"entrypoints\":{\"main\":[\"a.Engine::go\",\"unnamed.Start\"]},\"name\":\"s\"}", tr("fabric.mod.json", "{\"entrypoints\":{\"main\":[\"a.b::go\",\"s\"]},\"name\":\"s\"}"));
        assertEquals("{\"package\":\"a.m\",\"client\":[\"BeastMixin\"],\"plugin\":\"a.Engine\"}", tr("a.mixins.json", "{\"package\":\"a.m\",\"client\":[\"c\"],\"plugin\":\"a.b\"}"));
        assertEquals("{\"mappings\":{\"a/m/BeastMixin\":{}}}", tr("r.json", "{\"mappings\":{\"a/m/c\":{}}}"));
        assertEquals("main: a.Engine\nname: a\n", tr("plugin.yml", "main: a.b\nname: a\n"));
        assertEquals("Main-Class: unnamed.Start\r\nFMLCorePlugin: a.Engine\r\n", tr("META-INF/MANIFEST.MF", "Main-Class: s\r\nFMLCorePlugin: a.b\r\n"));
        assertEquals("a.Engine\n", tr("META-INF/services/java.lang.Runnable", "a.b\n"));
        assertEquals("META-INF/services/a.Engine", names().entry("META-INF/services/a.b"));
        assertEquals("x.native_.K", tr("x.cfg", "x.native.K"));
        assertEquals("a.bc a.b.txt za.b", tr("x.txt", "a.bc a.b.txt za.b").replace("a.Engine.txt", "a.b.txt"));
    }

    @Test
    void legacyAccessTransformerAndCoremod() {
        assertEquals("public net.minecraft.Beast func_1_a()V # func   # public net.minecraft.Beast tick()V\npublic net.minecraft.Beast field_2_b   # public net.minecraft.Beast health\n", tr("META-INF/old_at.cfg", "public net.minecraft.Beast func_1_a()V # func\npublic net.minecraft.Beast field_2_b\n"));
        assertEquals("mapMethod('tick'); target('a.Engine')", tr("coremods/x.js", "mapMethod('func_1_a'); target('a.b')"));
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', (byte) 0xff};
        assertSame(png, names().translate("logo.json", png));
    }

    @Test
    void missingMapping_saysWhatToDo() {
        String offline = MappingHelp.explain(new java.io.IOException("x", new java.net.UnknownHostException("maven")), "1.20.1", "srg");
        assertTrue(offline.contains("Minecraft 1.20.1") && offline.contains("internete ulaşılamıyor") && offline.contains("m_1234_"), offline);
        assertTrue(MappingHelp.explain(new java.net.UnknownHostException("m"), null, "mcp").contains("func_1234_a"));
        assertTrue(MappingHelp.explain(new java.io.IOException("HTTP 404 — u"), "1.13", "mcp").contains("yayınlanmamış"));
        assertTrue(MappingHelp.explain(new java.io.IOException("HTTP 503 — u"), "1.13", "mcp").contains("503"));
        assertTrue(MappingHelp.explain(new java.io.IOException("Desteklenmeyen tiny biçimi"), "1.13", "intermediary").contains("önbelleği temizle"));
    }

    @Test
    void oneIntermediaryReferenceIsEnoughToRecogniseTheNames() throws Exception {
        Path api = api("i");
        Map<String, byte[]> e = Samples.compile(dir, "one", 17, Map.of("m/One", "package m; class One { net.minecraft.class_100 b; }"), api);
        assertEquals("intermediary", Analyzer.analyze(JarContents.read(Samples.jar(dir.resolve("one.jar"), e)), true).namespace);
        Map<String, byte[]> outer = Map.of("fabric.mod.json", Samples.text("{\"id\":\"o\"}"), "META-INF/jars/one.jar", Files.readAllBytes(dir.resolve("one.jar")));
        assertEquals("intermediary", Analyzer.analyze(JarContents.read(Samples.jar(dir.resolve("outer.jar"), outer)), true).nestedNamespace);
    }
}
