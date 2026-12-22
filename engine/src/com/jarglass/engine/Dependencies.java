package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Finds the libraries a project needs: classes its code refers to that are neither in the archive nor in the JDK, and
 * what a bundled pom.xml says about them. A version that is written nowhere is reported as unknown, never guessed.
 */
final class Dependencies {
    private Dependencies() {}

    /** One library. {@code version} is null when unknown; {@code scope} is a Gradle configuration. */
    record Library(String coordinates, String version, String scope, String from, int classes) {}

    static final class Result {
        final List<Library> libraries = new ArrayList<>();
        /** Packages nobody is known for -> number of classes that use them. */
        final Map<String, Integer> unknownPackages = new TreeMap<>();
        /** Classes (as written) that refer to something outside the archive and the JDK. */
        final Set<String> users = new TreeSet<>();
        /** JDK-internal packages: {@code --release} hides them. */
        final Set<String> internal = new TreeSet<>();
        /** Highest Kotlin metadata version, or null. */
        String kotlin;
        boolean fabricApi;
    }

    private static final Pattern COORDINATE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,120}");
    private static final Pattern IN_DESCRIPTOR = Pattern.compile("L([\\w$/-]+/[\\w$-]+)[;<]");

    /** Package prefix -> coordinates; the longest match counts. */
    private static final TreeMap<String, String> KNOWN = new TreeMap<>();
    static {
        String[][] l = {
                {"com/google/gson/", "com.google.code.gson:gson"}, {"com/google/common/", "com.google.guava:guava"},
                {"com/google/errorprone/annotations/", "com.google.errorprone:error_prone_annotations"},
                {"javax/annotation/Null", "com.google.code.findbugs:jsr305"}, {"javax/annotation/Nonnull", "com.google.code.findbugs:jsr305"},
                {"javax/annotation/ParametersAre", "com.google.code.findbugs:jsr305"}, {"javax/annotation/CheckForNull", "com.google.code.findbugs:jsr305"},
                {"javax/annotation/meta/", "com.google.code.findbugs:jsr305"}, {"javax/annotation/concurrent/", "com.google.code.findbugs:jsr305"},
                {"javax/annotation/PostConstruct", "javax.annotation:javax.annotation-api"}, {"javax/annotation/PreDestroy", "javax.annotation:javax.annotation-api"},
                {"javax/annotation/Resource", "javax.annotation:javax.annotation-api"}, {"javax/inject/", "javax.inject:javax.inject"},
                {"javax/xml/bind/", "javax.xml.bind:jaxb-api"}, {"javax/servlet/", "javax.servlet:javax.servlet-api"}, {"jakarta/servlet/", "jakarta.servlet:jakarta.servlet-api"},
                {"org/jetbrains/annotations/", "org.jetbrains:annotations"}, {"org/intellij/lang/annotations/", "org.jetbrains:annotations"},
                {"org/jspecify/annotations/", "org.jspecify:jspecify"}, {"org/checkerframework/", "org.checkerframework:checker-qual"},
                {"kotlin/", "org.jetbrains.kotlin:kotlin-stdlib"}, {"kotlin/reflect/full/", "org.jetbrains.kotlin:kotlin-reflect"},
                {"kotlinx/coroutines/", "org.jetbrains.kotlinx:kotlinx-coroutines-core"}, {"kotlinx/serialization/", "org.jetbrains.kotlinx:kotlinx-serialization-core"},
                {"kotlinx/serialization/json/", "org.jetbrains.kotlinx:kotlinx-serialization-json"}, {"scala/", "org.scala-lang:scala-library"}, {"groovy/lang/", "org.apache.groovy:groovy"},
                {"org/slf4j/", "org.slf4j:slf4j-api"}, {"org/apache/logging/log4j/", "org.apache.logging.log4j:log4j-api"},
                {"org/apache/logging/log4j/core/", "org.apache.logging.log4j:log4j-core"}, {"org/apache/log4j/", "log4j:log4j"},
                {"org/apache/commons/lang3/", "org.apache.commons:commons-lang3"}, {"org/apache/commons/io/", "commons-io:commons-io"},
                {"org/apache/commons/codec/", "commons-codec:commons-codec"}, {"org/apache/commons/collections4/", "org.apache.commons:commons-collections4"},
                {"org/apache/commons/compress/", "org.apache.commons:commons-compress"}, {"org/apache/commons/cli/", "commons-cli:commons-cli"},
                {"org/apache/http/", "org.apache.httpcomponents:httpclient"}, {"okhttp3/", "com.squareup.okhttp3:okhttp"}, {"okio/", "com.squareup.okio:okio"},
                {"com/fasterxml/jackson/core/", "com.fasterxml.jackson.core:jackson-core"}, {"com/fasterxml/jackson/databind/", "com.fasterxml.jackson.core:jackson-databind"},
                {"com/fasterxml/jackson/annotation/", "com.fasterxml.jackson.core:jackson-annotations"},
                {"org/objectweb/asm/", "org.ow2.asm:asm"}, {"org/objectweb/asm/tree/", "org.ow2.asm:asm-tree"}, {"org/objectweb/asm/tree/analysis/", "org.ow2.asm:asm-analysis"},
                {"org/objectweb/asm/commons/", "org.ow2.asm:asm-commons"}, {"org/objectweb/asm/util/", "org.ow2.asm:asm-util"},
                {"net/bytebuddy/", "net.bytebuddy:byte-buddy"}, {"javassist/", "org.javassist:javassist"},
                {"it/unimi/dsi/fastutil/", "it.unimi.dsi:fastutil"}, {"io/netty/", "io.netty:netty-all"}, {"org/joml/", "org.joml:joml"}, {"org/lwjgl/", "org.lwjgl:lwjgl"},
                {"org/yaml/snakeyaml/", "org.yaml:snakeyaml"}, {"org/json/", "org.json:json"}, {"org/json/simple/", "com.googlecode.json-simple:json-simple"},
                {"com/sun/jna/", "net.java.dev.jna:jna"}, {"org/sqlite/", "org.xerial:sqlite-jdbc"}, {"com/mysql/", "com.mysql:mysql-connector-j"},
                {"com/zaxxer/hikari/", "com.zaxxer:HikariCP"}, {"org/bouncycastle/", "org.bouncycastle:bcprov-jdk18on"}, {"io/jsonwebtoken/", "io.jsonwebtoken:jjwt-api"},
                {"org/msgpack/", "org.msgpack:msgpack-core"}, {"org/locationtech/jts/", "org.locationtech.jts:jts-core"}, {"com/github/benmanes/caffeine/", "com.github.ben-manes.caffeine:caffeine"},
                {"javafx/", "org.openjfx:javafx-controls"}, {"org/junit/jupiter/", "org.junit.jupiter:junit-jupiter"}, {"org/junit/", "junit:junit"},
                {"com/electronwill/nightconfig/", "com.electronwill.night-config:core"}, {"org/reactivestreams/", "org.reactivestreams:reactive-streams"},
                {"io/github/llamalad7/mixinextras/", "io.github.llamalad7:mixinextras-common"}, {"com/llamalad7/mixinextras/", "io.github.llamalad7:mixinextras-common"},
        };
        for (String[] e : l) KNOWN.put(e[0], e[1]);
    }

    /** What the game and its loaders put on the classpath of every mod. */
    private static final List<String> WITH_THE_GAME = List.of("net/minecraft/", "com/mojang/", "net/fabricmc/", "org/quiltmc/", "net/minecraftforge/", "net/neoforged/", "cpw/mods/",
            "org/spongepowered/asm/", "com/llamalad7/mixinextras/", "com/google/gson/", "com/google/common/", "org/slf4j/", "org/apache/logging/", "org/apache/commons/lang3/", "org/apache/commons/io/",
            "org/apache/commons/codec/", "org/apache/commons/compress/", "io/netty/", "it/unimi/dsi/fastutil/", "org/joml/", "org/lwjgl/", "com/ibm/icu/", "com/sun/jna/", "oshi/", "joptsimple/", "javax/annotation/",
            "org/jetbrains/annotations/", "org/objectweb/asm/", "org/jspecify/");
    private static final List<String> SERVER_PLUGIN = List.of("org/bukkit/", "org/spigotmc/", "io/papermc/", "com/destroystokyo/", "net/md_5/bungee/", "com/velocitypowered/", "net/kyori/", "net/minecraft/");

    static boolean inJdk(String c) {
        if (c.startsWith("java/") || c.startsWith("jdk/") || c.startsWith("sun/") || c.startsWith("netscape/javascript/")) return true;
        if (c.startsWith("com/sun/")) return !c.startsWith("com/sun/jna/") && !c.startsWith("com/sun/mail/");
        if (c.startsWith("org/w3c/dom/") || c.startsWith("org/xml/sax/") || c.startsWith("org/ietf/jgss/")) return true;
        if (!c.startsWith("javax/")) return false;
        for (String gone : new String[]{"javax/annotation/", "javax/inject/", "javax/xml/bind/", "javax/xml/ws/", "javax/jws/", "javax/servlet/", "javax/mail/", "javax/activation/", "javax/persistence/", "javax/ws/", "javax/enterprise/", "javax/ejb/", "javax/vecmath/"})
            if (c.startsWith(gone)) return c.startsWith("javax/annotation/processing/");
        return true;
    }

    private static boolean hidden(String c) {
        return c.startsWith("sun/") || c.startsWith("jdk/internal/") || c.startsWith("com/sun/") && !c.matches("com/sun/(net/httpserver|nio/sctp|source|tools|jdi|security/(auth|jgss)|management|nio/file)/.*");
    }

    /**
     * @param code      the classes the sources were written from
     * @param skipped   class groups in {@code code} that are not written as source
     * @param present   further archives on the compile classpath
     * @param loader    see {@link Analyzer.Result#loader}
     */
    static Result find(Path code, Set<String> skipped, List<Path> present, JarContents archive, Analyzer.Result a, String loader) throws IOException {
        Result r = new Result();
        Set<String> here = new HashSet<>();
        for (Path p : present) names(p, here);
        Map<String, Set<String>> uses = new LinkedHashMap<>();
        try (ZipFile zf = new ZipFile(code.toFile())) {
            zf.stream().map(ZipEntry::getName).filter(n -> n.endsWith(".class")).forEach(n -> here.add(n.substring(0, n.length() - 6)));
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) continue;
                String group = DecompileJob.groupOf(e.getName().substring(0, e.getName().length() - 6));
                if (skipped.contains(group)) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    byte[] b = in.readAllBytes();
                    uses.computeIfAbsent(group, k -> new HashSet<>()).addAll(referencesOf(b));
                    r.kotlin = higher(r.kotlin, kotlinMetadata(b));
                } catch (RuntimeException unreadable) { /* it has no source either */ }
            }
        }
        List<String> game = switch (loader) {
            case "fabric", "quilt", "forge", "neoforge", "legacyforge", "minecraft" -> WITH_THE_GAME;
            case "paper", "bukkit", "bungee", "velocity" -> SERVER_PLUGIN;
            default -> List.of();
        };
        Map<String, Integer> found = new TreeMap<>();
        for (Map.Entry<String, Set<String>> u : uses.entrySet()) {
            Set<String> mine = new TreeSet<>(), nobody = new TreeSet<>();
            for (String c : u.getValue()) {
                if (here.contains(c)) continue;
                if (inJdk(c)) { if (hidden(c)) r.internal.add(c.substring(0, c.lastIndexOf('/')).replace('/', '.')); continue; }
                r.users.add(u.getKey());
                r.fabricApi |= c.startsWith("net/fabricmc/fabric/api/");
                if (game.stream().anyMatch(c::startsWith)) continue;
                String known = lookup(c);
                if (known != null) mine.add(known);
                else nobody.add(c.indexOf('/') < 0 ? "(paketsiz)" : c.substring(0, c.lastIndexOf('/')).replace('/', '.'));
            }
            for (String k : mine) found.merge(k, 1, Integer::sum);
            for (String p : nobody) r.unknownPackages.merge(p, 1, Integer::sum);
        }
        Map<String, Library> all = new LinkedHashMap<>();
        for (Library l : ownPom(archive, a)) all.put(l.coordinates, l);
        Map<String, String> bundled = BuildFiles.pomVersions(archive);
        for (Map.Entry<String, Integer> f : found.entrySet()) {
            Library pom = all.get(f.getKey());
            String version = bundled.get(f.getKey()), from = version != null ? "jar içindeki pom.properties" : "sürümü jar'da yazmıyor";
            if (version == null && f.getKey().equals("org.jetbrains.kotlin:kotlin-stdlib") && r.kotlin != null) { version = r.kotlin; from = "sınıflardaki Kotlin üst verisi"; }
            all.put(f.getKey(), pom != null && pom.version != null ? new Library(pom.coordinates, pom.version, pom.scope, pom.from, f.getValue())
                    : new Library(f.getKey(), ProjectMeta.isVersion(version) ? version : null, "implementation", from, f.getValue()));
        }
        r.libraries.addAll(all.values());
        return r;
    }

    private static void names(Path jar, Set<String> into) throws IOException {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            zf.stream().map(ZipEntry::getName).filter(n -> n.endsWith(".class")).forEach(n -> into.add(n.substring(0, n.length() - 6)));
        }
    }

    static String lookup(String cls) {
        String best = null;
        int length = 0;
        for (Map.Entry<String, String> e : KNOWN.entrySet())
            if (e.getKey().length() > length && cls.startsWith(e.getKey())) { best = e.getValue(); length = e.getKey().length(); }
        return best;
    }

    /** Every class a class file names, in code, descriptors and annotations. */
    static Set<String> referencesOf(byte[] b) {
        Set<String> out = new HashSet<>();
        ClassReader cr = new ClassReader(b);
        char[] buf = new char[cr.getMaxStringLength()];
        for (int i = 1; i < cr.getItemCount(); i++) {
            int at = cr.getItem(i);
            if (at == 0) continue;
            int tag = b[at - 1];
            if (tag == 7) {
                String n = cr.readUTF8(at, buf);
                if (n == null) continue;
                if (n.startsWith("[")) descriptor(n, out); else out.add(n);
            } else if (tag == 1) {
                int len = cr.readUnsignedShort(at);
                if (len < 4 || len > 4000 || b[at + 2] != 'L' && b[at + 2] != '(' && b[at + 2] != '[' && b[at + 2] != '<') continue;
                descriptor(new String(b, at + 2, len, java.nio.charset.StandardCharsets.UTF_8), out);
            }
        }
        return out;
    }

    private static void descriptor(String s, Set<String> out) {
        if (s.indexOf(' ') >= 0) return; // text, not a type
        Matcher m = IN_DESCRIPTOR.matcher(s);
        while (m.find()) out.add(m.group(1));
    }

    /** "2.1.0" from {@code @kotlin.Metadata(mv = ...)}; before 1.4 that number is not the compiler's version. */
    static String kotlinMetadata(byte[] b) {
        int[][] mv = new int[1][];
        new ClassReader(b).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override public org.objectweb.asm.AnnotationVisitor visitAnnotation(String d, boolean visible) {
                return !d.equals("Lkotlin/Metadata;") ? null : new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override public void visit(String name, Object v) { if ("mv".equals(name) && v instanceof int[] x) mv[0] = x; }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        int[] v = mv[0];
        if (v == null || v.length < 2 || v[0] < 1 || v[0] > 99 || v[1] < 0 || v[1] > 99 || v[0] == 1 && v[1] < 4) return null;
        return v[0] + "." + v[1] + "." + (v.length > 2 && v[2] >= 0 && v[2] < 1000 ? v[2] : 0);
    }

    private static String higher(String a, String b) { return a == null ? b : b == null || BuildFiles.compareVersions(a, b) >= 0 ? a : b; }

    // ------------------------------------------------------------------ pom.xml

    /** Dependencies of the project's own pom.xml. A jar with several of them carries other people's: then the name decides. */
    static List<Library> ownPom(JarContents archive, Analyzer.Result a) {
        Map<String, byte[]> poms = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : archive.entries.entrySet())
            if (e.getKey().startsWith("META-INF/maven/") && e.getKey().endsWith("/pom.xml")) poms.put(e.getKey(), e.getValue());
        if (poms.size() > 1) poms.keySet().removeIf(k -> {
            String[] p = k.split("/");
            return p.length < 5 || !(archive.name.startsWith(p[3] + "-") || archive.name.equals(p[3] + ".jar") || p[3].equalsIgnoreCase(String.valueOf(a.modId)));
        });
        return poms.size() != 1 ? List.of() : pom(poms.values().iterator().next());
    }

    static List<Library> pom(byte[] xml) {
        List<Library> out = new ArrayList<>();
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); // no entities: neither files nor bombs
            f.setExpandEntityReferences(false);
            var builder = f.newDocumentBuilder();
            builder.setErrorHandler(null);
            Element root = builder.parse(new ByteArrayInputStream(xml)).getDocumentElement();
            Map<String, String> props = new HashMap<>();
            Element p = child(root, "properties"), parent = child(root, "parent");
            if (p != null) for (Element e : children(p)) props.put(e.getTagName(), e.getTextContent().trim());
            for (String k : new String[]{"version", "groupId", "artifactId"}) {
                String v = text(root, k) != null ? text(root, k) : parent != null ? text(parent, k) : null;
                if (v != null) { props.put("project." + k, v); props.put("pom." + k, v); }
            }
            Map<String, String> managed = new HashMap<>();
            Element dm = child(root, "dependencyManagement");
            if (dm != null && child(dm, "dependencies") != null)
                for (Element d : children(child(dm, "dependencies"))) managed.put(text(d, "groupId") + ":" + text(d, "artifactId"), text(d, "version"));
            Element deps = child(root, "dependencies");
            if (deps == null) return out;
            for (Element d : children(deps)) {
                String g = fill(text(d, "groupId"), props), art = fill(text(d, "artifactId"), props), v = text(d, "version"), scope = text(d, "scope");
                if (g == null || art == null || !COORDINATE.matcher(g).matches() || !COORDINATE.matcher(art).matches()) continue;
                if ("test".equals(scope) || "system".equals(scope) || "import".equals(scope)) continue;
                v = fill(v != null ? v : managed.get(g + ":" + art), props);
                out.add(new Library(g + ":" + art, ProjectMeta.isVersion(v) ? v : null,
                        "provided".equals(scope) ? "compileOnly" : "runtime".equals(scope) ? "runtimeOnly" : "implementation",
                        ProjectMeta.isVersion(v) ? "jar içindeki pom.xml" : "jar içindeki pom.xml, ama sürümü orada yazmıyor", 0));
            }
        } catch (Exception unreadable) {
            return out;
        }
        return out;
    }

    private static String fill(String v, Map<String, String> props) {
        for (int i = 0; v != null && v.contains("${") && i < 5; i++) {
            Matcher m = Pattern.compile("\\$\\{([^}]+)}").matcher(v);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                if (props.get(m.group(1)) == null) return null;
                m.appendReplacement(sb, Matcher.quoteReplacement(props.get(m.group(1))));
            }
            v = m.appendTail(sb).toString();
            if (v.length() > 500) return null; // properties that multiply themselves
        }
        return v == null || v.contains("${") ? null : v.trim();
    }

    private static List<Element> children(Element e) {
        List<Element> out = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element x) out.add(x);
        return out;
    }
    private static Element child(Element e, String name) {
        for (Element c : children(e)) if (c.getTagName().equals(name)) return c;
        return null;
    }
    private static String text(Element e, String name) {
        Element c = child(e, name);
        return c == null ? null : c.getTextContent().trim();
    }
}
