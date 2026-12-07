package com.jarglass.engine;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Replaces methods that failed to decompile in a "base" source file with the same methods taken
 * from a "donor" decompiler's output for the same class.
 * <p>Two paths (see {@link #splice}): an AST path ({@link AstMethodSplicer}, JavaParser) used whenever both
 * texts are parseable Java, and the line-based lexer below as the fallback for donor/base text that is not
 * Java at all (unstructured goto output, digit-named locals, {@code <unrepresentable>} placeholders). The
 * lexer assumes one declaration per line with the brace on that line — true of Vineflower/CFR output, and
 * the reason a hand-wrapped declaration is only handled by the AST path.
 */
public final class MethodSplicer {
    private MethodSplicer() {}

    public static final String VF_FAIL = "$VF: Couldn't be decompiled";
    /** Vineflower's placeholder for a synthetic parameter/field type it could not reconstruct — not valid Java on its own. */
    private static final String UNREPRESENTABLE = "<unrepresentable>";
    private static final String[] HARD_FAIL = {VF_FAIL, "$VF: Unable to decompile", "This method has failed to decompile",
            "Exception decompiling", "Unable to fully structure code", "This method could not be decompiled",
            "// Byte code:", "/* Error */", "// Internal error", UNREPRESENTABLE};

    private static final Set<String> NOT_NAMES = Set.of("if", "for", "while", "switch", "catch", "synchronized", "try",
            "return", "new", "else", "do", "throw", "case", "assert", "yield");
    private static final Pattern TYPE_DECL = Pattern.compile(
            "^(?:@[\\w.$]+(?:\\([^)]*\\))?\\s+)*(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed|strictfp)\\s+)*(?:class|interface|enum|record|@interface)\\s+([\\w$]+)");
    private static final Pattern METHOD_DECL = Pattern.compile(
            "^(?:@[\\w.$]+(?:\\([^)]*\\))?\\s+)*(?:(?:public|protected|private|static|final|synchronized|native|abstract|default|strictfp)\\s+)*(?:<.+?>\\s+)?(?:([\\w$.<>\\[\\]?, &]+?)\\s+)?([\\w$]+)\\((.*)\\)\\s*(?:throws\\s+[\\w$.<>, ]+)?\\s*\\{$");
    private static final Pattern IMPORT = Pattern.compile("^import\\s+(static\\s+)?([\\w.$]+(?:\\.\\*)?);\\s*$");

    static final class Method {
        String key;      // owner#name(types)
        String ownerName;// owner#name, without the parameter list — used for the arity fallback below
        int paramCount;
        int sig;         // declaration line index
        int end;         // closing brace line index
        int commentStart;// first line of the comment block directly above (== sig when none)
        String indent;
        boolean failed;
        /** The declaration line itself names a type Vineflower could not reconstruct ("<unrepresentable>" placeholder) — not valid Java; the exact key will never match a donor's, so {@link #splice} also tries a same-name/same-arity fallback for it. */
        boolean unrepresentableSig;
    }

    public static final class Result {
        public String text;
        public int replaced;
        public int remainingFailures;
        /** true when the repair was located and applied through the JavaParser AST path ({@link AstMethodSplicer}),
         *  false when the line-based lexer fallback below had to be used (one side was not parseable Java). */
        public boolean usedAst;
    }

    public static boolean hardFailed(String text) {
        for (String m : HARD_FAIL) if (text.contains(m)) return true;
        return false;
    }

    /** Whether a method's text (its comment/annotation lines plus declaration and body) is a failed decompilation. */
    static boolean failedBody(String body) {
        // CFR's unstructured fallback ("** GOTO lbl12", "** continue;") is not Java either
        return hardFailed(body) || body.contains("** GOTO") || body.contains("** continue") || body.contains("** break")
                || GOTO_STMT.matcher(body).find() || PURE_DIGIT_DECL.matcher(body).find();
    }

    public static int countVfFailures(String text) {
        int c = count(text, VF_FAIL) + count(text, UNREPRESENTABLE);
        return c;
    }

    private static int count(String text, String needle) {
        int c = 0, i = 0;
        while ((i = text.indexOf(needle, i)) >= 0) { c++; i += needle.length(); }
        return c;
    }

    /**
     * Repairs every failed method of {@code base} from {@code donor}.
     * <p>Primary path: {@link AstMethodSplicer} — both texts are parsed with JavaParser, methods are identified
     * and bounded by the AST (owner type chain + name + normalised parameter types), so multi-line declarations,
     * generics, and method-like text inside strings/comments are handled exactly. Fallback: the line-based lexer
     * ({@link #spliceText}), used only when one side is not parseable Java at all — which is precisely the case
     * for the hardest donor output (Procyon/CFR unstructured "goto" fallbacks, digit-named locals, Vineflower's
     * {@code <unrepresentable>} placeholder) that a real Java parser rejects by definition.
     *
     * @param tag short label written in a comment above every transplanted method
     */
    public static Result splice(String base, String donor, String tag) {
        if (donor != null && !donor.isEmpty()) {
            Result ast = AstMethodSplicer.trySplice(base, donor, tag);
            if (ast != null && ast.replaced > 0) return ast;
        }
        return spliceText(base, donor, tag);
    }

    /** The line-based lexer path — see {@link #splice}. Package-private so tests can exercise it directly. */
    static Result spliceText(String base, String donor, String tag) {
        Result r = new Result();
        r.text = base;
        if (donor == null || donor.isEmpty()) {
            r.remainingFailures = countVfFailures(base);
            return r;
        }
        List<String> b = new ArrayList<>(Arrays.asList(base.split("\n", -1)));
        List<String> d = Arrays.asList(donor.split("\n", -1));
        List<Method> bm = methods(b);
        List<Method> dm = methods(d);
        Map<String, List<Method>> dByKey = new HashMap<>();
        for (Method m : dm) dByKey.computeIfAbsent(m.key, k -> new ArrayList<>()).add(m);
        Map<String, Integer> seen = new HashMap<>();
        Set<Method> usedByArity = new HashSet<>();
        // occurrence index per key in base order
        List<Object[]> plan = new ArrayList<>();
        for (Method m : bm) {
            int occ = seen.merge(m.key, 1, Integer::sum) - 1;
            if (!m.failed) continue;
            List<Method> cands = dByKey.get(m.key);
            Method dmatch = (cands != null && occ < cands.size()) ? cands.get(occ) : null;
            if (dmatch != null && dmatch.failed) dmatch = null;
            // the base declaration names a type Vineflower could not reconstruct ("<unrepresentable>"): its key
            // can never match a donor's exact key, since the donor names the type correctly. Fall back to the
            // same owner + method name + parameter count, picking a donor method not already used this way.
            if (dmatch == null && m.unrepresentableSig) {
                for (Method cand : dm) {
                    if (cand.failed || usedByArity.contains(cand)) continue;
                    if (cand.ownerName.equals(m.ownerName) && cand.paramCount == m.paramCount) { dmatch = cand; break; }
                }
                if (dmatch != null) usedByArity.add(dmatch);
            }
            if (dmatch == null) continue;
            if (!plausible(b, m, d, dmatch)) continue; // the donor silently dropped code
            plan.add(new Object[]{m, dmatch});
        }
        if (plan.isEmpty()) {
            r.remainingFailures = countVfFailures(base);
            return r;
        }
        // simple names the donor imports that mean something else in the base: write them fully qualified
        Map<String, String> clashes = clashes(b, d);
        // apply bottom-up so indices stay valid
        plan.sort((x, y) -> Integer.compare(((Method) y[0]).sig, ((Method) x[0]).sig));
        StringBuilder transplanted = new StringBuilder();
        for (Object[] p : plan) {
            Method bmeth = (Method) p[0];
            Method dmeth = (Method) p[1];
            List<String> repl = new ArrayList<>();
            repl.add(bmeth.indent + "// JarGlass: bu metot " + tag + " ile çözüldü");
            for (int i = dmeth.commentStart; i < dmeth.sig; i++) {
                String t = d.get(i).trim();
                if (t.startsWith("/*") || t.startsWith("*") || t.startsWith("//")) repl.add(reindent(d.get(i), dmeth.indent, bmeth.indent));
            }
            for (int i = dmeth.sig; i <= dmeth.end; i++) {
                String line = qualify(reindent(d.get(i), dmeth.indent, bmeth.indent), clashes);
                repl.add(line);
                transplanted.append(line).append('\n');
            }
            fixDigitIdentifiers(repl);
            // keep base's annotations (they sit above sig); replace sig..end
            List<String> head = new ArrayList<>(b.subList(0, bmeth.sig));
            List<String> tail = new ArrayList<>(b.subList(bmeth.end + 1, b.size()));
            b = new ArrayList<>(head);
            b.addAll(repl);
            b.addAll(tail);
            r.replaced++;
        }
        b = mergeImports(b, d, transplanted.toString());
        r.text = String.join("\n", b);
        r.remainingFailures = countVfFailures(r.text);
        return r;
    }

    private static final Pattern DUMP_INVOKE = Pattern.compile("^\\s*//\\s*[0-9a-f]+:\\s*invoke(static|virtual|special|interface|dynamic)\\b");
    private static final Pattern CALL = Pattern.compile("[\\w$>]\\s*\\(|::");
    private static final Set<String> NOT_CALLS = Set.of("if", "for", "while", "switch", "catch", "synchronized", "return", "throw", "new");

    /**
     * Vineflower leaves the failed method's bytecode as a comment. A donor version must contain a fair share of its
     * calls: a decompiler that "succeeds" with an empty body (JD-Core does that on hard flow) is rejected.
     */
    static boolean plausible(List<String> base, Method bm, List<String> donor, Method dm) {
        int invokes = 0;
        for (int i = bm.sig; i <= bm.end; i++) {
            String l = base.get(i);
            if (!DUMP_INVOKE.matcher(l).find()) continue;
            // calls source code writes implicitly: string concatenation, boxing/unboxing
            if (l.contains("java/lang/StringBuilder") || l.contains("java/lang/StringBuffer") || l.contains("makeConcat")
                    || l.contains(".valueOf (") || l.matches(".*\\.(int|long|short|byte|char|float|double|boolean)Value \\(.*")) continue;
            invokes++;
        }
        if (invokes < 2) return true; // no listing (or nothing to compare)
        int calls = 0;
        for (int i = dm.sig + 1; i <= dm.end; i++) {
            String l = donor.get(i).trim();
            if (l.startsWith("//") || l.startsWith("*") || l.startsWith("/*")) continue;
            Matcher c = CALL.matcher(l);
            while (c.find()) {
                // skip control keywords written like calls: "if (", "while ("
                int s = c.start();
                int w = s;
                while (w > 0 && Character.isJavaIdentifierPart(l.charAt(w - 1))) w--;
                String word = l.substring(w, Math.min(l.length(), s + 1)).trim();
                if (!NOT_CALLS.contains(word)) calls++;
            }
        }
        return calls * 2 >= invokes;
    }

    /** Donor imports whose simple name the base binds differently (another import or a type declared in the file). */
    static Map<String, String> clashes(List<String> base, List<String> donor) {
        Map<String, String> baseSimple = new HashMap<>();
        Set<String> declared = new HashSet<>();
        for (String l : base) {
            Matcher m = IMPORT.matcher(l.trim());
            if (m.matches() && m.group(1) == null) {
                String fqn = m.group(2);
                baseSimple.put(fqn.substring(fqn.lastIndexOf('.') + 1), fqn);
            }
            Matcher t = TYPE_DECL.matcher(l.trim());
            if (t.find()) declared.add(t.group(1));
        }
        Map<String, String> out = new HashMap<>();
        for (String l : donor) {
            Matcher m = IMPORT.matcher(l.trim());
            if (!m.matches() || m.group(1) != null) continue;
            String fqn = m.group(2);
            String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
            if (simple.equals("*")) continue;
            String mine = baseSimple.get(simple);
            if (mine != null && !mine.equals(fqn) || mine == null && declared.contains(simple)) out.put(simple, fqn.replace('$', '.'));
        }
        return out;
    }

    private static final Pattern DIGIT_IDENT = Pattern.compile("(?<![\\w.$\"'])(\\d[\\w$]*[A-Za-z_$][\\w$]*)(?![\\w$])");
    private static final Pattern DIGIT_DECL = Pattern.compile("([\\w$]+[>\\]]*)\\s+(\\d[\\w$]*[A-Za-z_$][\\w$]*)\\s*(?:=|:|;|\\))");
    /** Procyon's unstructured fallback. */
    private static final Pattern GOTO_STMT = Pattern.compile("(?m)^\\s*goto \\w+;");
    /** A local named only with digits ("final _36 36 = ...", "boolean 0 = ..."): cannot be told apart from literals. */
    private static final Pattern PURE_DIGIT_DECL = Pattern.compile("(?m)(?:final\\s+)?(?!(?:case|return|yield|throw|else|new|default|assert|instanceof)\\b)[A-Za-z_$][\\w$.]*(?:<[^;=()]*>)?(?:\\[\\])*\\s+\\d+\\s*(?:=|,\\s*(?:final\\s+)?[A-Za-z_$]|\\)\\s*\\{|:)");
    private static final Set<String> NOT_TYPES =Set.of("return", "case", "yield", "throw", "else", "assert", "new", "default", "do");
    private static final Pattern NUMBER = Pattern.compile("(?i)(0x[0-9a-f_]+l?|0b[01_]+l?|[\\d_]+(\\.[\\d_]*)?(e[+-]?\\d+)?[lfd]?)");

    /** Procyon/CFR name locals after obfuscated members ("String[] 1n = ..."): not Java identifiers. */
    static void fixDigitIdentifiers(List<String> lines) {
        Set<String> names = new HashSet<>();
        for (String l : lines) {
            if (l.trim().startsWith("//")) continue;
            Matcher m = DIGIT_IDENT.matcher(l);
            while (m.find()) if (!NUMBER.matcher(m.group(1)).matches()) names.add(m.group(1));
            // declared names that look like literals ("_3f 3f = ...", "for (Foo 1d : xs)")
            Matcher d = DIGIT_DECL.matcher(l);
            while (d.find()) if (!NOT_TYPES.contains(d.group(1))) names.add(d.group(2));
        }
        if (names.isEmpty()) return;
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            if (l.trim().startsWith("//")) continue;
            Matcher m = DIGIT_IDENT.matcher(l);
            StringBuilder sb = new StringBuilder();
            while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(names.contains(m.group(1)) ? "_" + m.group(1) : m.group(1)));
            m.appendTail(sb);
            lines.set(i, sb.toString());
        }
    }

    static String qualify(String line, Map<String, String> clashes) {
        if (clashes.isEmpty()) return line;
        for (Map.Entry<String, String> e : clashes.entrySet()) {
            if (!line.contains(e.getKey())) continue;
            line = line.replaceAll("(?<![\\w.$\"])" + Pattern.quote(e.getKey()) + "(?![\\w$\"])", Matcher.quoteReplacement(e.getValue()));
        }
        return line;
    }

    private static String reindent(String line, String from, String to) {
        if (from.equals(to)) return line;
        if (line.startsWith(from)) return to + line.substring(from.length());
        if (line.isBlank()) return line;
        // line less indented than the declaration (shouldn't happen) — leave as is
        return line;
    }

    static List<String> mergeImports(List<String> base, List<String> donor, String usedText) {
        Map<String, String> baseSimple = new HashMap<>(); // simple -> fqn
        Set<String> baseImports = new HashSet<>();
        int lastImport = -1, pkgLine = -1;
        Set<String> declaredTypes = new HashSet<>();
        for (int i = 0; i < base.size(); i++) {
            String l = base.get(i);
            Matcher m = IMPORT.matcher(l.trim());
            if (m.matches()) {
                baseImports.add(l.trim());
                String fqn = m.group(2);
                baseSimple.put(fqn.substring(fqn.lastIndexOf('.') + 1), fqn);
                lastImport = i;
            } else if (l.startsWith("package ")) pkgLine = i;
            Matcher t = TYPE_DECL.matcher(l.trim());
            if (t.find()) declaredTypes.add(t.group(1));
        }
        List<String> add = new ArrayList<>();
        for (String l : donor) {
            Matcher m = IMPORT.matcher(l.trim());
            if (!m.matches() || baseImports.contains(l.trim())) continue;
            String fqn = m.group(2);
            String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
            if (simple.equals("*")) continue;
            if (!Pattern.compile("\\b" + Pattern.quote(simple) + "\\b").matcher(usedText).find()) continue;
            String existing = baseSimple.get(simple);
            if (existing != null || declaredTypes.contains(simple)) continue;
            add.add(l.trim());
            baseSimple.put(simple, fqn);
        }
        if (add.isEmpty()) return base;
        List<String> out = new ArrayList<>(base);
        int at = lastImport >= 0 ? lastImport + 1 : (pkgLine >= 0 ? pkgLine + 1 : 0);
        if (lastImport < 0) add.add(0, "");
        out.addAll(at, add);
        return out;
    }

    // ------------------------------------------------------------------ parsing

    static List<Method> methods(List<String> lines) {
        int n = lines.size();
        int[] depth = new int[n];
        boolean[] cleanStart = new boolean[n];
        // lexer over the whole file: depth at the start of each line
        int dep = 0;
        int state = 0; // 0 normal, 1 block comment, 2 text block
        for (int li = 0; li < n; li++) {
            depth[li] = dep;
            cleanStart[li] = state == 0;
            String s = lines.get(li);
            int[] res = lex(s, state, dep, -1);
            state = res[0];
            dep = res[1];
        }
        List<Method> out = new ArrayList<>();
        Deque<Object[]> types = new ArrayDeque<>(); // {name, depth}
        for (int i = 0; i < n; i++) {
            if (!cleanStart[i]) continue;
            while (!types.isEmpty() && (int) types.peek()[1] >= depth[i]) types.pop();
            String t = lines.get(i).trim();
            Matcher td = TYPE_DECL.matcher(t);
            if (td.find()) {
                // CFR puts "extends/implements ... {" on following lines
                int j = i;
                while (j < n && j < i + 6 && !lines.get(j).trim().endsWith("{")) j++;
                if (j < n && lines.get(j).trim().endsWith("{")) {
                    types.push(new Object[]{td.group(1), depth[i]});
                    i = j;
                }
                continue;
            }
            if (types.isEmpty() || depth[i] != (int) types.peek()[1] + 1) continue;
            String name, params;
            if (t.equals("static {")) {
                name = "<clinit>";
                params = "";
            } else {
                if (!t.endsWith("{") || t.contains("->") || t.contains(" = ")) continue;
                Matcher md = METHOD_DECL.matcher(t);
                if (!md.matches()) continue;
                name = md.group(2);
                String type = md.group(1);
                if (NOT_NAMES.contains(name) || (type != null && NOT_NAMES.contains(type.trim()))) continue;
                if (type == null && !name.equals(types.peek()[0])) continue; // constructor must match class
                params = md.group(3);
            }
            int end = blockEnd(lines, i);
            if (end < 0) continue;
            Method m = new Method();
            StringBuilder owner = new StringBuilder();
            List<Object[]> st = new ArrayList<>(types);
            Collections.reverse(st);
            for (Object[] o : st) owner.append(o[0]).append('.');
            m.key = owner + "#" + name + "(" + normParams(params) + ")";
            m.ownerName = owner + "#" + name;
            m.paramCount = countParams(params);
            m.unrepresentableSig = t.contains(UNREPRESENTABLE);
            m.sig = i;
            m.end = end;
            m.indent = lines.get(i).substring(0, lines.get(i).indexOf(t.charAt(0)));
            int cs = i;
            while (cs - 1 >= 0) {
                String pt = lines.get(cs - 1).trim();
                if (pt.startsWith("@") || pt.startsWith("/*") || pt.startsWith("*") || pt.startsWith("//")) cs--;
                else break;
            }
            m.commentStart = cs;
            StringBuilder body = new StringBuilder();
            for (int k = cs; k <= end; k++) body.append(lines.get(k)).append('\n');
            m.failed = failedBody(body.toString());
            out.add(m);
        }
        return out;
    }

    /** Line index of the brace closing the block opened on line {@code start}. */
    static int blockEnd(List<String> lines, int start) {
        int state = 0, dep = 0;
        for (int li = start; li < lines.size(); li++) {
            int[] res = lex(lines.get(li), state, dep, li == start ? 0 : 1);
            state = res[0];
            dep = res[1];
            if (res[2] == 1) return li;
        }
        return -1;
    }

    /**
     * Lexes one line. Returns {state, depth, closedToZero}. When {@code track} >= 0 the third value is 1 if
     * depth went from >0 back to 0 on this line.
     */
    private static int[] lex(String s, int state, int dep, int track) {
        int closed = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (state == 1) {
                if (c == '*' && i + 1 < len && s.charAt(i + 1) == '/') { state = 0; i++; }
                continue;
            }
            if (state == 2) {
                if (c == '\\') { i++; continue; }
                if (c == '"' && s.startsWith("\"\"\"", i)) { state = 0; i += 2; }
                continue;
            }
            if (c == '/' && i + 1 < len && s.charAt(i + 1) == '/') break;
            if (c == '/' && i + 1 < len && s.charAt(i + 1) == '*') { state = 1; i++; continue; }
            if (c == '"') {
                if (s.startsWith("\"\"\"", i)) { state = 2; i += 2; continue; }
                i++;
                while (i < len && s.charAt(i) != '"') { if (s.charAt(i) == '\\') i++; i++; }
                continue;
            }
            if (c == '\'') {
                i++;
                while (i < len && s.charAt(i) != '\'') { if (s.charAt(i) == '\\') i++; i++; }
                continue;
            }
            if (c == '{') dep++;
            else if (c == '}') {
                dep--;
                if (track >= 0 && dep == 0) { closed = 1; return new int[]{state, dep, closed}; }
            }
        }
        return new int[]{state, dep, closed};
    }

    /** Number of parameters, independent of whether their types can be resolved to text (see {@link #normParams}, which can collapse an unrepresentable type to ""). */
    static int countParams(String params) {
        if (params == null || params.isBlank()) return 0;
        return splitParams(params).size();
    }

    private static List<String> splitParams(String params) {
        List<String> parts = new ArrayList<>();
        int angle = 0, paren = 0;
        StringBuilder cur = new StringBuilder();
        for (char c : params.toCharArray()) {
            if (c == '<') angle++;
            else if (c == '>') angle--;
            else if (c == '(') paren++;
            else if (c == ')') paren--;
            if (c == ',' && angle == 0 && paren == 0) { parts.add(cur.toString()); cur.setLength(0); continue; }
            cur.append(c);
        }
        parts.add(cur.toString());
        return parts;
    }

    static String normParams(String params) {
        if (params == null || params.isBlank()) return "";
        List<String> parts = splitParams(params);
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            String x = p.replaceAll("@[\\w.$]+(\\([^)]*\\))?", "").replace("final ", "").trim();
            x = stripGenerics(x);
            x = x.replace("...", "[]");
            int sp = x.lastIndexOf(' ');
            String type = sp > 0 ? x.substring(0, sp).trim() : x;
            type = type.replace(" ", "");
            String dims = "";
            while (type.endsWith("[]")) { dims += "[]"; type = type.substring(0, type.length() - 2); }
            type = type.substring(type.lastIndexOf('.') + 1);
            if (out.length() > 0) out.append(',');
            out.append(type).append(dims);
        }
        return out.toString();
    }

    private static String stripGenerics(String s) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (char c : s.toCharArray()) {
            if (c == '<') { depth++; continue; }
            if (c == '>') { depth--; continue; }
            if (depth == 0) sb.append(c);
        }
        return sb.toString();
    }
}
