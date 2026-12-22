package com.jarglass.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Brings files that several decompilers wrote into one shape: imports sorted, without duplicates and without those the
 * file never uses; spaces instead of tabs, no trailing blanks, no runs of empty lines. Text blocks and comments keep
 * their content. Nothing here changes what the code means.
 */
final class SourceTidy {
    private SourceTidy() {}

    /** @param line old line number - 1 -> new line number - 1 */
    record Result(String text, int[] line, int importsDropped) {}

    private static final Pattern IMPORT = Pattern.compile("import\\s+(static\\s+)?([\\p{L}\\p{N}_$.]+?)(\\.\\*)?\\s*;");
    private static final Pattern ERROR_LINE = Pattern.compile("^satır (\\d+):");

    /** Tidies every source of an archive and corrects the line numbers in the compiler's report. @return {files changed, imports dropped} */
    static int[] all(Map<String, Path> saved, CompileRepair.Report compile, int java) {
        AtomicInteger changed = new AtomicInteger(), dropped = new AtomicInteger();
        saved.entrySet().parallelStream().forEach(e -> {
            if (!e.getValue().toString().endsWith(".java")) return;
            try {
                String before = Files.readString(e.getValue(), StandardCharsets.UTF_8);
                Result r = tidy(java > 0 && java < 10 ? withoutVar(before) : before);
                if (r.text.equals(before)) return;
                Files.writeString(e.getValue(), r.text, StandardCharsets.UTF_8);
                changed.incrementAndGet();
                dropped.addAndGet(r.importsDropped);
                if (compile != null) compile.firstError.computeIfPresent(e.getKey(), (k, v) -> move(v, r.line));
            } catch (IOException | RuntimeException keepAsIs) { /* the untidy file is still right */ }
        });
        return new int[]{changed.get(), dropped.get()};
    }

    private static final Pattern VAR_CAST = Pattern.compile("(?m)^(\\s*)var (\\w+ = \\()([\\w.]+(?:<[\\w.<>?, ]*>)?)( & )");

    /** Vineflower writes "var r = (A & B)x" for an intersection type; before Java 10 there is no var, and A is what such a variable was declared as. */
    static String withoutVar(String src) {
        return src.contains("var ") ? VAR_CAST.matcher(src).replaceAll("$1$3 $2$3$4") : src;
    }

    private static String move(String error, int[] line) {
        Matcher m = ERROR_LINE.matcher(error);
        if (!m.find()) return error;
        int n = Integer.parseInt(m.group(1));
        return n < 1 || n > line.length ? error : "satır " + (line[n - 1] + 1) + ":" + error.substring(m.end());
    }

    static Result tidy(String src) {
        String[] lines = src.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        boolean[] inside = insideTextOrComment(lines);
        List<String> out = new ArrayList<>(lines.length);
        int[] map = new int[lines.length];
        int first = -1, last = -1;
        boolean plain = true;
        for (int i = 0; i < lines.length; i++) {
            if (inside[i]) continue;
            String t = lines[i].trim();
            if (t.startsWith("import ")) {
                if (first < 0) first = i;
                last = i;
                plain &= IMPORT.matcher(t).matches();
            } else if (first >= 0 && !t.isEmpty()) break;
        }
        int dropped = 0;
        List<String> imports = List.of();
        if (first >= 0 && plain) {
            imports = imports(lines, first, last);
            for (int i = first; i <= last; i++) if (!lines[i].isBlank()) dropped++;
            for (String s : imports) if (!s.isEmpty()) dropped--;
        }
        for (int i = 0; i < lines.length; i++) {
            if (first >= 0 && plain && i >= first && i <= last) {
                if (i == first) out.addAll(imports);
                map[i] = Math.max(0, out.size() - 1);
                continue;
            }
            String s = lines[i];
            if (!inside[i]) s = untab(s).stripTrailing();
            boolean blank = s.isEmpty() && !inside[i];
            if (blank && (out.isEmpty() || out.get(out.size() - 1).isEmpty())) { map[i] = Math.max(0, out.size() - 1); continue; }
            map[i] = out.size();
            out.add(s);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return new Result(out.isEmpty() ? "" : String.join("\n", out) + "\n", map, dropped);
    }

    private static List<String> imports(String[] lines, int first, int last) {
        Set<String> used = new HashSet<>();
        for (int i = 0; i < lines.length; i++) if (i < first || i > last) words(lines[i], used);
        TreeSet<String> types = new TreeSet<>(), statics = new TreeSet<>();
        for (int i = first; i <= last; i++) {
            Matcher m = IMPORT.matcher(lines[i].trim());
            if (!m.matches()) continue;
            String name = m.group(2), simple = name.substring(name.lastIndexOf('.') + 1);
            if (m.group(3) == null && !used.contains(simple)) continue;
            (m.group(1) != null ? statics : types).add(name + (m.group(3) != null ? ".*" : ""));
        }
        List<String> out = new ArrayList<>();
        for (String t : types) out.add("import " + t + ";");
        if (!types.isEmpty() && !statics.isEmpty()) out.add("");
        for (String t : statics) out.add("import static " + t + ";");
        return out;
    }

    /** Every word, also those in comments and texts: an import is only dropped when its name appears nowhere at all. */
    private static void words(String s, Set<String> into) {
        for (int i = 0; i < s.length(); ) {
            if (!Character.isJavaIdentifierStart(s.charAt(i))) { i++; continue; }
            int j = i;
            while (j < s.length() && Character.isJavaIdentifierPart(s.charAt(j))) j++;
            into.add(s.substring(i, j));
            i = j;
        }
    }

    private static String untab(String s) {
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        return s.lastIndexOf('\t', i) < 0 || i == 0 ? s : s.substring(0, i).replace("\t", "    ") + s.substring(i);
    }

    /** Lines that begin inside a text block or a block comment. */
    static boolean[] insideTextOrComment(String[] lines) {
        boolean[] in = new boolean[lines.length];
        boolean text = false, comment = false;
        for (int l = 0; l < lines.length; l++) {
            in[l] = text || comment;
            String s = lines[l];
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (comment) { if (s.startsWith("*/", i)) { comment = false; i++; } continue; }
                if (text) { if (c == '\\') i++; else if (s.startsWith("\"\"\"", i)) { text = false; i += 2; } continue; }
                if (s.startsWith("//", i)) break;
                if (s.startsWith("/*", i)) { comment = true; i++; }
                else if (s.startsWith("\"\"\"", i)) { text = true; i += 2; }
                else if (c == '"' || c == '\'') { for (i++; i < s.length() && s.charAt(i) != c; i++) if (s.charAt(i) == '\\') i++; }
            }
        }
        return in;
    }
}
