package com.jarglass.engine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a mod says about itself and what it does to the game: loaders, dependencies, entry points, mixins with their
 * targets, access wideners and access transformers. Works on the untouched jar as well as on the translated output.
 */
final class ModDetails {
    record Dependency(String id, String version, String kind) {}
    record Entry(String kind, String cls, String member) {}
    record Change(String kind, String method, String at, String handler) {}
    record Mixin(String config, String side, String cls, List<String> targets, List<Change> changes) {}
    /** One line of an access widener or transformer; what: class, method, field, "*" (every field), "*()" (every method). */
    record Access(String access, String what, String owner, String name, String desc, int line) {}
    record AccessFile(String file, String type, List<Access> entries) {}

    static final int LIMIT = 600;

    List<String> loaders = new ArrayList<>();
    List<Dependency> dependencies = new ArrayList<>();
    List<Entry> entrypoints = new ArrayList<>();
    List<Mixin> mixins = new ArrayList<>();
    List<AccessFile> access = new ArrayList<>();
    /** What {@code @Mod} says; old Forge mods often have nothing else. */
    transient String modId, modName, modVersion, minecraft;

    boolean isEmpty() { return dependencies.isEmpty() && entrypoints.isEmpty() && mixins.isEmpty() && access.isEmpty(); }

