package com.jarglass.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import javax.lang.model.element.*;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.*;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Gives one class, method or field of a finished output another name: in the sources (javac says what each word refers
 * to), in the kept classes, in the text resources and in the symbol index. Methods that override each other change
 * together. The result is checked with the compiler before a single file is written; every step is remembered and can
 * be taken back.
 */
final class SourceRename {
    static final String HISTORY = "renames.json";

    /** kind: class, method, field; cls: internal name of the (declaring) class; name is unused for a class. */
    record Op(String kind, String cls, String name, String desc, String to) {}

    /** The user has to say yes first. */
    static final class Doubt extends IOException { Doubt(String m) { super(m); } }

    private record Unit(Path src, Path jar, Map<String, byte[]> classes) {}
    private record Word(String text, int pos, String key) {}
    private record Seen(Map<String, List<Word>> words, Map<String, Integer> errors, Map<String, String> firstError) {}

    private final Path root;
    private final Op op;
    private final List<Unit> units = new ArrayList<>();
    private final Map<String, ClassInfo> pool = new HashMap<>();
    private final Map<String, byte[]> bytes = new HashMap<>();
    private final Mappings map = new Mappings("elle", "intermediary");
    private final Set<String> targets = new HashSet<>();   // keys of what is being renamed
    private String old;                                    // the word in the sources
    private Map<String, List<String>> children;

    private SourceRename(Path root, Op op) { this.root = root; this.op = op; }

    // ------------------------------------------------------------------ commands

    static Map<String, Object> apply(Path root, Op op, boolean sure) throws IOException { return new SourceRename(root, op).run(sure, true); }

    static Map<String, Object> undo(Path root) throws IOException {
        JsonArray h = history(root);
        if (h.isEmpty()) throw new IOException("Geri alınacak ad değişikliği yok");
        JsonObject last = h.get(h.size() - 1).getAsJsonObject(), a = last.getAsJsonObject("after");
        String back = last.get("kind").getAsString().equals("class") ? ObfNames.simpleOf(last.get("cls").getAsString()) : last.get("name").getAsString();
        Map<String, Object> r = new SourceRename(root, new Op(last.get("kind").getAsString(), a.get("cls").getAsString(), a.get("name").getAsString(), a.get("desc").getAsString(), back)).run(true, false);
        h.remove(h.size() - 1);
        Files.writeString(root.resolve(OutputIndex.DIR).resolve(HISTORY), Out.GSON.toJson(h));
        r.put("left", h.size());
        return r;
    }

    static List<Op> remembered(Path root) {
        List<Op> l = new ArrayList<>();
        try {
            for (JsonElement e : history(root)) {
                JsonObject o = e.getAsJsonObject();
                l.add(new Op(o.get("kind").getAsString(), o.get("cls").getAsString(), o.get("name").getAsString(), o.get("desc").getAsString(), o.get("to").getAsString()));
            }
        } catch (IOException | RuntimeException broken) { l.clear(); }
        return l;
    }

    static JsonArray history(Path root) throws IOException {
        Path p = root.resolve(OutputIndex.DIR).resolve(HISTORY);
        return Files.isRegularFile(p) ? JsonParser.parseString(Files.readString(p)).getAsJsonArray() : new JsonArray();
    }

    // ------------------------------------------------------------------ one rename

