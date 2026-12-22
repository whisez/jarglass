package com.jarglass.cancel;

import org.jetbrains.java.decompiler.main.decompiler.ConsoleDecompiler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * Start class of the older Vineflower. The build puts it into that jar, so it runs with the Vineflower found there;
 * it adds the end together with the engine and arguments from a file.
 */
public final class LegacyMain {
    private LegacyMain() {}

    /** @param args the argument file (one argument per line), its path as Base64 of UTF-8 */
    public static void main(String[] args) throws Exception {
        ParentWatch.start();
        Path file = Path.of(new String(Base64.getDecoder().decode(args[0]), StandardCharsets.UTF_8));
        ConsoleDecompiler.main(Files.readAllLines(file, StandardCharsets.UTF_8).toArray(new String[0]));
        System.exit(0);
    }
}
