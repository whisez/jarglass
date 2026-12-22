package com.jarglass.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Detects mod loader, metadata, Minecraft version and the naming scheme used by a jar. */
public final class Analyzer {

    public static final class Nested {
        public String name, path, modId, modName, version, loader;
        public ModDetails details;
        public long size;
        public int classes;
    }

    public static final class Result {
        public String file, path;
        public long size;
        public String loader = "java", loaderLabel = "Java";
        public String modId, modName, modVersion, description;
        public List<String> authors = new ArrayList<>();
        public String mcVersion, mcVersionRaw;
        public int classes, topLevelClasses, resources;
        public List<Nested> nested = new ArrayList<>();
        public String namespace = "none", namespaceLabel = "Minecraft yok";
        public Map<String, Integer> nsHits = new LinkedHashMap<>();
        public boolean kotlin;
        public int kotlinClasses, mixinClasses, codeClasses, lvtClasses;
        public List<String> mixinConfigs = new ArrayList<>();
        public boolean obfuscated, multiRelease;
        public String mainClass;
        public int javaMajor;
        public String javaVersion;
        public String icon;
        public String nestedNamespace;                           // naming scheme found only in nested jars
        public ModDetails details;
        public List<String> topPackages = new ArrayList<>();
        public List<String> ownEntries = new ArrayList<>();      // entrypoints / mixin packages / @Mod classes
        public int libraryClasses;                               // classes of well-known bundled libraries
        public List<String> libraries = new ArrayList<>();       // "ViaVersion (3.253)" ...
        public transient Map<String, Map<String, String>> refmap = new HashMap<>();
        public transient Set<String> topLevelNames = new LinkedHashSet<>();
    }