    /** @param texts metadata and access files by their name in the jar */
    static ModDetails of(Map<String, byte[]> texts, Iterable<byte[]> classes) {
        ModDetails d = new ModDetails();
        Map<String, ClassNode> mixins = new TreeMap<>();
        for (byte[] b : classes) {
            ClassScan s;
            try { s = ClassScan.of(b); } catch (RuntimeException unreadable) { continue; }
            if (!s.valid) continue;
            boolean mixin = s.utf8.contains("Lorg/spongepowered/asm/mixin/Mixin;"), mod = false;
            for (String m : MOD) mod |= s.utf8.contains(m);
            if (!mixin && !mod) continue;
            try {
                ClassNode n = new ClassNode();
                new ClassReader(b).accept(n, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
                if (mixin) mixins.put(n.name, n);
                if (mod) d.mod(n);
            } catch (RuntimeException unreadable) { /* shown elsewhere as damaged */ }
        }
        d.metadata(texts);
        d.mixins(texts, mixins);
        d.accessFiles(texts);
        return d;
    }

    // ------------------------------------------------------------------ metadata of each loader

    private static final List<String> MOD = List.of("Lnet/minecraftforge/fml/common/Mod;", "Lnet/neoforged/fml/common/Mod;", "Lcpw/mods/fml/common/Mod;");

    private void metadata(Map<String, byte[]> t) {
        attempt(t, "fabric.mod.json", "Fabric", b -> fabric(json(b)));
        attempt(t, "quilt.mod.json", "Quilt", b -> quilt(json(b)));
        attempt(t, "META-INF/neoforge.mods.toml", "NeoForge", this::modsToml);
        attempt(t, "META-INF/mods.toml", "Forge", this::modsToml);
        attempt(t, "mcmod.info", "Forge (eski)", this::mcmod);
        attempt(t, "paper-plugin.yml", "Paper", this::paper);
        attempt(t, "plugin.yml", "Bukkit/Spigot", b -> plugin(b, "depend", "softdepend"));
        attempt(t, "bungee.yml", "BungeeCord", b -> plugin(b, "depends", "softDepends"));
        attempt(t, "velocity-plugin.json", "Velocity", b -> velocity(json(b)));
        byte[] mf = t.get("META-INF/MANIFEST.MF");
        if (mf != null) try {
            var a = new Manifest(new ByteArrayInputStream(mf)).getMainAttributes();
            for (String k : List.of("Main-Class", "FMLCorePlugin", "TweakClass", "MixinConnector", "Premain-Class", "Agent-Class"))
                if (a.getValue(k) != null) entry(k, a.getValue(k).trim());
        } catch (java.io.IOException | RuntimeException broken) { /* no entry points from here */ }
        dependencies = new ArrayList<>(new LinkedHashSet<>(dependencies));
        entrypoints = new ArrayList<>(new LinkedHashSet<>(entrypoints));
    }

    private interface Reader { void read(byte[] b); }

    private void attempt(Map<String, byte[]> t, String file, String loader, Reader r) {
        byte[] b = t.get(file);
        if (b == null) return;
        loaders.add(loader);
        try { r.read(b); } catch (RuntimeException broken) { /* the analyzer already said so; the rest is still shown */ }
    }

    private static JsonObject json(byte[] b) { return JsonParser.parseString(Analyzer.str(b)).getAsJsonObject(); }

    private void entry(String kind, String value) {
        if (value == null || value.isBlank()) return;
        int m = value.indexOf("::");
        entrypoints.add(new Entry(kind, (m < 0 ? value : value.substring(0, m)).replace('/', '.'), m < 0 ? "" : value.substring(m + 2)));
    }

    private static String version(JsonElement e) {
        if (e == null || e.isJsonNull()) return "";
        if (e.isJsonPrimitive()) return e.getAsString();
        List<String> l = new ArrayList<>();
        if (e.isJsonArray()) for (JsonElement x : e.getAsJsonArray()) l.add(version(x));
        else for (Map.Entry<String, JsonElement> x : e.getAsJsonObject().entrySet()) l.add(version(x.getValue()));
        return String.join(" | ", l);
    }

    private static List<JsonElement> list(JsonElement e) {
        if (e == null || e.isJsonNull()) return List.of();
        List<JsonElement> l = new ArrayList<>();
        if (e.isJsonArray()) e.getAsJsonArray().forEach(l::add); else l.add(e);
        return l;
    }

    private static String text(JsonObject o, String k) { return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null; }

    private void entries(JsonElement points) {
        if (points == null || !points.isJsonObject()) return;
        for (Map.Entry<String, JsonElement> p : points.getAsJsonObject().entrySet())
            for (JsonElement x : list(p.getValue())) entry(p.getKey(), x.isJsonPrimitive() ? x.getAsString() : x.isJsonObject() ? text(x.getAsJsonObject(), "value") : null);
    }

    private void fabric(JsonObject o) {
        entries(o.get("entrypoints"));
        String[][] kinds = {{"depends", "gerekli"}, {"recommends", "önerilen"}, {"suggests", "isteğe bağlı"}, {"breaks", "bozar"}, {"conflicts", "çakışır"}};
        for (String[] k : kinds) if (o.has(k[0]) && o.get(k[0]).isJsonObject())
            for (Map.Entry<String, JsonElement> d : o.getAsJsonObject(k[0]).entrySet()) dependencies.add(new Dependency(d.getKey(), version(d.getValue()), k[1]));
    }

    private void quilt(JsonObject root) {
        JsonObject o = root.getAsJsonObject("quilt_loader");
        entries(o.get("entrypoints"));
        for (String k : List.of("depends", "breaks")) for (JsonElement d : list(o.get(k))) {
            if (d.isJsonPrimitive()) { dependencies.add(new Dependency(d.getAsString(), "", k.equals("depends") ? "gerekli" : "bozar")); continue; }
            if (!d.isJsonObject()) continue;
            JsonObject x = d.getAsJsonObject();
            boolean optional = x.has("optional") && x.get("optional").getAsBoolean();
            dependencies.add(new Dependency(String.valueOf(text(x, "id")), version(x.get("versions")), !k.equals("depends") ? "bozar" : optional ? "isteğe bağlı" : "gerekli"));
        }
    }

    private void modsToml(byte[] b) {
        String section = "";
        Map<String, String> now = new HashMap<>();
        String[] lines = (Analyzer.str(b) + "\n[end]").split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String line = Analyzer.stripComment(lines[i]).trim();
            if (line.startsWith("[")) {
                if (section.startsWith("dependencies") && now.containsKey("modId")) {
                    String type = now.getOrDefault("type", "false".equals(now.get("mandatory")) ? "optional" : "required").toLowerCase(Locale.ROOT);
                    dependencies.add(new Dependency(now.get("modId"), now.getOrDefault("versionRange", ""), switch (type) {
                        case "optional" -> "isteğe bağlı";
                        case "incompatible" -> "bozar";
                        case "discouraged" -> "çakışır";
                        default -> "gerekli";
                    }));
                }
                section = line.replaceAll("[\\[\\]\\s\"]", "");
                now.clear();
                continue;
            }
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            String v = line.substring(eq + 1).trim();
            if (v.startsWith("'''") || v.startsWith("\"\"\"")) { // a description may contain anything
                String q = v.substring(0, 3);
                boolean open = v.indexOf(q, 3) < 0;
                while (open && ++i < lines.length) open = !lines[i].contains(q);
                continue;
            }
            now.put(line.substring(0, eq).trim(), Analyzer.unquote(v));
        }
    }