    private Map<String, Object> run(boolean sure, boolean remember) throws IOException {
        load();
        if (!op.to.matches("[\\p{L}_$][\\p{L}\\p{N}_$]*") || !Mappings.ident(op.to).equals(op.to) || op.to.length() > 80) throw new IOException("“" + op.to + "” geçerli bir Java adı değil");
        ClassInfo c = pool.get(op.cls);
        if (c == null) throw new IOException("Sınıf bulunamadı: " + op.cls.replace('/', '.'));
        List<String> doubts = new ArrayList<>();
        switch (op.kind) {
            case "class" -> renameClass();
            case "field" -> renameField(c, op.name, op.desc, doubts);
            case "method" -> renameMethod(c, doubts);
            default -> throw new IOException("Bilinmeyen tür: " + op.kind);
        }
        if (!sure && !doubts.isEmpty()) throw new Doubt(String.join(" ", doubts));

        Path work = Files.createTempDirectory("jarglass-");
        try {
            // ---- classes
            List<Path> before = new ArrayList<>(), after = new ArrayList<>();
            JarRemapper remapper = new JarRemapper(map, null);
            for (Unit u : units) {
                // a copy: javac may keep the class path open for a while, and Windows does not replace open files
                before.add(Files.copy(u.jar, work.resolve("o" + after.size() + ".jar")));
                Path p = work.resolve(after.size() + ".jar");
                after.add(p);
                remapJar(u.classes, p, remapper);
            }
            // ---- sources
            Map<Path, byte[]> write = new LinkedHashMap<>();
            Set<Path> delete = new LinkedHashSet<>();
            List<Map<String, Object>> unsure = new ArrayList<>();
            int places = 0, files = 0;
            for (int i = 0; i < units.size(); i++) {
                Map<Path, String> texts = candidates(units.get(i), unsure);
                if (texts.isEmpty()) continue;
                List<Path> cp = first(before, i), cpAfter = first(after, i);
                Seen seen = look(texts, cp);
                Map<Path, String> changed = new LinkedHashMap<>();
                Map<String, List<Integer>> edits = new HashMap<>();
                boolean unique = unique();
                for (Map.Entry<Path, String> t : texts.entrySet()) {
                    List<Integer> at = new ArrayList<>();
                    for (Word w : seen.words.getOrDefault(t.getKey().toString(), List.of())) {
                        if (!w.text.equals(old)) continue;
                        if (targets.contains(w.key) || w.key.startsWith("?") && unique && w.key.endsWith(op.kind)) at.add(w.pos);
                        else if (w.key.startsWith("?") && (w.key.endsWith(op.kind) || op.kind.equals("class")) && unsure.size() < 200) unsure.add(place(t.getKey(), t.getValue(), w.pos));
                    }
                    Collections.sort(at);
                    edits.put(t.getKey().toString(), at);
                    StringBuilder b = new StringBuilder(t.getValue());
                    for (int k = at.size() - 1; k >= 0; k--) b.replace(at.get(k), at.get(k) + old.length(), op.to);
                    changed.put(t.getKey(), b.toString());
                    places += at.size();
                }
                verify(texts, changed, edits, seen, look(changed, cpAfter));
                for (Map.Entry<Path, String> t : changed.entrySet()) {
                    Path to = movedTo(units.get(i), t.getKey());
                    if (t.getValue().equals(texts.get(t.getKey())) && to.equals(t.getKey())) continue;
                    files++;
                    write.put(to, t.getValue().getBytes(StandardCharsets.UTF_8));
                    if (!to.equals(t.getKey())) delete.add(t.getKey());
                }
            }
            if (places == 0) throw new IOException("Kaynakta bu ada ait yer bulunamadı");
            resources(write, delete);
            for (int i = 0; i < units.size(); i++) write.put(units.get(i).jar, Files.readAllBytes(after.get(i)));
            libraries(write, remapper);
            symbols(write);
            table(write);
            String cls = map.mapClass(op.cls), desc = op.desc.isEmpty() ? "" : descriptor(op.desc);
            if (remember) {
                JsonArray h = history(root);
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("kind", op.kind);
                e.put("cls", op.cls);
                e.put("name", op.name);
                e.put("desc", op.desc);
                e.put("to", op.to);
                e.put("after", Map.of("cls", cls, "name", op.kind.equals("class") ? "" : op.to, "desc", desc));
                h.add(Out.GSON.toJsonTree(e));
                write.put(root.resolve(OutputIndex.DIR).resolve(HISTORY), Out.GSON.toJson(h).getBytes(StandardCharsets.UTF_8));
            }
            commit(write, delete);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("kind", op.kind);
            r.put("from", old);
            r.put("to", op.to);
            r.put("cls", cls);
            r.put("files", files);
            r.put("places", places);
            r.put("unsure", unsure);
            r.put("left", history(root).size());
            Map<String, String> moved = new LinkedHashMap<>();
            for (Path d : delete) if (d.toString().endsWith(".java")) for (Unit u : units) if (d.startsWith(u.src)) moved.put(slash(d), slash(movedTo(u, d)));
            r.put("moved", moved);
            return r;
        } finally {
            DecompileJob.deleteTree(work);
        }
    }

    private String slash(Path p) { return root.relativize(p).toString().replace('\\', '/'); }

    private static List<Path> first(List<Path> l, int i) {
        List<Path> r = new ArrayList<>(l);
        r.add(0, r.remove(i));
        return r;
    }