    static final Pattern P_INTER_CLASS = Pattern.compile("net/minecraft/class_\\d+");
    static final Pattern P_INTER_MEMBER = Pattern.compile("^(method|field)_\\d+$");
    static final Pattern P_SRG = Pattern.compile("^[mf]_\\d+_$");
    static final Pattern P_LEGACY = Pattern.compile("^(func|field)_\\d+_[a-zA-Z]+_?$");
    static final Pattern P_VERSION = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)?)");
    static final Pattern P_MC_GUESS = Pattern.compile("(?<![\\d.])(1\\.(?:[7-9]|1\\d|2\\d)(?:\\.\\d{1,2})?|2[6-9]\\.\\d(?:\\.\\d{1,2})?)(?!\\d)(?!\\.\\d)");

    public static Result analyze(JarContents jar, boolean withNested) {
        Result r = new Result();
        r.file = jar.name;
        r.size = jar.size;

        Map<String, byte[]> e = jar.entries;
        int inter = 0, srg = 0, legacy = 0, mcRefs = 0, shortNames = 0;
        Map<String, Integer> pkgCount = new HashMap<>();
        Set<String> seenTokens = new HashSet<>();
        boolean interClass = false;
        for (Map.Entry<String, byte[]> en : e.entrySet()) {
            String n = en.getKey();
            if (n.startsWith("META-INF/versions/")) {
                if (n.endsWith(".class")) r.multiRelease = true;
                continue;
            }
            if (!n.endsWith(".class")) {
                if (!JarContents.isNestedJar(n)) r.resources++;
                continue;
            }
            r.classes++;
            ClassScan s = ClassScan.of(en.getValue());
            if (!s.valid) continue;
            r.javaMajor = Math.max(r.javaMajor, s.major);
            if (!s.nested) {
                r.topLevelClasses++;
                r.topLevelNames.add(s.name);
            }
            String simple = s.name.substring(s.name.lastIndexOf('/') + 1);
            if (!s.nested && !simple.contains("$") && simple.length() <= 2 && simple.chars().allMatch(Character::isLowerCase)) shortNames++;
            int slash = s.name.indexOf('/');
            if (slash > 0) {
                int second = s.name.indexOf('/', slash + 1);
                String pkg = (second > 0 ? s.name.substring(0, second) : s.name.substring(0, slash)).replace('/', '.');
                pkgCount.merge(pkg, 1, Integer::sum);
            }
            boolean kt = false, mixin = false, code = false, lvt = false;
            for (String u : s.utf8) {
                if (u.equals("Code")) code = true;
                else if (u.equals("LocalVariableTable")) lvt = true;
                if (u.equals("Lkotlin/Metadata;")) kt = true;
                else if (u.equals("Lorg/spongepowered/asm/mixin/Mixin;")) mixin = true;
                if (u.contains("net/minecraft/")) {
                    mcRefs++;
                    Matcher m = P_INTER_CLASS.matcher(u);
                    while (m.find()) { interClass = true; if (seenTokens.add(m.group())) inter++; }
                }
                if (u.length() < 32 && u.indexOf('_') > 0) {
                    if (P_INTER_MEMBER.matcher(u).matches()) { if (seenTokens.add(u)) inter++; }
                    else if (P_SRG.matcher(u).matches()) { if (seenTokens.add(u)) srg++; }
                    else if (P_LEGACY.matcher(u).matches()) { if (seenTokens.add(u)) legacy++; }
                }
            }
            if (code) r.codeClasses++;
            if (code && lvt) r.lvtClasses++;
            if (kt) r.kotlinClasses++;
            if (s.utf8.contains("Lnet/minecraftforge/fml/common/Mod;") || s.utf8.contains("Lnet/neoforged/fml/common/Mod;"))
                r.ownEntries.add(s.name);
            if (mixin) r.mixinClasses++;
        }
        r.kotlin = r.kotlinClasses > 0;
        r.javaVersion = ClassScan.javaVersion(r.javaMajor);
        r.obfuscated = r.topLevelClasses >= 8 && shortNames > r.topLevelClasses * 0.4;
        pkgCount.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(4)
                .forEach(x -> r.topPackages.add(x.getKey()));
        r.nsHits.put("intermediary", inter);
        r.nsHits.put("srg", srg);
        r.nsHits.put("mcp", legacy);
        r.nsHits.put("minecraftRefs", mcRefs);

        // these tokens cannot be anything else, one is enough; "field_12" alone could be somebody's own name
        int sure = interClass ? 1 : 2;
        if (mcRefs > 0 && inter >= sure && inter >= srg && inter >= legacy) {
            r.namespace = "intermediary"; r.namespaceLabel = "Intermediary (Fabric/Quilt)";
        } else if (mcRefs > 0 && srg >= 1 && srg >= legacy) {
            r.namespace = "srg"; r.namespaceLabel = "SRG (Forge 1.17+)";
        } else if (mcRefs > 0 && legacy >= 1) {
            r.namespace = "mcp"; r.namespaceLabel = "Searge (Eski Forge)";
        } else if (mcRefs > 0) {
            r.namespace = "named"; r.namespaceLabel = "Okunabilir (Mojang)";
        }

        Manifest mf = null;
        byte[] mfb = e.get("META-INF/MANIFEST.MF");
        if (mfb != null) {
            try { mf = new Manifest(new ByteArrayInputStream(mfb)); } catch (Exception ignored) {}
        }
        if (mf != null) {
            r.mainClass = mf.getMainAttributes().getValue("Main-Class");
            if ("true".equalsIgnoreCase(mf.getMainAttributes().getValue("Multi-Release"))) r.multiRelease = true;
        }

        r.details = ModDetails.of(e, () -> e.entrySet().stream().filter(x -> JarContents.isClass(x.getKey())).map(Map.Entry::getValue).iterator());
        String iconPath = null;
        if (e.containsKey("fabric.mod.json")) iconPath = readFabric(r, e.get("fabric.mod.json"));
        else if (e.containsKey("quilt.mod.json")) iconPath = readQuilt(r, e.get("quilt.mod.json"));
        else if (e.containsKey("META-INF/neoforge.mods.toml")) iconPath = readModsToml(r, e.get("META-INF/neoforge.mods.toml"), "neoforge", mf);
        else if (e.containsKey("META-INF/mods.toml")) iconPath = readModsToml(r, e.get("META-INF/mods.toml"), "forge", mf);
        else if (e.containsKey("mcmod.info")) iconPath = readMcmodInfo(r, e.get("mcmod.info"));
        else if (e.containsKey("paper-plugin.yml")) readPluginYml(r, e.get("paper-plugin.yml"), "paper", "Paper Eklentisi");
        else if (e.containsKey("plugin.yml")) readPluginYml(r, e.get("plugin.yml"), "bukkit", "Bukkit/Spigot Eklentisi");
        else if (e.containsKey("bungee.yml")) readPluginYml(r, e.get("bungee.yml"), "bungee", "BungeeCord Eklentisi");
        else if (e.containsKey("velocity-plugin.json")) readVelocity(r, e.get("velocity-plugin.json"));
        else if (r.details.modId != null) {
            r.loader = "legacyforge"; r.loaderLabel = "Forge (Eski)";
        } else if (r.mixinClasses > 0 || r.namespace.equals("intermediary") || r.namespace.equals("srg") || r.namespace.equals("mcp")) {
            r.loader = "minecraft"; r.loaderLabel = "Minecraft Modu";
        }
        if (r.loader.equals("legacyforge")) { // mcmod.info is optional and often a template
            ModDetails d = r.details;
            if (r.modId == null) r.modId = d.modId;
            if (r.modName == null) r.modName = d.modName;
            if (d.modVersion != null && (r.modVersion == null || r.modVersion.contains("${"))) r.modVersion = d.modVersion;
            if (d.minecraft != null && (r.mcVersionRaw == null || !P_VERSION.matcher(r.mcVersionRaw).find())) r.mcVersionRaw = d.minecraft;
        }
        for (ModDetails.Entry p : r.details.entrypoints) r.ownEntries.add(p.cls().replace('.', '/'));
        if (r.modVersion != null && r.modVersion.contains("${") && mf != null) {
            String iv = mf.getMainAttributes().getValue("Implementation-Version");
            if (iv != null) r.modVersion = iv;
        }
        if (r.modName == null && mf != null) {
            String t = mf.getMainAttributes().getValue("Implementation-Title");
            if (t != null) r.modName = t;
        }
        if (r.modName == null) r.modName = jar.name.replaceAll("(?i)\\.jar$", "");
        if (r.mcVersionRaw != null && r.mcVersion == null) {
            Matcher m = P_VERSION.matcher(r.mcVersionRaw);
            if (m.find()) r.mcVersion = m.group(1);
        }
        // "minecraft": "*" (or nothing): guess from the file name / manifest / mod version, e.g. Client-Fabric-1.21.11.jar
        if (r.mcVersion == null && !r.namespace.equals("none")) {
            List<String> hints = new ArrayList<>(List.of(jar.name));
            if (mf != null && mf.getMainAttributes().getValue("Implementation-Version") != null)
                hints.add(mf.getMainAttributes().getValue("Implementation-Version"));
            if (r.modVersion != null) hints.add(r.modVersion);
            for (String h : hints) {
                Matcher m = P_MC_GUESS.matcher(h);
                if (m.find()) {
                    r.mcVersion = m.group(1);
                    r.mcVersionRaw = r.mcVersion + " (tahmin)";
                    break;
                }
            }
        }

        if (r.mainClass != null) r.ownEntries.add(r.mainClass.replace('.', '/'));
        for (String c : r.mixinConfigs) {
            byte[] cb = e.get(c);
            if (cb == null) continue;
            try {
                JsonObject o = JsonParser.parseString(str(cb)).getAsJsonObject();
                if (o.has("package")) r.ownEntries.add(o.get("package").getAsString().replace('.', '/') + "/");
            } catch (Exception ignored) {}
        }
        Set<String> skippable = Libraries.skippable(r.ownEntries);
        Map<String, Integer> libCount = new LinkedHashMap<>();
        for (String n : e.keySet()) {
            if (!JarContents.isClass(n)) continue;
            String p = Libraries.match(n, skippable);
            if (p != null) libCount.merge(Libraries.KNOWN.get(p), 1, Integer::sum);
        }
        for (int c : libCount.values()) r.libraryClasses += c;
        libCount.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue())
                .forEach(x -> r.libraries.add(x.getKey() + " (" + x.getValue() + ")"));

        if (iconPath != null) {
            iconPath = iconPath.startsWith("/") ? iconPath.substring(1) : iconPath;
            byte[] ic = e.get(iconPath);
            if (ic != null && ic.length < 600_000) {
                String mime = iconPath.toLowerCase(java.util.Locale.ROOT).endsWith(".jpg") || iconPath.toLowerCase(java.util.Locale.ROOT).endsWith(".jpeg") ? "image/jpeg" : "image/png";
                r.icon = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(ic);
            }
        }

        // mixin configs + refmaps
        Set<String> configs = new LinkedHashSet<>(r.mixinConfigs);
        if (mf != null) {
            String mc = mf.getMainAttributes().getValue("MixinConfigs");
            if (mc != null) for (String c : mc.split(",")) if (!c.isBlank()) configs.add(c.trim());
        }
        for (String n : e.keySet()) {
            String l = n.toLowerCase(java.util.Locale.ROOT);
            if (!n.contains("/") && l.endsWith(".json") && l.contains("mixin")) configs.add(n);
        }
        r.mixinConfigs = new ArrayList<>(configs);
        for (String c : configs) {
            byte[] cb = e.get(c);
            if (cb == null) continue;
            try {
                JsonObject o = JsonParser.parseString(str(cb)).getAsJsonObject();
                if (o.has("refmap")) loadRefmap(r, e.get(o.get("refmap").getAsString()));
            } catch (Exception ignored) {}
        }
        if (r.refmap.isEmpty()) {
            for (Map.Entry<String, byte[]> en : e.entrySet()) {
                if (!en.getKey().contains("/") && en.getKey().toLowerCase(java.util.Locale.ROOT).endsWith("refmap.json")) loadRefmap(r, en.getValue());
            }
        }

        // nested jars
        JarContents.Room room = new JarContents.Room();
        for (Map.Entry<String, byte[]> en : e.entrySet()) {
            if (!JarContents.isNestedJar(en.getKey())) continue;
            Nested n = new Nested();
            n.path = en.getKey();
            n.name = en.getKey().substring(en.getKey().lastIndexOf('/') + 1);
            n.size = en.getValue().length;
            if (withNested) {
                try {
                    JarContents nj = JarContents.read(n.name, en.getValue(), room);
                    room.release(nj);
                    n.classes = nj.countClasses();
                    Result nr = analyze(nj, false);
                    n.modId = nr.modId;
                    n.modName = nr.modName;
                    n.version = nr.modVersion;
                    n.loader = nr.loader;
                    if (nr.details != null && !nr.details.isEmpty()) n.details = nr.details;
                    if ((r.namespace.equals("none") || r.namespace.equals("named")) && !nr.namespace.equals("none") && !nr.namespace.equals("named") && r.nestedNamespace == null) {
                        r.nestedNamespace = nr.namespace;
                        r.namespaceLabel = nr.namespaceLabel + " — iç içe JAR'larda";
                    } else if (r.namespace.equals("none") && !nr.namespace.equals("none") && !r.namespaceLabel.contains("iç içe"))
                        r.namespaceLabel = nr.namespaceLabel + " — iç içe JAR'larda";
                } catch (Exception ex) {
                    n.classes = 0;
                }
            }
            r.nested.add(n);
        }
        return r;
    }

    private static void loadRefmap(Result r, byte[] data) {
        if (data == null) return;
        try {
            JsonObject o = JsonParser.parseString(str(data)).getAsJsonObject();
            JsonObject maps = o.has("mappings") ? o.getAsJsonObject("mappings") : null;
            if (maps == null) return;
            for (Map.Entry<String, JsonElement> cls : maps.entrySet()) {
                if (!cls.getValue().isJsonObject()) continue;
                Map<String, String> target = r.refmap.computeIfAbsent(cls.getKey(), k -> new HashMap<>());
                for (Map.Entry<String, JsonElement> kv : cls.getValue().getAsJsonObject().entrySet()) {
                    if (kv.getValue().isJsonPrimitive()) target.put(kv.getKey(), kv.getValue().getAsString());
                }
            }
        } catch (Exception ignored) {}
    }

    static String str(byte[] b) {
        String s = new String(b, StandardCharsets.UTF_8);
        return s.startsWith("﻿") ? s.substring(1) : s;
    }

    private static String optString(JsonObject o, String k) {
        JsonElement el = o == null ? null : o.get(k);
        return el != null && el.isJsonPrimitive() ? el.getAsString() : null;
    }

    private static String versionFrom(JsonElement el) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonPrimitive()) return el.getAsString();
        if (el.isJsonArray()) {
            JsonArray a = el.getAsJsonArray();
            List<String> parts = new ArrayList<>();
            for (JsonElement x : a) if (x.isJsonPrimitive()) parts.add(x.getAsString());
            return String.join(" | ", parts);
        }
        return null;
    }

    private static String readFabric(Result r, byte[] b) {
        r.loader = "fabric"; r.loaderLabel = "Fabric";
        try {
            JsonObject o = JsonParser.parseString(str(b)).getAsJsonObject();
            r.modId = optString(o, "id");
            r.modName = optString(o, "name");
            r.modVersion = optString(o, "version");
            r.description = optString(o, "description");
            if (o.has("authors") && o.get("authors").isJsonArray()) {
                for (JsonElement a : o.getAsJsonArray("authors")) {
                    if (a.isJsonPrimitive()) r.authors.add(a.getAsString());
                    else if (a.isJsonObject() && a.getAsJsonObject().has("name")) r.authors.add(a.getAsJsonObject().get("name").getAsString());
                }
            }
            if (o.has("depends") && o.get("depends").isJsonObject()) {
                r.mcVersionRaw = versionFrom(o.getAsJsonObject("depends").get("minecraft"));
            }
            if (o.has("entrypoints") && o.get("entrypoints").isJsonObject()) {
                for (Map.Entry<String, JsonElement> ep : o.getAsJsonObject("entrypoints").entrySet()) {
                    if (!ep.getValue().isJsonArray()) continue;
                    for (JsonElement x : ep.getValue().getAsJsonArray()) {
                        String v = x.isJsonPrimitive() ? x.getAsString()
                                : x.isJsonObject() && x.getAsJsonObject().has("value") ? x.getAsJsonObject().get("value").getAsString() : null;
                        if (v != null) r.ownEntries.add(v.replaceAll("::.*$", "").replace('.', '/'));
                    }
                }
            }
            if (o.has("mixins") && o.get("mixins").isJsonArray()) {
                for (JsonElement m : o.getAsJsonArray("mixins")) {
                    if (m.isJsonPrimitive()) r.mixinConfigs.add(m.getAsString());
                    else if (m.isJsonObject() && m.getAsJsonObject().has("config")) r.mixinConfigs.add(m.getAsJsonObject().get("config").getAsString());
                }
            }
            JsonElement icon = o.get("icon");
            if (icon != null && icon.isJsonPrimitive()) return icon.getAsString();
            if (icon != null && icon.isJsonObject()) {
                String best = null; int bestSize = -1;
                for (Map.Entry<String, JsonElement> en : icon.getAsJsonObject().entrySet()) {
                    try {
                        int sz = Integer.parseInt(en.getKey());
                        if (sz > bestSize && sz <= 512) { bestSize = sz; best = en.getValue().getAsString(); }
                    } catch (Exception ignored) {}
                }
                return best;
            }
        } catch (Exception ex) {
            Out.warn("fabric.mod.json okunamadı: " + ex.getMessage());
        }
        return null;
    }

    private static String readQuilt(Result r, byte[] b) {
        r.loader = "quilt"; r.loaderLabel = "Quilt";
        try {
            JsonObject root = JsonParser.parseString(str(b)).getAsJsonObject();
            JsonObject ql = root.getAsJsonObject("quilt_loader");
            r.modId = optString(ql, "id");
            r.modVersion = optString(ql, "version");
            JsonObject meta = ql.has("metadata") ? ql.getAsJsonObject("metadata") : null;
            if (meta != null) {
                r.modName = optString(meta, "name");
                r.description = optString(meta, "description");
                if (meta.has("contributors") && meta.get("contributors").isJsonObject())
                    r.authors.addAll(meta.getAsJsonObject("contributors").keySet());
            }
            if (ql.has("depends") && ql.get("depends").isJsonArray()) {
                for (JsonElement d : ql.getAsJsonArray("depends")) {
                    if (d.isJsonObject() && "minecraft".equals(optString(d.getAsJsonObject(), "id")))
                        r.mcVersionRaw = versionFrom(d.getAsJsonObject().get("versions"));
                }
            }
            if (root.has("mixin")) {
                JsonElement m = root.get("mixin");
                if (m.isJsonPrimitive()) r.mixinConfigs.add(m.getAsString());
                else if (m.isJsonArray()) for (JsonElement x : m.getAsJsonArray()) r.mixinConfigs.add(x.getAsString());
            }
            if (meta != null && meta.has("icon")) {
                JsonElement icon = meta.get("icon");
                if (icon.isJsonPrimitive()) return icon.getAsString();
            }
        } catch (Exception ex) {
            Out.warn("quilt.mod.json okunamadı: " + ex.getMessage());
        }
        return null;
    }

    /** Minimal TOML reader good enough for mods.toml. */
    private static String readModsToml(Result r, byte[] b, String loader, Manifest mf) {
        r.loader = loader;
        r.loaderLabel = loader.equals("neoforge") ? "NeoForge" : "Forge";
        String section = "";
        boolean firstMod = true, inFirstMod = false;
        String depModId = null, depRange = null, logo = null;
        String text = str(b);
        String[] lines = text.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String line = stripComment(lines[i]).trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("[")) {
                if (depModId != null && "minecraft".equals(depModId) && depRange != null) r.mcVersionRaw = depRange;
                if ("neoforge".equals(depModId)) { r.loader = "neoforge"; r.loaderLabel = "NeoForge"; }
                depModId = null; depRange = null;
                section = line.replaceAll("[\\[\\]\\s]", "");
                if (section.equals("mods")) { inFirstMod = firstMod; firstMod = false; } else inFirstMod = false;
                continue;
            }
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            String key = line.substring(0, eq).trim();
            String val = line.substring(eq + 1).trim();
            if (val.startsWith("'''") || val.startsWith("\"\"\"")) {
                String q = val.substring(0, 3);
                StringBuilder sb = new StringBuilder(val.substring(3));
                while (!sb.toString().contains(q) && i + 1 < lines.length) sb.append('\n').append(lines[++i]);
                String s = sb.toString();
                val = s.contains(q) ? s.substring(0, s.indexOf(q)) : s;
            } else {
                val = unquote(val);
            }
            if (section.isEmpty()) {
                if (key.equals("logoFile")) logo = val;
            } else if (section.equals("mods") && inFirstMod) {
                switch (key) {
                    case "modId" -> r.modId = val;
                    case "displayName" -> r.modName = val;
                    case "version" -> r.modVersion = val;
                    case "description" -> r.description = val.trim();
                    case "authors" -> r.authors.add(val);
                    case "logoFile" -> logo = val;
                    default -> {}
                }
            } else if (section.startsWith("dependencies")) {
                if (key.equals("modId")) depModId = val;
                if (key.equals("versionRange")) depRange = val;
            } else if (section.equals("mixins")) {
                if (key.equals("config")) r.mixinConfigs.add(val);
            }
        }
        if (depModId != null && "minecraft".equals(depModId) && depRange != null) r.mcVersionRaw = depRange;
        if ("neoforge".equals(depModId)) { r.loader = "neoforge"; r.loaderLabel = "NeoForge"; }
        return logo;
    }

    static String stripComment(String l) {
        boolean inStr = false; char q = 0;
        for (int i = 0; i < l.length(); i++) {
            char c = l.charAt(i);
            if (inStr) { if (c == q) inStr = false; }
            else if (c == '"' || c == '\'') { inStr = true; q = c; }
            else if (c == '#') return l.substring(0, i);
        }
        return l;
    }

    static String unquote(String v) {
        v = v.trim();
        if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'")))
            return v.substring(1, v.length() - 1);
        return v;
    }

    private static String readMcmodInfo(Result r, byte[] b) {
        r.loader = "legacyforge"; r.loaderLabel = "Forge (Eski)";
        try {
            JsonElement root = JsonParser.parseString(str(b));
            JsonArray list = root.isJsonArray() ? root.getAsJsonArray()
                    : root.getAsJsonObject().has("modList") ? root.getAsJsonObject().getAsJsonArray("modList") : null;
            if (list != null && !list.isEmpty()) {
                JsonObject o = list.get(0).getAsJsonObject();
                r.modId = optString(o, "modid");
                r.modName = optString(o, "name");
                r.modVersion = optString(o, "version");
                r.description = optString(o, "description");
                r.mcVersionRaw = optString(o, "mcversion");
                if (o.has("authorList") && o.get("authorList").isJsonArray())
                    for (JsonElement a : o.getAsJsonArray("authorList")) r.authors.add(a.getAsString());
                return optString(o, "logoFile");
            }
        } catch (Exception ex) {
            Out.warn("mcmod.info okunamadı: " + ex.getMessage());
        }
        return null;
    }

    private static void readPluginYml(Result r, byte[] b, String loader, String label) {
        r.loader = loader; r.loaderLabel = label;
        for (String raw : str(b).split("\r?\n")) {
            if (raw.startsWith(" ") || raw.startsWith("\t") || !raw.contains(":")) continue;
            String k = raw.substring(0, raw.indexOf(':')).trim();
            String v = unquote(raw.substring(raw.indexOf(':') + 1).trim());
            switch (k) {
                case "name" -> r.modName = v;
                case "version" -> r.modVersion = v;
                case "description" -> r.description = v;
                case "main" -> r.mainClass = v;
                case "api-version" -> r.mcVersionRaw = v;
                case "author" -> r.authors.add(v);
                case "authors" -> { for (String a : v.replaceAll("[\\[\\]]", "").split(",")) if (!a.isBlank()) r.authors.add(unquote(a.trim())); }
                default -> {}
            }
        }
        r.modId = r.modName;
    }

    private static void readVelocity(Result r, byte[] b) {
        r.loader = "velocity"; r.loaderLabel = "Velocity Eklentisi";
        try {
            JsonObject o = JsonParser.parseString(str(b)).getAsJsonObject();
            r.modId = optString(o, "id");
            r.modName = optString(o, "name");
            r.modVersion = optString(o, "version");
            r.description = optString(o, "description");
            r.mainClass = optString(o, "main");
            if (o.has("authors")) for (JsonElement a : o.getAsJsonArray("authors")) r.authors.add(a.getAsString());
        } catch (Exception ignored) {}
    }
}
