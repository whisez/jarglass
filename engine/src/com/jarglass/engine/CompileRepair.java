package com.jarglass.engine;

import javax.tools.*;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lets the real Java compiler judge every decompiled file and repairs what it rejects. A file is compiled against the
 * original classes, so its verdict does not depend on mistakes in other files. For a rejected method, first small
 * edits that only add what the decompiler dropped (a cast, the order around {@code super()}) are tried, then the same
 * method from the other decompilers. A change is kept only if the compiler has fewer complaints afterwards.
 * Nothing that is compiled here is ever loaded or run, and annotation processors are off.
 */
final class CompileRepair {
    interface Donor {
        Map<String, String> decompile(Collection<String> names, long deadline);
        /** @param sink gets "a/b/C.java" and its source, at the latest when this returns */
        default void stream(Collection<String> names, long deadline, Predicate<String> wanted, BiConsumer<String, String> sink) { decompile(names, deadline).forEach(sink); }
    }

    /** A donor that hands over every source as soon as it has it, and leaves out classes nobody waits for any more. */
    interface Streaming extends Donor {
        @Override void stream(Collection<String> names, long deadline, Predicate<String> wanted, BiConsumer<String, String> sink);
        @Override default Map<String, String> decompile(Collection<String> names, long deadline) {
            Map<String, String> r = new ConcurrentHashMap<>();
            stream(names, deadline, n -> true, r::put);
            return r;
        }
    }

    static final class Report {
        String skipped;                 // why nothing was checked, or null
        int files, clean, cleanBefore, unknown; // unknown: only complaints about libraries that are not here
        int edits, methods, wholeFiles;
        final Map<String, List<String>> choices = new ConcurrentSkipListMap<>();  // class -> what was taken from where and why
        int compared, different, differentBefore;   // methods whose recompiled code was held against the original
        final Map<String, String> odd = new ConcurrentSkipListMap<>();            // class -> methods that still differ
        final Map<String, String> firstError = new ConcurrentSkipListMap<>();     // class -> first complaint that is left
        long ms;
    }

    private record Complaint(int start, int end, int pos, long line, String code, String text) {}

    /** A file under repair. */
    private static final class Item {
        final String name;
        final Path path;
        String text;
        List<Complaint> complaints;
        Twin.Result twin;       // null until the file compiles
        int oddBefore;
        int odd() { return twin == null ? 0 : twin.size(); }
        Item(String name, Path path, String text) { this.name = name; this.path = path; this.text = text; }
    }

    private static final Set<String> MISSING_LIBRARY = Set.of("compiler.err.doesnt.exist", "compiler.err.cant.access", "compiler.err.cant.apply.symbol.noargs");
    private static final int CHUNK = 40, AT_ONCE = 200, BATCH = 60;

    /** The verdict on one text: complaints, or the classes when there are none. */
    private record Verdict(List<Complaint> complaints, Map<String, byte[]> classes) {}

    private final List<Path> classpath;
    private final java.util.function.Function<String, byte[]> original;
    private final int threads;
    private final long deadline;
    private volatile boolean closed;
    private final List<StandardJavaFileManager> managers = Collections.synchronizedList(new ArrayList<>());
    private final ThreadLocal<StandardJavaFileManager> manager;
    private final JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    private final List<String> options = new ArrayList<>(List.of("-proc:none", "-implicit:none", "-nowarn", "-Xlint:none", "-Xmaxerrs", "100000", "-XDshould-stop.ifError=FLOW"));

    /** @param original the classes the sources were made from */
    CompileRepair(List<Path> classpath, java.util.function.Function<String, byte[]> original, int threads, long deadline) {
        this.original = original;
        this.classpath = classpath;
        this.threads = (int) Math.max(1, Math.min(threads, Math.min(12, Runtime.getRuntime().maxMemory() / (400L << 20))));
        this.deadline = deadline;
        // the Java most mods are built with; newer rules (code before super()) would hide real problems
        if (Runtime.version().feature() > 21) options.addAll(List.of("-source", "21"));
        manager = ThreadLocal.withInitial(() -> {
            StandardJavaFileManager fm = javac.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8);
            try {
                fm.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
                noPlugins(fm);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            managers.add(fm);
            return fm;
        });
    }