    private void load() throws IOException {
        JsonObject m = JsonParser.parseString(Files.readString(root.resolve(OutputIndex.MARKER))).getAsJsonObject();
        List<Path> jars = OutputIndex.jars(root);
        for (int i = 0; i < jars.size(); i++) {
            Path src = root.resolve(m.getAsJsonArray("units").get(i).getAsJsonObject().get("src").getAsString()).normalize();
            if (!src.startsWith(root)) throw new IOException("Geçersiz kaynak yolu");
            Map<String, byte[]> classes = new LinkedHashMap<>();
            try (ZipFile zf = new ZipFile(jars.get(i).toFile())) {
                for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    try (InputStream in = zf.getInputStream(e)) { classes.put(e.getName(), in.readAllBytes()); }
                }
            }
            units.add(new Unit(src, jars.get(i), classes));
            for (Map.Entry<String, byte[]> e : classes.entrySet()) if (e.getKey().endsWith(".class")) try {
                ClassInfo c = ClassInfo.read(e.getValue());
                if (pool.putIfAbsent(c.name, c) == null) bytes.put(c.name, e.getValue());
            } catch (RuntimeException unreadable) { /* nothing to rename in it */ }
        }
        map.pool = pool;
        children = new HashMap<>();
        for (ClassInfo c : pool.values()) for (String s : parents(c)) children.computeIfAbsent(s, k -> new ArrayList<>()).add(c.name);
    }

    private static List<String> parents(ClassInfo c) {
        List<String> l = new ArrayList<>(List.of(c.interfaces));
        if (c.superName != null) l.add(c.superName);
        return l;
    }

    // ------------------------------------------------------------------ what changes

    private void renameClass() throws IOException {
        int cut = Math.max(op.cls.lastIndexOf('/'), op.cls.lastIndexOf('$')) + 1;
        old = op.cls.substring(cut);
        if (old.isEmpty() || Character.isDigit(old.charAt(0))) throw new IOException("Adsız sınıfa ad verilemez");
        if (op.to.indexOf('$') >= 0) throw new IOException("Sınıf adında $ olamaz");
        String to = op.cls.substring(0, cut) + op.to;
        if (to.equals(op.cls)) throw new IOException("Ad zaten bu");
        for (String n : pool.keySet()) {
            if (n.equalsIgnoreCase(to) && !n.equals(op.cls)) throw new IOException("Bu adda bir sınıf zaten var: " + n.replace('/', '.'));
            if (n.startsWith(to + "/")) throw new IOException("Bu adda bir paket var: " + to.replace('/', '.'));
        }
        for (String part : op.cls.substring(op.cls.lastIndexOf('/') + 1, Math.max(op.cls.lastIndexOf('/') + 1, cut)).split("\\$")) if (part.equals(op.to)) throw new IOException("İç sınıf dış sınıfıyla aynı adı taşıyamaz");
        for (String n : pool.keySet()) if (n.startsWith(op.cls + "$") && ObfNames.simpleOf(n).equals(op.to)) throw new IOException("Sınıfın içinde bu adda bir sınıf var");
        if (ObfNames.Jdk.methods("java/lang/" + op.to) != null) throw new IOException("“" + op.to + "” java.lang içinde de var; karışmaması için başka bir ad seç");
        if (!SafePaths.segment(op.to).equals(op.to)) throw new IOException("Windows bu adda bir dosyaya izin vermiyor");
        map.classes.put(op.cls, to);
        targets.add("C " + op.cls);
    }

    private void renameField(ClassInfo c, String name, String desc, List<String> doubts) throws IOException {
        old = name;
        if (name.equals(op.to)) throw new IOException("Ad zaten bu");
        if (!c.hasField(name, desc)) throw new IOException("Alan bulunamadı: " + name);
        for (String n : around(c.name)) if (pool.get(n).hasField(op.to)) throw new IOException("Bu adda bir alan zaten var: " + n.replace('/', '.') + "." + op.to);
        if (c.fields.stream().filter(x -> x.name.equals(name)).count() > 1) throw new IOException("Sınıfta bu adda birden çok alan var; JAR'ı “Karartılmış isimleri düzelt” açıkken yeniden çıkar");
        map.ownerFields.put(c.name + " " + name + " " + desc, op.to);
        targets.add("F " + c.name + " " + name);
        ClassInfo.Member f = null;
        for (ClassInfo.Member x : c.fields) if (x.name.equals(name) && x.desc.equals(desc)) f = x;
        if (c.superName != null && c.superName.equals("java/lang/Enum") && f.isStatic() && desc.equals("L" + c.name + ";")) doubts.add("Enum sabitinin adı name() ve valueOf() sonucunu da değiştirir.");
        if ("java/lang/Record".equals(c.superName) && !f.isStatic()) { // a component is a field, a method and a parameter
            targets.add("A " + c.name + " " + name);
            if (c.method(name, "()" + desc) != null) family(c, name, "()" + desc, doubts);
        }
        mixin(c, doubts);
    }

    private void renameMethod(ClassInfo c, List<String> doubts) throws IOException {
        if (op.name.startsWith("<")) throw new IOException("Kurucunun adı sınıfın adıdır; sınıfı yeniden adlandır");
        if (c.method(op.name, op.desc) == null) throw new IOException("Metot bulunamadı: " + op.name + op.desc);
        if ("java/lang/Record".equals(c.superName) && op.desc.startsWith("()") && c.hasField(op.name, op.desc.substring(2))) { renameField(c, op.name, op.desc.substring(2), doubts); return; }
        old = op.name;
        if (op.name.equals(op.to)) throw new IOException("Ad zaten bu");
        if ("java/lang/Enum".equals(c.superName) && (op.name.equals("values") && op.desc.startsWith("()") || op.name.equals("valueOf"))) throw new IOException("Bu metodu derleyici üretiyor, adı değişmez");
        if (op.name.equals("main") && op.desc.equals("([Ljava/lang/String;)V")) doubts.add("Bu, programın başlangıç metodu.");
        family(c, op.name, op.desc, doubts);
        mixin(c, doubts);
    }

    private void mixin(ClassInfo c, List<String> doubts) {
        if (ClassScan.of(bytes.get(c.name)).utf8.contains("Lorg/spongepowered/asm/mixin/Mixin;")) doubts.add("Sınıf bir mixin; ad oyundaki bir üyeyi gösteriyorsa mixin çalışmaz olur.");
    }

    /** Every method that shares its name with this one because they override each other. */
    private void family(ClassInfo start, String name, String desc, List<String> doubts) throws IOException {
        Deque<String[]> todo = new ArrayDeque<>(List.<String[]>of(new String[]{start.name, desc}));
        Set<String> done = new LinkedHashSet<>();
        Set<String> unknown = new TreeSet<>();
        while (!todo.isEmpty()) {
            String[] at = todo.poll();
            ClassInfo c = pool.get(at[0]);
            ClassInfo.Member m = c.method(name, at[1]);
            if (m == null || !done.add(at[0] + " " + at[1])) continue;
            if ((m.access & Opcodes.ACC_NATIVE) != 0) throw new IOException("Native metodun adı değiştirilemez: yerel kitaplık onu bu adla arar");
            Set<String> near = around(c.name);
            for (String n : near) for (ClassInfo.Member o : pool.get(n).methods)
                if (o.name.equals(op.to) && Arrays.equals(Type.getArgumentTypes(o.desc), Type.getArgumentTypes(at[1]))) throw new IOException("Aynı ad ve parametrelerle bir metot zaten var: " + n.replace('/', '.') + "." + op.to);
            if (m.isPrivate() || m.isStatic()) continue;
            for (String other : bridged(c.name, name, at[1])) todo.add(new String[]{c.name, other});
            for (String below : below(c.name)) for (String up : above(below)) {
                ClassInfo u = pool.get(up);
                if (u == null) {
                    Set<String> known = ObfNames.Jdk.methods(up);
                    if (known == null) unknown.add(up);
                    else if (known.contains(name + at[1])) throw new IOException("Bu metot " + up.replace('/', '.') + " içinden geliyor; adı değiştirilemez");
                    continue;
                }
                ClassInfo.Member o = u.method(name, at[1]);
                if (o != null && !o.isPrivate() && !o.isStatic()) todo.add(new String[]{up, at[1]});
            }
        }
        for (String d : done) {
            String owner = d.substring(0, d.indexOf(' ')), md = d.substring(d.indexOf(' ') + 1);
            map.ownerMethods.put(owner + " " + name + " " + md, op.to);
            targets.add("M " + owner + " " + name + " " + md);
        }
        if (!unknown.isEmpty()) doubts.add("Üst sınıf bu JAR'da yok (" + unknown.iterator().next().replace('/', '.') + "). Metot oradan geliyorsa adını değiştirmek kodu bozar.");
    }

    /** Descriptors of methods of the class tied to this one by a compiler-made bridge, in either direction. */
    private List<String> bridged(String cls, String name, String desc) {
        List<String> r = new ArrayList<>();
        ClassNode n = new ClassNode();
        new ClassReader(bytes.get(cls)).accept(n, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        for (MethodNode m : n.methods) {
            if (!m.name.equals(name) || (m.access & Opcodes.ACC_BRIDGE) == 0) continue;
            for (AbstractInsnNode i : m.instructions) if (i instanceof MethodInsnNode k && k.name.equals(name) && !k.desc.equals(m.desc)) {
                if (m.desc.equals(desc)) r.add(k.desc);
                else if (k.desc.equals(desc)) r.add(m.desc);
            }
        }
        return r;
    }

    private Set<String> below(String c) {
        Set<String> r = new LinkedHashSet<>();
        Deque<String> q = new ArrayDeque<>(List.of(c));
        while (!q.isEmpty()) { String x = q.poll(); if (r.add(x)) q.addAll(children.getOrDefault(x, List.of())); }
        return r;
    }

    private Set<String> above(String c) {
        Set<String> r = new LinkedHashSet<>();
        Deque<String> q = new ArrayDeque<>(List.of(c));
        while (!q.isEmpty()) { String x = q.poll(); if (r.add(x) && pool.containsKey(x)) q.addAll(parents(pool.get(x))); }
        r.add("java/lang/Object");
        return r;
    }

    private Set<String> around(String c) {
        Set<String> r = new LinkedHashSet<>();
        for (String b : below(c)) for (String a : above(b)) if (pool.containsKey(a)) r.add(a);
        return r;
    }

    /** Names only JarGlass or a mapping gives. */
    private static final Pattern GIVEN = Pattern.compile("(?:field|method|m|f|func|class)_.*\\d+.*");

    /** No other member of that kind in the whole output is called like this one: an unresolved word can only mean it. */
    private boolean unique() {
        for (ClassInfo c : pool.values()) switch (op.kind) {
            case "class" -> { if (ObfNames.simpleOf(c.name).equals(old) && !c.name.equals(op.cls)) return false; }
            case "field" -> { for (ClassInfo.Member f : c.fields) if (f.name.equals(old) && !targets.contains("F " + c.name + " " + old)) return false; }
            default -> { for (ClassInfo.Member m : c.methods) if (m.name.equals(old) && !targets.contains("M " + c.name + " " + old + " " + m.desc)) return false; }
        }
        // a library or the JDK may have one as well
        return !op.kind.equals("class") && GIVEN.matcher(old).matches();
    }

    // ------------------------------------------------------------------ sources

    private Map<Path, String> candidates(Unit u, List<Map<String, Object>> unsure) throws IOException {
        Map<Path, String> r = new TreeMap<>();
        if (!Files.isDirectory(u.src)) return r;
        Pattern word = Pattern.compile("(?<![\\w$])(?:" + Pattern.quote(old) + "|" + Pattern.quote(op.to) + ")(?![\\w$])");
        List<Path> files;
        try (Stream<Path> s = Files.walk(u.src)) { files = s.filter(Files::isRegularFile).toList(); }
        for (Path p : files) {
            boolean kotlin = p.toString().endsWith(".kt");
            if (!kotlin && !p.toString().endsWith(".java")) continue;
            String text = Files.readString(p);
            var m = word.matcher(text);
            if (!m.find()) continue;
            if (!kotlin) r.put(p, text);
            else if (unsure.size() < 200) unsure.add(place(p, text, m.start()));
        }
        return r;
    }

    private Map<String, Object> place(Path p, String text, int pos) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", slash(p));
        m.put("line", (int) text.substring(0, pos).chars().filter(c -> c == '\n').count() + 1);
        return m;
    }

    private Path movedTo(Unit u, Path file) {
        if (!op.kind.equals("class") || !file.getFileName().toString().equals(old + ".java")) return file;
        String rel = u.src.relativize(file).toString().replace('\\', '/');
        String cls = rel.substring(0, rel.length() - 5);
        return cls.equals(op.cls) || cls.endsWith("/" + op.cls) ? file.resolveSibling(op.to + ".java") : file;
    }

    private static final class Text extends SimpleJavaFileObject {
        final String text;
        Text(Path p, String text) { super(URI.create("string:///" + UUID.randomUUID() + "/" + p.getFileName().toString().replaceAll("[^\\w.$]", "_")), Kind.SOURCE); this.text = text; }
        @Override public CharSequence getCharContent(boolean ignore) { return text; }
        @Override public boolean isNameCompatible(String simple, Kind kind) { return true; }
    }

    /** Lets javac resolve the given files against the classes; reports every occurrence of the old and the new word. */
    private Seen look(Map<Path, String> texts, List<Path> classpath) throws IOException {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) throw new IOException("Java derleyicisi yok; yeniden adlandırma yapılamıyor");
        Seen seen = new Seen(new HashMap<>(), new HashMap<>(), new HashMap<>());
        Map<Text, String> path = new IdentityHashMap<>();
        Map<String, Text> byUri = new HashMap<>();
        for (Map.Entry<Path, String> t : texts.entrySet()) { Text x = new Text(t.getKey(), t.getValue()); path.put(x, t.getKey().toString()); byUri.put(x.toUri().toString(), x); }
        DiagnosticListener<JavaFileObject> errors = d -> {
            if (d.getKind() != Diagnostic.Kind.ERROR || d.getSource() == null) return;
            String p = path.get(byUri.get(d.getSource().toUri().toString()));
            if (p == null) return;
            seen.errors.merge(p, 1, Integer::sum);
            seen.firstError.putIfAbsent(p, d.getLineNumber() + ". satır: " + d.getMessage(Locale.ROOT).lines().findFirst().orElse(""));
        };
        List<String> options = new ArrayList<>(List.of("-proc:none", "-implicit:none", "-nowarn", "-Xlint:none", "-Xmaxerrs", "100000", "-XDshould-stop.ifError=FLOW"));
        if (Runtime.version().feature() > 21) options.addAll(List.of("-source", "21"));
        try (StandardJavaFileManager fm = javac.getStandardFileManager(errors, Locale.ROOT, StandardCharsets.UTF_8)) {
            fm.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
            fm.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
            JavacTask task = (JavacTask) javac.getTask(java.io.Writer.nullWriter(), fm, errors, options, null, path.keySet());
            Trees trees = Trees.instance(task);
            List<CompilationUnitTree> parsed = new ArrayList<>();
            for (CompilationUnitTree cu : task.parse()) parsed.add(cu);
            try { task.analyze(); } catch (RuntimeException | StackOverflowError | AssertionError stopped) { throw new IOException("Derleyici kaynakları inceleyemedi: " + stopped); }
            for (CompilationUnitTree cu : parsed) {
                Text x = byUri.get(cu.getSourceFile().toUri().toString());
                List<Word> words = new ArrayList<>();
                new Finder(trees, task.getElements(), task.getTypes(), cu, x.text, words).scan(cu, null);
                Map<Integer, Word> once = new TreeMap<>();
                for (Word w : words) once.merge(w.pos, w, (a, b) -> a.key.startsWith("?") ? b : a);
                seen.words.put(path.get(x), new ArrayList<>(once.values()));
            }
        }
        return seen;
    }

    /** Every word of interest with what it refers to: "C class", "F owner name", "M owner name desc", "A" record parameter, "L" local, "P" package, "?kind" unknown. */
    private final class Finder extends TreePathScanner<Void, Void> {
        final Trees trees; final Elements elements; final Types types; final CompilationUnitTree cu; final String src; final List<Word> out; final SourcePositions pos;

        Finder(Trees trees, Elements elements, Types types, CompilationUnitTree cu, String src, List<Word> out) {
            this.trees = trees; this.elements = elements; this.types = types; this.cu = cu; this.src = src; this.out = out; pos = trees.getSourcePositions();
        }

        private int start(Tree t) { return t == null ? -1 : (int) pos.getStartPosition(cu, t); }
        private int end(Tree t) { return t == null ? -1 : (int) pos.getEndPosition(cu, t); }
        private boolean wanted(CharSequence n) { return old.contentEquals(n) || op.to.contentEquals(n); }

        private void add(String name, int at, String key) {
            if (at >= 0 && at + name.length() <= src.length() && src.startsWith(name, at)) out.add(new Word(name, at, key));
        }

        @Override
        public Void visitIdentifier(IdentifierTree t, Void v) {
            if (wanted(t.getName())) add(t.getName().toString(), start(t), key(element(), call(getCurrentPath()) ? "method" : "field"));
            return super.visitIdentifier(t, v);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree t, Void v) {
            if (wanted(t.getIdentifier())) {
                String n = t.getIdentifier().toString();
                String k = key(element(), call(getCurrentPath()) ? "method" : "field");
                if (k.startsWith("?") && getCurrentPath().getParentPath().getLeaf() instanceof ImportTree i && i.isStatic()) k = imported(t, n);
                add(n, end(t) - n.length(), k);
            }
            return super.visitMemberSelect(t, v);
        }

        /** "import static a.B.name" may bring in several members at once. */
        private String imported(MemberSelectTree t, String name) {
            Element q = trees.getElement(new TreePath(getCurrentPath(), t.getExpression()));
            if (!(q instanceof TypeElement type)) return "?";
            String owner = binary(type);
            for (String up : pool.containsKey(owner) ? above(owner) : Set.of(owner)) for (String k : targets) if (k.startsWith("M " + up + " " + name + " ") || k.equals("F " + up + " " + name)) return k;
            return "S " + owner + " " + name;
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree t, Void v) {
            if (wanted(t.getName())) add(t.getName().toString(), end(t) - t.getName().length(), key(element(), "method"));
            return super.visitMemberReference(t, v);
        }

        @Override
        public Void visitVariable(VariableTree t, Void v) {
            if (wanted(t.getName())) {
                String n = t.getName().toString();
                Element e = element();
                int from = e != null && e.getKind() == ElementKind.ENUM_CONSTANT ? Math.max(start(t), end(t.getModifiers())) : Math.max(start(t), end(t.getType()));
                add(n, word(n, from, end(t)), key(e, "field"));
            }
            return super.visitVariable(t, v);
        }

        @Override
        public Void visitMethod(MethodTree t, Void v) {
            Element e = element();
            boolean ctor = t.getReturnType() == null;
            String n = ctor ? e == null ? "" : e.getEnclosingElement().getSimpleName().toString() : t.getName().toString();
            if (wanted(n) && end(t) > 0) {
                int from = Math.max(start(t), Math.max(end(t.getModifiers()), end(t.getReturnType())));
                for (Tree p : t.getTypeParameters()) from = Math.max(from, end(p));
                add(n, word(n, from, end(t)), ctor ? key(e.getEnclosingElement(), "class") : key(e, "method"));
            }
            return super.visitMethod(t, v);
        }

        @Override
        public Void visitClass(ClassTree t, Void v) {
            if (wanted(t.getSimpleName())) add(t.getSimpleName().toString(), word(t.getSimpleName().toString(), Math.max(start(t), end(t.getModifiers())), end(t)), key(element(), "class"));
            return super.visitClass(t, v);
        }

        private Element element() {
            try { return trees.getElement(getCurrentPath()); } catch (RuntimeException | AssertionError broken) { return null; }
        }

        private static boolean call(TreePath p) { return p.getParentPath() != null && p.getParentPath().getLeaf() instanceof MethodInvocationTree m && m.getMethodSelect() == p.getLeaf(); }

        private String key(Element e, String kind) {
            if (e == null || e.asType() != null && e.asType().getKind() == TypeKind.ERROR) return "?" + kind;
            switch (e.getKind()) {
                case CLASS, INTERFACE, ENUM, RECORD, ANNOTATION_TYPE: return "C " + binary((TypeElement) e);
                case PACKAGE: return "P " + e;
                case METHOD: {
                    if (!(e.getEnclosingElement() instanceof TypeElement o)) return "?" + kind;
                    String owner = binary(o), name = e.getSimpleName().toString(), desc = descriptor((ExecutableElement) e), k = "M " + owner + " " + name + " " + desc;
                    ClassInfo c = pool.get(owner);
                    if (c == null || c.method(name, desc) != null || name.equals(op.to) && c.method(old, desc) != null) return k;
                    // the source says it a little differently than the bytecode: the only one with as many parameters
                    int args = Type.getArgumentTypes(desc).length;
                    String only = null;
                    for (ClassInfo.Member m : c.methods) if (m.name.equals(name) && Type.getArgumentTypes(m.desc).length == args && (m.access & Opcodes.ACC_BRIDGE) == 0) { if (only != null) return "?" + kind; only = m.desc; }
                    return only == null ? k : "M " + owner + " " + name + " " + only;
                }
                case FIELD, ENUM_CONSTANT, RECORD_COMPONENT: return e.getEnclosingElement() instanceof TypeElement o ? "F " + binary(o) + " " + e.getSimpleName() : "?" + kind;
                case PARAMETER: {
                    Element m = e.getEnclosingElement();
                    if (m != null && m.getKind() == ElementKind.CONSTRUCTOR && m.getEnclosingElement().getKind() == ElementKind.RECORD) return "A " + binary((TypeElement) m.getEnclosingElement()) + " " + e.getSimpleName();
                    return "L";
                }
                default: return "L";
            }
        }

        private String binary(TypeElement t) { return elements.getBinaryName(t).toString().replace('.', '/'); }

        private String descriptor(ExecutableElement m) {
            StringBuilder b = new StringBuilder("(");
            for (VariableElement p : m.getParameters()) type(p.asType(), b);
            type(m.getReturnType(), b.append(')'));
            return b.toString();
        }

        private void type(TypeMirror t, StringBuilder b) {
            switch (t.getKind()) {
                case VOID -> b.append('V');
                case BOOLEAN -> b.append('Z');
                case BYTE -> b.append('B');
                case SHORT -> b.append('S');
                case CHAR -> b.append('C');
                case INT -> b.append('I');
                case LONG -> b.append('J');
                case FLOAT -> b.append('F');
                case DOUBLE -> b.append('D');
                case ARRAY -> type(((ArrayType) t).getComponentType(), b.append('['));
                default -> {
                    TypeMirror e = types.erasure(t);
                    b.append('L').append(e instanceof DeclaredType d && d.asElement() instanceof TypeElement x ? binary(x) : "?").append(';');
                }
            }
        }

        private int word(String n, int from, int to) { return SourceRename.word(src, n, from, to); }
    }

    /** Position of the word n as an identifier of its own, outside comments and literals; -1 when there is none. */
    static int word(String s, String n, int from, int to) {
        for (int i = Math.max(0, from); i < to; ) {
            char c = s.charAt(i);
            if (s.startsWith("//", i)) { int e = s.indexOf('\n', i); if (e < 0) return -1; i = e; }
            else if (s.startsWith("/*", i)) { int e = s.indexOf("*/", i + 2); if (e < 0) return -1; i = e + 2; }
            else if (s.startsWith("\"\"\"", i)) { int e = i + 3; while (e < to && !s.startsWith("\"\"\"", e)) e += s.charAt(e) == '\\' ? 2 : 1; i = e + 3; }
            else if (c == '"' || c == '\'') { int e = i + 1; while (e < to && s.charAt(e) != c) e += s.charAt(e) == '\\' ? 2 : 1; i = e + 1; }
            else if (Character.isJavaIdentifierPart(c)) {
                int e = i;
                while (e < to && Character.isJavaIdentifierPart(s.charAt(e))) e++;
                if (e - i == n.length() && s.startsWith(n, i)) return i;
                i = Math.max(e, i + 1);
            } else i++;
        }
        return -1;
    }

    /** Every word must still mean what it meant; a local variable of the new name, for example, would silently take over. */
    private void verify(Map<Path, String> before, Map<Path, String> after, Map<String, List<Integer>> edits, Seen was, Seen is) throws IOException {
        Set<String> now = new HashSet<>();
        for (String t : targets) now.add(moved(t));
        int step = op.to.length() - old.length();
        for (Path p : before.keySet()) {
            String f = p.toString();
            List<Integer> at = edits.get(f);
            Map<Integer, Word> found = new HashMap<>();
            for (Word w : is.words.getOrDefault(f, List.of())) found.put(w.pos, w);
            for (Word w : was.words.getOrDefault(f, List.of())) {
                if (w.key.startsWith("?")) continue;
                int done = 0;
                for (int e : at) if (e < w.pos) done++;
                Word n = found.get(w.pos + done * step);
                boolean changed = Collections.binarySearch(at, w.pos) >= 0;
                if (n != null && (changed ? now.contains(n.key) : n.key.equals(moved(w.key)))) continue;
                throw new IOException("“" + op.to + "” burada başka bir şeyle karışıyor, başka bir ad seç: " + slash(p) + ", " + place(p, before.get(p), w.pos).get("line") + ". satır");
            }
            if (is.errors.getOrDefault(f, 0) > was.errors.getOrDefault(f, 0))
                throw new IOException("Bu adla kaynak derlenmez oluyor, başka bir ad seç: " + slash(p) + ", " + is.firstError.get(f));
        }
    }

    /** A key as it reads once the new names are in place. */
    private String moved(String key) {
        String[] p = key.split(" ");
        return switch (p[0]) {
            case "C" -> "C " + map.mapClass(p[1]);
            case "F" -> "F " + map.mapClass(p[1]) + " " + (targets.contains(key) ? op.to : p[2]);
            case "A" -> "A " + map.mapClass(p[1]) + " " + (targets.contains(key) ? op.to : p[2]);
            case "S" -> "S " + map.mapClass(p[1]) + " " + p[2];
            case "M" -> "M " + map.mapClass(p[1]) + " " + (targets.contains(key) ? op.to : p[2]) + " " + descriptor(p[3]);
            default -> key;
        };
    }

    private String descriptor(String d) { return descriptor(d, map); }

    private static String descriptor(String d, Mappings map) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < d.length(); i++) {
            char c = d.charAt(i);
            b.append(c);
            if (c != 'L') continue;
            int e = d.indexOf(';', i);
            b.append(map.mapClass(d.substring(i + 1, e))).append(';');
            i = e;
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ classes, resources, index

    private void remapJar(Map<String, byte[]> classes, Path to, JarRemapper remapper) throws IOException {
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(to))) {
            for (Map.Entry<String, byte[]> e : classes.entrySet()) {
                String n = e.getKey();
                byte[] b = e.getValue();
                if (n.endsWith(".class")) {
                    n = map.mapClass(n.substring(0, n.length() - 6)) + ".class";
                    if (mentions(b)) b = remapper.remap(b);
                }
                z.putNextEntry(new ZipEntry(n));
                z.write(b);
                z.closeEntry();
            }
        }
    }

    private boolean mentions(byte[] b) {
        String what = op.kind.equals("class") ? op.cls : old;
        for (String s : ClassScan.of(b).utf8) if (s.contains(what)) return true;
        return false;
    }

    private void resources(Map<Path, byte[]> write, Set<Path> delete) throws IOException {
        List<String> tops = new ArrayList<>();
        for (String n : pool.keySet()) if (n.indexOf('$', n.lastIndexOf('/') + 2) < 0) tops.add(n);
        TextNames names = new TextNames(map, tops);
        for (Unit u : units) {
            Path dir = u.src.resolveSibling("resources");
            if (!Files.isDirectory(dir)) continue;
            List<Path> files;
            try (Stream<Path> s = Files.walk(dir)) { files = s.filter(Files::isRegularFile).toList(); }
            for (Path p : files) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (rel.startsWith("assets/") || rel.startsWith("data/")) continue;
                byte[] b = Files.readAllBytes(p), t = names.translate(rel, b);
                Path to = dir.resolve(names.entry(rel)).normalize();
                if (t == b && to.equals(p)) continue;
                write.put(to, t);
                if (!to.equals(p)) delete.add(p);
            }
        }
    }

    /** The Gradle project compiles against copies of the nested jars. */
    private void libraries(Map<Path, byte[]> write, JarRemapper remapper) throws IOException {
        Path dir = root.resolve("libs");
        if (!Files.isDirectory(dir)) return;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path p : s) {
                Map<String, byte[]> classes = new LinkedHashMap<>();
                boolean any = false;
                try (ZipFile zf = new ZipFile(p.toFile())) {
                    for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                        ZipEntry e = en.nextElement();
                        if (e.isDirectory()) continue;
                        byte[] b = zf.getInputStream(e).readAllBytes();
                        classes.put(e.getName(), b);
                        any |= e.getName().endsWith(".class") && mentions(b);
                    }
                }
                if (!any) continue;
                Path t = Files.createTempFile("jarglass-", ".jar");
                try { remapJar(classes, t, remapper); write.put(p, Files.readAllBytes(t)); } finally { Files.deleteIfExists(t); }
            }
        }
    }

    private void symbols(Map<Path, byte[]> write) throws IOException {
        Path p = root.resolve(OutputIndex.DIR).resolve(OutputIndex.SYMBOLS);
        StringBuilder b = new StringBuilder();
        for (String line : Files.readAllLines(p)) {
            if (line.isEmpty()) continue;
            JsonObject c = JsonParser.parseString(line).getAsJsonObject();
            String n = c.get("n").getAsString();
            c.addProperty("n", map.mapClass(n));
            if (c.has("s")) c.addProperty("s", map.mapClass(c.get("s").getAsString()));
            if (c.has("i")) { JsonArray i = c.getAsJsonArray("i"); for (int k = 0; k < i.size(); k++) i.set(k, new com.google.gson.JsonPrimitive(map.mapClass(i.get(k).getAsString()))); }
            Path file = root.resolve(c.get("p").getAsString());
            for (Unit u : units) if (file.startsWith(u.src)) { c.addProperty("p", slash(movedTo(u, file))); break; }
            for (String k : List.of("m", "f")) for (JsonElement e : c.getAsJsonArray(k)) {
                JsonArray a = e.getAsJsonArray();
                String name = a.get(0).getAsString(), desc = a.get(1).getAsString();
                a.set(0, new com.google.gson.JsonPrimitive(k.equals("m") ? map.resolveMethod(n, name, desc) : map.resolveField(n, name, desc)));
                a.set(1, new com.google.gson.JsonPrimitive(descriptor(desc)));
            }
            b.append(Out.GSON.toJson(c)).append('\n');
        }
        write.put(p, b.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** The table of replaced machine-made names keeps telling the truth. */
    private void table(Map<Path, byte[]> write) throws IOException {
        Path p = root.resolve(DecompileJob.NAME_TABLE);
        if (!Files.isRegularFile(p)) return;
        List<String> lines = Files.readAllLines(p);
        Mappings then = new Mappings("", "intermediary"); // jar name -> name before this rename
        for (String l : lines) { String[] c = l.split("\t", -1); if (c.length > 5 && c[0].equals("sınıf")) then.classes.put(c[2].replace('.', '/'), c[5].replace('.', '/')); }
        StringBuilder b = new StringBuilder();
        for (String l : lines) {
            String[] c = l.split("\t", -1);
            if (c.length > 6 && c[0].equals("sınıf")) {
                String to = map.mapClass(c[5].replace('.', '/')).replace('/', '.');
                if (!to.equals(c[5]) && c[5].equals(op.cls.replace('/', '.'))) c[6] = "elle";
                c[5] = to;
            } else if (c.length > 6 && !c[0].equals("tür")) {
                String owner = c[4].replace('.', '/'), save = c[5];
                String desc = descriptor(c[3], then);
                c[5] = c[0].equals("metot") ? map.resolveMethod(owner, save, desc) : map.resolveField(owner, save, desc);
                if (!c[5].equals(save)) c[6] = "elle";
                c[4] = map.mapClass(owner).replace('/', '.');
            }
            b.append(String.join("\t", c)).append('\n');
        }
        write.put(p, b.toString().getBytes(StandardCharsets.UTF_8));
    }

    private interface FileStep { void run() throws IOException; }

    /** On Windows a virus scanner or indexer holds a freshly written file for a moment; that is no reason to give up. */
    private static void patiently(FileStep step) throws IOException {
        for (int i = 1; ; i++)
            try {
                step.run();
                return;
            } catch (NoSuchFileException | DirectoryNotEmptyException e) {
                throw e;
            } catch (FileSystemException e) {
                if (i == 15) throw e;
                try { Thread.sleep(20L * i); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); throw e; }
            }
    }

    /** All or nothing: what was there is put back when a file cannot be written. */
    private static void commit(Map<Path, byte[]> write, Set<Path> delete) throws IOException {
        Map<Path, byte[]> was = new LinkedHashMap<>();
        try {
            for (Path p : delete) { was.put(p, Files.readAllBytes(p)); patiently(() -> Files.delete(p)); }
            for (Map.Entry<Path, byte[]> e : write.entrySet()) {
                Path p = e.getKey();
                was.putIfAbsent(p, Files.exists(p) ? Files.readAllBytes(p) : null);
                Files.createDirectories(p.getParent());
                Path part = p.resolveSibling(p.getFileName() + ".part");
                try (OutputStream o = Files.newOutputStream(part)) { o.write(e.getValue()); }
                patiently(() -> Files.move(part, p, StandardCopyOption.REPLACE_EXISTING));
            }
        } catch (IOException failed) {
            for (Map.Entry<Path, byte[]> e : was.entrySet()) try {
                patiently(() -> { if (e.getValue() == null) Files.deleteIfExists(e.getKey()); else Files.write(e.getKey(), e.getValue()); });
            } catch (IOException lost) { failed.addSuppressed(lost); }
            throw new IOException("Dosyalar yazılamadı, her şey eski haline döndürüldü: " + failed.getMessage(), failed);
        }
    }
}
