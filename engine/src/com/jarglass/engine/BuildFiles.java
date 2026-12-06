package com.jarglass.engine;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Turns the decompiled output into a buildable Gradle project: build.gradle for the detected loader,
 * settings.gradle, gradle.properties and libs/ with the bytecode of everything that was not written as source
 * (skipped bundled libraries, nested jars), so the sources compile against exactly what the original jar shipped.
 */
final class BuildFiles {
    private BuildFiles() {}

    static final class Lib {
        final String name;
        final Path jar;
        Lib(String name, Path jar) { this.name = name; this.jar = jar; }
    }

    /** Writes libs/bundled-libraries.jar with the classes of the given top-level groups from a (remapped) jar. */
    static int writeLibraryJar(Path remappedJar, Set<String> groups, Path target) throws IOException {
        if (groups.isEmpty()) return 0;
        Files.createDirectories(target.getParent());
        int n = 0;
        try (ZipFile zf = new ZipFile(remappedJar.toFile()); OutputStream os = Files.newOutputStream(target);
             ZipOutputStream z = new ZipOutputStream(os)) {
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) continue;
                String cls = e.getName().substring(0, e.getName().length() - 6);
                if (!groups.contains(DecompileJob.groupOf(cls))) continue;
                z.putNextEntry(new ZipEntry(e.getName()));
                zf.getInputStream(e).transferTo(z);
                z.closeEntry();
                n++;
            }
        }
        return n;
    }

    /** Maven coordinates of libraries that projects usually pull from a repository instead of a jar file. */
    private static final Map<String, String> COORDS = Map.ofEntries(
            Map.entry("ViaVersion", "com.viaversion:viaversion-common"), Map.entry("JJWT", "io.jsonwebtoken:jjwt-api"),
            Map.entry("JTS", "org.locationtech.jts:jts-core"), Map.entry("Cloth Config", "me.shedaniel.cloth:cloth-config-fabric"),
            Map.entry("YACL", "dev.isxander:yet-another-config-lib"), Map.entry("Mod Menu", "com.terraformersmc:modmenu"),
            Map.entry("Fabric API / Loader", "net.fabricmc.fabric-api:fabric-api"), Map.entry("MixinExtras", "io.github.llamalad7:mixinextras-fabric"),
            Map.entry("Kotlin", "org.jetbrains.kotlin:kotlin-stdlib"), Map.entry("MessagePack", "org.msgpack:msgpack-core"),
            Map.entry("Simple Voice Chat", "de.maxhenkel.voicechat:voicechat-api"), Map.entry("Sodium / Lithium", "maven.modrinth:sodium"),
            Map.entry("Iris", "maven.modrinth:iris"), Map.entry("BouncyCastle", "org.bouncycastle:bcprov-jdk18on"),
            Map.entry("Jackson", "com.fasterxml.jackson.core:jackson-databind"), Map.entry("OkHttp", "com.squareup.okhttp3:okhttp"));

    static void write(Path root, Analyzer.Result a, String mcVersion, String mappingInfo, Map<String, Integer> skippedLibs,
                      List<Lib> libs, Map<String, String> pomVersions) throws IOException {
        String name = a.modId != null ? a.modId.replaceAll("[^A-Za-z0-9_.-]", "-") : root.getFileName().toString();
        int java = Math.max(8, parseJava(a.javaVersion));
        String loader = a.loader == null ? "java" : a.loader;
        StringBuilder g = new StringBuilder();
        g.append("// JarGlass tarafından üretildi. Kaynak kod decompile edildiği için derleme ilk seferde küçük düzeltmeler isteyebilir;\n")
                .append("// DECOMPILE_REPORT.md içindeki uyarılara bakın.\n\n");
        boolean yarn = mappingInfo != null && mappingInfo.startsWith("Yarn");
        String yarnVersion = yarn ? mappingInfo.substring(5).split(" ")[0] : null;
        FabricMeta fm = loader.equals("fabric") || loader.equals("quilt") || loader.equals("minecraft") ? FabricMeta.read(root) : null;
        switch (loader) {
            case "fabric", "quilt", "minecraft" -> {
                String mc = mcVersion != null ? mcVersion : "1.21.1";
                String loom = latestRelease("https://maven.fabricmc.net/net/fabricmc/fabric-loom/maven-metadata.xml", null);
                g.append("plugins {\n    id 'fabric-loom' version '").append(loom != null ? loom + "'" : "1.11-SNAPSHOT' // Minecraft sürümüne uygun Loom sürümünü seçin")
                        .append("\n}\n\n");
                header(g, a, java);
                if (fm.accessWidener != null)
                    g.append("loom {\n    accessWidenerPath = file('src/main/resources/").append(fm.accessWidener).append("')\n}\n\n");
                g.append("repositories {\n    maven { url = 'https://maven.fabricmc.net/' }\n    maven { url = 'https://api.modrinth.com/maven' }\n    mavenCentral()\n}\n\n");
                g.append("dependencies {\n");
                g.append("    minecraft 'com.mojang:minecraft:").append(mc).append("'\n");
                g.append(yarn ? "    mappings 'net.fabricmc:yarn:" + yarnVersion + ":v2'\n" : "    mappings loom.officialMojangMappings()\n");
                g.append("    modImplementation 'net.fabricmc:fabric-loader:").append(loaderVersion(fm)).append("'");
                if (fm.loaderRange != null) g.append(" // fabric.mod.json: \"fabricloader\": \"").append(fm.loaderRange).append('"');
                g.append('\n');
                if (fm.fabricApi != null) {
                    String v = fabricApiVersion(fm.fabricApi, mc);
                    g.append("    modImplementation 'net.fabricmc.fabric-api:fabric-api:").append(v != null ? v : "<" + mc + " için Fabric API sürümü>")
                            .append("' // fabric.mod.json: \"fabric-api\": \"").append(fm.fabricApi).append('"')
                            .append(v == null ? " — https://fabricmc.net/develop/ adresinden sürümü yazın" : "").append('\n');
                }
            }
            case "neoforge" -> {
                g.append("plugins {\n    id 'net.neoforged.moddev' version '2.0.+'\n}\n\n");
                header(g, a, java);
                g.append("neoForge {\n    version = '21.1.+' // modun hedeflediği NeoForge sürümünü yazın (Minecraft ")
                        .append(mcVersion).append(")\n}\n\n");
                g.append("repositories {\n    mavenCentral()\n}\n\ndependencies {\n");
            }
            case "forge" -> {
                g.append("plugins {\n    id 'net.minecraftforge.gradle' version '[6.0,6.2)'\n}\n\n");
                header(g, a, java);
                g.append("minecraft {\n    mappings channel: 'official', version: '").append(mcVersion).append("'\n}\n\n");
                g.append("repositories {\n    mavenCentral()\n}\n\ndependencies {\n");
                g.append("    minecraft 'net.minecraftforge:forge:").append(mcVersion).append("-+' // tam Forge sürümünü yazın\n");
            }
            default -> {
                g.append("plugins {\n    id 'java'\n}\n\n");
                header(g, a, java);
                g.append("repositories {\n    mavenCentral()\n}\n\ndependencies {\n");
            }
        }
        for (Lib l : libs) {
            g.append("    implementation files('libs/").append(l.jar.getFileName()).append("') // ").append(l.name).append('\n');
            // Fabric ships nested jars inside the mod jar (Jar-in-Jar), exactly like the original
            if (fm != null && l.name.startsWith("iç içe JAR")) g.append("    include files('libs/").append(l.jar.getFileName()).append("')\n");
        }
        if (!skippedLibs.isEmpty()) {
            g.append("\n    // Jar içinde gömülü olan kütüphaneler (yukarıdaki bundled-libraries.jar hepsini içerir).\n")
                    .append("    // Depodan almak isterseniz jar satırını kaldırıp bunları kullanın:\n");
            for (Map.Entry<String, Integer> e : skippedLibs.entrySet()) {
                String c = COORDS.get(e.getKey());
                String v = c == null ? null : pomVersions.get(c);
                g.append("    // ").append(c != null ? "implementation '" + c + ":" + (v != null ? v : "<sürüm>") + "'" : e.getKey())
                        .append("  — ").append(e.getValue()).append(" sınıf\n");
            }
        }
        g.append("}\n");
        Files.writeString(root.resolve("build.gradle"), g.toString(), StandardCharsets.UTF_8);
        Files.writeString(root.resolve("settings.gradle"),
                (loader.equals("fabric") || loader.equals("quilt") || loader.equals("minecraft")
                        ? "pluginManagement {\n    repositories {\n        maven { url = 'https://maven.fabricmc.net/' }\n        gradlePluginPortal()\n    }\n}\n\n"
                        : loader.equals("forge") ? "pluginManagement {\n    repositories {\n        maven { url = 'https://maven.minecraftforge.net/' }\n        gradlePluginPortal()\n    }\n}\n\n" : "")
                        + "rootProject.name = '" + name + "'\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("gradle.properties"), "org.gradle.jvmargs=-Xmx4G\norg.gradle.parallel=true\n", StandardCharsets.UTF_8);
    }

    private static void header(StringBuilder g, Analyzer.Result a, int java) {
        g.append("version = '").append(a.modVersion != null ? a.modVersion.replace("'", "") : "1.0.0").append("'\n");
        g.append("group = '").append(a.modId != null ? a.modId.replaceAll("[^A-Za-z0-9_.]", "") : "decompiled").append("'\n\n");
        g.append("java {\n    toolchain.languageVersion = JavaLanguageVersion.of(").append(Math.max(java, 8)).append(")\n}\n\n");
        g.append("tasks.withType(JavaCompile).configureEach {\n    options.encoding = 'UTF-8'\n}\n\n");
    }

    /** What fabric.mod.json (or quilt.mod.json) says about the build. */
    static final class FabricMeta {
        String loaderRange, fabricApi, accessWidener;

        static FabricMeta read(Path root) {
            FabricMeta m = new FabricMeta();
            Path res = root.resolve("src/main/resources");
            try {
                Path f = res.resolve("fabric.mod.json");
                if (!Files.exists(f)) return m;
                com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
                if (o.has("accessWidener") && o.get("accessWidener").isJsonPrimitive()) {
                    String aw = o.get("accessWidener").getAsString();
                    Path resolved = res.resolve(aw).normalize();
                    if (resolved.startsWith(res.normalize()) && Files.exists(resolved)) m.accessWidener = aw.replace('\\', '/');
                }
                for (String block : new String[]{"depends", "recommends", "suggests"}) {
                    if (!o.has(block) || !o.get(block).isJsonObject()) continue;
                    com.google.gson.JsonObject d = o.getAsJsonObject(block);
                    if (block.equals("depends") && d.has("fabricloader")) m.loaderRange = range(d.get("fabricloader"));
                    for (String api : new String[]{"fabric-api", "fabric"})
                        if (d.has(api) && m.fabricApi == null && block.equals("depends")) m.fabricApi = range(d.get(api));
                }
            } catch (Exception ignored) {}
            return m;
        }

        private static String range(com.google.gson.JsonElement e) {
            if (e.isJsonPrimitive()) return e.getAsString();
            if (e.isJsonArray() && e.getAsJsonArray().size() > 0) return e.getAsJsonArray().get(0).getAsString();
            return "*";
        }
    }

    /** The loader the mod requires at least (">=0.18.2", "^0.16", "0.15.11"), else a current one. */
    private static String loaderVersion(FabricMeta fm) {
        String min = fm.loaderRange == null ? null : firstVersion(fm.loaderRange);
        String latest = latestRelease("https://maven.fabricmc.net/net/fabricmc/fabric-loader/maven-metadata.xml", null);
        if (min == null) return latest != null ? latest : "0.17.2";
        if (min.split("\\.").length < 3) min = min + ".0".repeat(3 - min.split("\\.").length);
        return min;
    }

    private static String firstVersion(String range) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)*)").matcher(range);
        return m.find() ? m.group(1) : null;
    }

    /** A Fabric API build for this Minecraft version (the newest, or the minimum the mod names). */
    private static String fabricApiVersion(String range, String mc) {
        String wanted = firstVersion(range);
        if (wanted != null && range.contains("+")) return range.replaceAll("^[^0-9]*", "");
        return latestRelease("https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml", "+" + mc);
    }

    private static final Map<String, List<String>> META_CACHE = new HashMap<>();

    /** Newest version in a Maven metadata file (optionally only those ending with {@code suffix}); null offline. */
    static synchronized String latestRelease(String url, String suffix) {
        List<String> versions = META_CACHE.get(url);
        if (versions == null) {
            versions = new ArrayList<>();
            try {
                String xml = Http.getString(url);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("<version>([^<]+)</version>").matcher(xml);
                while (m.find()) versions.add(m.group(1));
            } catch (Exception ignored) {}
            META_CACHE.put(url, versions);
        }
        String best = null;
        for (String v : versions) {
            if (suffix != null ? !v.endsWith(suffix) : v.contains("-") || v.contains("+")) continue; // no snapshots / pre-releases
            if (best == null || compareVersions(v, best) > 0) best = v;
        }
        return best;
    }

    static int compareVersions(String a, String b) {
        String[] x = a.split("[.+-]"), y = b.split("[.+-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int num(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    private static int parseJava(String v) {
        try { return Integer.parseInt(v.startsWith("1.") ? v.substring(2) : v); } catch (Exception e) { return 17; }
    }

    /** "group:artifact" -> version from META-INF/maven/.../pom.properties entries bundled in the jar. */
    static Map<String, String> pomVersions(JarContents jar) {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
            if (!e.getKey().startsWith("META-INF/maven/") || !e.getKey().endsWith("pom.properties")) continue;
            Properties p = new Properties();
            try { p.load(new java.io.ByteArrayInputStream(e.getValue())); } catch (IOException ignored) { continue; }
            if (p.getProperty("groupId") != null) out.put(p.getProperty("groupId") + ":" + p.getProperty("artifactId"), p.getProperty("version"));
        }
        return out;
    }
}
