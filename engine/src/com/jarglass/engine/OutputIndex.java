package com.jarglass.engine;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * What the code browser needs besides the sources, kept in the hidden folder {@code .jarglass.d} of an output:
 * the exact classes the sources were written from (deobfuscated and renamed) and a symbol table (one JSON per line).
 * The marker file {@code .jarglass} says whether the output is complete and which archive belongs to which folder.
 */
final class OutputIndex {
    static final String MARKER = ".jarglass";
    static final String DIR = ".jarglass.d";
    static final String SYMBOLS = "symbols.jsonl";

    private OutputIndex() {}

    /** One archive of the output: its label, source folder, classes and (class -> written file). */
    record Archive(String label, Path src, Path classes, Map<String, Path> files) {}

    static void begin(Path root, Path input) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("complete", false);
        m.put("input", input.toString());
        Files.writeString(root.resolve(MARKER), Out.GSON.toJson(m) + "\n");
    }

    static void finish(Path root, Path input, List<Archive> archives) throws IOException {
        Path dir = root.resolve(DIR);
        Files.createDirectories(dir);
        List<Map<String, Object>> units = new ArrayList<>();
        try (BufferedWriter w = Files.newBufferedWriter(dir.resolve(SYMBOLS), StandardCharsets.UTF_8)) {
            for (Archive a : archives) {
                String jar = units.size() + ".jar";
                Files.copy(a.classes, dir.resolve(jar), StandardCopyOption.REPLACE_EXISTING);
                writeSymbols(w, root, a, units.size());
                Map<String, Object> u = new LinkedHashMap<>();
                u.put("label", a.label);
                u.put("src", slash(root.relativize(a.src)));
                u.put("jar", DIR + "/" + jar);
                units.add(u);
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("complete", true);
        m.put("input", input.toString());
        m.put("units", units);
        Files.writeString(root.resolve(MARKER), Out.GSON.toJson(m) + "\n");
    }

    private static String slash(Path p) { return p.toString().replace('\\', '/'); }

    private static void writeSymbols(BufferedWriter w, Path root, Archive a, int unit) throws IOException {
        try (ZipFile zf = new ZipFile(a.classes.toFile())) {
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory() || !e.getName().endsWith(".class")) continue;
                Map<String, Object> c = new LinkedHashMap<>();
                List<Object[]> methods = new ArrayList<>(), fields = new ArrayList<>();
                try (InputStream in = zf.getInputStream(e)) {
                    new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                        @Override
                        public void visit(int v, int access, String name, String sig, String sup, String[] itf) {
                            c.put("n", name);
                            c.put("a", access);
                            if (sup != null && !sup.equals("java/lang/Object")) c.put("s", sup);
                            if (itf != null && itf.length > 0) c.put("i", itf);
                        }

                        @Override
                        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                            if ((access & Opcodes.ACC_SYNTHETIC) == 0 && !name.equals("<clinit>")) methods.add(new Object[]{name, desc, access});
                            return null;
                        }

                        @Override
                        public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                            if ((access & Opcodes.ACC_SYNTHETIC) == 0) fields.add(new Object[]{name, desc, access});
                            return null;
                        }
                    }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                } catch (RuntimeException broken) {
                    continue; // an unreadable class has no source either
                }
                String name = (String) c.get("n");
                if (name == null) continue;
                Path file = fileOf(a.files, name);
                if (file == null) continue; // skipped library
                c.put("u", unit);
                c.put("p", slash(root.relativize(file)));
                c.put("m", methods);
                c.put("f", fields);
                w.write(Out.GSON.toJson(c));
                w.write('\n');
            }
        }
    }

    /** The file of a class is the file of its outermost class. */
    private static Path fileOf(Map<String, Path> files, String name) {
        Path p = files.get(name);
        for (int i = name.lastIndexOf('$'); p == null && i > name.lastIndexOf('/') + 1; i = name.lastIndexOf('$', i - 1)) p = files.get(name.substring(0, i));
        return p;
    }

    // ------------------------------------------------------------------ reading

    static List<Path> jars(Path root) throws IOException {
        JsonObject m;
        try {
            m = JsonParser.parseString(Files.readString(root.resolve(MARKER))).getAsJsonObject();
        } catch (RuntimeException old) {
            throw new IOException("Bu çıktı eski bir sürümle üretilmiş. JAR'ı yeniden çıkar.");
        }
        List<Path> out = new ArrayList<>();
        if (m.has("units")) for (var u : m.getAsJsonArray("units")) {
            Path p = root.resolve(u.getAsJsonObject().get("jar").getAsString()).normalize();
            if (!p.startsWith(root.resolve(DIR))) throw new IOException("Geçersiz arşiv yolu");
            out.add(p);
        }
        return out;
    }

    static Path jar(Path root, int unit) throws IOException {
        List<Path> l = jars(root);
        if (unit < 0 || unit >= l.size() || !Files.isRegularFile(l.get(unit))) throw new IOException("Bu dosyanın sınıfları bulunamadı. JAR'ı yeniden çıkar.");
        return l.get(unit);
    }

    /** The mod as the finished output shows it: the same facts as for the jar, with readable names and the files they are in. */
    static Map<String, Object> modInfo(Path root) throws IOException {
        JsonObject m = JsonParser.parseString(Files.readString(root.resolve(MARKER))).getAsJsonObject();
        List<Path> jars = jars(root);
        Map<String, String> files = new HashMap<>();
        for (String line : Files.readAllLines(root.resolve(DIR).resolve(SYMBOLS))) if (!line.isEmpty()) {
            JsonObject c = JsonParser.parseString(line).getAsJsonObject();
            files.putIfAbsent(c.get("n").getAsString(), c.get("p").getAsString());
        }
        List<Map<String, Object>> units = new ArrayList<>();
        for (int i = 0; i < jars.size(); i++) {
            JsonObject u = m.getAsJsonArray("units").get(i).getAsJsonObject();
            Path res = root.resolve(u.get("src").getAsString()).normalize().resolveSibling("resources");
            if (!res.startsWith(root)) throw new IOException("Geçersiz kaynak yolu");
            Map<String, byte[]> texts = new TreeMap<>();
            if (Files.isDirectory(res)) try (var s = Files.walk(res)) {
                for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                    String n = slash(res.relativize(p));
                    if (!n.startsWith("assets/") && !n.startsWith("data/") && Files.size(p) < 4_000_000) texts.put(n, Files.readAllBytes(p));
                }
            }
            List<byte[]> classes = new ArrayList<>();
            forEachClass(jars.get(i), (n, cr) -> classes.add(cr.b));
            ModDetails d = ModDetails.of(texts, classes);
            if (d.isEmpty()) continue;
            Map<String, String> where = new TreeMap<>();
            for (ModDetails.Entry e : d.entrypoints) where.put(e.cls(), files.get(e.cls().replace('.', '/')));
            for (ModDetails.Mixin x : d.mixins) where.put(x.cls(), files.get(x.cls().replace('.', '/')));
            where.values().removeIf(Objects::isNull);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("label", u.get("label").getAsString());
            out.put("resources", slash(root.relativize(res)));
            out.put("details", d);
            out.put("files", where);
            units.add(out);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("units", units);
        return r;
    }

    static final int MAX_USAGES = 2000;

    /**
     * Every place that refers to a class, method or field. A method or field also counts when it is reached through a
     * sub- or supertype of its owner (that is how virtual calls are compiled). desc may be empty: every overload.
     */
    static Map<String, Object> usages(Path root, String owner, String kind, String name, String desc) throws IOException {
        List<Path> jars = jars(root);
        Map<String, List<String>> parents = new HashMap<>();
        for (Path j : jars) forEachClass(j, (in, cr) -> {
            List<String> up = new ArrayList<>(List.of(cr.getInterfaces()));
            if (cr.getSuperName() != null) up.add(cr.getSuperName());
            parents.putIfAbsent(cr.getClassName(), up);
        });
        Set<String> owners = new HashSet<>();
        if (!kind.equals("class")) {
            Set<String> above = closure(owner, parents);
            owners.addAll(above);
            for (String c : parents.keySet()) if (closure(c, parents).contains(owner)) owners.add(c);
        }
        List<Map<String, Object>> found = new ArrayList<>();
        int[] total = {0};
        for (int u = 0; u < jars.size(); u++) {
            final int unit = u;
            forEachClass(jars.get(u), (n, cr) -> {
                if (kind.equals("class") && cr.getClassName().equals(owner)) return; // its own calls on this
                cr.accept(new RefVisitor(owner, owners, kind, name, desc) {
                @Override
                void hit(String method, String methodDesc, int count) {
                    total[0] += count;
                    if (found.size() >= MAX_USAGES) return;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("unit", unit);
                    m.put("cls", cr.getClassName());
                    m.put("method", method);
                    m.put("desc", methodDesc);
                    m.put("count", count);
                    found.add(m);
                }
                }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
            });
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("usages", found);
        r.put("total", total[0]);
        r.put("truncated", found.size() >= MAX_USAGES);
        return r;
    }

    private static Set<String> closure(String c, Map<String, List<String>> parents) {
        Set<String> seen = new HashSet<>();
        Deque<String> q = new ArrayDeque<>(List.of(c));
        while (!q.isEmpty()) {
            String t = q.poll();
            if (!seen.add(t)) continue;
            for (String p : parents.getOrDefault(t, List.of())) if (parents.containsKey(p)) q.add(p);
        }
        return seen;
    }

    private interface ClassUse { void accept(String entry, ClassReader cr); }

    private static void forEachClass(Path jar, ClassUse use) throws IOException {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory() || !e.getName().endsWith(".class")) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    use.accept(e.getName(), new ClassReader(in));
                } catch (RuntimeException broken) {
                    // unreadable class: nothing to report
                }
            }
        }
    }

    /** Counts references per method; references outside a method (super types, field types) are reported with method "". */
    private abstract static class RefVisitor extends ClassVisitor {
        private final String owner, kind, name, desc;
        private final Set<String> owners;
        private int outside;

        RefVisitor(String owner, Set<String> owners, String kind, String name, String desc) {
            super(Opcodes.ASM9);
            this.owner = owner;
            this.owners = owners;
            this.kind = kind;
            this.name = name;
            this.desc = desc;
        }

        abstract void hit(String method, String methodDesc, int count);

        private int type(String internalOrDesc) {
            if (!kind.equals("class") || internalOrDesc == null) return 0;
            return internalOrDesc.equals(owner) || internalOrDesc.contains("L" + owner + ";") ? 1 : 0;
        }

        private int member(String k, String o, String n, String d) {
            return kind.equals(k) && n.equals(name) && (desc.isEmpty() || desc.equals(d)) && owners.contains(o) ? 1 : 0;
        }

        @Override
        public void visit(int v, int access, String n, String sig, String sup, String[] itf) {
            outside += type(sup);
            if (itf != null) for (String i : itf) outside += type(i);
        }

        @Override
        public FieldVisitor visitField(int access, String n, String d, String sig, Object value) {
            outside += type(d);
            return null;
        }

        @Override
        public void visitEnd() {
            if (outside > 0) hit("", "", outside);
        }

        @Override
        public MethodVisitor visitMethod(int access, String mName, String mDesc, String sig, String[] ex) {
            return new MethodVisitor(Opcodes.ASM9) {
                private int count = type(mDesc);

                @Override public void visitTypeInsn(int op, String t) { count += type(t); }
                @Override public void visitMultiANewArrayInsn(String d, int dims) { count += type(d); }
                @Override public void visitTryCatchBlock(Label s, Label e, Label h, String t) { count += type(t); }
                @Override public void visitFieldInsn(int op, String o, String n, String d) { count += type(o) + member("field", o, n, d); }
                @Override public void visitMethodInsn(int op, String o, String n, String d, boolean itf) { count += type(o) + member("method", o, n, d); }
                @Override public void visitLdcInsn(Object v) { if (v instanceof Type t) count += type(t.getDescriptor()); }

                @Override
                public void visitInvokeDynamicInsn(String n, String d, Handle bsm, Object... args) {
                    for (Object a : args) if (a instanceof Handle h) count += type(h.getOwner()) + member(h.getTag() <= Opcodes.H_PUTSTATIC ? "field" : "method", h.getOwner(), h.getName(), h.getDesc());
                }

                @Override public void visitEnd() { if (count > 0) hit(mName, mDesc, count); }
            };
        }
    }

    // ------------------------------------------------------------------ one class, another decompiler

    static final List<String> ENGINES = List.of("vineflower-legacy", "cfr", "procyon", "jdcore");

    static String decompileWith(Path jar, String top, String engine) throws IOException {
        long deadline = System.currentTimeMillis() + 60_000;
        Map<String, String> r;
        switch (engine) {
            case "cfr" -> r = CfrFallback.decompile(jar, Set.of(top), List.of());
            case "procyon" -> r = ProcyonFallback.decompile(jar, Set.of(top), List.of(), 1, deadline);
            case "jdcore" -> r = JdCoreFallback.decompile(jar, Set.of(top), List.of(), 1, deadline);
            case "vineflower-legacy" -> {
                Path legacy = LegacyVineflower.locate();
                if (legacy == null) throw new IOException("Vineflower 1.10 bulunamadı");
                Path work = Files.createTempDirectory("jarglass-");
                try {
                    r = LegacyVineflower.decompile(legacy, jar, Set.of(top), List.of(), work, 2, false, deadline);
                } finally {
                    DecompileJob.deleteTree(work);
                }
            }
            default -> throw new IllegalArgumentException("Bilinmeyen motor: " + engine);
        }
        for (Map.Entry<String, String> e : r.entrySet())
            if (e.getKey().equals(top) || e.getKey().equals(top + ".java") || r.size() == 1) return Hygiene.source(e.getValue());
        throw new IOException("Bu motor sınıfı çözemedi");
    }
}