    /**
     * Even with -proc:none javac asks the class path for compiler plugins (META-INF/services/com.sun.source.util.Plugin)
     * and runs what it finds, unless there is a processor path. An empty one keeps the code of the archive from running.
     */
    static void noPlugins(StandardJavaFileManager fm) throws IOException {
        fm.setLocationFromPaths(StandardLocation.ANNOTATION_PROCESSOR_PATH, List.of());
    }

    /** @param saved class -> file; files are rewritten in place when a repair is kept */
    Report run(Map<String, Path> saved, Map<String, Donor> donors, int limit) {
        Report rep = new Report();
        long t0 = System.currentTimeMillis();
        if (javac == null) { rep.skipped = "bu Java çalışma ortamında derleyici yok"; return rep; }
        List<Item> items = new ArrayList<>();
        for (Map.Entry<String, Path> e : new TreeMap<>(saved).entrySet()) {
            if (!e.getValue().toString().endsWith(".java") || e.getKey().endsWith("-info")) continue;
            try {
                items.add(new Item(e.getKey(), e.getValue(), Files.readString(e.getValue())));
            } catch (IOException ignored) {}
        }
        rep.files = items.size();
        if (items.isEmpty()) return rep;
        if (items.size() > limit) { rep.skipped = items.size() + " dosya, denetim sınırının (" + limit + ") üzerinde"; return rep; }
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> { Thread t = new Thread(null, r, "javac", 64L << 20); t.setDaemon(true); return t; });
        ExecutorService helpers = Executors.newCachedThreadPool(r -> { Thread t = new Thread(null, r, "donor", 64L << 20); t.setDaemon(true); return t; });
        try {
            List<List<Item>> chunks = new ArrayList<>();
            int size = Math.max(10, Math.min(CHUNK, items.size() / threads + 1));
            for (int i = 0; i < items.size(); i += size) chunks.add(items.subList(i, Math.min(items.size(), i + size)));
            AtomicInteger done = new AtomicInteger();
            each(pool, chunks, c -> {
                Set<Item> suspect = together(c);
                for (Item it : c) {
                    if (it.twin != null) it.complaints = List.of();
                    else take(it, it.text, judge(it.name, it.text));
                    it.oddBefore = it.twin == null ? 0 : it.twin.differences().size();
                    Out.repair(3, done.incrementAndGet(), rep.files, "javac");
                }
            });
            List<Item> left = new ArrayList<>();
            for (Item it : items) {
                if (it.complaints == null) continue; // time ran out
                if (it.complaints.isEmpty()) rep.cleanBefore++;
                rep.differentBefore += it.oddBefore;
                if (open(it)) left.add(it);
            }
            each(pool, left, it -> {
                int n = patch(it);
                if (n > 0) { synchronized (rep) { rep.edits += n; } note(rep, it, n + " yerde düşen tür dönüşümü ya da sıra düzeltildi"); save(it); }
            });
            left.removeIf(it -> !open(it));
            if (!left.isEmpty()) new Line(donors, left, pool, helpers, rep).run();
            each(pool, items, it -> {
                if (it.complaints == null) return;
                if (it.odd() > 0) warnInSource(it);
            });
            for (Item it : items) {
                if (it.complaints == null) { rep.unknown++; continue; }
                if (it.twin != null) {
                    rep.compared += it.twin.methods();
                    rep.different += it.twin.differences().size();
                    if (it.odd() > 0) rep.odd.put(it.name, it.twin.differences().stream().limit(4).map(x -> x.method() + " (" + x.sample() + ")").collect(java.util.stream.Collectors.joining("; ")));
                }
                if (it.complaints.isEmpty()) rep.clean++;
                else if (!repairable(it.complaints)) rep.unknown++;
                else { Complaint c = it.complaints.get(0); rep.firstError.put(it.name, "satır " + c.line + ": " + c.text.lines().findFirst().orElse(c.code)); }
            }
        } finally {
            closed = true;
            pool.shutdownNow();
            helpers.shutdownNow();
            // they read the archive, which is deleted soon
            try { helpers.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            for (StandardJavaFileManager fm : List.copyOf(managers)) try { fm.close(); } catch (IOException ignored) {}
            rep.ms = System.currentTimeMillis() - t0;
        }
        return rep;
    }

    /**
     * Every file goes from donor to donor on its own: it is repaired the moment a donor has its class, and later donors
     * only see what is still open. With few files the slow starters begin before anyone asks.
     */
    private final class Line {
        private final class Feed {
            final String engine;
            final Donor donor;
            final Map<String, CompletableFuture<String>> answers = new ConcurrentHashMap<>();
            final List<String> asked = new ArrayList<>();
            int coming;             // files that may still ask
            Feed(String engine, Donor donor) { this.engine = engine; this.donor = donor; }

