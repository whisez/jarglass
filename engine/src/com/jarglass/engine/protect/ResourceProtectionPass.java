package com.jarglass.engine.protect;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Type-aware resource protection pass.
 * <p>
 * Protects eligible application text/config resources ({@code .properties}, {@code .json}, {@code .xml},
 * {@code .yaml}/{@code .yml}) while strictly preserving JVM and framework metadata ({@code MANIFEST.MF},
 * {@code META-INF/services/*}, {@code fabric.mod.json}, {@code mixins.*.json}, {@code plugin.yml},
 * {@code mods.toml}, etc.). Every resource is explicitly reported as either protected or skipped with its reason.
 */
public final class ResourceProtectionPass {
    public static final class Report {
        public final Map<String, String> protectedResources = new LinkedHashMap<>();
        public final Map<String, String> skippedResources = new LinkedHashMap<>();
    }

    private static final Set<String> FRAMEWORK_EXACT_NAMES = Set.of(
            "meta-inf/manifest.mf",
            "meta-inf/mods.toml",
            "meta-inf/neoforge.mods.toml",
            "fabric.mod.json",
            "quilt.mod.json",
            "plugin.yml",
            "paper-plugin.yml",
            "bungee.yml",
            "velocity-plugin.json",
            "mcmod.info",
            "pack.mcmeta",
            "module-info.class"
    );

    private ResourceProtectionPass() {}

    public static Report run(Map<String, byte[]> resources, boolean stripManifestMetadata) {
        Report report = new Report();
        List<String> keys = new ArrayList<>(resources.keySet());

        for (String path : keys) {
            byte[] raw = resources.get(path);
            if (raw == null || raw.length == 0) {
                report.skippedResources.put(path, "empty-or-directory");
                continue;
            }
            String lower = path.toLowerCase(Locale.ROOT);

            // Handle MANIFEST.MF metadata cleanup separately (preserving Main-Class / Manifest-Version / Class-Path)
            if (lower.equals("meta-inf/manifest.mf")) {
                if (stripManifestMetadata) {
                    byte[] cleaned = cleanManifest(raw);
                    resources.put(path, cleaned);
                    report.skippedResources.put(path, "framework-manifest (build headers stripped, runtime headers preserved)");
                } else {
                    report.skippedResources.put(path, "framework-manifest");
                }
                continue;
            }

            if (isFrameworkResource(lower)) {
                report.skippedResources.put(path, "framework-metadata");
                continue;
            }

            if (lower.endsWith(".properties")) {
                byte[] out = protectProperties(raw);
                if (out != null) {
                    resources.put(path, out);
                    report.protectedResources.put(path, "properties:comments-stripped+unicode-escaped");
                } else {
                    report.skippedResources.put(path, "properties-parse-error");
                }
            } else if (lower.endsWith(".json")) {
                byte[] out = protectJson(raw);
                if (out != null) {
                    resources.put(path, out);
                    report.protectedResources.put(path, "json:minified+unicode-escaped");
                } else {
                    report.skippedResources.put(path, "json-parse-error");
                }
            } else if (lower.endsWith(".xml")) {
                byte[] out = protectXml(raw);
                resources.put(path, out);
                report.protectedResources.put(path, "xml:comments-stripped+compacted");
            } else if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
                byte[] out = protectYaml(raw);
                resources.put(path, out);
                report.protectedResources.put(path, "yaml:comments-stripped");
            } else {
                report.skippedResources.put(path, "non-config-or-binary");
            }
        }
        return report;
    }

    static boolean isFrameworkResource(String lowerPath) {
        if (FRAMEWORK_EXACT_NAMES.contains(lowerPath)) return true;
        if (lowerPath.startsWith("meta-inf/services/")) return true;
        if (lowerPath.startsWith("meta-inf/versions/")) return true;
        if (lowerPath.startsWith("meta-inf/maven/")) return true;
        if (lowerPath.startsWith("meta-inf/") && (lowerPath.endsWith(".sf") || lowerPath.endsWith(".rsa")
                || lowerPath.endsWith(".dsa") || lowerPath.endsWith(".ec"))) {
            return true;
        }
        int slash = lowerPath.lastIndexOf('/');
        String file = slash >= 0 ? lowerPath.substring(slash + 1) : lowerPath;
        if (FRAMEWORK_EXACT_NAMES.contains(file)) return true;
        return file.contains("mixin") && file.endsWith(".json");
    }

    private static byte[] cleanManifest(byte[] raw) {
        String txt = new String(raw, StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        for (String line : txt.split("\\r?\\n")) {
            String low = line.toLowerCase(Locale.ROOT);
            if (low.startsWith("created-by:") || low.startsWith("built-by:")
                    || low.startsWith("build-jdk:") || low.startsWith("build-jdk-spec:")
                    || low.startsWith("ant-version:") || low.startsWith("archiver-version:")) {
                continue;
            }
            if (!line.isEmpty()) {
                sb.append(line).append("\r\n");
            }
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] protectProperties(byte[] raw) {
        try {
            String txt = new String(raw, StandardCharsets.UTF_8);
            Properties props = new Properties();
            props.load(new StringReader(txt));
            StringBuilder sb = new StringBuilder();
            List<String> names = new ArrayList<>(props.stringPropertyNames());
            Collections.sort(names);
            for (String k : names) {
                String v = props.getProperty(k);
                sb.append(escapePropertiesKey(k)).append('=').append(unicodeEscapeAll(v)).append('\n');
            }
            return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String escapePropertiesKey(String k) {
        StringBuilder sb = new StringBuilder(k.length() * 2);
        for (int i = 0; i < k.length(); i++) {
            char c = k.charAt(i);
            if (c == ' ' || c == '=' || c == ':' || c == '\\' || c < 0x20 || c > 0x7E) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static byte[] protectJson(byte[] raw) {
        try {
            String txt = new String(raw, StandardCharsets.UTF_8);
            JsonElement root = JsonParser.parseString(txt);
            StringBuilder sb = new StringBuilder(txt.length() * 2);
            writeEscapedJson(root, sb);
            return sb.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeEscapedJson(JsonElement el, StringBuilder sb) {
        if (el == null || el.isJsonNull()) {
            sb.append("null");
        } else if (el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isString()) {
                sb.append('"').append(unicodeEscapeAll(p.getAsString())).append('"');
            } else {
                sb.append(p.toString());
            }
        } else if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            sb.append('[');
            for (int i = 0; i < arr.size(); i++) {
                if (i > 0) sb.append(',');
                writeEscapedJson(arr.get(i), sb);
            }
            sb.append(']');
        } else if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                // Keep JSON keys valid while still escaping string values
                sb.append('"').append(unicodeEscapeAll(e.getKey())).append("\":");
                writeEscapedJson(e.getValue(), sb);
            }
            sb.append('}');
        }
    }

    private static String unicodeEscapeAll(String s) {
        StringBuilder sb = new StringBuilder(s.length() * 6);
        for (int i = 0; i < s.length(); i++) {
            sb.append(String.format("\\u%04x", (int) s.charAt(i)));
        }
        return sb.toString();
    }

    private static byte[] protectXml(byte[] raw) {
        String txt = new String(raw, StandardCharsets.UTF_8);
        String noComments = txt.replaceAll("(?s)<!--.*?-->", "");
        String compact = noComments.replaceAll(">\\s+<", "><").trim();
        return compact.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] protectYaml(byte[] raw) {
        String txt = new String(raw, StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        for (String line : txt.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            sb.append(line).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
