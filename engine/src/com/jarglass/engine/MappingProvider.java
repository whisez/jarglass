package com.jarglass.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Downloads, caches and joins Minecraft mapping sets. */
public final class MappingProvider {
    private static final String MOJANG_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String FABRIC_MAVEN = "https://maven.fabricmc.net/net/fabricmc/";
    private static final String FORGE_MAVEN = "https://maven.minecraftforge.net/de/oceanlabs/mcp/";

    private final Path cache;
    private JsonArray manifestVersions;
    private final Map<String, ObfTables> tableCache = new HashMap<>();

    public MappingProvider(Path cache) {
        this.cache = cache;
    }

    /** Tables keyed in the obfuscated ("official") namespace. */
    static final class ObfTables {
        final Map<String, String> classes = new HashMap<>();
        final Map<String, String> methods = new HashMap<>(); // "owner name desc" -> name
        final Map<String, String> fields = new HashMap<>();  // "owner name" -> name
    }

    // ------------------------------------------------------------------ versions

    private JsonArray manifest() throws IOException {
        if (manifestVersions != null) return manifestVersions;
        Path p = Http.cached(MOJANG_MANIFEST, cache.resolve("mojang/version_manifest_v2.json"), "Sürüm listesi", 6 * 3600_000L);
        manifestVersions = JsonParser.parseString(Files.readString(p)).getAsJsonObject().getAsJsonArray("versions");
        return manifestVersions;
    }

    public List<String> releaseVersions() throws IOException {
        List<String> out = new ArrayList<>();
        for (JsonElement v : manifest()) {
            JsonObject o = v.getAsJsonObject();
            if ("release".equals(o.get("type").getAsString())) out.add(o.get("id").getAsString());
        }
        return out;
    }

    private JsonObject manifestEntry(String id) throws IOException {
        for (JsonElement v : manifest()) {
            JsonObject o = v.getAsJsonObject();
            if (o.get("id").getAsString().equals(id)) return o;
        }
        return null;
    }

    static int[] parseVer(String v) {
        Matcher m = Pattern.compile("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?").matcher(v == null ? "" : v);
        if (!m.find()) return new int[]{0, 0, 0};
        int[] r = new int[3];
        for (int i = 0; i < 3; i++) r[i] = m.group(i + 1) == null ? 0 : Integer.parseInt(m.group(i + 1));
        return r;
    }

    public static int compareVer(String a, String b) {
        int[] x = parseVer(a), y = parseVer(b);
        for (int i = 0; i < 3; i++) if (x[i] != y[i]) return Integer.compare(x[i], y[i]);
        return 0;
    }

    /** Turns a loose hint ("1.20", "~1.20.1", "1.21.x", null) into a concrete Minecraft version id. */
    public String resolveVersion(String hint, String sourceNs) throws IOException {
        String h = hint == null ? null : hint.trim();
        if (h != null && h.endsWith(".x")) h = h.substring(0, h.length() - 2);
        if (h != null && !h.isEmpty()) {
            if (manifestEntry(h) != null) return h;
            for (String id : releaseVersions()) if (id.startsWith(h + ".")) return id;
        }
        if ("mcp".equals(sourceNs)) return "1.12.2";
        // unknown: newest release that still has intermediary / mcp_config
        for (String id : releaseVersions()) {
            if ("intermediary".equals(sourceNs)) {
                if (Http.exists(FABRIC_MAVEN + "intermediary/" + id + "/intermediary-" + id + "-v2.jar")) return id;
            } else if ("srg".equals(sourceNs)) {
                if (compareVer(id, "1.20.4") <= 0 && compareVer(id, "1.17") >= 0) return id;
            } else return id;
        }
        throw new IOException("Minecraft sürümü belirlenemedi");
    }

    public boolean hasMojangMappings(String version) {
        try {
            return mojangDownloads(version).has("client_mappings");
        } catch (Exception e) {
            return false;
        }
    }

    private JsonObject mojangDownloads(String version) throws IOException {
        JsonObject entry = manifestEntry(version);
        if (entry == null) throw new IOException("Mojang sürüm listesinde yok: " + version);
        Path p = Http.cached(entry.get("url").getAsString(), cache.resolve("mojang/" + version + "/version.json"), version + " bilgisi", 0);
        return JsonParser.parseString(Files.readString(p)).getAsJsonObject().getAsJsonObject("downloads");
    }

    // ------------------------------------------------------------------ public entry

