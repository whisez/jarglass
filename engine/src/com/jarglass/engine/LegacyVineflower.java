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
            java.security.CodeSource from = Main.class.getProtectionDomain().getCodeSource(); // null in the protected build
            Path engine = from != null ? Paths.get(from.getLocation().toURI()) : Paths.get(System.getProperty("java.class.path"));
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
            List<String> start = new ArrayList<>(List.of(java, "-Xmx" + maxMb + "m", "-Xss4m", "-XX:+ExitOnOutOfMemoryError", "-Dfile.encoding=UTF-8",
                    "-Duser.language=en", "-Djarglass.parent=" + ProcessHandle.current().pid(), "-cp", legacyJar.toString(), "com.jarglass.cancel.LegacyMain",
                    Base64.getEncoder().encodeToString(arguments.toString().getBytes(StandardCharsets.UTF_8))));
            // for a few classes the process ends before the optimising compiler would pay for itself
            if (picked <= 150) start.addAll(1, List.of("-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC"));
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // nobody waits for it any more
        } catch (Exception e) {
            Out.warn("Vineflower 1.10 çalıştırılamadı: " + e.getMessage());
        } finally {
            if (p != null) p.destroyForcibly();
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