    private void mcmod(byte[] b) {
        JsonElement root = JsonParser.parseString(Analyzer.str(b));
        for (JsonElement m : root.isJsonArray() ? list(root) : list(root.getAsJsonObject().get("modList"))) {
            if (!m.isJsonObject()) continue;
            JsonObject o = m.getAsJsonObject();
            for (JsonElement d : list(o.get("requiredMods"))) required(d.getAsString(), "gerekli");
            for (JsonElement d : list(o.get("dependencies"))) if (list(o.get("requiredMods")).stream().noneMatch(d::equals)) required(d.getAsString(), "sıralama");
        }
    }

    /** "jei@[4.0,)" */
    private void required(String text, String kind) {
        int at = text.indexOf('@');
        dependencies.add(new Dependency((at < 0 ? text : text.substring(0, at)).trim(), at < 0 ? "" : text.substring(at + 1).trim(), kind));
    }

    private void plugin(byte[] b, String hard, String soft) {
        String t = Analyzer.str(b);
        for (String m : yaml(t, "main")) entry("main", m);
        for (String d : yaml(t, hard)) dependencies.add(new Dependency(d, "", "gerekli"));
        for (String d : yaml(t, soft)) dependencies.add(new Dependency(d, "", "isteğe bağlı"));
    }

    private void paper(byte[] b) {
        String t = Analyzer.str(b);
        for (String k : List.of("main", "bootstrapper", "loader")) for (String m : yaml(t, k)) entry(k, m);
        String name = null, required = null;
        boolean inside = false;
        for (String line : (t + "\nend:").split("\r?\n")) {
            if (line.isBlank() || line.trim().startsWith("#")) continue;
            int depth = line.length() - line.stripLeading().length();
            if (depth <= 4 && name != null) { dependencies.add(new Dependency(name, "", "false".equals(required) ? "isteğe bağlı" : "gerekli")); name = required = null; }
            if (depth == 0) inside = line.startsWith("dependencies:");
            else if (inside && depth == 4) name = Analyzer.unquote(line.trim().replaceAll(":.*$", ""));
            else if (inside && line.trim().startsWith("required:")) required = line.trim().substring(9).trim();
        }
    }

    /** Values of a top-level key: "k: v", "k: [a, b]" or the "- a" lines under it. */
    static List<String> yaml(String text, String key) {
        List<String> out = new ArrayList<>();
        boolean under = false;
        for (String line : text.split("\r?\n")) {
            String s = line.replaceAll("\\s+#.*$", "").strip();
            if (under && s.startsWith("-")) { out.add(Analyzer.unquote(s.substring(1))); continue; }
            if (!s.isEmpty() && !s.startsWith("#")) under = false;
            if (!line.startsWith(key + ":")) continue;
            String v = s.substring(key.length() + 1).trim();
            if (v.isEmpty()) under = true;
            else if (v.startsWith("[")) for (String x : v.replaceAll("[\\[\\]]", "").split(",")) { if (!x.isBlank()) out.add(Analyzer.unquote(x)); }
            else out.add(Analyzer.unquote(v));
        }
        return out;
    }

