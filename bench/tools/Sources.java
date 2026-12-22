import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticListener;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/** One decompiled file: its structure, the places a decompiler gave up, and what javac thinks of it. */
final class Sources {
    /** What decompilers write when they fail. Kept apart from the engine's own list on purpose. */
    static final Pattern GAVE_UP = Pattern.compile("\\$VF: Couldn't be decompiled|\\$VF: Unable to|\\$FF: Couldn't be decompiled|This method has failed to decompile|Exception decompiling"
            + "|Unable to fully structure code|This method could not be decompiled|could not be decompiled|// ?Byte code:|/\\* Error \\*/|// Internal error|<unrepresentable>|\\*\\* GOTO|\\*\\* continue|\\*\\* break"
            + "|This method was not decompiled");

    static final class Method {
        String name;
        int params;
        long from, to;
        boolean gaveUp;
    }

    static final class Type {
        String path;
        long from, to;
        final List<Method> methods = new ArrayList<>();
        boolean gaveUp;
    }

    record Problem(String code, String message, long line, String method, boolean syntax) {}

    static final class Unit {
        Path file;
        String text, pkg = "";
        final Map<String, Type> types = new TreeMap<>();
        final List<Problem> problems = new ArrayList<>();
        final Set<String> literals = new HashSet<>();
        Map<String, byte[]> classes = Map.of();
        boolean syntaxError, crashed;

        /** Internal name of the first top-level type. */
        String name() {
            for (String t : types.keySet()) if (t.indexOf('.') < 0) return pkg.isEmpty() ? t : pkg.replace('.', '/') + "/" + t;
            return null;
        }

        private String methodAt(long pos) {
            String best = null;
            long size = Long.MAX_VALUE;
            for (Type t : types.values())
                for (Method m : t.methods)
                    if (pos >= m.from && pos <= m.to && m.to - m.from < size) {
                        best = t.path + "." + m.name + "/" + m.params + "@" + m.from;
                        size = m.to - m.from;
                    }
            return best;
        }
    }

    static final List<String> OPTIONS = List.of("-proc:none", "-nowarn", "-Xlint:none", "-Xmaxerrs", "100000", "-implicit:none", "-XDshould-stop.ifError=FLOW", "-source", "21");

    /** For messages that belong to no file. */
    static final Path NOWHERE = Path.of("-");

    private Sources() {}

    /** Parses, and when a class path is given also compiles, one file on its own. */
    static Unit examine(Path file, String text, StandardJavaFileManager fm, boolean compile) throws IOException {
        Unit u = new Unit();
        u.file = file;
        u.text = text;
        List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
        DiagnosticListener<JavaFileObject> all = d -> { if (d.getKind() == Diagnostic.Kind.ERROR) diagnostics.add(d); };
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        Compiler.Memory out = new Compiler.Memory(fm);
        JavacTask task = (JavacTask) jc.getTask(null, out, all, OPTIONS, null, List.of(new Compiler.Source(file.getFileName().toString(), text)));
        try {
            CompilationUnitTree tree = task.parse().iterator().next();
            u.syntaxError = !diagnostics.isEmpty();
            structure(u, tree, Trees.instance(task).getSourcePositions());
            if (compile && !u.syntaxError) {
                task.analyze();
                if (diagnostics.isEmpty()) {
                    task.generate();
                    if (diagnostics.isEmpty()) u.classes = out.classes;
                }
            }
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            u.crashed = true;
            u.problems.add(new Problem("javac.crash", String.valueOf(e), 0, null, false));
        }
        for (var d : diagnostics) u.problems.add(new Problem(d.getCode(), firstLine(d.getMessage(null)), d.getLineNumber(), u.methodAt(d.getPosition()), u.syntaxError));
        marks(u);
        return u;
    }

    private static String firstLine(String s) {
        String[] l = s.split("\r?\n");
        StringBuilder sb = new StringBuilder(l[0]);
        for (int i = 1; i < Math.min(l.length, 4); i++) sb.append(" | ").append(l[i].strip());
        return sb.toString();
    }