            synchronized CompletableFuture<String> ask(String name) {
                return answers.computeIfAbsent(name, k -> { asked.add(k); return new CompletableFuture<>(); });
            }
            synchronized void passed() { coming--; notifyAll(); }

            void serve() {
                try {
                    while (true) {
                        List<String> names;
                        synchronized (this) {
                            while (asked.size() < BATCH && coming > 0) wait();
                            if (asked.isEmpty()) return;
                            names = new ArrayList<>(asked);
                            asked.clear();
                        }
                        try {
                            names.removeIf(settled::contains);
                            if (!names.isEmpty()) donor.stream(names, deadline, n -> !settled.contains(n), (file, s) -> {
                                CompletableFuture<String> f = answers.get(file.substring(0, file.length() - 5));
                                if (f != null) f.complete(s);
                            });
                        } catch (RuntimeException | StackOverflowError e) {
                            Out.warn(engine + " çalıştırılamadı: " + e);
                        } finally {
                            for (String n : names) answers.get(n).complete(null);
                        }
                    }
                } catch (InterruptedException ignored) {}
            }
        }

        final List<Feed> feeds = new ArrayList<>();
        final List<Item> items;
        final Set<String> settled = ConcurrentHashMap.newKeySet();
        final ExecutorService pool, helpers;
        final Report rep;
        final CountDownLatch open;

        Line(Map<String, Donor> donors, List<Item> items, ExecutorService pool, ExecutorService helpers, Report rep) {
            donors.forEach((k, v) -> feeds.add(new Feed(k, v)));
            this.items = items;
            this.pool = pool;
            this.helpers = helpers;
            this.rep = rep;
            open = new CountDownLatch(items.size());
        }