    private void velocity(JsonObject o) {
        entry("main", text(o, "main"));
        for (JsonElement d : list(o.get("dependencies"))) {
            JsonObject x = d.getAsJsonObject();
            dependencies.add(new Dependency(String.valueOf(text(x, "id")), "", x.has("optional") && x.get("optional").getAsBoolean() ? "isteğe bağlı" : "gerekli"));
        }
    }

    /** {@code @Mod(modid="x", dependencies="required-after:forge@[14,);after:jei")} */
    private void mod(ClassNode n) {
        for (List<AnnotationNode> l : Arrays.asList(n.visibleAnnotations, n.invisibleAnnotations)) if (l != null) for (AnnotationNode a : l) {
            if (!MOD.contains(a.desc)) continue;
            entry("@Mod", n.name);
            Map<String, Object> v = values(a);
            if (modId != null) continue;
            modId = str(v.getOrDefault("modid", v.get("value")));
            modName = str(v.get("name"));
            modVersion = str(v.get("version"));
            minecraft = str(v.get("acceptedMinecraftVersions"));
            String deps = str(v.get("dependencies"));
            if (deps != null) for (String d : deps.split(";")) {
                int c = d.indexOf(':');
                if (c > 0) required(d.substring(c + 1), d.startsWith("required") ? "gerekli" : "sıralama");
            }
        }
    }

    private static String str(Object o) { return o instanceof String s && !s.isBlank() ? s : null; }

