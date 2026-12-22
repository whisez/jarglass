package com.jarglass.engine;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Turns the decompiled output into a buildable Gradle project: build.gradle for the detected loader, settings.gradle,
 * gradle.properties with every version and where it was read, and libs/ with the bytecode of everything that was not
 * written as source (skipped bundled libraries, nested jars), so the sources compile against exactly what the original
 * jar shipped. A version that is written nowhere stays empty and the build says so.
 * Texts from the examined jar end up in scripts that Gradle runs: they only get in through {@link #quoted}, {@link #note}
 * or a strict pattern.
 */
final class BuildFiles {
    private BuildFiles() {}

    static final class Lib {
        final String name;
        final Path jar;
        Lib(String name, Path jar) { this.name = name; this.jar = jar; }
    }

    /** Everything the build files are written from; the report shows it too. */
    static final class Project {
        Path root;
        Analyzer.Result analysis;
        ProjectMeta meta;
        String kind;                // java | fabric | forge | legacyforge | neoforge | plugin
        String mapping;             // see DecompileJob.mappingInfo
        int java = 8;               // the Java the classes were compiled for
        int toolchain;              // the Java the game needs, 0 = any
        boolean kotlin;             // sources are .kt
        String mainClass;           // null when there is none among the sources
        final List<Lib> libs = new ArrayList<>();
        final List<Path> nested = new ArrayList<>();   // original nested jars, inside the resources
        final Map<Integer, String> versioned = new TreeMap<>(); // Java version -> module name or ""
        final Map<String, Integer> skippedLibs = new LinkedHashMap<>();
        final Map<String, ProjectMeta.Known> versions = new LinkedHashMap<>(); // gradle.properties key -> value
        final List<String> notes = new ArrayList<>();
        Dependencies.Result dependencies = new Dependencies.Result();

        /** {@code --release} hides JDK internals the code uses. */
        boolean release() { return dependencies.internal.isEmpty(); }
        List<String> unknownVersions() {
            List<String> l = new ArrayList<>();
            for (Map.Entry<String, ProjectMeta.Known> e : versions.entrySet()) if (!e.getValue().known()) l.add(e.getKey());
            return l;
        }
        boolean needsGame() { return !kind.equals("java") && !kind.equals("plugin"); }
    }

    /** Finds the newest version in a Maven metadata file that satisfies a test, or null; the tests replace it. */
    interface Repository { String newest(String url, java.util.function.Predicate<String> accept); }
    static Repository repository = BuildFiles::newest;

    // ------------------------------------------------------------------ text from the jar

    /** A Groovy string literal: single quotes, no interpolation. */
    static String quoted(String s) {
        StringBuilder sb = new StringBuilder("'");
        for (int i = 0; i < Math.min(s.length(), 2000); i++) {
            char c = s.charAt(i);
            if (c == '\'' || c == '\\') sb.append('\\').append(c);
            else if (c < 32 || c == 127 || Character.getType(c) == Character.FORMAT || c == 0x2028 || c == 0x2029 || c == 0x85) sb.append(' ');
            else sb.append(c);
        }
        return sb.append('\'').toString();
    }

    /** Text for the rest of a comment line. A backslash could start a unicode escape, which Groovy reads even there. */
    static String note(String s) {
        String t = ReportFiles.visible(s).replace('\\', '/');
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }

    private static final Pattern CLASS_NAME = Pattern.compile("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*(\\.[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*)*");

    // ------------------------------------------------------------------ collecting

    /** Writes a jar with the classes of the given top-level groups from a (remapped) jar. */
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

    /** Collects libs/, resources that belong to the build and the versions; nothing is written as text yet. */
    static Project collect(Path root, List<DecompileJob.Unit> units, String mcUsed, String mapping, DecompileJob.Config cfg) throws IOException {
        DecompileJob.Unit main = units.get(0);
        Project p = new Project();
        p.root = root;
        p.analysis = main.analysis;
        p.mapping = mapping == null ? "" : mapping;
        p.meta = ProjectMeta.read(main.jar, main.analysis, mcUsed, cfg.mcVersion);
        p.kind = kind(main.analysis);
        p.kotlin = cfg.kotlin && units.stream().anyMatch(u -> u.saved.values().stream().anyMatch(f -> f.toString().endsWith(".kt")));
        main.skippedLibs.forEach((k, v) -> p.skippedLibs.merge(k, v, Integer::sum));
        if (!main.skipGroups.isEmpty()) {
            Path lj = root.resolve("libs/bundled-libraries.jar");
            int n = writeLibraryJar(main.remappedJar, main.skipGroups, lj);
            if (n > 0) p.libs.add(new Lib("atlanan gömülü kütüphaneler, " + n + " sınıf", lj));
        }
        int classes = main.analysis.classes, major = main.analysis.javaMajor;
        for (DecompileJob.Unit u : units) {
            if (u == main || u.archivePath == null) continue;
            if (u.archivePath.startsWith("META-INF/versions/")) {
                p.versioned.put(Integer.parseInt(u.archivePath.substring(18)), moduleName(u.srcDir));
                continue;
            }
            if (u.remappedJar == null) continue;
            if (classes == 0) major = Math.max(major, u.analysis.javaMajor); // all the code is in nested jars
            if (u.classes == 0) continue;
            Path lj = root.resolve("libs").resolve(unique(p.libs, u.label)); // two folders may hold the same name
            Files.createDirectories(lj.getParent());
            Files.copy(u.remappedJar, lj, StandardCopyOption.REPLACE_EXISTING);
            p.libs.add(new Lib("iç içe JAR " + u.label + " (kaynağı nested/ altında)", lj));
        }
        // the archive keeps its nested jars where the loader looks for them; libs/ is only what the sources compile against
        SafePaths res = new SafePaths(root.resolve("src/main/resources"));
        for (Map.Entry<String, byte[]> e : main.jar.entries.entrySet()) {
            if (!JarContents.isNestedJar(e.getKey())) continue;
            Path to = res.resolve(e.getKey());
            Files.createDirectories(to.getParent());
            Files.write(to, e.getValue());
            p.nested.add(to);
            if (!cfg.nested) p.libs.add(new Lib("iç içe JAR (çözülmedi)", to));
        }
        p.java = Math.max(1, major - 44);
        if (major == 0) p.java = 0;
        String mc = p.meta.minecraft.value();
        if (p.needsGame() && mc != null) p.toolchain = gameJava(mc);
        if (p.java == 0) p.java = p.toolchain > 0 ? p.toolchain : 8;
        else if (p.java < 8) { p.notes.add("Sınıflar Java " + p.java + " için derlenmiş; güncel javac en düşük 8 üretebildiği için proje Java 8 olarak ayarlandı"); p.java = 8; }
        if (p.toolchain > 0) p.toolchain = Math.max(p.toolchain, p.java);
        String mc0 = main.analysis.mainClass;
        if (mc0 != null && CLASS_NAME.matcher(mc0).matches() && main.saved.containsKey(mc0.replace('.', '/'))) p.mainClass = mc0;
        try {
            if (main.remappedJar != null)
                p.dependencies = Dependencies.find(main.remappedJar, main.skipGroups, p.libs.stream().map(l -> l.jar).toList(), main.jar, main.analysis, p.kind.equals("java") ? "java" : main.analysis.loader);
        } catch (IOException | RuntimeException e) {
            p.notes.add("Bağımlılıklar aranamadı: " + e.getMessage());
        }
        versions(p);
        return p;
    }

    private static String unique(List<Lib> taken, String label) {
        String base = SafePaths.segment(label.replaceAll("(?i)\\.(jar|litemod)$", "")).replaceAll("[^A-Za-z0-9_.+-]", "_"), name = base + ".jar";
        for (int n = 2; ; n++) {
            String t = name;
            if (taken.stream().noneMatch(l -> l.jar.getFileName().toString().equalsIgnoreCase(t))) return name;
            name = base + "_" + n + ".jar";
        }
    }

    private static String moduleName(Path src) {
        try {
            Matcher m = Pattern.compile("\\bmodule\\s+([\\w.]+)\\s*\\{").matcher(Files.readString(src.resolve("module-info.java")));
            return m.find() ? m.group(1) : "";
        } catch (IOException none) {
            return "";
        }
    }

    static String kind(Analyzer.Result a) {
        return switch (a.loader == null ? "java" : a.loader) {
            case "fabric", "quilt" -> "fabric";
            case "forge" -> "forge";
            case "neoforge" -> "neoforge";
            case "legacyforge" -> "legacyforge";
            case "minecraft" -> a.namespace.equals("srg") ? "forge" : a.namespace.equals("mcp") ? "legacyforge" : "fabric"; // a mixin jar without metadata: its names tell
            case "paper", "bukkit", "bungee", "velocity" -> "plugin";
            default -> "java";
        };
    }

    /** The Java that Minecraft itself was compiled for. */
    static int gameJava(String mc) {
        int[] v = MappingProvider.parseVer(mc);
        if (v[0] >= 26) return 25;
        if (MappingProvider.compareVer(mc, "1.20.5") >= 0) return 21;
        if (MappingProvider.compareVer(mc, "1.18") >= 0) return 17;
        return MappingProvider.compareVer(mc, "1.17") >= 0 ? 16 : 8;
    }

    private static final String FABRIC = "https://maven.fabricmc.net/net/fabricmc/", FORGE = "https://maven.minecraftforge.net/net/minecraftforge/forge/maven-metadata.xml",
            NEO = "https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml";

    /** Fills {@link Project#versions}. What the jar does not say is looked up in the loader's own repository, and marked so. */
    private static void versions(Project p) {
        ProjectMeta m = p.meta;
        String mc = m.minecraft.value();
        if (p.needsGame()) p.versions.put("minecraft_version", m.minecraft);
        switch (p.kind) {
            case "fabric" -> {
                boolean api = m.fabricApi.known() || m.asksFabricApi || p.dependencies.fabricApi;
                p.versions.put("loader_version", orNewest(m.fabricLoader, FABRIC + "fabric-loader/maven-metadata.xml", BuildFiles::plain));
                p.versions.put("loom_version", orNewest(m.loom, FABRIC + "fabric-loom/maven-metadata.xml", BuildFiles::plain));
                if (api) p.versions.put("fabric_api_version", mc == null ? m.fabricApi
                        : orNewest(m.fabricApi, FABRIC + "fabric-api/fabric-api/maven-metadata.xml", v -> v.endsWith("+" + mc)));
                if (p.mapping.startsWith("Yarn ")) {
                    String y = p.mapping.substring(5).split(" ")[0];
                    p.versions.put("yarn_version", ProjectMeta.isVersion(y) ? new ProjectMeta.Known(y, "isimler bu eşlemeyle çözüldü") : ProjectMeta.Known.none("eşleme sürümü okunamadı"));
                }
            }
            case "forge", "legacyforge" -> {
                String major = firstNumber(m.forge.from());
                p.versions.put("forge_version", mc == null || m.forge.known() ? m.forge
                        : strip(orNewest(m.forge, FORGE, v -> v.startsWith(mc + "-" + (major == null ? "" : major + "."))), mc + "-"));
            }
            case "neoforge" -> {
                int[] v = MappingProvider.parseVer(mc);
                String line = mc == null ? null : v[0] == 1 ? v[1] + "." + v[2] + "." : v[0] + "." + v[1] + "." + v[2] + ".";
                p.versions.put("neoforge_version", line == null || m.neoforge.known() ? m.neoforge : orNewest(m.neoforge, NEO, x -> x.startsWith(line) && plain(x)));
            }
            default -> {}
        }
    }

    private static boolean plain(String v) { return v.indexOf('-') < 0 && v.indexOf('+') < 0; }

    private static String firstNumber(String from) {
        Matcher n = Pattern.compile("[\\[(>= ](\\d+)").matcher(from == null ? "" : from);
        return n.find() ? n.group(1) : null;
    }

    private static ProjectMeta.Known strip(ProjectMeta.Known k, String prefix) {
        return k.known() && k.value().startsWith(prefix) ? new ProjectMeta.Known(k.value().substring(prefix.length()), k.from()) : k;
    }

    private static ProjectMeta.Known orNewest(ProjectMeta.Known k, String url, java.util.function.Predicate<String> accept) {
        if (k.known()) return k;
        String v = repository.newest(url, accept);
        return ProjectMeta.isVersion(v) ? new ProjectMeta.Known(v, k.from() + "; depodaki en yeni uygun sürüm yazıldı") : k;
    }

    // ------------------------------------------------------------------ writing

    static void write(Project p) throws IOException {
        Files.writeString(p.root.resolve("build.gradle"), script(p), StandardCharsets.UTF_8);
        Files.writeString(p.root.resolve("settings.gradle"), settings(p), StandardCharsets.UTF_8);
        Files.writeString(p.root.resolve("gradle.properties"), properties(p), StandardCharsets.UTF_8);
        Path wrapper = p.root.resolve("gradle/wrapper/gradle-wrapper.properties");
        Files.createDirectories(wrapper.getParent());
        Files.writeString(wrapper, "# IDE'ler bu sürümü kullanır. Komut satırı için: gradle wrapper (gradlew dosyalarını üretir)\n"
                + "distributionBase=GRADLE_USER_HOME\ndistributionPath=wrapper/dists\n"
                + "distributionUrl=https\\://services.gradle.org/distributions/gradle-" + gradle(p) + "-bin.zip\n"
                + "zipStoreBase=GRADLE_USER_HOME\nzipStorePath=wrapper/dists\n", StandardCharsets.UTF_8);
    }

    /** What the original build used, else a version the plugins of this kind run on: ForgeGradle 6 stops at Gradle 8. */
    static String gradle(Project p) {
        String said = p.meta.gradle.value();
        if (said != null && said.matches("\\d+\\.\\d+(\\.\\d+)?")) return said;
        return p.kind.equals("forge") || p.kind.equals("legacyforge") ? "8.14.3" : "9.9.3";
    }

    private static String projectName(Project p) {
        String n = p.analysis.modId != null ? p.analysis.modId : p.analysis.file != null ? p.analysis.file.replaceAll("(?i)\\.(jar|zip|litemod)$", "") : "proje";
        n = n.replaceAll("[^A-Za-z0-9_.-]", "-").replaceAll("^[.]+|[.]+$", "");
        return n.isEmpty() ? "proje" : n;
    }

    static String settings(Project p) {
        String repo = switch (p.kind) {
            case "fabric" -> "https://maven.fabricmc.net/";
            case "forge", "legacyforge" -> "https://maven.minecraftforge.net/";
            case "neoforge" -> "https://maven.neoforged.net/releases";
            default -> null;
        };
        StringBuilder s = new StringBuilder();
        if (repo != null) {
            s.append("pluginManagement {\n    repositories {\n        maven { url = '").append(repo).append("' }\n");
            if (mixinGradle(p)) s.append("        maven { url = 'https://repo.spongepowered.org/repository/maven-public/' }\n");
            s.append("        mavenCentral()\n        gradlePluginPortal()\n    }\n}\n\n");
        }
        return s.append("rootProject.name = ").append(quoted(projectName(p))).append('\n').toString();
    }

    static String properties(Project p) {
        StringBuilder s = new StringBuilder("org.gradle.jvmargs=-Xmx3G\norg.gradle.parallel=true\n");
        if (!p.versions.isEmpty()) s.append("\n# Sürümler ve nereden okundukları. Boş olan BİLİNMİYOR: tahmin yazılmadı, elle doldurun.\n");
        for (Map.Entry<String, ProjectMeta.Known> e : p.versions.entrySet())
            s.append("# ").append(e.getValue().known() ? "" : "BİLİNMİYOR — ").append(note(e.getValue().from())).append('\n')
                    .append(e.getKey()).append('=').append(e.getValue().known() ? e.getValue().value() : "").append('\n');
        return s.toString();
    }

    private static boolean mixinGradle(Project p) { return p.kind.equals("forge") && p.analysis.namespace.equals("srg") && !p.analysis.mixinConfigs.isEmpty(); }

    static String script(Project p) {
        StringBuilder g = new StringBuilder();
        g.append("// JarGlass üretti. Derlemek için: gradle build   (Java ").append(Math.max(p.java, p.toolchain)).append(" ya da yenisi)\n")
                .append("// Kaynaklar bytecode'dan geri çevrildi; derleyicinin takıldığı yerler rapor.html ve DECOMPILE_REPORT.md içinde.\n");
        if (p.needsGame()) g.append("// Sürümler gradle.properties dosyasında, her birinin yanında nereden okunduğu yazıyor.\n");
        for (String n : p.notes) g.append("// ").append(note(n)).append('\n');
        g.append('\n');
        String mc = p.meta.minecraft.value();
        boolean unobfuscated = mc != null && MappingProvider.parseVer(mc)[0] >= 26; // no mappings and no remapping from 26.1 on
        boolean oldNeo = p.kind.equals("neoforge") && "1.20.1".equals(mc);
        g.append("plugins {\n");
        switch (p.kind) {
            case "fabric" -> g.append("    id '").append(unobfuscated ? "net.fabricmc.fabric-loom" : "fabric-loom").append("' version \"${loom_version}\"\n");
            case "forge", "legacyforge" -> {
                g.append("    id 'net.minecraftforge.gradle' version '[6.0.24,6.2)'\n");
                if (mixinGradle(p)) g.append("    id 'org.spongepowered.mixin' version '0.7.+'\n");
            }
            case "neoforge" -> g.append("    id 'net.neoforged.moddev").append(oldNeo ? ".legacyforge" : "").append("' version '2.0.+'\n");
            default -> g.append("    id 'java'\n").append(p.mainClass != null ? "    id 'application'\n" : "");
        }
        if (p.kotlin) g.append("    id 'org.jetbrains.kotlin.jvm' version '").append(p.dependencies.kotlin != null ? p.dependencies.kotlin + "'" : "SÜRÜM' // BİLİNMİYOR: Kotlin sürümünü yazın").append('\n');
        g.append("}\n\n");
        List<String> empty = p.unknownVersions();
        if (!empty.isEmpty())
            g.append("// Şu sürümler jar'da yazmıyor: ").append(String.join(", ", empty)).append('\n');
        if (p.needsGame()) {
            g.append("def eksik = [").append(p.versions.keySet().stream().map(k -> "'" + k + "'").collect(Collectors.joining(", "))).append("].findAll { !findProperty(it)?.toString()?.trim() }\n")
                    .append("if (eksik) throw new GradleException(\"gradle.properties içinde sürümü yazılmamış: ${eksik.join(', ')}. Bu bilgi jar'da yok, elle doldurun.\")\n\n");
        }
        g.append("group = ").append(quoted(p.analysis.modId != null ? p.analysis.modId.replaceAll("[^A-Za-z0-9_.]", "") : "decompiled")).append('\n');
        String v = p.analysis.modVersion;
        boolean fits = v != null && v.matches("[A-Za-z0-9][A-Za-z0-9_.+ -]{0,80}");
        g.append("version = ").append(quoted(fits ? v : "0.0.0")).append(fits ? "" : v == null ? " // jar'da sürüm yazmıyor" : " // jar'daki sürüm dosya adında kullanılamıyor: " + note(v)).append("\n\n");

        java(g, p);
        switch (p.kind) {
            case "fabric" -> { if (p.meta.accessWidener != null) g.append("loom {\n    accessWidenerPath = file(").append(quoted("src/main/resources/" + p.meta.accessWidener)).append(")\n}\n\n"); }
            case "forge", "legacyforge" -> minecraftBlock(g, p);
            case "neoforge" -> {
                g.append(oldNeo ? "legacyForge {\n    enable {\n        neoForgeVersion = \"${minecraft_version}-${neoforge_version}\"\n    }\n}\n\n" : "neoForge {\n    version = neoforge_version\n}\n\n");
                if (!p.meta.accessTransformers.isEmpty()) g.append("// META-INF/accesstransformer.cfg eklenti tarafından kendiliğinden kullanılır\n\n");
            }
            default -> { if (p.mainClass != null) g.append("application {\n    mainClass = ").append(quoted(p.mainClass)).append("\n}\n\n"); }
        }
        repositories(g, p);
        dependencies(g, p, unobfuscated);
        packaging(g, p);
        return g.toString();
    }

    private static void java(StringBuilder g, Project p) {
        if (p.toolchain > 0) g.append("java {\n    toolchain.languageVersion = JavaLanguageVersion.of(").append(p.toolchain).append(") // Minecraft bu Java ile derlenmiş\n}\n\n");
        if (!p.release()) g.append("// Kod JDK'nın iç sınıflarını kullanıyor (").append(note(String.join(", ", p.dependencies.internal))).append("); --release bunları gizler, onun yerine kaynak/hedef sürümü veriliyor\n")
                .append("java {\n    sourceCompatibility = JavaVersion.toVersion(").append(p.java).append(")\n    targetCompatibility = JavaVersion.toVersion(").append(p.java).append(")\n}\n\n");
        g.append("tasks.withType(JavaCompile).configureEach {\n    options.encoding = 'UTF-8'\n");
        if (p.release()) g.append(p.versioned.isEmpty() ? "" : "}\ntasks.named('compileJava') {\n").append("    options.release = ").append(p.java).append(" // jar'daki sınıfların Java sürümü\n");
        g.append("}\n\n");
        for (Map.Entry<Integer, String> e : p.versioned.entrySet()) {
            int n = e.getKey();
            String set = "java" + n, task = "compileJava" + n + "Java";
            g.append("// Çok sürümlü jar: Java ").append(n).append(" ve sonrası için ayrı sınıflar\n")
                    .append("sourceSets {\n    ").append(set).append(" {\n        java.srcDirs = ['src/main/java").append(n).append("']\n        resources.srcDirs = []\n")
                    .append("        compileClasspath += sourceSets.main.output + sourceSets.main.compileClasspath\n    }\n}\n")
                    .append("tasks.named('").append(task).append("') {\n    options.release = ").append(n).append('\n');
            if (!e.getValue().isEmpty())
                g.append("    // module-info ana sınıflarla tek modül olarak derlenir\n    modularity.inferModulePath = false\n    def classes = sourceSets.main.output\n    def libraries = sourceSets.main.compileClasspath\n")
                        .append("    options.compilerArgumentProviders.add({ ['--patch-module', '").append(e.getValue()).append("=' + classes.asPath, '--module-path', libraries.asPath] } as CommandLineArgumentProvider)\n");
            g.append("}\n\n");
        }
    }

    private static final Pattern MCP = Pattern.compile("(stable|snapshot(?:_nodoc)?)_(\\d+)-([\\d.]+)");

    private static void minecraftBlock(StringBuilder g, Project p) {
        g.append("minecraft {\n");
        Matcher mcp = MCP.matcher(p.mapping);
        if (mcp.find()) g.append("    mappings channel: '").append(mcp.group(1)).append("', version: '").append(mcp.group(2)).append('-').append(mcp.group(3)).append("'\n");
        else g.append("    mappings channel: 'official', version: minecraft_version\n");
        for (String at : p.meta.accessTransformers) g.append("    accessTransformer = file(").append(quoted("src/main/resources/" + at)).append(")\n");
        g.append("}\n");
        String mc = p.meta.minecraft.value();
        if (mc != null && MappingProvider.compareVer(mc, "1.12.2") < 0) g.append("// ForgeGradle 6 en eski 1.12.2'yi destekler; ").append(note(mc)).append(" için o dönemin ForgeGradle sürümü gerekir\n");
        if (p.analysis.namespace.equals("srg") || p.kind.equals("legacyforge")) g.append("tasks.named('jar') { finalizedBy 'reobfJar' } // oyun içinde SRG isimleri kullanılır\n");
        g.append('\n');
        if (mixinGradle(p)) {
            g.append("mixin {\n");
            for (String r : p.meta.refmaps) g.append("    add sourceSets.main, ").append(quoted(r)).append('\n');
            for (String c : p.analysis.mixinConfigs) g.append("    config ").append(quoted(c)).append('\n');
            g.append("}\n\n");
        }
    }

    private static void repositories(StringBuilder g, Project p) {
        g.append("repositories {\n");
        switch (p.kind) {
            case "fabric" -> { if (!p.meta.mods.isEmpty()) g.append("    maven { url = 'https://api.modrinth.com/maven' }\n"); }
            case "plugin" -> g.append(p.analysis.loader.equals("bungee") ? "    maven { url = 'https://oss.sonatype.org/content/repositories/snapshots' }\n" : "    maven { url = 'https://repo.papermc.io/repository/maven-public/' }\n");
            default -> {}
        }
        g.append("    mavenCentral()\n}\n\n");
    }

    private static void dependencies(StringBuilder g, Project p, boolean unobfuscated) {
        g.append("dependencies {\n");
        String mod = unobfuscated ? "implementation" : "modImplementation";
        switch (p.kind) {
            case "fabric" -> {
                g.append("    minecraft \"com.mojang:minecraft:${minecraft_version}\"\n");
                if (unobfuscated) g.append("    // bu sürümden itibaren Minecraft karartılmadan yayımlanıyor, eşleme gerekmez\n");
                else if (p.versions.containsKey("yarn_version")) g.append("    mappings \"net.fabricmc:yarn:${yarn_version}:v2\"\n");
                else if (p.mapping.startsWith("Mojang") || p.analysis.namespace.equals("named") || p.analysis.namespace.equals("none")) g.append("    mappings loom.officialMojangMappings()\n");
                else g.append("    mappings loom.layered { } // isimler çözülemedi: kaynaklar ara isimlerle (class_123) yazıldı\n");
                g.append("    ").append(mod).append(" \"net.fabricmc:fabric-loader:${loader_version}\"\n");
                if (p.versions.containsKey("fabric_api_version")) g.append("    ").append(mod).append(" \"net.fabricmc.fabric-api:fabric-api:${fabric_api_version}\"\n");
            }
            case "forge", "legacyforge" -> {
                g.append("    minecraft \"net.minecraftforge:forge:${minecraft_version}-${forge_version}\"\n");
                if (mixinGradle(p)) g.append("    annotationProcessor 'org.spongepowered:mixin:0.8.5:processor'\n");
            }
            case "plugin" -> plugin(g, p);
            default -> {}
        }
        for (Lib l : p.libs) g.append(p.kind.equals("fabric") && p.nested.contains(l.jar) ? "    modImplementation files(" : "    implementation files(").append(quoted(p.root.relativize(l.jar).toString().replace('\\', '/'))).append(") // ").append(note(l.name)).append('\n');
        List<String> open = new ArrayList<>();
        for (Dependencies.Library l : p.dependencies.libraries) {
            String use = l.classes() > 0 ? l.classes() + " sınıf kullanıyor; " : "";
            if (l.version() != null) g.append("    ").append(l.scope()).append(" '").append(l.coordinates()).append(':').append(l.version()).append("' // ").append(use).append(l.from()).append('\n');
            else open.add("    // " + l.scope() + " '" + l.coordinates() + ":SÜRÜM' // " + use + l.from());
        }
        if (!open.isEmpty()) {
            g.append("\n    // SÜRÜMÜ BİLİNMEYENLER: kod bunları istiyor, sürümü jar'da yazmıyor. Sürümü yazıp satırı açın:\n");
            for (String s : open) g.append(s).append('\n');
        }
        if (!p.dependencies.unknownPackages.isEmpty()) {
            g.append("\n    // KİTAPLIĞI BULUNAMAYANLAR: kod bu paketleri kullanıyor, jar'da ve bilinen kitaplıklarda yok:\n");
            p.dependencies.unknownPackages.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(20)
                    .forEach(e -> g.append("    //   ").append(note(e.getKey())).append(" (").append(e.getValue()).append(" sınıf)\n"));
            if (p.dependencies.unknownPackages.size() > 20) g.append("    //   … ve ").append(p.dependencies.unknownPackages.size() - 20).append(" paket daha\n");
        }
        if (!p.meta.mods.isEmpty()) {
            g.append("\n    // Modun istediği başka modlar (mod dosyasında yazan aralıkla). Kod bunları kullanıyorsa sürümünü seçip ekleyin:\n");
            for (ProjectMeta.ModDependency d : p.meta.mods.subList(0, Math.min(40, p.meta.mods.size())))
                g.append("    //   ").append(note(d.id())).append(' ').append(note(d.range())).append(d.required() ? "" : " (isteğe bağlı)").append('\n');
        }
        if (!p.skippedLibs.isEmpty()) {
            g.append("\n    // bundled-libraries.jar içindekiler (kaynağı yazılmayan kütüphaneler):\n");
            for (Map.Entry<String, Integer> e : p.skippedLibs.entrySet()) g.append("    //   ").append(note(e.getKey())).append(" — ").append(e.getValue()).append(" sınıf\n");
        }
        g.append("}\n\n");
    }

    private static void plugin(StringBuilder g, Project p) {
        String api = p.analysis.mcVersionRaw;
        switch (p.analysis.loader) {
            case "paper", "bukkit" -> {
                boolean full = api != null && api.matches("\\d+\\.\\d+(\\.\\d+)?") && MappingProvider.compareVer(api, "1.17") >= 0 && MappingProvider.parseVer(api)[0] == 1;
                g.append(full ? "    compileOnly 'io.papermc.paper:paper-api:" + api + "-R0.1-SNAPSHOT' // plugin.yml: api-version (kabul edilen en düşük sürüm)\n"
                        : "    // SÜRÜM BİLİNMİYOR (plugin.yml: api-version " + note(String.valueOf(api)) + "):\n    // compileOnly 'io.papermc.paper:paper-api:SÜRÜM-R0.1-SNAPSHOT'\n");
            }
            case "bungee" -> g.append("    // SÜRÜM BİLİNMİYOR, bungee.yml yazmıyor:\n    // compileOnly 'net.md-5:bungeecord-api:SÜRÜM'\n");
            default -> g.append("    // SÜRÜM BİLİNMİYOR, velocity-plugin.json yazmıyor:\n    // compileOnly 'com.velocitypowered:velocity-api:SÜRÜM'\n");
        }
    }

    private static void packaging(StringBuilder g, Project p) {
        g.append("processResources {\n    // eski imza yeni derlenen sınıflara uymaz\n    exclude 'META-INF/*.SF', 'META-INF/*.RSA', 'META-INF/*.DSA', 'META-INF/*.EC'\n");
        if (!p.meta.refmaps.isEmpty())
            g.append("    // refmap derleme sırasında yeniden üretilir\n    exclude ").append(p.meta.refmaps.stream().map(BuildFiles::quoted).collect(Collectors.joining(", "))).append('\n');
        g.append("}\n");
        Map<String, String> attributes = new LinkedHashMap<>(p.meta.manifest);
        if (!p.versioned.isEmpty()) attributes.put("Multi-Release", "true");
        if (attributes.isEmpty() && p.versioned.isEmpty()) return;
        g.append("\ntasks.named('jar') {\n");
        for (int n : p.versioned.keySet()) g.append("    into('META-INF/versions/").append(n).append("') { from sourceSets.java").append(n).append(".output }\n");
        if (!attributes.isEmpty()) {
            g.append("    manifest {\n        // özgün MANIFEST.MF'nin çalışmayı etkileyen satırları\n");
            for (Map.Entry<String, String> e : attributes.entrySet()) g.append("        attributes(").append(quoted(e.getKey())).append(": ").append(quoted(e.getValue())).append(")\n");
            g.append("    }\n");
        }
        g.append("}\n");
    }

    // ------------------------------------------------------------------ versions

    private static final Map<String, List<String>> META_CACHE = new HashMap<>();

    /** Newest version in a Maven metadata file that satisfies the test; null offline. */
    static synchronized String newest(String url, java.util.function.Predicate<String> accept) {
        List<String> versions = META_CACHE.get(url);
        if (versions == null) {
            versions = new ArrayList<>();
            try {
                Matcher m = Pattern.compile("<version>([^<]+)</version>").matcher(Http.getString(url));
                while (m.find()) versions.add(m.group(1));
            } catch (Exception ignored) {}
            META_CACHE.put(url, versions);
        }
        String best = null;
        for (String v : versions) if (accept.test(v) && (best == null || compareVersions(v, best) > 0)) best = v;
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

    /** "group:artifact" -> version from META-INF/maven/.../pom.properties entries bundled in the jar. */
    static Map<String, String> pomVersions(JarContents jar) {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
            if (!e.getKey().startsWith("META-INF/maven/") || !e.getKey().endsWith("pom.properties")) continue;
            Properties p = new Properties();
            try { p.load(new java.io.ByteArrayInputStream(e.getValue())); } catch (IOException | IllegalArgumentException ignored) { continue; }
            if (p.getProperty("groupId") != null) out.put(p.getProperty("groupId") + ":" + p.getProperty("artifactId"), p.getProperty("version"));
        }
        return out;
    }
}
