package com.jarglass.engine;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Runs the bundled older Vineflower (1.10.x) in a separate JVM on a subset of classes. Newer Vineflower
 * releases regressed on some try/finally shapes that 1.10 still handles, so it is a valuable donor.
 */
public final class LegacyVineflower {
    private LegacyVineflower() {}

    public static Path locate() {
        try {
            Path p = placeOf(Main.class).resolveSibling("vineflower-legacy.jar");
            return Files.isRegularFile(p) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The jar or folder a class comes from. */
    private static Path placeOf(Class<?> c) throws java.net.URISyntaxException {
        java.security.CodeSource from = c.getProtectionDomain().getCodeSource(); // null in the protected build
        return from != null ? Paths.get(from.getLocation().toURI()) : Paths.get(System.getProperty("java.class.path"));
    }

    /**
     * @param deadline epoch millis after which the run is stopped and whatever was produced is returned
     * @return entry path (com/foo/Bar.java) -> source
     */
    public static Map<String, String> decompile(Path legacyJar, Path fullJar, Collection<String> topLevel, List<Path> libs,
                                                Path work, int threads, boolean renameVars, long deadline) {
        Map<String, String> out = new HashMap<>();
        Process p = null;
        try {
            Files.createDirectories(work);
            Path subset = work.resolve("subset.jar");
            Path context = work.resolve("context.jar");
            int picked = JarSubset.split(fullJar, topLevel, subset, context);
            if (picked == 0) return out;
            Path dest = work.resolve("out");
            Files.createDirectories(dest);
            String java = ProcessHandle.current().info().command().orElse("java");
            long maxMb = Math.max(512, Runtime.getRuntime().maxMemory() / (1024 * 1024) / 2);
            List<String> cmd = new ArrayList<>(List.of("--log-level=error", "--indent-string=    ", "--thread-count=" + threads, "--include-runtime=current",
                    "--skip-extra-files=1", "--decompile-generics=1", "--remove-synthetic=1", "--remove-bridge=1",
                    "--use-method-parameters=1", "--pattern-matching=1", "--ternary-constant-simplification=1",
                    "--override-annotation=1", "--max-time-per-method=30", "--new-line-separator=1",
                    "--dump-exception-on-error=0", "--ignore-invalid-bytecode=1", "--decompile-switch-expressions=1"));
            if (renameVars) {
                // "jad" naming: the "tiny" renamer can crash on parameters it cannot type
                cmd.add("--variable-renaming=jad");
                cmd.add("--rename-parameters=1");
            }
            cmd.add("-e=" + context);
            for (Path l : libs) cmd.add("-e=" + l);
            cmd.add(subset.toString());
            cmd.add(dest.toString());
            // a file, because hundreds of nested jars do not fit in a Windows command line
            Path arguments = Files.write(work.resolve("args.txt"), cmd, StandardCharsets.UTF_8);
            Path self = placeOf(Main.class);
            List<String> start = new ArrayList<>(List.of(java, "-Xmx" + maxMb + "m", "-Xss4m", "-XX:+ExitOnOutOfMemoryError", "-Dfile.encoding=UTF-8",
                    "-Duser.language=en", "-Djarglass.parent=" + ProcessHandle.current().pid()));
            if (Files.isRegularFile(self)) start.addAll(List.of("-jar", self.toString()));
            else start.addAll(List.of("-cp", self + File.pathSeparator + placeOf(com.google.gson.Gson.class), Main.class.getName())); // run from class folders
            for (String a : List.of("legacy-vineflower", legacyJar.toString(), arguments.toString()))
                start.add(a.chars().allMatch(c -> c < 128) ? a : "b64:" + Base64.getEncoder().encodeToString(a.getBytes(StandardCharsets.UTF_8)));
            p = new ProcessBuilder(start)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            int expected = topLevel.size();
            boolean late = false;
            while (!p.waitFor(700, TimeUnit.MILLISECONDS)) {
                Out.repair(0, countJava(dest), expected, "Vineflower 1.10");
                if (late = System.currentTimeMillis() > deadline) {
                    p.destroyForcibly().waitFor(5, TimeUnit.SECONDS); // its files stay locked until it is really gone
                    Out.warn("Vineflower 1.10 süre sınırına ulaştı, üretilen kadarı kullanılıyor");
                    break;
                }
            }
            try (Stream<Path> files = Files.walk(dest)) {
                files.filter(Files::isRegularFile).filter(f -> f.toString().endsWith(".java")).forEach(f -> {
                    try {
                        String s = Files.readString(f, StandardCharsets.UTF_8);
                        // ignore a file that was being written when the process was stopped
                        if (s.stripTrailing().endsWith("}")) out.put(dest.relativize(f).toString().replace('\\', '/'), s);
                    } catch (IOException ignored) {}
                });
            }
            if (!late && p.exitValue() != 0)
                Out.warn("Vineflower 1.10 yarıda kaldı (" + (p.exitValue() == 3 ? "bellek yetmedi" : "çıkış kodu " + p.exitValue()) + "), " + (out.isEmpty() ? "üretilen kaynak yok" : "yazdığı " + out.size() + " kaynak kullanılıyor"));
        } catch (Exception e) {
            Out.warn("Vineflower 1.10 çalıştırılamadı: " + e.getMessage());
        } finally {
            if (p != null) p.destroyForcibly();
            DecompileJob.deleteTree(work);
        }
        return out;
    }

    /**
     * The other side: runs in the JVM started above. Going through {@link Main} makes it end together with the engine,
     * and the own class loader keeps the two Vineflower versions apart.
     */
    static void child(String[] args) throws Exception {
        List<String> a = Files.readAllLines(Paths.get(args[2]), StandardCharsets.UTF_8);
        java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[]{Paths.get(args[1]).toUri().toURL()}, ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        loader.loadClass("org.jetbrains.java.decompiler.main.decompiler.ConsoleDecompiler")
                .getMethod("main", String[].class).invoke(null, (Object) a.toArray(new String[0]));
    }

    private static int countJava(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            return (int) s.filter(f -> f.toString().endsWith(".java")).count();
        } catch (IOException e) {
            return 0;
        }
    }
}