    /**
     * @param sourceNs intermediary | srg | mcp
     * @param target   mojang | yarn | mcp
     */
    public Mappings load(String sourceNs, String target, String version) throws IOException {
        switch (sourceNs + ">" + target) {
            case "intermediary>yarn" -> { return yarn(version); }
            case "intermediary>mojang" -> {
                ObfTables inter = intermediaryTables(version);
                Mappings m = new Mappings("Mojang (resmi) " + version, "intermediary");
                join(inter, mojang(version), m);
                return m;
            }
            case "srg>mojang", "mcp>mojang" -> {
                ObfTables srg = tsrg(mcpConfig(version));
                Mappings m = new Mappings("Mojang (resmi) " + version, sourceNs);
                join(srg, mojang(version), m);
                return m;
            }
            case "mcp>mcp" -> { return mcpCsv(version); }
            default -> throw new IOException("Desteklenmeyen eşleme: " + sourceNs + " → " + target);
        }
    }

    /** official -> intermediary tables (with owners), cached. */
    ObfTables intermediaryTables(String version) throws IOException {
        ObfTables t = tableCache.get("inter " + version);
        if (t == null) {
            t = tiny(Http.cached(FABRIC_MAVEN + "intermediary/" + version + "/intermediary-" + version + "-v2.jar",
                    cache.resolve("fabric/intermediary-" + version + "-v2.jar"), "Intermediary " + version, 0), "official", "intermediary");
            tableCache.put("inter " + version, t);
        }
        return t;
    }

    /** official -> Mojang names, cached. */
    ObfTables mojangTables(String version) throws IOException {
        return mojang(version);
    }

    /** The official (obfuscated) Minecraft client jar of a version. */
    Path vanillaClient(String version) throws IOException {
        JsonObject d = mojangDownloads(version);
        if (!d.has("client")) throw new IOException("İstemci jar'ı bulunamadı: " + version);
        return Http.cached(d.getAsJsonObject("client").get("url").getAsString(),
                cache.resolve("mojang/" + version + "/client.jar"), "Minecraft " + version + " istemcisi", 0);
    }

    private static void join(ObfTables runtime, ObfTables named, Mappings out) {
        for (Map.Entry<String, String> e : runtime.classes.entrySet()) {
            String n = named.classes.get(e.getKey());
            if (n != null && !n.equals(e.getValue())) out.classes.put(e.getValue(), n);
        }
        for (Map.Entry<String, String> e : runtime.methods.entrySet()) {
            String n = named.methods.get(e.getKey());
            if (n != null && !n.equals(e.getValue())) out.methods.putIfAbsent(e.getValue(), n);
        }
        for (Map.Entry<String, String> e : runtime.fields.entrySet()) {
            String n = named.fields.get(e.getKey());
            if (n != null && !n.equals(e.getValue())) out.fields.putIfAbsent(e.getValue(), n);
        }
    }

    // ------------------------------------------------------------------ yarn

    private Mappings yarn(String version) throws IOException {
        Path metaFile = cache.resolve("fabric/yarn-" + version + ".json");
        String json;
        try {
            json = Http.getString("https://meta.fabricmc.net/v2/versions/yarn/" + version);
            Files.createDirectories(metaFile.getParent());
            Files.writeString(metaFile, json);
        } catch (IOException e) {
            if (!Files.exists(metaFile)) throw e;
            json = Files.readString(metaFile);
        }
        JsonArray builds = JsonParser.parseString(json).getAsJsonArray();
        if (builds.isEmpty()) throw new IOException("Bu sürüm için Yarn yok: " + version);
        JsonObject best = null;
        for (JsonElement b : builds) {
            JsonObject o = b.getAsJsonObject();
            if (best == null || o.get("build").getAsInt() > best.get("build").getAsInt()) best = o;
        }
        String yv = best.get("version").getAsString();
        Path jar = Http.cached(FABRIC_MAVEN + "yarn/" + yv + "/yarn-" + yv + "-v2.jar",
                cache.resolve("fabric/yarn-" + yv.replace('+', '_') + "-v2.jar"), "Yarn " + yv, 0);
        ObfTables t = tiny(jar, "intermediary", "named");
        Mappings m = new Mappings("Yarn " + yv, "intermediary");
        m.classes.putAll(t.classes);
        for (Map.Entry<String, String> e : t.methods.entrySet()) m.methods.putIfAbsent(e.getKey().split(" ")[1], e.getValue());
        for (Map.Entry<String, String> e : t.fields.entrySet()) m.fields.putIfAbsent(e.getKey().split(" ")[1], e.getValue());
        m.classes.entrySet().removeIf(e -> e.getKey().equals(e.getValue()));
        m.methods.entrySet().removeIf(e -> e.getKey().equals(e.getValue()));
        m.fields.entrySet().removeIf(e -> e.getKey().equals(e.getValue()));
        return m;
    }

