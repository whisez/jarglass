package com.jarglass.engine;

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
            Path engine = Paths.get(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path p = engine.resolveSibling("vineflower-legacy.jar");
            return Files.isRegularFile(p) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * @param deadline epoch millis after which the run is stopped and whatever was produced is returned
     * @return entry path (com/foo/Bar.java) -> source
     */
    public static Map<String, String> decompile(Path legacyJar, Path fullJar, Collection<String> topLevel, List<Path> libs,
                                                Path work, int threads, boolean renameVars, long deadline) {
        Map<String, String> out = new HashMap<>();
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
            List<String> cmd = new ArrayList<>(List.of(java, "-Xmx" + maxMb + "m", "-XX:+ExitOnOutOfMemoryError",
                    "-Duser.language=en", "-jar", legacyJar.toString(),
                    "--log-level=error", "--indent-string=    ", "--thread-count=" + threads, "--include-runtime=current",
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
            Process p = new ProcessBuilder(cmd)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            int expected = topLevel.size();
            while (!p.waitFor(700, TimeUnit.MILLISECONDS)) {
                Out.repair(0, countJava(dest), expected, "Vineflower 1.10");
                if (System.currentTimeMillis() > deadline) {
                    p.destroyForcibly();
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
            if (out.isEmpty()) {
                try {
                    if (!p.isAlive() && p.exitValue() != 0)
                        Out.warn("Vineflower 1.10 alt süreci hata ile sonlandı (çıkış kodu " + p.exitValue() + "), üretilen kaynak yok");
                } catch (IllegalThreadStateException ignored) {}
            }
        } catch (Exception e) {
            Out.warn("Vineflower 1.10 çalıştırılamadı: " + e.getMessage());
        } finally {
            DecompileJob.deleteTree(work);
        }
        return out;
    }

    private static int countJava(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            return (int) s.filter(f -> f.toString().endsWith(".java")).count();
        } catch (IOException e) {
            return 0;
        }
    }
}
