package com.jarglass.engine;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runtime-name -> readable-name tables. Intermediary, SRG and Searge member names are globally
 * unique tokens, so members are keyed by name only; classes by full internal name.
 */
public final class Mappings {
    public final String label;
    public final String sourceNs;
    public final Map<String, String> classes = new HashMap<>();
    public final Map<String, String> methods = new HashMap<>();
    public final Map<String, String> fields = new HashMap<>();
    /** Owner-specific names (for renamed embedded game classes): "owner name desc" / "owner name". */
    public final Map<String, String> ownerMethods = new HashMap<>();
    public final Map<String, String> ownerFields = new HashMap<>();
    /** Machine-made names were replaced ({@link ObfNames}). */
    boolean renamed;
    /** Compiler-made classes without a name of their own -> the class they belong to (both as the jar names them). */
    final Map<String, String> nameless = new HashMap<>();
    /** Class headers of the jar, used to resolve members through super types. */
    Map<String, ClassInfo> pool;
    private final Map<String, String> methodCache = new ConcurrentHashMap<>();
    private final Map<String, String> fieldCache = new ConcurrentHashMap<>();
    private final Pattern methodToken;
    private final Pattern fieldToken;

    private static final Pattern CLASS_TOKEN = Pattern.compile("((?:net|com)[/.](?:minecraft|mojang|blaze3d)(?:[/.$][\\w$]+)+)");

    public Mappings(String label, String sourceNs) {
        this.label = label;
        this.sourceNs = sourceNs;
        switch (sourceNs) {
            case "intermediary" -> {
                methodToken = Pattern.compile("\\bmethod_\\d+\\b");
                fieldToken = Pattern.compile("\\bfield_\\d+\\b");
            }
            case "srg" -> {
                methodToken = Pattern.compile("\\bm_\\d+_\\b");
                fieldToken = Pattern.compile("\\bf_\\d+_\\b");
            }
            default -> {
                methodToken = Pattern.compile("\\bfunc_\\d+_[a-zA-Z]+_?\\b");
                fieldToken = Pattern.compile("\\bfield_\\d+_[a-zA-Z]+_?\\b");
            }
        }
    }

    public boolean isEmpty() {
        return classes.isEmpty() && methods.isEmpty() && fields.isEmpty();
    }

    // ---------------------------------------------------------------- source-level fixes
    static final java.util.Set<String> KEYWORDS = java.util.Set.of("abstract", "assert", "boolean", "break", "byte", "case",
            "catch", "char", "class", "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long",
            "native", "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp", "super",
            "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void", "volatile", "while", "true",
            "false", "null", "var", "record", "yield", "sealed", "permits", "_");
    /** Packages renamed so the source is compilable: case-insensitive clashes, keywords ("ntf/native" -> "ntf/native_"). */
    public final Map<String, String> packageFixes = new ConcurrentHashMap<>();
    /** Classes (as {@link #mapClassRaw} names them) that need another name: to have a file of their own, or to be told from a package. */
    public final Map<String, String> classFixes = new ConcurrentHashMap<>();
    private final Map<String, String> classFixCache = new ConcurrentHashMap<>();