    private static Map<String, Object> values(AnnotationNode a) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; a.values != null && i + 1 < a.values.size(); i += 2) m.put(String.valueOf(a.values.get(i)), a.values.get(i + 1));
        return m;
    }

    // ------------------------------------------------------------------ mixins

    private void mixins(Map<String, byte[]> texts, Map<String, ClassNode> classes) {
        Set<String> seen = new HashSet<>();
        for (Map.Entry<String, byte[]> e : new TreeMap<>(texts).entrySet()) {
            String l = e.getKey().toLowerCase(Locale.ROOT);
            if (!l.endsWith(".json") || !l.contains("mixin") || l.startsWith("assets/") || l.startsWith("data/")) continue;
            try {
                JsonObject o = json(e.getValue());
                String pkg = text(o, "package");
                if (pkg == null) continue;
                for (String side : List.of("mixins", "client", "server")) for (JsonElement c : list(o.get(side))) {
                    String name = pkg.replace('.', '/') + "/" + c.getAsString().replace('.', '/');
                    ClassNode n = classes.get(name);
                    if (n == null) n = classes.get(pkg.replace('.', '/') + "/" + c.getAsString()); // "Outer$Inner"
                    if (seen.add(name) && mixins.size() < LIMIT) mixins.add(mixin(e.getKey(), side.equals("mixins") ? "" : side, name, n));
                }
            } catch (RuntimeException broken) { /* not a mixin config */ }
        }
        for (Map.Entry<String, ClassNode> c : classes.entrySet()) if (seen.add(c.getKey()) && mixins.size() < LIMIT) mixins.add(mixin("", "", c.getKey(), c.getValue()));
    }

    private static Mixin mixin(String config, String side, String name, ClassNode n) {
        List<String> targets = new ArrayList<>();
        List<Change> changes = new ArrayList<>();
        if (n != null) {
            for (List<AnnotationNode> l : Arrays.asList(n.invisibleAnnotations, n.visibleAnnotations)) if (l != null) for (AnnotationNode a : l) {
                if (!a.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;")) continue;
                Map<String, Object> v = values(a);
                for (String k : List.of("value", "targets")) if (v.get(k) instanceof List<?> t) for (Object x : t) targets.add(x instanceof Type y ? y.getClassName() : String.valueOf(x).replace('/', '.'));
            }
            for (MethodNode m : n.methods) for (List<AnnotationNode> l : Arrays.asList(m.visibleAnnotations, m.invisibleAnnotations)) if (l != null) for (AnnotationNode a : l) {
                Change c = change(a, m);
                if (c != null && changes.size() < LIMIT) changes.add(c);
            }
        }
        return new Mixin(config, side, name.replace('/', '.'), targets, changes);
    }

    private static Change change(AnnotationNode a, MethodNode m) {
        boolean injector = a.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/") || a.desc.startsWith("Lcom/llamalad7/mixinextras/injector/");
        String kind = ObfNames.simpleOf(a.desc.substring(0, a.desc.length() - 1));
        if (!injector && !Set.of("Overwrite", "Accessor", "Invoker").contains(kind) || Set.of("At", "Slice", "Surrogate", "Coerce").contains(kind)) return null;
        Map<String, Object> v = values(a);
        String method = v.get("method") instanceof List<?> l ? String.join(", ", l.stream().map(String::valueOf).toList()) : str(v.get("value"));
        if (method == null) method = kind.equals("Overwrite") ? m.name : m.name.replaceFirst("^(?:get|set|is|call|invoke)(?=[A-Z])", "");
        if (kind.equals("Accessor") && v.get("value") == null) method = ObfNames.lower(method);
        List<String> at = new ArrayList<>();
        for (Object x : v.get("at") instanceof List<?> l ? l : v.get("at") == null ? List.of() : List.of(v.get("at"))) if (x instanceof AnnotationNode p) {
            Map<String, Object> w = values(p);
            at.add(w.getOrDefault("value", "") + (w.get("target") != null ? " " + w.get("target") : ""));
        }
        return new Change("@" + kind, method, String.join(", ", at), m.name);
    }

    // ------------------------------------------------------------------ access wideners and transformers

    private void accessFiles(Map<String, byte[]> texts) {
        for (Map.Entry<String, byte[]> e : new TreeMap<>(texts).entrySet()) {
            String n = e.getKey(), l = n.toLowerCase(Locale.ROOT);
            byte[] b = e.getValue();
            if (b.length > 4_000_000 || l.startsWith("assets/") || l.startsWith("data/")) continue;
            String head = new String(b, 0, Math.min(b.length, 40), StandardCharsets.ISO_8859_1);
            if (head.startsWith("accessWidener") || head.startsWith("classTweaker")) access.add(new AccessFile(n, "widener", widener(Analyzer.str(b))));
            else if (l.endsWith("accesstransformer.cfg") || l.endsWith("_at.cfg")) access.add(new AccessFile(n, "transformer", transformer(Analyzer.str(b))));
        }
    }

    static List<Access> widener(String text) {
        List<Access> out = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        for (int i = 1; i < lines.length && out.size() < LIMIT; i++) {
            String[] p = lines[i].replaceAll("#.*$", "").trim().split("\\s+");
            if (p.length < 3) continue;
            out.add(new Access(p[0], p[1], p[2].replace('/', '.'), p.length > 3 ? p[3] : "", p.length > 4 ? p[4] : "", i + 1));
        }
        return out;
    }

    private static final Pattern MEMBER = Pattern.compile("([^(\\s]+)(\\([^)]*\\)\\S*)?");

    static List<Access> transformer(String text) {
        List<Access> out = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        for (int i = 0; i < lines.length && out.size() < LIMIT; i++) {
            String[] p = lines[i].replaceAll("#.*$", "").trim().split("\\s+");
            if (p.length < 2) continue;
            String owner = p[1].replace('/', '.'), member = p.length > 2 ? p[2] : "";
            if (p.length == 2 && owner.matches(".*\\.(?:func_\\d+|field_\\d+).*|.*\\(.*")) { // 1.6: "public abc.func_1_a(I)V"
                int cut = owner.lastIndexOf('.', owner.indexOf('(') < 0 ? owner.length() : owner.indexOf('('));
                member = p[1].substring(cut + 1);
                owner = owner.substring(0, cut);
            }
            Matcher m = MEMBER.matcher(member);
            if (member.isEmpty()) out.add(new Access(p[0], "class", owner, "", "", i + 1));
            else if (member.equals("*") || member.startsWith("*(")) out.add(new Access(p[0], member.equals("*") ? "*" : "*()", owner, "", "", i + 1));
            else if (m.matches()) out.add(new Access(p[0], m.group(2) == null ? "field" : "method", owner, m.group(1), m.group(2) == null ? "" : m.group(2), i + 1));
        }
        return out;
    }
}
