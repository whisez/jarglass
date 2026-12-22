package com.jarglass.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an archive says about how it was built: versions, dependencies and manifest attributes, each with the place it
 * was read from. A version that is written nowhere stays unknown. Everything here comes from the examined jar, so a
 * value only counts as a version or a name when it looks like one: it ends up in a build script.
 */
final class ProjectMeta {
    /** A version and where it was found; {@code value} is null when it is not known. */
    record Known(String value, String from) {
        static Known none(String why) { return new Known(null, why); }
        boolean known() { return value != null; }
    }

    /** Another mod this one asks for: id and the range as written. */
    record ModDependency(String id, String range, boolean required) {}

    private static final Pattern VERSION = Pattern.compile("[0-9][A-Za-z0-9_.+-]{0,60}");
    private static final Pattern NUMBERS = Pattern.compile("\\d+(?:\\.\\d+)*");
    /** Manifest attributes that change how the jar is run; the others describe the original build. */
    private static final Set<String> RUNTIME_ATTRIBUTES = Set.of("Main-Class", "Launcher-Agent-Class", "Premain-Class", "Agent-Class", "Can-Redefine-Classes",
            "Can-Retransform-Classes", "Can-Set-Native-Method-Prefix", "Boot-Class-Path", "Automatic-Module-Name", "Add-Opens", "Add-Exports", "Enable-Native-Access",
            "Specification-Title", "Specification-Vendor", "Specification-Version", "Implementation-Title", "Implementation-Vendor", "Implementation-Version",
            "MixinConfigs", "MixinConnector", "FMLAT", "FMLCorePlugin", "FMLCorePluginContainsFMLMod", "FMLModType", "ForceLoadAsMod", "TweakClass", "TweakOrder", "TweakMetaFile");

    final Map<String, String> manifest = new LinkedHashMap<>();
    final List<ModDependency> mods = new ArrayList<>();
    Known minecraft, fabricLoader, fabricApi, forge, neoforge, loom, gradle;
    boolean asksFabricApi;
    String accessWidener;            // path inside the resources
    final List<String> accessTransformers = new ArrayList<>();
    final List<String> refmaps = new ArrayList<>();

    static boolean isVersion(String s) { return s != null && VERSION.matcher(s).matches(); }

    /**
     * @param mcUsed the Minecraft version whose names were used, or null
     * @param chosen the version the user picked, or null
     */
    static ProjectMeta read(JarContents jar, Analyzer.Result a, String mcUsed, String chosen) {
        ProjectMeta m = new ProjectMeta();
        Map<String, String> raw = new HashMap<>();
        byte[] mf = jar.entries.get("META-INF/MANIFEST.MF");
        if (mf != null) try {
            for (Map.Entry<Object, Object> e : new Manifest(new ByteArrayInputStream(mf)).getMainAttributes().entrySet()) {
                String k = ((Attributes.Name) e.getKey()).toString(), v = String.valueOf(e.getValue());
                raw.put(k, v);
                if (RUNTIME_ATTRIBUTES.contains(k)) m.manifest.put(k, v);
            }
        } catch (Exception ignored) {}
        m.loom = inManifest(raw, "Fabric-Loom-Version");
        m.gradle = inManifest(raw, "Fabric-Gradle-Version");
        m.minecraft = minecraft(raw, a, mcUsed, chosen);
        m.fabricLoader = inManifest(raw, "Fabric-Loader-Version");
        m.fabricApi = Known.none("kod Fabric API sınıflarını kullanıyor ama mod dosyası sürüm yazmıyor");
        m.forge = Known.none("mods.toml içinde tam Forge sürümü yazmıyor");
        m.neoforge = Known.none("mods.toml içinde tam NeoForge sürümü yazmıyor");
        m.readFabric(jar);
        m.readQuilt(jar);
        m.readToml(jar.entries.get("META-INF/neoforge.mods.toml") != null ? jar.entries.get("META-INF/neoforge.mods.toml") : jar.entries.get("META-INF/mods.toml"));
        if (jar.entries.containsKey("META-INF/accesstransformer.cfg")) m.accessTransformers.add("META-INF/accesstransformer.cfg");
        String fmlat = m.manifest.get("FMLAT");
        if (fmlat != null) for (String f : fmlat.trim().split("\\s+")) if (jar.entries.containsKey("META-INF/" + f)) m.accessTransformers.add("META-INF/" + f);
        for (String c : a.mixinConfigs) {
            JsonObject o = json(jar.entries.get(c));
            String r = o == null ? null : text(o.get("refmap"));
            if (r != null && jar.entries.containsKey(r) && !m.refmaps.contains(r)) m.refmaps.add(r);
        }
        return m;
    }

