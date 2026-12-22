import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/** javac from memory to memory. */
final class Compiler {
    private Compiler() {}

    static final class Source extends SimpleJavaFileObject {
        final String text;

        Source(String name, String text) {
            super(uri(name), Kind.SOURCE);
            this.text = text;
        }

        private static URI uri(String name) {
            try {
                return new URI("mem", null, "/" + name, null);
            } catch (java.net.URISyntaxException e) {
                throw new IllegalArgumentException(name, e);
            }
        }

        @Override
        public CharSequence getCharContent(boolean ignore) { return text; }
    }

    /** Keeps the classes it is asked to write. */
    static final class Memory extends ForwardingJavaFileManager<JavaFileManager> {
        final Map<String, byte[]> classes = new TreeMap<>();

        Memory(JavaFileManager fm) { super(fm); }

        @Override
        public JavaFileObject getJavaFileForOutput(Location l, String name, JavaFileObject.Kind kind, FileObject sibling) {
            return new SimpleJavaFileObject(URI.create("out:///" + name.replace('.', '/') + kind.extension), kind) {
                @Override
                public OutputStream openOutputStream() {
                    return new ByteArrayOutputStream() {
                        @Override
                        public void close() throws IOException {
                            super.close();
                            synchronized (classes) { classes.put(name.replace('.', '/') + ".class", toByteArray()); }
                        }
                    };
                }
            };
        }

        @Override
        public void close() {}
    }

    /** Compiles or fails with every message; used for the benchmark's own sources. */
    static Map<String, byte[]> compile(Map<String, String> sources, List<Path> classpath, String... options) throws IOException {
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diag = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = jc.getStandardFileManager(diag, null, null)) {
            fm.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
            Memory out = new Memory(fm);
            List<JavaFileObject> in = new ArrayList<>();
            sources.forEach((n, t) -> in.add(new Source(n, t)));
            List<String> opts = new ArrayList<>(List.of("-proc:none", "-Xlint:-options"));
            opts.addAll(List.of(options));
            if (!jc.getTask(null, out, diag, opts, null, in).call()) {
                StringBuilder sb = new StringBuilder("derlenemedi:\n");
                diag.getDiagnostics().stream().limit(40).forEach(d -> sb.append(d).append('\n'));
                throw new IllegalStateException(sb.toString());
            }
            return out.classes;
        }
    }

    private static final Pattern PACKAGE = Pattern.compile("^package ([\\w.]+);$", Pattern.MULTILINE);
    private static final Pattern TYPE = Pattern.compile("^(?:public |final |abstract |sealed )*(?:@?interface|class|enum|record) (\\w+)");

    /**
     * Splits the outline files into one source per type. A line "@21 text" counts only when the flavour is "21".
     * Every type sees every package of every outline file.
     */
    static Map<String, String> outlines(List<String> files, String flavour) {
        StringBuilder imports = new StringBuilder("import java.lang.annotation.*;\nimport java.nio.file.Path;\nimport java.util.*;\nimport java.util.concurrent.CompletableFuture;\nimport java.util.function.*;\n");
        List<String> kept = new ArrayList<>();
        for (String text : files) {
            StringBuilder sb = new StringBuilder();
            for (String line : text.split("\r?\n")) {
                if (line.startsWith("#")) continue;
                Matcher m = Pattern.compile("^(\\s*)@(\\d\\d) (.*)$").matcher(line);
                if (m.matches()) {
                    if (!m.group(2).equals(flavour)) continue;
                    line = m.group(1) + m.group(3);
                }
                sb.append(line).append('\n');
            }
            kept.add(sb.toString());
        }
        List<String> packages = new ArrayList<>();
        Map<String, String> bodies = new TreeMap<>();
        for (String text : kept) {
            String pkg = null, type = null;
            StringBuilder body = new StringBuilder();
            for (String line : (text + "package end;\n").split("\n")) {
                Matcher p = PACKAGE.matcher(line);
                boolean starts = !line.isEmpty() && !Character.isWhitespace(line.charAt(0)) && line.charAt(0) != '}';
                boolean previousClosed = body.toString().isBlank() || body.toString().stripTrailing().endsWith("}");
                if (starts && previousClosed && type != null) {
                    bodies.put(pkg.replace('.', '/') + "/" + type + ".java", body.toString());
                    body.setLength(0);
                    type = null;
                }
                if (p.matches()) {
                    pkg = p.group(1);
                    continue;
                }
                Matcher t = TYPE.matcher(line);
                if (starts && type == null && t.find()) type = t.group(1);
                body.append(line).append('\n');
            }
        }
        for (String k : bodies.keySet()) {
            String pkg = k.substring(0, k.lastIndexOf('/')).replace('/', '.');
            if (!packages.contains(pkg)) packages.add(pkg);
        }
        for (String p : packages) imports.append("import ").append(p).append(".*;\n");
        Map<String, String> r = new TreeMap<>();
        bodies.forEach((k, v) -> r.put(k, "package " + k.substring(0, k.lastIndexOf('/')).replace('/', '.') + ";\n" + imports + v));
        return r;
    }
}