        void run() {
            for (int d = 0; d < feeds.size(); d++) {
                Feed f = feeds.get(d);
                f.coming = items.size();
                // JD-Core starts at once and is rarely needed, the others need a second or two just to start
                if (d == 0 || items.size() <= AT_ONCE && !f.engine.equals("JD-Core")) for (Item it : items) f.ask(it.name);
                if (!f.asked.isEmpty()) f.coming = 0;
                helpers.submit(f::serve);
            }
            for (Item it : items) next(it, 0);
            try {
                open.await(Math.max(1000, deadline + 20_000 - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void next(Item it, int d) {
            if (d == feeds.size() || !open(it) || System.currentTimeMillis() > deadline) {
                settled.add(it.name);
                for (Feed f : feeds.subList(d, feeds.size())) f.passed();
                open.countDown();
                return;
            }
            Feed f = feeds.get(d);
            CompletableFuture<String> answer = f.ask(it.name);
            f.passed();
            answer.thenAcceptAsync(s -> {
                try {
                    if (s != null) repair(it, s, f.engine, rep);
                } catch (Exception | StackOverflowError | AssertionError ignored) {
                } finally {
                    next(it, d + 1);
                }
            }, pool);
        }
    }

    private void repair(Item it, String s, String engine, Report rep) {
        try { s = Hygiene.source(s); } catch (RuntimeException ignored) {}
        if (!it.complaints.isEmpty()) transplant(it, s, engine, rep);
        if (it.complaints.isEmpty() && it.odd() > 0) align(it, s, engine, rep);
        if (it.complaints.isEmpty() && it.odd() > 0 && engine.equals("CFR")) {
            String exits = withLoopExits(s);
            if (exits != null) align(it, exits, engine, rep);
        }
    }

    private interface Work<T> { void on(T t) throws Exception; }

    private <T> void each(ExecutorService pool, List<T> list, Work<T> w) {
        List<Future<?>> fs = new ArrayList<>();
        for (T t : list) fs.add(pool.submit(() -> {
            if (System.currentTimeMillis() > deadline) return;
            try { w.on(t); } catch (Exception | StackOverflowError | AssertionError ignored) {}
        }));
        for (Future<?> f : fs)
            try {
                f.get(Math.max(1000, deadline + 20_000 - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                f.cancel(true);
            } catch (InterruptedException | ExecutionException ignored) {}
    }

    // ------------------------------------------------------------------ the compiler

    private static final class Source extends SimpleJavaFileObject {
        final String text;
        Source(String name, String text) throws URISyntaxException {
            super(new URI("mem", null, "/" + name + ".java", null), Kind.SOURCE);
            this.text = text;
        }
        @Override public CharSequence getCharContent(boolean ignore) { return text; }
        @Override public boolean isNameCompatible(String simple, Kind k) { return super.isNameCompatible(simple, k); }
    }

    private static final class Memory extends ForwardingJavaFileManager<JavaFileManager> {
        final Map<String, byte[]> classes = new TreeMap<>();
        Memory(JavaFileManager fm) { super(fm); }
        @Override public JavaFileObject getJavaFileForOutput(Location l, String name, JavaFileObject.Kind kind, FileObject sibling) {
            return new SimpleJavaFileObject(URI.create("out:///c" + kind.extension), kind) {
                @Override public java.io.OutputStream openOutputStream() {
                    return new java.io.ByteArrayOutputStream() {
                        @Override public void close() { classes.put(name.replace('.', '/'), toByteArray()); }
                    };
                }
            };
        }
        @Override public void close() {}
    }

    private static boolean open(Item it) { return it.complaints.isEmpty() ? it.odd() > 0 : repairable(it.complaints); }

    private void take(Item it, String text, Verdict v) {
        it.text = text;
        it.complaints = v.complaints;
        it.twin = v.complaints.isEmpty() ? Twin.compare(v.classes, original) : null;
    }

    /**
     * Compiles files as a group, which is much quicker than one by one, and compares the ones that pass.
     * @return the files that have to be judged alone
     */
    private Set<Item> together(List<Item> c) {
        Set<Item> bad = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Item> good = c;
        for (int round = 0; round < 2 && !good.isEmpty(); round++) {
            try {
                Map<String, Item> byUri = new HashMap<>();
                List<JavaFileObject> in = new ArrayList<>();
                for (Item it : good) { Source s = new Source(it.name, it.text); in.add(s); byUri.put(s.toUri().toString(), it); }
                boolean[] homeless = {false};
                int known = bad.size();
                Map<String, byte[]> classes = compile(in, d -> {
                    Item it = d.getSource() == null ? null : byUri.get(d.getSource().toUri().toString());
                    if (it == null) homeless[0] = true; else bad.add(it);
                });
                if (homeless[0]) { bad.addAll(c); return bad; }
                if (bad.size() == known) {
                    Map<Item, Map<String, byte[]>> of = new IdentityHashMap<>();
                    Map<String, Item> byName = new HashMap<>();
                    for (Item it : good) byName.put(it.name, it);
                    for (Map.Entry<String, byte[]> e : classes.entrySet()) {
                        String n = e.getKey();
                        Item it = byName.get(n);
                        for (int d = n.lastIndexOf('$'); it == null && d > 0; d = n.lastIndexOf('$', d - 1)) it = byName.get(n.substring(0, d));
                        if (it != null) of.computeIfAbsent(it, k -> new TreeMap<>()).put(n, e.getValue());
                    }
                    for (Item it : good) it.twin = Twin.compare(of.getOrDefault(it, Map.of()), original);
                    return bad;
                }
                good = good.stream().filter(it -> !bad.contains(it)).toList();
            } catch (Exception | StackOverflowError | AssertionError e) {
                bad.addAll(c);
                return bad;
            }
        }
        return bad;
    }

    private Verdict judge(String name, String text) {
        List<Complaint> r = new ArrayList<>();
        Map<String, byte[]> classes = Map.of();
        try {
            classes = compile(List.of(new Source(name, text)), d -> r.add(new Complaint((int) d.getStartPosition(), (int) d.getEndPosition(), (int) d.getPosition(), d.getLineNumber(), String.valueOf(d.getCode()), d.getMessage(Locale.ROOT))));
        } catch (Exception | StackOverflowError | AssertionError e) {
            r.add(new Complaint(-1, -1, -1, 0, "crash", "derleyici bu dosyada durdu: " + e));
        }
        return new Verdict(r, classes);
    }

    private Map<String, byte[]> compile(List<JavaFileObject> in, java.util.function.Consumer<Diagnostic<? extends JavaFileObject>> sink) {
        DiagnosticListener<JavaFileObject> l = d -> { if (d.getKind() == Diagnostic.Kind.ERROR) sink.accept(d); };
        Memory out = new Memory(manager.get());
        javac.getTask(java.io.Writer.nullWriter(), out, l, options, null, in).call();
        return out.classes;
    }

    /** False when everything the compiler says may simply come from a library that is not here (Minecraft, for a mod). */
    private static boolean repairable(List<Complaint> l) {
        boolean missing = false;
        for (Complaint c : l) missing |= MISSING_LIBRARY.contains(c.code);
        for (Complaint c : l) {
            if (MISSING_LIBRARY.contains(c.code)) continue;
            if (missing && c.code.startsWith("compiler.err.cant.resolve")) continue;
            return true;
        }
        return false;
    }

    private void save(Item it) {
        if (closed) return; // a late thread: the files belong to the next step by now
        try { Files.writeString(it.path, it.text, StandardCharsets.UTF_8); } catch (IOException ignored) {}
    }

    private static void note(Report rep, Item it, String what) {
        rep.choices.computeIfAbsent(it.name, k -> Collections.synchronizedList(new ArrayList<>())).add(what);
    }

    // ------------------------------------------------------------------ small edits

    private static final Pattern CONVERT = Pattern.compile("(?:.*: )?(\\S.*?) cannot be converted to (\\S.*)$", Pattern.MULTILINE);
    private static final Set<String> PRIMITIVE = Set.of("int", "long", "short", "byte", "char", "boolean", "float", "double");

    private record Edit(int from, int to, String text) {}

    private int patch(Item it) {
        int kept = 0;
        for (int round = 0; round < 8 && !it.complaints.isEmpty() && System.currentTimeMillis() < deadline; round++) {
            boolean better = false;
            for (int variant = 0; variant < 3 && !better; variant++) {
                List<Edit> edits = new ArrayList<>();
                for (Complaint c : it.complaints) { Edit e = edit(it.text, c, variant); if (e != null) edits.add(e); }
                if (edits.isEmpty()) continue;
                int n = keep(it, edits);
                if (n == 0 && edits.size() > 1)
                    for (int i = 0; i < Math.min(edits.size(), 12); i++) if (keep(it, edits.subList(i, i + 1)) > 0) { n = 1; break; }
                kept += n;
                better = n > 0;
            }
            if (!better) break;
        }
        return kept;
    }

    private int keep(Item it, List<Edit> edits) {
        List<Edit> l = new ArrayList<>(edits);
        l.sort((a, b) -> b.from != a.from ? b.from - a.from : b.to - a.to);
        StringBuilder sb = new StringBuilder(it.text);
        int limit = Integer.MAX_VALUE, n = 0;
        for (Edit e : l) {
            if (e.to > limit) continue; // inside an expression that is already being changed
            sb.replace(e.from, e.to, e.text);
            limit = e.from;
            n++;
        }
        String text = sb.toString();
        Verdict now = judge(it.name, text);
        if (now.complaints.size() >= it.complaints.size()) return 0;
        take(it, text, now);
        return n;
    }

    private static Edit edit(String s, Complaint c, int variant) {
        if (c.start < 0 || c.end > s.length() || c.end <= c.start) return null;
        if (c.code.equals("compiler.err.call.must.be.first.stmt.in.ctor") || c.code.startsWith("compiler.err.call.must") || c.code.contains("ctor.calls.not.allowed"))
            return variant == 0 ? checksAfterSuper(s, c.pos) : null;
        if (c.text.startsWith("flexible constructors")) return variant == 0 ? superFirst(s, c.pos) : null;
        Matcher m = CONVERT.matcher(c.text);
        if (!m.find()) return null;
        Edit apart = storesApart(s, c.start);
        if (apart != null) return variant == 0 ? apart : null;
        String to = m.group(2).trim();
        if (to.contains("#") || to.contains("capture ") || to.contains("<any>") || to.contains("INT#")) {
            int g = to.indexOf('<');
            if (to.startsWith("CAP#") || to.startsWith("capture") || g < 0) return null;
            to = to.substring(0, g);
        }
        to = to.replace("<null>", "Object");
        if (to.isEmpty() || to.contains(",") && !to.contains("<")) return null;
        String expr = s.substring(c.start, c.end);
        // "(LivingEntity)this": the decompiler dropped the detour over Object
        String before = s.substring(Math.max(0, c.start - 200), c.start).stripTrailing();
        String simple = to.replaceAll("<.*", "").replaceAll(".*[.$]", "");
        boolean cast = before.endsWith(")") && before.replaceAll("<[^()]*>", "").matches("(?s).*[(.$]" + Pattern.quote(simple) + "\\)");
        if (cast) return variant == 0 ? new Edit(c.start, c.end, "(Object)" + expr) : null;
        boolean lambda = expr.contains("->") || expr.contains("::");
        String raw = to.contains("<") && !lambda ? to.replaceAll("<.*>", "") : to;
        return switch (variant) {
            case 0 -> new Edit(c.start, c.end, "(" + to + ")" + wrap(expr));
            // boxing first and casting then would compile and always fail at run time
            case 1 -> PRIMITIVE.contains(to) || PRIMITIVE.contains(m.group(1).trim()) ? null : new Edit(c.start, c.end, "(" + to + ")(Object)" + wrap(expr));
            default -> raw.equals(to) ? null : new Edit(c.start, c.end, "(" + raw + ")" + wrap(expr));
        };
    }

    private static final Pattern FOLDED = Pattern.compile("([ \\t]*)([\\w.$]+\\[\\]) (\\w+) = new ([\\w.$]+)\\[\\]\\{([^\"'(){}]*)\\};");

    /** "Object[] o = new String[]{1};": the stores were separate statements that fail when run; an initializer does not compile. */
    private static Edit storesApart(String s, int at) {
        int from = s.lastIndexOf('\n', at) + 1, to = s.indexOf('\n', at);
        if (to < 0) return null;
        Matcher m = FOLDED.matcher(s.substring(from, to).stripTrailing());
        if (!m.matches() || m.group(2).equals(m.group(4) + "[]")) return null;
        String[] values = m.group(5).split(",");
        StringBuilder sb = new StringBuilder(m.group(1) + m.group(2) + " " + m.group(3) + " = new " + m.group(4) + "[" + values.length + "];");
        for (int i = 0; i < values.length; i++) sb.append('\n').append(m.group(1)).append(m.group(3)).append('[').append(i).append("] = ").append(values[i].trim()).append(';');
        return new Edit(from, from + m.end(), sb.toString());
    }

    private static String wrap(String e) {
        return e.matches("[\\w$.]+") ? e : "(" + e + ")";
    }

    private static final Pattern NULL_CHECK = Pattern.compile("\\s*Intrinsics\\.check\\w+\\([^;]*\\);\\s*");

    /** Kotlin checks its parameters before super(); Java 21 wants them behind it. The checks have no other effect. */
    private static Edit checksAfterSuper(String s, int at) {
        int line = s.lastIndexOf('\n', at) + 1, end = s.indexOf(';', at);
        if (end < 0 || !s.substring(line, at).isBlank()) return null;
        end = s.indexOf('\n', end) + 1;
        int from = line;
        while (from > 0) {
            int prev = s.lastIndexOf('\n', from - 2) + 1;
            if (!NULL_CHECK.matcher(s.substring(prev, from)).matches()) break;
            from = prev;
        }
        return from == line || end <= 0 ? null : new Edit(from, end, s.substring(line, end) + s.substring(from, line));
    }

    private static final Pattern SUPER_CALL = Pattern.compile("(?m)^\\s*(?:[\\w.]+\\.)?(?:super|this)\\([^;{}]*\\);\\s*\\n");
    private static final Pattern STORE = Pattern.compile("\\s*this\\.[\\w$]+ = [\\w$]+;\\s*|" + NULL_CHECK.pattern());

    /** "this.outer = x; super();" is how captured values look in bytecode; before Java 25 super() has to come first. */
    private static Edit superFirst(String s, int at) {
        Matcher m = SUPER_CALL.matcher(s);
        for (int p = s.lastIndexOf('\n', at) + 1; m.find(p); p = m.end()) {
            if (m.start() > at + 2000) return null;
            String head = s.substring(m.start(), m.end());
            int begin = m.start();
            while (begin > 0) {
                int prev = s.lastIndexOf('\n', begin - 2) + 1;
                if (!STORE.matcher(s.substring(prev, begin)).matches()) break;
                begin = prev;
            }
            if (begin == m.start()) continue;
            return new Edit(begin, m.end(), head + s.substring(begin, m.start()));
        }
        return null;
    }

    // ------------------------------------------------------------------ other decompilers

    /**
     * CFR leaves out "default: break loop;" when the switch is the last thing in the loop, which turns the loop into an
     * endless one. The branch is put back here; the comparison with the original decides whether that is right.
     */
    private static String withLoopExits(String donor) {
        var cu = AstMethodSplicer.parsed(donor).cu();
        if (cu == null) return null;
        int[] lines = AstMethodSplicer.lineStarts(donor);
        TreeMap<Integer, String> insert = new TreeMap<>(Comparator.reverseOrder());
        for (var l : cu.findAll(com.github.javaparser.ast.stmt.LabeledStmt.class)) {
            com.github.javaparser.ast.stmt.Statement body = l.getStatement() instanceof com.github.javaparser.ast.stmt.WhileStmt w ? w.getBody()
                    : l.getStatement() instanceof com.github.javaparser.ast.stmt.ForStmt f ? f.getBody()
                    : l.getStatement() instanceof com.github.javaparser.ast.stmt.DoStmt d ? d.getBody() : null;
            if (body == null || !body.isBlockStmt() || body.asBlockStmt().getStatements().isEmpty()) continue;
            var last = body.asBlockStmt().getStatements().getLast().orElseThrow();
            if (!last.isSwitchStmt() || last.getRange().isEmpty() || last.asSwitchStmt().getEntries().stream().anyMatch(e -> e.getLabels().isEmpty())) continue;
            insert.put(AstMethodSplicer.offset(lines, last.getRange().get().end), "default: break " + l.getLabel().asString() + ";\n");
        }
        if (insert.isEmpty()) return null;
        StringBuilder sb = new StringBuilder(donor);
        insert.forEach(sb::insert);
        return sb.toString();
    }

    private void transplant(Item it, String donor, String engine, Report rep) {
        int before = it.complaints.size();
        List<Complaint> old = it.complaints;
        Set<String> wrong = new HashSet<>(membersAt(it.text, old).keySet());
        if (!wrong.isEmpty()) {
            Set<String> take = wrong;
            for (int round = 0; round < 2 && !take.isEmpty(); round++) {
                Set<String> now = take;
                MethodSplicer.Result r = AstMethodSplicer.trySplice(it.text, donor, engine, m -> now.contains(m.key));
                if (r == null || r.replaced == 0) break;
                Verdict v = judge(it.name, r.text);
                List<Complaint> after = v.complaints;
                Map<String, Integer> still = membersAt(r.text, after);
                if (after.isEmpty()) {
                    // it compiles but does something else: a visible error on the right logic is worth more than that
                    if (membersOf(r.text, Twin.compare(v.classes, original)).stream().anyMatch(take::contains)) break;
                }
                if (after.size() < it.complaints.size() && (round > 0 || Collections.disjoint(still.keySet(), take))) {
                    accept(it, r.text, v, rep, engine, r.replaced, before);
                    break;
                }
                // some replacements are no better: keep only the ones the compiler accepts
                Set<String> good = new HashSet<>(take);
                good.removeAll(still.keySet());
                if (good.size() == take.size()) break;
                take = good;
            }
        }
        if (!it.complaints.isEmpty() && repairable(it.complaints) && !MethodSplicer.hardFailed(donor) && !MethodSplicer.failedBody(donor)) {
            Verdict whole = judge(it.name, donor);
            if (whole.complaints.isEmpty() && sameMembers(it.text, donor) && Twin.compare(whole.classes, original).size() == 0) {
                take(it, donor, whole);
                save(it);
                synchronized (rep) { rep.wholeFiles++; }
                note(rep, it, "dosyanın tamamı " + engine + " çıktısından alındı: derleyici önceki halinde " + before + " hata buluyordu, bunda bulmuyor");
            }
        }
    }

    /** The file compiles, but some methods do not do what the original does: take each from the donor if that is closer. */
    private void align(Item it, String donor, String engine, Report rep) {
        int before = it.twin.differences().size(), taken = 0;
        Set<String> take = membersOf(it.text, it.twin);
        // all at once first; what the compiler or the comparison rejects is left out of the next try
        for (int round = 0; round < 3 && !take.isEmpty() && System.currentTimeMillis() < deadline; round++) {
            Set<String> now = take;
            MethodSplicer.Result r = AstMethodSplicer.trySplice(it.text, donor, engine, m -> now.contains(m.key));
            if (r == null || r.replaced == 0) break;
            Verdict v = judge(it.name, r.text);
            Set<String> bad;
            if (!v.complaints.isEmpty()) {
                bad = membersAt(r.text, v.complaints).keySet();
            } else {
                Twin.Result t = Twin.compare(v.classes, original);
                Map<String, Integer> was = weights(it.text, it.twin), is = weights(r.text, t);
                bad = new HashSet<>();
                // a method that is only a little less wrong is no reason to mix two styles in one file
                for (String k : now) if (is.getOrDefault(k, 0) * 2 > was.getOrDefault(k, 0)) bad.add(k);
                if (bad.isEmpty() && t.methods() >= it.twin.methods() && t.size() < it.odd()) {
                    it.text = r.text;
                    it.twin = t;
                    taken = r.replaced;
                    break;
                }
            }
            take = new HashSet<>(now);
            if (!take.removeAll(bad)) break;
        }
        if (taken == 0) return;
        save(it);
        int n = taken;
        synchronized (rep) { rep.methods += n; }
        note(rep, it, taken + " metot " + engine + " çıktısından alındı: asıl bytecode'dan farklı metot " + before + " → " + it.twin.differences().size());
    }

    private void accept(Item it, String text, Verdict v, Report rep, String engine, int methods, int before) {
        List<Complaint> now = v.complaints;
        take(it, text, v);
        save(it);
        synchronized (rep) { rep.methods += methods; }
        note(rep, it, methods + " metot " + engine + " çıktısından alındı: derleyici hatası " + before + " → " + now.size());
    }

    private static Set<String> membersOf(String text, Twin.Result t) {
        Set<String> r = new HashSet<>();
        if (t.differences().isEmpty()) return r;
        for (AstMethodSplicer.Member m : members(text))
            for (Twin.Difference d : t.differences()) if (d.line() - 1 >= m.declLine && d.line() - 1 <= m.endLine) r.add(m.key);
        return r;
    }

    /** Member key -> how much of it differs. */
    private static Map<String, Integer> weights(String text, Twin.Result t) {
        Map<String, Integer> r = new HashMap<>();
        if (t.differences().isEmpty()) return r;
        for (AstMethodSplicer.Member m : members(text))
            for (Twin.Difference d : t.differences()) if (d.line() - 1 >= m.declLine && d.line() - 1 <= m.endLine) r.merge(m.key, d.size(), Integer::sum);
        return r;
    }

    private static List<AstMethodSplicer.Member> members(String text) {
        List<AstMethodSplicer.Member> ms = AstMethodSplicer.parsed(text).members();
        return ms == null ? List.of() : ms;
    }

    /** Says in the source itself which methods compile but do not seem to do what the original does. */
    private void warnInSource(Item it) {
        int[] lines = AstMethodSplicer.lineStarts(it.text);
        TreeMap<Integer, String> insert = new TreeMap<>(Comparator.reverseOrder());
        for (AstMethodSplicer.Member m : members(it.text))
            for (Twin.Difference d : it.twin.differences()) {
                if (d.line() - 1 < m.declLine || d.line() - 1 > m.endLine) continue;
                int at = lines[m.declLine], end = at;
                while (end < it.text.length() && (it.text.charAt(end) == ' ' || it.text.charAt(end) == '\t')) end++;
                String why = d.sample().replaceAll("[\\p{Cntrl}\\\\]", "?");
                insert.putIfAbsent(at, it.text.substring(at, end) + "// JarGlass: dikkat, bu metot asıl bytecode'dan farklı görünüyor (" + (why.length() > 160 ? why.substring(0, 160) + "…" : why) + ")\n");
            }
        if (insert.isEmpty()) return;
        StringBuilder sb = new StringBuilder(it.text);
        insert.forEach(sb::insert);
        it.text = sb.toString();
        save(it);
    }

    /** Member key -> number of complaints inside it. */
    private static Map<String, Integer> membersAt(String text, List<Complaint> l) {
        Map<String, Integer> r = new HashMap<>();
        if (l.isEmpty()) return r;
        List<AstMethodSplicer.Member> ms = members(text);
        for (Complaint c : l)
            for (AstMethodSplicer.Member m : ms) if (c.pos >= m.declStart - 1 && c.pos < m.end) r.merge(m.key, 1, Integer::sum);
        return r;
    }

    /** A donor that leaves members out is not an improvement, however well it compiles. */
    private static boolean sameMembers(String base, String donor) {
        return count(donor) >= count(base);
    }

    private static int count(String text) {
        var cu = AstMethodSplicer.parsed(text).cu();
        if (cu == null) return Integer.MAX_VALUE;
        return cu.findAll(com.github.javaparser.ast.body.MethodDeclaration.class).size() + cu.findAll(com.github.javaparser.ast.body.FieldDeclaration.class).stream().mapToInt(f -> f.getVariables().size()).sum()
                + cu.findAll(com.github.javaparser.ast.body.EnumConstantDeclaration.class).size();
    }
}