    private static Known inManifest(Map<String, String> raw, String key) {
        String v = raw.get(key);
        return isVersion(v) ? new Known(v, "MANIFEST.MF: " + key) : Known.none("MANIFEST.MF içinde " + key + " yok");
    }

    private static Known minecraft(Map<String, String> manifest, Analyzer.Result a, String used, String chosen) {
        Known exact = inManifest(manifest, "Fabric-Minecraft-Version");
        if (exact.known()) return exact;
        if (chosen != null && isVersion(chosen.trim())) return new Known(chosen.trim(), "çıkarırken seçilen sürüm");
        if (!isVersion(a.mcVersion)) return Known.none("mod dosyasında Minecraft sürümü yazmıyor"
                + (used != null ? "; isimler " + used + " sürümünden alındı, bu bir tahmindir" : ""));
        String v = used != null && isVersion(used) ? used : a.mcVersion, raw = String.valueOf(a.mcVersionRaw);
        if (raw.endsWith("(tahmin)")) return new Known(v, "dosya adından TAHMİN; mod dosyasında yazmıyor");
        return new Known(v, raw.equals(v) ? "mod dosyasında yazıyor" : "mod dosyasındaki aralık: " + raw);
    }

    // ------------------------------------------------------------------ fabric / quilt

    private void readFabric(JarContents jar) {
        JsonObject o = json(jar.entries.get("fabric.mod.json"));
        if (o == null) return;
        String aw = text(o.get("accessWidener"));
        if (aw != null && jar.entries.containsKey(aw)) accessWidener = aw;
        for (String block : new String[]{"depends", "recommends"}) {
            JsonElement el = o.get(block);
            if (el == null || !el.isJsonObject()) continue;
            for (Map.Entry<String, JsonElement> d : el.getAsJsonObject().entrySet()) fabricDependency(d.getKey(), range(d.getValue()), block.equals("depends"), "fabric.mod.json");
        }
    }

    private void readQuilt(JarContents jar) {
        JsonObject o = json(jar.entries.get("quilt.mod.json"));
        if (o == null) return;
        String aw = text(o.get("access_widener"));
        if (aw != null && jar.entries.containsKey(aw)) accessWidener = aw;
        JsonElement ql = o.get("quilt_loader");
        if (ql == null || !ql.isJsonObject() || !(ql.getAsJsonObject().get("depends") instanceof JsonArray deps)) return;
        for (JsonElement d : deps) {
            if (d.isJsonPrimitive()) fabricDependency(d.getAsString(), "*", true, "quilt.mod.json");
            else if (d.isJsonObject() && text(d.getAsJsonObject().get("id")) != null)
                fabricDependency(text(d.getAsJsonObject().get("id")), range(d.getAsJsonObject().get("versions")), true, "quilt.mod.json");
        }
    }