    /** A name javac accepts: keywords get a trailing underscore, illegal characters become '_'. */
    static String ident(String s) {
        if (s == null || s.isEmpty() || s.equals("<init>") || s.equals("<clinit>")) return s;
        StringBuilder b = new StringBuilder(s.length() + 1);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // "ignorable" control characters count as identifier parts for the JDK, but javac rejects them in source
            boolean part = Character.isJavaIdentifierPart(c) && !Character.isIdentifierIgnorable(c);
            b.append(i == 0 ? (Character.isJavaIdentifierStart(c) ? c : (part ? "_" + c : "_"))
                    : (part ? String.valueOf(c) : "_"));
        }
        String r = b.toString();
        return KEYWORDS.contains(r) ? r + "_" : r;
    }

    static boolean needsFix(String internal) {
        int slash = internal.lastIndexOf('/');
        for (String seg : internal.split("[/$]")) {
            if (seg.isEmpty() || seg.chars().allMatch(Character::isDigit) || seg.equals("package-info") || seg.equals("module-info")) continue;
            if (!ident(seg).equals(seg)) return true;
        }
        return false;
    }

    String fixClass(String n) {
        if (n == null || n.startsWith("java/") || n.startsWith("[")) return n;
        String cached = classFixCache.get(n);
        if (cached != null) return cached;
        String asked = n;
        if (!classFixes.isEmpty()) {
            String whole = classFixes.get(n);
            int first = n.lastIndexOf('/') + 1, cut = n.length();
            while (whole == null && (cut = n.lastIndexOf('$', cut - 1)) > first) whole = classFixes.get(n.substring(0, cut));
            if (whole != null) n = whole + n.substring(cut);
        }
        int slash = n.lastIndexOf('/');
        String pkg = slash < 0 ? "" : n.substring(0, slash), simple = n.substring(slash + 1);
        String fp = packageFixes.get(pkg);
        StringBuilder b = new StringBuilder();
        if (!pkg.isEmpty()) {
            for (String seg : (fp != null ? fp : pkg).split("/")) b.append(ident(seg)).append('/');
        }
        String[] parts = simple.split("\\$", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) b.append('$');
            String p = parts[i];
            boolean keep = p.equals("package-info") || p.equals("module-info") || i > 0 && (p.isEmpty() || p.chars().allMatch(Character::isDigit));
            b.append(keep ? p : ident(p));
        }
        String r = b.toString();
        classFixCache.put(asked, r);
        return r;
    }

    public String mapClass(String internal) {
        return fixClass(mapClassRaw(internal));
    }

    String mapClassRaw(String internal) {
        if (internal == null) return null;
        String m = classes.get(internal);
        if (m != null) return m;
        int d = internal.lastIndexOf('$');
        while (d > 0) {
            String outer = classes.get(internal.substring(0, d));
            if (outer != null) return outer + internal.substring(d);
            d = internal.lastIndexOf('$', d - 1);
        }
        return internal;
    }

    public String mapMethod(String name) {
        String m = methods.get(name);
        if (m == null && name.indexOf('$') >= 0 && name.indexOf('_') > 0) m = replaceTokens(name, methodToken, methods); // "mod$method_123"
        return ident(m != null ? m : name);
    }

    public String mapField(String name) {
        String m = fields.get(name);
        return ident(m != null ? m : name);
    }

    void clearCaches() {
        methodCache.clear();
        fieldCache.clear();
        classFixCache.clear();
    }

    /** Method name for a reference/declaration on {@code owner}, looking through super types. */
    public String resolveMethod(String owner, String name, String desc) {
        if (ownerMethods.isEmpty() || pool == null || owner == null || name.startsWith("<")) return mapMethod(name);
        String key = owner + " " + name + " " + desc;
        String hit = methodCache.get(key);
        if (hit != null) return hit;
        hit = findMember(owner, name, desc, true);
        hit = hit == null ? mapMethod(name) : ident(hit);
        methodCache.put(key, hit);
        return hit;
    }

    public String resolveField(String owner, String name) { return resolveField(owner, name, null); }

    /** @param desc shrinkers give several fields of a class one name as long as their types differ; null when unknown */
    public String resolveField(String owner, String name, String desc) {
        if (ownerFields.isEmpty() || pool == null || owner == null) return mapField(name);
        String key = owner + " " + name + " " + desc;
        String hit = fieldCache.get(key);
        if (hit != null) return hit;
        hit = findMember(owner, name, desc, false);
        hit = hit == null ? mapField(name) : ident(hit);
        fieldCache.put(key, hit);
        return hit;
    }

    private String findMember(String owner, String name, String desc, boolean method) {
        Deque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(owner);
        while (!queue.isEmpty()) {
            String c = queue.poll();
            if (!seen.add(c)) continue;
            ClassInfo ci = pool.get(c);
            String hit = method ? ownerMethods.get(c + " " + name + " " + desc) : ownerField(c, name, desc);
            if (hit != null) {
                // a private member of a super type is not inherited
                ClassInfo.Member decl = ci == null || !method ? null : ci.method(name, desc);
                if (c.equals(owner) || decl == null || !decl.isPrivate()) return hit;
            }
            if (ci == null) continue;
            if (method && c.equals(owner)) {
                ClassInfo.Member own = ci.method(name, desc);
                if (own != null && (own.isPrivate() || own.isStatic())) return null; // declared here, not an override
            }
            // shadowed by an unmapped field
            if (!method && hit == null && (desc == null ? !c.equals(owner) && ci.hasField(name) : ci.hasField(name, desc))) return null;
            if (ci.superName != null) queue.add(ci.superName);
            for (String i : ci.interfaces) queue.add(i);
        }
        return null;
    }

    private String ownerField(String owner, String name, String desc) {
        String exact = desc == null ? null : ownerFields.get(owner + " " + name + " " + desc);
        return exact != null ? exact : ownerFields.get(owner + " " + name);
    }

    public boolean isRuntimeMethod(String name) {
        return methodToken.matcher(name).matches();
    }

    public boolean isRuntimeField(String name) {
        return fieldToken.matcher(name).matches();
    }

    /** Remaps every runtime token found inside an arbitrary string (mixin selectors, access wideners, ATs...). */
    public String remapString(String s) {
        if (s == null || s.isEmpty()) return s;
        String out = s;
        if (!classes.isEmpty() && (out.contains("minecraft") || out.contains("mojang") || out.contains("blaze3d"))) {
            Matcher m = CLASS_TOKEN.matcher(out);
            StringBuilder sb = new StringBuilder();
            while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(mapClassToken(m.group(1))));
            m.appendTail(sb);
            out = sb.toString();
        }
        out = replaceTokens(out, methodToken, methods);
        out = replaceTokens(out, fieldToken, fields);
        return out;
    }

    private String mapClassToken(String token) {
        boolean dotted = token.indexOf('/') < 0;
        String slash = token.replace('.', '/');
        String[] segs = slash.split("/");
        // try the longest prefix that is a known class; the rest (if any) is kept verbatim
        for (int n = segs.length; n >= 2; n--) {
            String cand = String.join("/", java.util.Arrays.copyOf(segs, n));
            String mapped = classes.get(cand);
            if (mapped == null && cand.indexOf('$') > 0) {
                String viaOuter = mapClass(cand);
                if (!viaOuter.equals(cand)) mapped = viaOuter;
            }
            if (mapped != null) {
                StringBuilder r = new StringBuilder(mapped);
                for (int i = n; i < segs.length; i++) r.append('/').append(segs[i]);
                String res = r.toString();
                return dotted ? res.replace('/', '.') : res;
            }
        }
        return token;
    }

    private static String replaceTokens(String s, Pattern p, Map<String, String> table) {
        if (table.isEmpty()) return s;
        Matcher m = p.matcher(s);
        if (!m.find()) return s;
        m.reset();
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String r = table.get(m.group());
            m.appendReplacement(sb, Matcher.quoteReplacement(r != null ? r : m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