    /** Reads a tiny v2 file (from a jar's mappings/mappings.tiny) keyed by namespace {@code from}. */
    private static ObfTables tiny(Path jar, String from, String to) throws IOException {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry e = zf.getEntry("mappings/mappings.tiny");
            if (e == null) throw new IOException("mappings.tiny bulunamadı: " + jar.getFileName());
            try (BufferedReader r = new BufferedReader(new InputStreamReader(zf.getInputStream(e), StandardCharsets.UTF_8))) {
                return tiny(r, from, to);
            }
        }
    }

    static ObfTables tiny(BufferedReader r, String from, String to) throws IOException {
        String header = r.readLine();
        if (header == null || !header.startsWith("tiny\t2")) throw new IOException("Desteklenmeyen tiny biçimi");
        String[] h = header.split("\t");
        List<String> ns = Arrays.asList(h).subList(3, h.length);
        int fi = ns.indexOf(from), ti = ns.indexOf(to);
        if (fi < 0 || ti < 0) throw new IOException("Namespace bulunamadı: " + from + "/" + to);
        if (fi != 0) throw new IOException("Kaynak namespace ilk sütun olmalı");
        ObfTables t = new ObfTables();
        String owner = null;
        String line;
        while ((line = r.readLine()) != null) {
            if (line.isEmpty()) continue;
            int depth = 0;
            while (depth < line.length() && line.charAt(depth) == '\t') depth++;
            String[] p = line.substring(depth).split("\t", -1);
            if (depth == 0 && p[0].equals("c") && p.length > 1 + ti) {
                owner = p[1];
                t.classes.put(p[1 + fi], nz(p[1 + ti], p[1 + fi]));
            } else if (depth == 1 && owner != null && (p[0].equals("m") || p[0].equals("f")) && p.length > 2 + ti) {
                String desc = p[1];
                String fromName = p[2 + fi];
                String toName = nz(p[2 + ti], fromName);
                if (p[0].equals("m")) t.methods.put(owner + " " + fromName + " " + desc, toName);
                else t.fields.put(owner + " " + fromName, toName);
            }
        }
        return t;
    }

    private static String nz(String s, String fallback) {
        return s == null || s.isEmpty() ? fallback : s;
    }

    // ------------------------------------------------------------------ mojang (proguard)

    private ObfTables mojang(String version) throws IOException {
        ObfTables cached = tableCache.get("moj " + version);
        if (cached != null) return cached;
        JsonObject d = mojangDownloads(version);
        if (!d.has("client_mappings")) throw new IOException(version + " için Mojang eşlemesi yayınlanmamış");
        Path client = Http.cached(d.getAsJsonObject("client_mappings").get("url").getAsString(),
                cache.resolve("mojang/" + version + "/client.txt"), "Mojang eşlemesi (istemci) " + version, 0);
        ObfTables t = new ObfTables();
        proguard(client, t);
        if (d.has("server_mappings")) {
            try {
                Path server = Http.cached(d.getAsJsonObject("server_mappings").get("url").getAsString(),
                        cache.resolve("mojang/" + version + "/server.txt"), "Mojang eşlemesi (sunucu) " + version, 0);
                ObfTables s = new ObfTables();
                proguard(server, s);
                s.classes.forEach(t.classes::putIfAbsent);
                s.methods.forEach(t.methods::putIfAbsent);
                s.fields.forEach(t.fields::putIfAbsent);
            } catch (IOException e) {
                Out.warn("Sunucu eşlemesi alınamadı, yalnızca istemci kullanılacak");
            }
        }
        tableCache.put("moj " + version, t);
        return t;
    }

    private record PgMember(String owner, String type, String name, String params, String obf, boolean method) {}

    static void proguard(Path file, ObfTables t) throws IOException {
        Map<String, String> namedToObf = new HashMap<>();
        List<PgMember> members = new ArrayList<>();
        String owner = null;
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                int arrow = line.lastIndexOf(" -> ");
                if (arrow < 0) continue;
                if (!line.startsWith(" ")) {
                    String named = line.substring(0, arrow).replace('.', '/');
                    String obf = line.substring(arrow + 4).replace(":", "").trim().replace('.', '/');
                    owner = named;
                    namedToObf.put(named, obf);
                    t.classes.put(obf, named);
                    continue;
                }
                if (owner == null) continue;
                String left = line.substring(0, arrow).trim();
                String obf = line.substring(arrow + 4).trim();
                left = left.replaceFirst("^\\d+:\\d+:", "");
                int paren = left.indexOf('(');
                int sp = left.indexOf(' ');
                if (sp < 0) continue;
                String type = left.substring(0, sp);
                if (paren > 0) {
                    int close = left.indexOf(')', paren);
                    if (close < 0) continue;
                    String name = left.substring(sp + 1, paren);
                    String params = left.substring(paren + 1, close);
                    if (name.equals("<init>") || name.equals("<clinit>")) continue;
                    members.add(new PgMember(owner, type, name, params, obf, true));
                } else {
                    members.add(new PgMember(owner, type, left.substring(sp + 1), null, obf, false));
                }
            }
        }
        for (PgMember m : members) {
            String obfOwner = namedToObf.getOrDefault(m.owner, m.owner);
            if (m.method) {
                StringBuilder desc = new StringBuilder("(");
                if (!m.params.isEmpty()) for (String p : m.params.split(",")) desc.append(toDesc(p.trim(), namedToObf));
                desc.append(')').append(toDesc(m.type, namedToObf));
                t.methods.put(obfOwner + " " + m.obf + " " + desc, m.name);
            } else {
                t.fields.put(obfOwner + " " + m.obf, m.name);
            }
        }
    }

    private static String toDesc(String type, Map<String, String> namedToObf) {
        StringBuilder sb = new StringBuilder();
        while (type.endsWith("[]")) {
            sb.append('[');
            type = type.substring(0, type.length() - 2);
        }
        switch (type) {
            case "void" -> sb.append('V');
            case "boolean" -> sb.append('Z');
            case "byte" -> sb.append('B');
            case "char" -> sb.append('C');
            case "short" -> sb.append('S');
            case "int" -> sb.append('I');
            case "long" -> sb.append('J');
            case "float" -> sb.append('F');
            case "double" -> sb.append('D');
            default -> {
                String slash = type.replace('.', '/');
                sb.append('L').append(namedToObf.getOrDefault(slash, slash)).append(';');
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ forge

    private Path mcpConfig(String version) throws IOException {
        return Http.cached(FORGE_MAVEN + "mcp_config/" + version + "/mcp_config-" + version + ".zip",
                cache.resolve("forge/mcp_config-" + version + ".zip"), "MCPConfig " + version, 0);
    }

    /** Parses config/joined.tsrg (TSRG v1 or v2) from an MCPConfig zip: obf -> srg. */
    static ObfTables tsrg(Path zip) throws IOException {
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            ZipEntry e = zf.getEntry("config/joined.tsrg");
            if (e == null) throw new IOException("joined.tsrg bulunamadı");
            try (BufferedReader r = new BufferedReader(new InputStreamReader(zf.getInputStream(e), StandardCharsets.UTF_8))) {
                return tsrg(r);
            }
        }
    }

    static ObfTables tsrg(BufferedReader r) throws IOException {
        ObfTables t = new ObfTables();
        String first = r.readLine();
        int names = 2, srgCol = 1;
        boolean v2 = first != null && first.startsWith("tsrg2");
        String owner = null;
        if (v2) {
            String[] h = first.trim().split(" ");
            names = h.length - 1;
            srgCol = Math.max(1, Arrays.asList(h).subList(1, h.length).indexOf("srg"));
        }
        String line = v2 ? r.readLine() : first;
        for (; line != null; line = r.readLine()) {
            if (line.isBlank() || line.startsWith("#")) continue;
            if (line.startsWith("\t\t")) continue;
            if (!line.startsWith("\t") && !line.startsWith(" ")) {
                String[] p = line.trim().split(" ");
                owner = p[0];
                if (p.length > srgCol) t.classes.put(p[0], p[srgCol]);
                continue;
            }
            if (owner == null) continue;
            String[] p = line.trim().split(" ");
            if (p.length >= 2 && p[1].startsWith("(")) {
                if (p.length > srgCol + 1) t.methods.put(owner + " " + p[0] + " " + p[1], p[srgCol + 1]);
            } else if (v2 && p.length == names + 1) {
                t.fields.put(owner + " " + p[0], p[srgCol + 1]);
            } else if (p.length > srgCol) {
                t.fields.put(owner + " " + p[0], p[srgCol]);
            }
        }
        return t;
    }

    private Mappings mcpCsv(String version) throws IOException {
        String stable = pickMcp(version, "stable");
        String snapshot = pickMcp(version, "snapshot");
        if (stable == null && snapshot == null && unreachable != null) throw unreachable;
        if (stable == null && snapshot == null) throw new IOException("Bu sürüm için MCP eşlemesi bulunamadı: " + version);
        StringBuilder label = new StringBuilder("MCP");
        Mappings m = null;
        IOException failed = null;
        // stable first (curated), then the newest snapshot fills names stable does not have yet
        for (String[] pick : new String[][]{{"stable", stable}, {"snapshot", snapshot}}) {
            if (pick[1] == null) continue;
            String channel = pick[0], ver = pick[1];
            try {
                Path zip = Http.cached(FORGE_MAVEN + "mcp_" + channel + "/" + ver + "/mcp_" + channel + "-" + ver + ".zip",
                        cache.resolve("forge/mcp_" + channel + "-" + ver + ".zip"), "MCP " + channel + " " + ver, 0);
                if (m == null) m = new Mappings("", "mcp");
                Map<String, String> meth = new HashMap<>(), fld = new HashMap<>();
                try (ZipFile zf = new ZipFile(zip.toFile())) {
                    readCsv(zf, "methods.csv", meth);
                    readCsv(zf, "fields.csv", fld);
                }
                meth.forEach(m.methods::putIfAbsent);
                fld.forEach(m.fields::putIfAbsent);
                label.append(label.length() > 3 ? " + " : " ").append(channel).append('_').append(ver);
            } catch (IOException e) {
                failed = e;
                Out.warn("MCP " + channel + " alınamadı: " + e.getMessage());
            }
        }
        if (m == null || (m.methods.isEmpty() && m.fields.isEmpty())) throw new IOException("MCP arşivi alınamadı: " + version, failed);
        Mappings out = new Mappings(label.toString(), "mcp");
        out.methods.putAll(m.methods);
        out.fields.putAll(m.fields);
        return out;
    }

    private static void readCsv(ZipFile zf, String name, Map<String, String> into) throws IOException {
        ZipEntry e = zf.getEntry(name);
        if (e == null) return;
        try (InputStream in = zf.getInputStream(e); Reader rd = new InputStreamReader(in, StandardCharsets.UTF_8);
             BufferedReader r = new BufferedReader(rd)) {
            String line = r.readLine(); // header
            while ((line = r.readLine()) != null) {
                String[] p = line.split(",", 3);
                if (p.length >= 2 && !p[0].isEmpty() && !p[1].isEmpty()) into.put(p[0], p[1]);
            }
        }
    }

    private IOException unreachable; // why the list of MCP exports could not be read

    /** Picks the best MCP export of a channel for a Minecraft version (null when none). */
    private String pickMcp(String version, String channel) {
        List<String> versions;
        Path meta = cache.resolve("forge/mcp_" + channel + "-metadata.xml");
        try {
            Http.cached(FORGE_MAVEN + "mcp_" + channel + "/maven-metadata.xml", meta, "MCP listesi", 24 * 3600_000L);
            versions = new ArrayList<>();
            Matcher mm = Pattern.compile("<version>([^<]+)</version>").matcher(Files.readString(meta));
            while (mm.find()) versions.add(mm.group(1));
        } catch (IOException e) {
            unreachable = e;
            return null;
        }
        String best = null;
        long bestScore = -1;
        int[] want = parseVer(version);
        for (String v : versions) {
            int dash = v.indexOf('-');
            if (dash < 0) continue;
            String mc = v.substring(dash + 1);
            int[] have = parseVer(mc);
            int tier;
            if (mc.equals(version)) tier = 3;
            else if (version.startsWith(mc + ".")) tier = 2;
            else if (have[0] == want[0] && have[1] == want[1]) tier = 1;
            else continue;
            long build;
            try { build = Long.parseLong(v.substring(0, dash)); } catch (NumberFormatException e) { continue; }
            long score = tier * 100_000_000_000L + build;
            if (score > bestScore) { bestScore = score; best = v; }
        }
        return best;
    }
}