    private void fabricDependency(String id, String range, boolean required, String file) {
        String bare = id.substring(id.lastIndexOf(':') + 1);
        switch (bare) {
            case "minecraft", "java" -> {}
            case "fabricloader", "fabric-loader", "quilt_loader" -> { if (!fabricLoader.known()) fabricLoader = lowest(range, 3, file, bare); }
            case "fabric-api", "fabric", "quilted_fabric_api" -> {
                if (!required) return;
                asksFabricApi = true;
                // only a version with the game version in it ("0.92.0+1.20.1") names one build
                String v = range.replaceAll("^[^0-9]*", "").trim();
                fabricApi = v.contains("+") && isVersion(v) ? new Known(v, file + ": " + bare + " " + range) : Known.none(file + " yalnız şunu istiyor: " + bare + " " + range);
            }
            default -> {
                if (!bare.matches("fabric-.*-v\\d+")) { mods.add(new ModDependency(bare, range, required)); return; }
                asksFabricApi |= required; // one module of Fabric API
                if (!fabricApi.known()) fabricApi = Known.none(file + " bir Fabric API parçası istiyor: " + bare + " " + range);
            }
        }
    }

    /** The lowest version a range allows, when it is written out in full. */
    static Known lowest(String range, int parts, String file, String id) {
        String said = file + ": " + id + " " + range;
        Matcher n = NUMBERS.matcher(range);
        if (!n.find() || range.trim().startsWith("(,") || range.trim().startsWith("<")) return Known.none(said);
        String v = n.group();
        int have = v.split("\\.").length;
        if (have < parts) return Known.none(said + " (tam sürüm değil)");
        return new Known(v, said + " (kabul edilen en düşük sürüm)");
    }

    // ------------------------------------------------------------------ mods.toml

    private void readToml(byte[] b) {
        if (b == null) return;
        String section = "", id = null, range = null;
        boolean required = true;
        List<String> lines = new ArrayList<>(List.of(Analyzer.str(b).split("\r?\n")));
        lines.add("[end]");
        String closing = null;
        for (String raw : lines) {
            if (closing != null) { if (raw.contains(closing)) closing = null; continue; }
            String line = raw.trim();
            if (line.startsWith("#") || line.isEmpty()) continue;
            if (line.startsWith("[")) {
                if (section.startsWith("dependencies") && id != null) forgeDependency(id, range == null ? "" : range, required);
                id = range = null;
                required = true;
                section = line.replaceAll("[\\[\\]\\s\"]", "");
                continue;
            }
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            String key = line.substring(0, eq).trim(), val = line.substring(eq + 1).trim();
            for (String q : new String[]{"'''", "\"\"\""}) if (val.startsWith(q) && !val.substring(3).contains(q)) closing = q;
            Matcher quoted = Pattern.compile("^([\"'])(.*?)\\1").matcher(val);
            if (quoted.find()) val = quoted.group(2);
            if (!section.startsWith("dependencies")) continue;
            switch (key) {
                case "modId" -> id = val;
                case "versionRange" -> range = val;
                case "mandatory" -> required = !val.startsWith("false");
                case "type" -> required = val.equalsIgnoreCase("required");
                default -> {}
            }
        }
    }

    private void forgeDependency(String id, String range, boolean required) {
        switch (id) {
            case "minecraft" -> {}
            case "forge" -> forge = lowest(range, 3, "mods.toml", id);
            case "neoforge" -> neoforge = lowest(range, 3, "mods.toml", id);
            default -> mods.add(new ModDependency(id, range, required));
        }
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject json(byte[] b) {
        if (b == null) return null;
        try {
            JsonElement e = JsonParser.parseString(Analyzer.str(b));
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException notJson) {
            return null;
        }
    }

    private static String text(JsonElement e) { return e != null && e.isJsonPrimitive() ? e.getAsString() : null; }

    private static String range(JsonElement e) {
        if (e == null) return "*";
        if (e.isJsonPrimitive()) return e.getAsString();
        if (e.isJsonArray()) {
            List<String> l = new ArrayList<>();
            for (JsonElement x : e.getAsJsonArray()) l.add(range(x));
            return l.isEmpty() ? "*" : String.join(" || ", l);
        }
        return "*";
    }
}
