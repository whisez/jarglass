package com.jarglass.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Position;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.util.*;

/**
 * AST-based method recovery — the primary path of {@link MethodSplicer#splice}.
 * <p>Both the failing ("base") source and the donor decompiler's source are parsed with JavaParser. Every
 * method, constructor and static initialiser declared directly in a named (top-level or member) type is
 * identified by its owner type chain, its name and its parameter types read from the AST — so a declaration
 * wrapped over several lines, generic signatures, varargs, and method-like text inside string literals or
 * comments are all handled by the parser itself, never by pattern matching.
 * <p>The replacement is applied to the exact character ranges the AST reports, so everything outside a
 * repaired method (formatting, comments, other members) stays byte-for-byte identical. Names from the donor
 * that clash with a different import in the base are qualified by editing only real type/scope references in
 * the donor method's AST — a string literal or comment that happens to contain the same word is never touched.
 * <p>Returns {@code null} when either side is not parseable Java (or contains Vineflower's
 * {@code <unrepresentable>} placeholder): the caller then falls back to the line-based lexer, which exists
 * precisely for that non-Java decompiler output.
 */
final class AstMethodSplicer {
    private AstMethodSplicer() {}

    private static final ParserConfiguration CONFIG = new ParserConfiguration()
            .setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE)
            .setTabSize(1)
            .setAttributeComments(true);

    /** One callable member located in a parsed source. Offsets are into that source's text. */
    static final class Member {
        String key;          // Owner.Inner.#name(Type,Type[]) — same normalisation as the lexer path
        String ownerName;    // Owner.Inner.#name
        int declStart;       // first character of the declaration proper, after its annotations
        int end;             // exclusive end (one past the closing brace)
        int declLine;        // 0-based line of declStart
        int endLine;         // 0-based line of the closing brace
        boolean failed;
        CallableDeclaration<?> callable;       // null for a static initialiser
        InitializerDeclaration initializer;    // null for a method/constructor
        Node node() { return callable != null ? callable : initializer; }
    }

    static MethodSplicer.Result trySplice(String base, String donor, String tag) {
        return trySplice(base, donor, tag, m -> m.failed);
    }

    /** @param wanted which members of {@code base} to replace; a donor member that failed itself is never used */
    static MethodSplicer.Result trySplice(String base, String donor, String tag, java.util.function.Predicate<Member> wanted) {
        if (base == null || donor == null || base.contains("<unrepresentable>")) return null;
        Parsed bp = parsed(base), dp = parsed(donor);
        if (bp.cu == null || dp.cu == null) return null;

        int[] bLines = bp.starts, dLines = dp.starts;
        List<String> bLineList = bp.lines, dLineList = dp.lines;
        List<Member> bm = bp.members, dm = dp.members;
        if (bm == null || dm == null) return null;

        Map<String, List<Member>> dByKey = new HashMap<>();
        for (Member m : dm) dByKey.computeIfAbsent(m.key, k -> new ArrayList<>()).add(m);
        Map<String, Integer> seen = new HashMap<>();
        List<Member[]> plan = new ArrayList<>();
        for (Member m : bm) {
            int occ = seen.merge(m.key, 1, Integer::sum) - 1;
            if (!wanted.test(m)) continue;
            List<Member> cands = dByKey.get(m.key);
            if (cands == null || occ >= cands.size()) continue;
            Member d = cands.get(occ);
            if (d.failed) continue;
            if (!MethodSplicer.plausible(bLineList, lexerView(m), dLineList, lexerView(d))) continue; // donor silently dropped code
            plan.add(new Member[]{m, d});
        }
        MethodSplicer.Result r = new MethodSplicer.Result();
        r.text = base;
        r.usedAst = true;
        if (plan.isEmpty()) {
            r.remainingFailures = MethodSplicer.countVfFailures(base);
            return r;
        }

        Map<String, String> clashes = MethodSplicer.clashes(bLineList, dLineList);
        StringBuilder used = new StringBuilder();
        List<int[]> spans = new ArrayList<>();       // {start, end} in base
        List<String> replacements = new ArrayList<>();
        for (Member[] p : plan) {
            Member b = p[0], d = p[1];
            String baseIndent = indentOf(base, bLines[b.declLine]);
            String donorIndent = indentOf(donor, dLines[d.declLine]);
            String body = qualifiedSlice(donor, dLines, d, clashes);
            collectUsedNames(d.node(), used);
            StringBuilder repl = new StringBuilder();
            repl.append("// JarGlass: bu metot ").append(tag).append(" ile çözüldü\n").append(baseIndent);
            String[] lines = body.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) repl.append('\n').append(reindent(lines[i], donorIndent, baseIndent));
                else repl.append(lines[i]);
            }
            spans.add(new int[]{b.declStart, b.end});
            replacements.add(repl.toString());
            r.replaced++;
        }
        // apply bottom-up so earlier offsets stay valid
        Integer[] order = new Integer[spans.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (x, y) -> Integer.compare(spans.get(y)[0], spans.get(x)[0]));
        StringBuilder out = new StringBuilder(base);
        for (int i : order) out.replace(spans.get(i)[0], spans.get(i)[1], replacements.get(i));

        List<String> merged = MethodSplicer.mergeImports(new ArrayList<>(Arrays.asList(out.toString().split("\n", -1))), dLineList, used.toString());
        r.text = String.join("\n", merged);
        r.remainingFailures = MethodSplicer.countVfFailures(r.text);
        return r;
    }

    // ------------------------------------------------------------------ parsing

    /** A parsed text; nothing of it may be changed. {@code cu} is null when the text is not Java, {@code members} also when a range is missing. */
    record Parsed(CompilationUnit cu, int[] starts, List<String> lines, List<Member> members) {}

    /** The same source and donor come back in every try of a repair: the last few texts of a thread are parsed once. */
    private static final ThreadLocal<Map<String, Parsed>> RECENT = ThreadLocal.withInitial(() -> new LinkedHashMap<>(8, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Parsed> e) { return size() > 4; }
    });

    static Parsed parsed(String text) {
        Map<String, Parsed> recent = RECENT.get();
        Parsed p = recent.get(text);
        if (p != null) return p;
        CompilationUnit cu = parse(text);
        int[] starts = lineStarts(text);
        List<String> lines = Collections.unmodifiableList(Arrays.asList(text.split("\n", -1)));
        p = new Parsed(cu, starts, lines, cu == null ? null : members(cu, text, starts, lines));
        recent.put(text, p);
        return p;
    }

    static CompilationUnit parse(String text) {
        try {
            ParseResult<CompilationUnit> pr = new JavaParser(CONFIG).parse(text);
            return pr.isSuccessful() && pr.getResult().isPresent() ? pr.getResult().get() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Callables declared directly in named types, in source order. null if any range is missing. */
    static List<Member> members(CompilationUnit cu, String text, int[] lineStarts, List<String> lines) {
        List<Member> out = new ArrayList<>();
        List<Node> nodes = new ArrayList<>();
        cu.walk(Node.TreeTraversal.PREORDER, n -> {
            if ((n instanceof MethodDeclaration || n instanceof ConstructorDeclaration) && ownedByNamedType(n)) nodes.add(n);
            else if (n instanceof InitializerDeclaration init && init.isStatic() && ownedByNamedType(n)) nodes.add(n);
        });
        for (Node n : nodes) {
            if (n.getRange().isEmpty()) return null;
            Member m = new Member();
            String name;
            String params;
            if (n instanceof InitializerDeclaration init) {
                m.initializer = init;
                name = "<clinit>";
                params = "";
            } else {
                CallableDeclaration<?> c = (CallableDeclaration<?>) n;
                m.callable = c;
                name = c.getNameAsString();
                StringBuilder ps = new StringBuilder();
                for (Parameter p : c.getParameters()) {
                    if (ps.length() > 0) ps.append(", ");
                    ps.append(p.getType().asString()).append(p.isVarArgs() ? "..." : "").append(' ').append(p.getNameAsString());
                }
                params = ps.toString();
            }
            String owner = ownerChain(n);
            m.key = owner + "#" + name + "(" + MethodSplicer.normParams(params) + ")";
            m.ownerName = owner + "#" + name;
            Range range = n.getRange().get();
            m.declStart = declStart(n, text, lineStarts);
            m.end = offset(lineStarts, range.end) + 1;
            m.declLine = lineOf(lineStarts, m.declStart);
            m.endLine = range.end.line - 1;
            // same failure test as the lexer: the declaration's own lines plus the comment/annotation lines above
            int cs = lineOf(lineStarts, offset(lineStarts, range.begin));
            while (cs - 1 >= 0) {
                String pt = lines.get(cs - 1).trim();
                if (pt.startsWith("@") || pt.startsWith("/*") || pt.startsWith("*") || pt.startsWith("//")) cs--;
                else break;
            }
            m.failed = MethodSplicer.failedBody(text.substring(lineStarts[cs], Math.min(text.length(), m.end)));
            out.add(m);
        }
        return out;
    }

    /** A member of a class/interface/enum/record/annotation that is itself top-level or a member type — not a
     *  local class inside a method body, an anonymous class, or an enum constant's body. */
    private static boolean ownedByNamedType(Node n) {
        Node p = n.getParentNode().orElse(null);
        if (!(p instanceof TypeDeclaration<?>)) return false;
        Node q = p;
        while (true) {
            Node up = q.getParentNode().orElse(null);
            if (up == null || up instanceof CompilationUnit) return true;
            if (!(up instanceof TypeDeclaration<?>)) return false;
            q = up;
        }
    }

    /** "Outer.Inner." — the same owner format the lexer path builds from its type stack. */
    private static String ownerChain(Node n) {
        Deque<String> names = new ArrayDeque<>();
        Node p = n.getParentNode().orElse(null);
        while (p instanceof TypeDeclaration<?> td) {
            names.push(td.getNameAsString());
            p = td.getParentNode().orElse(null);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : names) sb.append(s).append('.');
        return sb.toString();
    }

    /** Start of the declaration proper: after the last annotation (the base keeps its own annotations). */
    private static int declStart(Node n, String text, int[] lineStarts) {
        int start = offset(lineStarts, n.getRange().get().begin);
        if (n instanceof NodeWithAnnotations<?> wa && !wa.getAnnotations().isEmpty()) {
            int after = start;
            for (AnnotationExpr a : wa.getAnnotations())
                if (a.getRange().isPresent()) after = Math.max(after, offset(lineStarts, a.getRange().get().end) + 1);
            while (after < text.length() && Character.isWhitespace(text.charAt(after))) after++;
            return after;
        }
        return start;
    }

    // ------------------------------------------------------------------ donor slice + AST-aware qualification

    /** The donor member's text from its declaration start to its closing brace, with clashing simple names
     *  replaced by their fully qualified form at real type/scope references only. */
    private static String qualifiedSlice(String donor, int[] lineStarts, Member d, Map<String, String> clashes) {
        int from = d.declStart, to = d.end;
        if (clashes.isEmpty()) return donor.substring(from, to);
        List<int[]> edits = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        Node root = d.node();
        for (ClassOrInterfaceType t : root.findAll(ClassOrInterfaceType.class)) {
            if (t.getScope().isPresent()) continue;
            String fq = clashes.get(t.getNameAsString());
            if (fq != null && t.getName().getRange().isPresent()) addEdit(edits, texts, lineStarts, t.getName().getRange().get(), fq);
        }
        for (NameExpr ne : root.findAll(NameExpr.class)) {
            String fq = clashes.get(ne.getNameAsString());
            if (fq == null || ne.getRange().isEmpty()) continue;
            Node parent = ne.getParentNode().orElse(null);
            boolean isScope = parent instanceof MethodCallExpr mc && mc.getScope().filter(s -> s == ne).isPresent()
                    || parent instanceof FieldAccessExpr fa && fa.getScope() == ne
                    || parent instanceof MethodReferenceExpr mr && mr.getScope() == ne;
            if (isScope) addEdit(edits, texts, lineStarts, ne.getRange().get(), fq);
        }
        for (AnnotationExpr a : root.findAll(AnnotationExpr.class)) {
            if (a.getName().getQualifier().isPresent()) continue;
            String fq = clashes.get(a.getNameAsString());
            if (fq != null && a.getName().getRange().isPresent()) addEdit(edits, texts, lineStarts, a.getName().getRange().get(), fq);
        }
        StringBuilder sb = new StringBuilder(donor.substring(from, to));
        Integer[] order = new Integer[edits.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (x, y) -> Integer.compare(edits.get(y)[0], edits.get(x)[0]));
        for (int i : order) {
            int s = edits.get(i)[0], e = edits.get(i)[1];
            if (s < from || e > to) continue; // e.g. an annotation of the base-kept header
            sb.replace(s - from, e - from, texts.get(i));
        }
        return sb.toString();
    }

    private static void addEdit(List<int[]> edits, List<String> texts, int[] lineStarts, Range r, String text) {
        edits.add(new int[]{offset(lineStarts, r.begin), offset(lineStarts, r.end) + 1});
        texts.add(text);
    }

    /** Simple type/scope names the transplanted member really references (AST, not text): fed to
     *  {@link MethodSplicer#mergeImports} so a word inside a string or comment can never pull in an import. */
    private static void collectUsedNames(Node root, StringBuilder used) {
        for (ClassOrInterfaceType t : root.findAll(ClassOrInterfaceType.class))
            if (t.getScope().isEmpty()) used.append(t.getNameAsString()).append(' ');
        for (NameExpr ne : root.findAll(NameExpr.class)) used.append(ne.getNameAsString()).append(' ');
        for (AnnotationExpr a : root.findAll(AnnotationExpr.class))
            if (a.getName().getQualifier().isEmpty()) used.append(a.getNameAsString()).append(' ');
        for (MethodCallExpr mc : root.findAll(MethodCallExpr.class))
            if (mc.getScope().isEmpty()) used.append(mc.getNameAsString()).append(' '); // static imports
    }

    // ------------------------------------------------------------------ helpers

    /** Adapter so the lexer path's {@link MethodSplicer#plausible} heuristic can be reused unchanged. */
    private static MethodSplicer.Method lexerView(Member m) {
        MethodSplicer.Method lm = new MethodSplicer.Method();
        lm.sig = m.declLine;
        lm.end = m.endLine;
        return lm;
    }

    static int[] lineStarts(String text) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') starts.add(i + 1);
        int[] a = new int[starts.size()];
        for (int i = 0; i < a.length; i++) a[i] = starts.get(i);
        return a;
    }

    /** JavaParser positions are 1-based line/column; column counts characters (tab size 1). */
    static int offset(int[] lineStarts, Position p) {
        return lineStarts[p.line - 1] + (p.column - 1);
    }

    private static int lineOf(int[] lineStarts, int offset) {
        int i = Arrays.binarySearch(lineStarts, offset);
        return i >= 0 ? i : -i - 2;
    }

    private static String indentOf(String text, int lineStart) {
        int i = lineStart;
        while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) i++;
        return text.substring(lineStart, i);
    }

    private static String reindent(String line, String from, String to) {
        if (from.equals(to) || line.isBlank()) return line;
        return line.startsWith(from) ? to + line.substring(from.length()) : line;
    }
}