    private static void structure(Unit u, CompilationUnitTree tree, SourcePositions at) {
        if (tree.getPackageName() != null) u.pkg = tree.getPackageName().toString();
        new TreeScanner<Void, Void>() {
            final Deque<Type> open = new ArrayDeque<>();
            int hidden; // inside an anonymous or local class

            @Override
            public Void visitClass(ClassTree c, Void v) {
                boolean local = hidden > 0 || inMethod > 0 || c.getSimpleName().isEmpty();
                Type t = new Type();
                t.path = local ? "?" : open.isEmpty() ? c.getSimpleName().toString() : open.peek().path + "." + c.getSimpleName();
                t.from = at.getStartPosition(tree, c);
                t.to = at.getEndPosition(tree, c);
                if (local) t.path = "(" + (c.getSimpleName().isEmpty() ? "anonim" : c.getSimpleName()) + ")@" + t.from;
                u.types.put(t.path, t);
                open.push(t);
                int methods = inMethod;
                inMethod = 0;
                if (local) hidden++;
                super.visitClass(c, v);
                if (local) hidden--;
                inMethod = methods;
                open.pop();
                return null;
            }

            int inMethod;

            @Override
            public Void visitMethod(MethodTree m, Void v) {
                Method r = new Method();
                r.name = m.getName().toString();
                r.params = m.getParameters().size();
                r.from = at.getStartPosition(tree, m);
                r.to = at.getEndPosition(tree, m);
                if (r.from >= 0) open.peek().methods.add(r); // javac adds a default constructor without a position
                inMethod++;
                super.visitMethod(m, v);
                inMethod--;
                return null;
            }

            @Override
            public Void visitLiteral(LiteralTree l, Void v) {
                if (l.getKind() == Tree.Kind.STRING_LITERAL) u.literals.add((String) l.getValue());
                return null;
            }
        }.scan(tree, null);
    }

    private static void marks(Unit u) {
        Matcher m = GAVE_UP.matcher(withoutTexts(u.text));
        while (m.find()) {
            Method inner = null;
            Type owner = null;
            for (Type t : u.types.values()) {
                if (m.start() < t.from || m.start() > t.to) continue;
                if (owner == null || t.to - t.from < owner.to - owner.from) owner = t;
                for (Method x : t.methods) if (m.start() >= x.from - 400 && m.start() <= x.to && (inner == null || distance(x, m.start()) < distance(inner, m.start()))) inner = x;
            }
            if (inner != null) inner.gaveUp = true;
            else if (owner != null) owner.gaveUp = true;
            else for (Type t : u.types.values()) t.gaveUp = true;
        }
    }

    /** Same length, but string literals are blank: a decompiler that is itself decompiled has all these marks in its texts. */
    static String withoutTexts(String s) {
        char[] c = s.toCharArray();
        for (int i = 0; i < c.length; i++) {
            if (c[i] == '/' && i + 1 < c.length && c[i + 1] == '/') while (i < c.length && c[i] != '\n') i++;
            else if (c[i] == '/' && i + 1 < c.length && c[i + 1] == '*') {
                int end = s.indexOf("*/", i + 2);
                i = end < 0 ? c.length : end + 1;
            } else if (c[i] == '"' || c[i] == '\'') {
                boolean block = s.startsWith("\"\"\"", i);
                char quote = c[i];
                int k = i + (block ? 3 : 1);
                while (k < c.length && (block ? !s.startsWith("\"\"\"", k) : c[k] != quote && c[k] != '\n')) {
                    if (c[k] == '\\' && k + 1 < c.length) c[k++] = ' ';
                    if (c[k] != '\n') c[k] = ' ';
                    k++;
                }
                i = k + (block ? 2 : 0);
            }
        }
        return new String(c);
    }

    /** Inside: the size of the method, so that the innermost wins. In front of it (a comment above): far away. */
    private static long distance(Method m, long pos) { return pos >= m.from ? m.to - m.from : 1_000_000_000L + m.from - pos; }

    /** All files together, the way a build would do it. @return errors per file */
    static Map<Path, List<Problem>> project(Map<Path, String> files, StandardJavaFileManager fm) {
        Map<Path, List<Problem>> r = new HashMap<>();
        Map<String, Path> byUri = new HashMap<>();
        List<JavaFileObject> in = new ArrayList<>();
        int n = 0;
        for (var e : files.entrySet()) {
            Compiler.Source s = new Compiler.Source("f" + n++ + "/" + e.getKey().getFileName(), e.getValue());
            byUri.put(s.toUri().toString(), e.getKey());
            in.add(s);
        }
        DiagnosticListener<JavaFileObject> all = d -> {
            if (d.getKind() != Diagnostic.Kind.ERROR) return;
            Path p = d.getSource() == null ? NOWHERE : byUri.getOrDefault(d.getSource().toUri().toString(), NOWHERE);
            r.computeIfAbsent(p, k -> new ArrayList<>()).add(new Problem(d.getCode(), firstLine(d.getMessage(null)), d.getLineNumber(), null, false));
        };
        try {
            ((JavacTask) ToolProvider.getSystemJavaCompiler().getTask(null, new Compiler.Memory(fm), all, OPTIONS, null, in)).analyze();
        } catch (IOException | RuntimeException | StackOverflowError | AssertionError e) {
            r.computeIfAbsent(NOWHERE, k -> new ArrayList<>()).add(new Problem("javac.crash", String.valueOf(e), 0, null, false));
        }
        return r;
    }
}
