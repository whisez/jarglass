package com.jarglass.engine;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps the text files of a jar in step with the renamed code: access wideners, access transformers, mixin configs,
 * refmaps, coremods and the metadata of every loader name Minecraft members and classes of the mod.
 */
final class TextNames {
    private final Mappings map;
    private final Set<String> tops;

    /** @param topLevel every top-level class of the output, under the name it has in the jar */
    TextNames(Mappings map, Collection<String> topLevel) {
        this.map = map;
        this.tops = new HashSet<>(topLevel);
    }

    private static final Pattern READABLE = Pattern.compile("(?i).*\\.(?:json5?|toml|cfg|mf|properties|info|ya?ml|txt|js|xml|conf|accesswidener|aw|classtweaker|ct|csv)|META-INF/services/[^/]+");
    private static final Pattern CLASS_PATH = Pattern.compile("(?<![\\w$./-])[A-Za-z_$][\\w$]*(?:([./])[A-Za-z_$][\\w$]*)+(?:::([A-Za-z_$][\\w$]*))?");
    private static final Pattern LETTER_PATH = Pattern.compile("(?<=L)[A-Za-z_$][\\w$]*(?:/[A-Za-z_$][\\w$]*)+(?=;)");

    byte[] translate(String name, byte[] data) {
        if (data.length == 0 || data.length > 8_000_000 || name.startsWith("assets/") || name.startsWith("data/")) return data;
        boolean widener = starts(data, "accessWidener") || starts(data, "classTweaker");
        if (!widener && !READABLE.matcher(name).matches()) return data;
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException binary) {
            return data;
        }
        String l = name.toLowerCase(Locale.ROOT);
        if (!map.sourceNs.equals("intermediary") && (l.endsWith("accesstransformer.cfg") || l.endsWith("_at.cfg"))) {
            String out = transformer(text);
            return out.equals(text) ? data : out.getBytes(StandardCharsets.UTF_8);
        }
        String out = map.remapString(text);
        if (widener && !out.equals(text) || widener && text.lines().findFirst().orElse("").contains("intermediary")) {
            int nl = out.indexOf('\n');
            out = nl < 0 ? out.replace("intermediary", "named") : out.substring(0, nl).replace("intermediary", "named") + out.substring(nl);
        }
        out = own(out);
        if (out.contains("\"package\"")) out = mixinConfig(out);
        out = bare(name, out);
        return out.equals(text) ? data : out.getBytes(StandardCharsets.UTF_8);
    }

    /** Forge reads runtime names here, also while building: the readable ones go in a comment. */
    private String transformer(String text) {
        StringBuilder b = new StringBuilder();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = own(lines[i]), named = map.remapString(line.replaceFirst("\\s*#.*", "")).strip();
            if (!named.isEmpty() && !line.startsWith(named)) line = line.stripTrailing() + "   # " + named;
            b.append(line);
            if (i < lines.length - 1) b.append('\n');
        }
        return b.toString();
    }

    /** A service file is named after the service. */
    String entry(String name) {
        if (!name.startsWith("META-INF/services/")) return name;
        String service = name.substring(18), to = classOf(service.replace('.', '/'));
        return to == null ? name : "META-INF/services/" + to.replace('/', '.');
    }

    private static boolean starts(byte[] data, String word) {
        if (data.length < word.length()) return false;
        for (int i = 0; i < word.length(); i++) if (data[i] != word.charAt(i)) return false;
        return true;
    }

    /** New name of a class of the jar, or null when it is no such class or keeps its name. */
    private String classOf(String internal) {
        int d = internal.indexOf('$', internal.lastIndexOf('/') + 2);
        if (!tops.contains(internal) && !(d > 0 && tops.contains(internal.substring(0, d)))) return null;
        String to = map.mapClass(internal);
        return to.equals(internal) ? null : to;
    }

    private String own(String text) {
        String r = CLASS_PATH.matcher(text).replaceAll(m -> Matcher.quoteReplacement(path(m.group(), m.group(1).charAt(0), m.group(2))));
        return LETTER_PATH.matcher(r).replaceAll(m -> { String to = classOf(m.group()); return Matcher.quoteReplacement(to == null ? m.group() : to); });
    }

    /** "pkg.Class", "pkg/Class", "pkg.Class.member", "pkg.Class::method" */
    private String path(String token, char sep, String member) {
        String head = member == null ? token : token.substring(0, token.length() - member.length() - 2);
        String[] parts = head.split(Pattern.quote(String.valueOf(sep)));
        for (int n = parts.length; n >= 2; n--) {
            String internal = String.join("/", Arrays.copyOf(parts, n));
            if (internal.indexOf('.') >= 0) return token;
            String to = classOf(internal);
            if (to == null && !isOwn(internal)) continue;
            StringBuilder b = new StringBuilder((to == null ? internal : to).replace('/', sep));
            for (int i = n; i < parts.length; i++) b.append(sep).append(member(internal, parts[i]));
            if (member != null) b.append("::").append(member(internal, member));
            return b.toString();
        }
        return token;
    }

    private boolean isOwn(String internal) {
        int d = internal.indexOf('$', internal.lastIndexOf('/') + 2);
        return tops.contains(d > 0 ? internal.substring(0, d) : internal);
    }

    private String member(String owner, String name) {
        ClassInfo c = map.pool == null ? null : map.pool.get(owner);
        if (c == null) return name;
        for (ClassInfo.Member m : c.methods) if (m.name.equals(name)) return map.resolveMethod(owner, name, m.desc);
        for (ClassInfo.Member f : c.fields) if (f.name.equals(name)) return map.resolveField(owner, name, f.desc);
        return name;
    }

    private static final Pattern PACKAGE = Pattern.compile("\"package\"\\s*:\\s*\"([\\w$.]+)\"");
    private static final Pattern MIXIN_LIST = Pattern.compile("(\"(?:mixins|client|server)\"\\s*:\\s*\\[)([^\\]]*)");
    private static final Pattern QUOTED = Pattern.compile("\"([\\w$.]+)\"");

    /** A mixin config lists its classes relative to its package. */
    private String mixinConfig(String text) {
        Matcher p = PACKAGE.matcher(text);
        if (!p.find()) return text;
        String pkg = p.group(1).replace('.', '/') + "/";
        return MIXIN_LIST.matcher(text).replaceAll(l -> Matcher.quoteReplacement(l.group(1) + QUOTED.matcher(l.group(2)).replaceAll(q -> {
            String to = classOf(pkg + q.group(1).replace('.', '/'));
            return Matcher.quoteReplacement(to == null || !to.startsWith(pkg) ? q.group() : "\"" + to.substring(pkg.length()).replace('/', '.') + "\"");
        })));
    }

    private static final Pattern ENTRY_POINTS = Pattern.compile("(?s)\"entrypoints\"\\s*:\\s*\\{.*?\\}(?=\\s*[,}])");
    private static final Pattern BARE = Pattern.compile("(?m)(^(?:Main-Class|main|Premain-Class|Agent-Class|FMLCorePlugin|TweakClass)\\s*:\\s*['\"]?)([\\w$]+)(?=['\"]?\\s*$)");

    /** Classes without a package look like any other word; only places that can hold nothing else are touched. */
    private String bare(String name, String text) {
        if (tops.stream().noneMatch(t -> t.indexOf('/') < 0)) return text;
        if (name.startsWith("META-INF/services/"))
            return Pattern.compile("(?m)^[\\w$]+(?=\\s*(?:#|$))").matcher(text).replaceAll(m -> { String to = classOf(m.group()); return Matcher.quoteReplacement(to == null ? m.group() : to.replace('/', '.')); });
        String l = name.toLowerCase(Locale.ROOT);
        if (l.endsWith("manifest.mf") || l.endsWith(".yml"))
            return BARE.matcher(text).replaceAll(m -> { String to = classOf(m.group(2)); return Matcher.quoteReplacement(to == null ? m.group() : m.group(1) + to.replace('/', '.')); });
        if (l.equals("fabric.mod.json") || l.equals("quilt.mod.json"))
            return ENTRY_POINTS.matcher(text).replaceAll(e -> Matcher.quoteReplacement(QUOTED.matcher(e.group()).replaceAll(q -> { String to = classOf(q.group(1)); return Matcher.quoteReplacement(to == null ? q.group() : "\"" + to.replace('/', '.') + "\""); })));
        return text;
    }
}
