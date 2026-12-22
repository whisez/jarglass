package com.jarglass.engine;

import javax.tools.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Tries to compile the written project as a whole, the way its build.gradle would: all sources together, only libs/ on
 * the classpath, the Java version of the build file. Unlike {@link CompileRepair}, no original class helps out, so a
 * mistake in one file shows in every file that uses it. Needs no Gradle and downloads nothing; a library that would
 * have to be downloaded is therefore missing here and reported as such. Nothing that is compiled is loaded or run.
 */
final class ProjectCheck {
    private ProjectCheck() {}

    static final class Result {
        /** Why it was not tried, or null. */
        String skipped;
        int files, errors;
        /** Files (relative to the project) -> first complaint. */
        final Map<String, String> failed = new TreeMap<>();
        /** Packages that are in no library here. */
        final Set<String> missingPackages = new TreeSet<>();
        long ms;
        boolean ok() { return skipped == null && errors == 0; }
        /** The build asks for libraries that have to be downloaded, so a real build can end differently. */
        boolean incomplete() { return !missingPackages.isEmpty(); }
    }

    static final int LIMIT = 3000;
    private static final Set<String> NO_PACKAGE = Set.of("compiler.err.doesnt.exist", "compiler.err.module.not.found", "compiler.err.cant.access");

    static Result run(BuildFiles.Project p, Path tmp, long timeoutMs) {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) return skip(r, "bu Java çalışma ortamında derleyici yok");
        if (p.kotlin) return skip(r, "kaynaklar Kotlin olarak yazıldı, Kotlin derleyicisi yok");
        if (p.needsGame()) return skip(r, "Minecraft ve yükleyici sınıfları indirilmeden proje derlenemez; dosyalar tek tek asıl sınıflara karşı denetlendi");
        List<Path> sources = sources(p.root.resolve("src/main/java"));
        for (int v : p.versioned.keySet()) r.files += sources(p.root.resolve("src/main/java" + v)).size();
        r.files += sources.size();
        if (r.files == 0) return skip(r, "yazılmış kaynak yok");
        if (r.files > LIMIT) return skip(r, r.files + " dosya, denetim sınırının (" + LIMIT + ") üzerinde");
        Result[] done = new Result[1];
        Thread t = new Thread(null, () -> {
            Result mine = new Result();
            mine.files = r.files;
            try {
                compile(javac, p, sources, tmp.resolve("project-main"), p.java, null, mine);
                for (Map.Entry<Integer, String> v : p.versioned.entrySet())
                    compile(javac, p, sources(p.root.resolve("src/main/java" + v.getKey())), tmp.resolve("project-" + v.getKey()), v.getKey(), tmp.resolve("project-main"), mine);
            } catch (Throwable e) {
                skip(mine, "derleyici durdu: " + e);
            }
            done[0] = mine;
        }, "project-check", 64L << 20);
        t.setDaemon(true);
        t.start();
        try { t.join(timeoutMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        Result out = done[0] != null ? done[0] : skip(r, timeoutMs / 1000 + " sn içinde bitmedi");
        out.ms = System.currentTimeMillis() - t0;
        return out;
    }

    private static Result skip(Result r, String why) { r.skipped = why; return r; }

    private static List<Path> sources(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(f -> f.toString().endsWith(".java")).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * A nested jar as the archive has it: only its classes and its module name go to javac. The rest of the manifest could
     * send javac to any file or network share (Class-Path), and META-INF/services could name code for it to run.
     */
    static Path harmless(Path jar, Path dir) throws IOException {
        JarContents in = JarContents.read(jar);
        Path to = dir.resolve(jar.getFileName());
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(to))) {
            byte[] mf = in.entries.get("META-INF/MANIFEST.MF");
            String module = null;
            if (mf != null) try { module = new Manifest(new ByteArrayInputStream(mf)).getMainAttributes().getValue("Automatic-Module-Name"); } catch (IOException | RuntimeException ignored) {}
            if (module != null) {
                Manifest m = new Manifest();
                m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
                m.getMainAttributes().putValue("Automatic-Module-Name", module);
                z.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
                m.write(z);
            }
            for (Map.Entry<String, byte[]> e : in.entries.entrySet()) {
                if (!JarContents.isClass(e.getKey())) continue;
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
            }
        }
        return to;
    }

    private static void compile(JavaCompiler javac, BuildFiles.Project p, List<Path> files, Path out, int release, Path main, Result r) throws IOException {
        if (files.isEmpty()) return;
        Files.createDirectories(out);
        String module = main == null ? "" : p.versioned.get(release);
        boolean modular = files.stream().anyMatch(f -> f.getFileName().toString().equals("module-info.java"));
        List<String> o = new ArrayList<>(List.of("-proc:none", "-nowarn", "-Xlint:none", "-Xmaxerrs", "10000", "-implicit:none", "-XDshould-stop.ifError=FLOW"));
        if (p.release() || main != null) o.addAll(List.of("--release", String.valueOf(release)));
        else o.addAll(List.of("-source", String.valueOf(release), "-target", String.valueOf(release)));
        if (main != null && modular && !module.isEmpty()) o.addAll(List.of("--patch-module", module + "=" + main));
        DiagnosticCollector<JavaFileObject> said = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = javac.getStandardFileManager(said, Locale.ROOT, StandardCharsets.UTF_8)) {
            List<Path> libs = new ArrayList<>();
            if (main != null && !modular) libs.add(main);
            int n = 0;
            for (BuildFiles.Lib l : p.libs) libs.add(p.nested.contains(l.jar) ? harmless(l.jar, Files.createDirectories(out.resolveSibling(out.getFileName() + "-lib" + n++))) : l.jar);
            // Gradle does the same: with a module-info the libraries go on the module path
            fm.setLocationFromPaths(modular ? StandardLocation.MODULE_PATH : StandardLocation.CLASS_PATH, libs);
            fm.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(out));
            CompileRepair.noPlugins(fm);
            javac.getTask(new PrintWriter(Writer.nullWriter()), fm, said, o, null, fm.getJavaFileObjectsFromPaths(files)).call();
        }
        for (Diagnostic<? extends JavaFileObject> d : said.getDiagnostics()) {
            if (d.getKind() != Diagnostic.Kind.ERROR) continue;
            r.errors++;
            String text = d.getMessage(Locale.ROOT).lines().findFirst().orElse(d.getCode());
            if (NO_PACKAGE.contains(d.getCode())) {
                var m = java.util.regex.Pattern.compile("(?:package|module not found:|class file for) ([\\w.$]+)").matcher(text);
                if (m.find()) r.missingPackages.add(m.group(1));
            }
            if (d.getSource() == null) { r.failed.putIfAbsent("(proje)", text); continue; }
            r.failed.putIfAbsent(p.root.relativize(Path.of(d.getSource().toUri())).toString().replace('\\', '/'), "satır " + d.getLineNumber() + ": " + text);
        }
    }
}
