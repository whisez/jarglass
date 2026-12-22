import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * Judges the output folders of the engine without trusting anything the engine says about itself.
 * Usage: Check &lt;jobs.json&gt; &lt;results.json&gt; [threads]
 */
public final class Check {
    static final class Job {
        String id, output, input;
        /** Run the program before and after. Only for programs whose source is in this repository. */
        boolean run;
        /** Jars with the classes the sources should describe. Empty: the classes the engine stored next to its output. */
        List<String> reference = List.of();
        List<String> libraries = List.of();
        /** The unprotected program, to count how many of its texts came back. */
        String texts;
        /** A jar with the classes that have to come out, whatever their names are by now. Guards against classes lost without a trace. */
        String program;
        /** Classes one can see in the input are only a loader (the program is in an encrypted file) and do not count. */
        boolean loader;
        String canaries;
    }

    static final class Result {
        String id;
        int files, lines;
        int classes, classesOk, classesMissing, classesSyntax, classesGaveUp, classesIncomplete;
        /** Bad: given up, missing or with a compile error; a method counts once. */
        int methods, methodsBad, methodsGaveUp, methodsMissing, methodsWithErrors;
        int measurable, recompiled, unmeasurable, errors;
        int projectFiles, projectOk, projectErrors;
        /** runStored: the same program made only of the classes the engine kept after deobfuscation. */
        Integer runLines, runSame, runReplaced, runStored;
        Integer texts, textsFound;
        Integer canaries, canariesFound;
        int leftoverNames;
        Map<String, Integer> errorCodes = new LinkedHashMap<>();
        List<String> badClasses = new ArrayList<>(), badMethods = new ArrayList<>(), errorSamples = new ArrayList<>(), notCompiled = new ArrayList<>();
        List<String> runDifferences = new ArrayList<>(), lostCanaries = new ArrayList<>(), lostTexts = new ArrayList<>(), missingTypes = new ArrayList<>();
        long millis;
    }

    private static final Pattern LEFTOVER = Pattern.compile("\\b(?:class_\\d+|method_\\d+|field_\\d+|comp_\\d+|m_\\d+_|f_\\d+_|func_\\d+_\\w+|field_\\d+_\\w+)\\b");

    public static void main(String[] a) throws Exception {
        Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
        Job[] jobs = gson.fromJson(Files.readString(Path.of(a[0])), Job[].class);
        int threads = a.length > 2 ? Integer.parseInt(a[2]) : Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
        List<Result> results = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads, work -> {
            Thread t = new Thread(null, work, "check", 64L << 20); // javac recurses deeply on long expressions
            t.setDaemon(true);
            return t;
        });
        for (Job j : jobs) {
            long t = System.nanoTime();
            Result r = new Check(j, pool, threads).run();
            r.millis = (System.nanoTime() - t) / 1_000_000;
            results.add(r);
        }
        pool.shutdown();
        try (Writer w = Files.newBufferedWriter(Path.of(a[1]))) { gson.toJson(results, w); }
    }

    private final Job job;
    private final ExecutorService pool;
    private final int threads;
    private final Result r = new Result();
    private final Path output;

    private Check(Job job, ExecutorService pool, int threads) {
        this.job = job;
        this.pool = pool;
        this.threads = threads;
        output = Path.of(job.output);
        r.id = job.id;
    }

    private Result run() throws Exception {
        Map<Path, String> texts = new TreeMap<>();
        if (Files.isDirectory(output))
            try (Stream<Path> s = Files.walk(output)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    String rel = output.relativize(p).toString().replace('\\', '/');
                    if (rel.endsWith(".java") && !rel.startsWith(".jarglass.d/")) texts.put(p, new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                }
            }
        List<Path> jars = paths(job.reference), libraries = paths(job.libraries);
        if (jars.isEmpty()) jars = stored();
        Reference ref = Reference.of(jars);
        if (job.program != null) complete(ref);
        Map<String, Reference.Type> known = new HashMap<>(Reference.of(libraries).types);
        known.putAll(ref.types);

        List<Path> classpath = new ArrayList<>(jars);
        classpath.addAll(libraries);
        List<Sources.Unit> units = examine(texts, classpath);
        Map<String, Sources.Unit> byName = new HashMap<>();
        for (Sources.Unit u : units) {
            r.files++;
            r.lines += (int) u.text.lines().count();
            Matcher m = LEFTOVER.matcher(u.text);
            while (m.find()) r.leftoverNames++;
            for (String t : u.types.keySet()) if (t.indexOf('.') < 0 && t.indexOf('@') < 0) byName.putIfAbsent(u.pkg.isEmpty() ? t : u.pkg.replace('.', '/') + "/" + t, u);
        }
        Map<String, String> written = symbols();
        Map<String, byte[]> recompiled = new HashMap<>();
        Set<String> replaced = new HashSet<>();
        for (var g : ref.groups.entrySet()) judge(g.getKey(), g.getValue(), byName, written, units, known, recompiled, replaced);
        projects(units, libraries);
        if (job.run) behaviour(ref, known, libraries, recompiled, replaced);
        if (job.texts != null) texts(units);
        if (job.canaries != null) canaries(texts);
        return r;
    }

    private static List<Path> paths(List<String> l) {
        List<Path> r = new ArrayList<>();
        for (String s : l) r.add(Path.of(s));
        return r;
    }

    /** Compares how many classes there are with how many there should be; the difference counts as missing. */
    private void complete(Reference ref) throws IOException {
        if (job.loader) {
            Set<String> loader = Reference.of(List.of(Path.of(job.input))).types.keySet();
            ref.groups.keySet().removeAll(loader);
            ref.types.keySet().removeAll(loader);
        }
        Reference inside = Reference.of(List.of(Path.of(job.program)));
        // an enum body or a switch table put back into its class makes a group less, but nothing is lost
        int gone = Math.min(inside.groups.size() - ref.groups.size(), inside.types.size() - ref.types.size());
        if (gone <= 0) return;
        int methods = ref.groups.isEmpty() ? inside.groups.values().stream().mapToInt(Check::methods).sum() : 0;
        r.classes += gone;
        r.classesMissing += gone;
        r.methods += methods;
        r.methodsMissing += methods;
        r.methodsBad += methods;
        r.badClasses.add(gone + (job.loader ? " sınıf şifreli dosyanın içinde kaldı" : " sınıf iz bırakmadan kayboldu"));
    }

    /** The classes the engine says it decompiled: after unprotecting and renaming. */
    private List<Path> stored() throws IOException {
        List<Path> r = new ArrayList<>();
        Path marker = output.resolve(".jarglass");
        if (!Files.exists(marker)) return r;
        JsonObject o = JsonParser.parseString(Files.readString(marker)).getAsJsonObject();
        if (o.has("units")) o.getAsJsonArray("units").forEach(u -> r.add(output.resolve(u.getAsJsonObject().get("jar").getAsString())));
        return r;
    }

    /** class -> file, only used when a class was written under another name (reserved words, clashes). */
    private Map<String, String> symbols() throws IOException {
        Map<String, String> m = new HashMap<>();
        Path p = output.resolve(".jarglass.d/symbols.jsonl");
        if (Files.exists(p))
            for (String l : Files.readAllLines(p)) {
                JsonObject o = JsonParser.parseString(l).getAsJsonObject();
                if (o.has("n") && o.has("p")) m.put(o.get("n").getAsString(), o.get("p").getAsString());
            }
        return m;
    }

    private List<Sources.Unit> examine(Map<Path, String> texts, List<Path> classpath) throws Exception {
        List<Path> files = new ArrayList<>(texts.keySet());
        List<Future<List<Sources.Unit>>> work = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int offset = t;
            work.add(pool.submit(() -> {
                List<Sources.Unit> l = new ArrayList<>();
                if (offset >= files.size()) return l;
                try (StandardJavaFileManager fm = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
                    fm.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
                    for (int i = offset; i < files.size(); i += threads) l.add(Sources.examine(files.get(i), texts.get(files.get(i)), fm, true));
                }
                return l;
            }));
        }
        List<Sources.Unit> all = new ArrayList<>();
        for (var f : work) all.addAll(f.get());
        all.sort((x, y) -> x.file.compareTo(y.file));
        return all;
    }

    // ------------------------------------------------------------------ classes and methods

    private void judge(String top, List<Reference.Type> group, Map<String, Sources.Unit> byName, Map<String, String> written, List<Sources.Unit> units,
                       Map<String, Reference.Type> known, Map<String, byte[]> recompiled, Set<String> replaced) throws IOException {
        r.classes++;
        int methods = methods(group);
        r.methods += methods;
        String name = top.replace('/', '.');
        Sources.Unit u = byName.get(top);
        if (u == null && written.containsKey(top)) { // "CON" and the like get another name
            Path p = output.resolve(written.get(top));
            u = units.stream().filter(x -> x.file.equals(p)).findFirst().orElse(null);
        }
        if (u == null) {
            r.classesMissing++;
            r.methodsMissing += methods;
            r.methodsBad += methods;
            r.badClasses.add(name + ": kaynak yok");
            return;
        }
        if (u.syntaxError) {
            r.classesSyntax++;
            r.measurable++;
            r.errors += u.problems.size();
            // nothing in a file that does not parse can be used
            r.methodsWithErrors += methods;
            r.methodsBad += methods;
            problems(name, u);
            r.badClasses.add(name + ": sözdizimi hatası (" + u.problems.get(0).message() + ", satır " + u.problems.get(0).line() + ")");
            return;
        }
        int gaveUp = 0, missing = 0;
        boolean classGaveUp = false;
        Set<String> bad = new HashSet<>();
        List<String> lost = new ArrayList<>();
        for (Sources.Type t : u.types.values()) {
            classGaveUp |= t.gaveUp;
            for (Sources.Method m : t.methods)
                if (m.gaveUp) {
                    gaveUp++;
                    bad.add(t.path + "." + m.name + "/" + m.params + "@" + m.from);
                    r.badMethods.add(name + "#" + (t.path.contains(".") ? t.path.substring(t.path.indexOf('.') + 1) + "." : "") + m.name + ": çözülemedi");
                }
        }
        String simple = top.substring(top.lastIndexOf('/') + 1), written0 = u.name();
        String first = u.types.containsKey(simple) || written0 == null ? simple : written0.substring(written0.lastIndexOf('/') + 1);
        for (Reference.Type t : group) if (shown(t)) missing += compare(t, u.types.get(first + t.path.substring(simple.length())), lost);
        for (String l : lost) r.badMethods.add(name + "#" + l);
        r.methodsGaveUp += gaveUp;
        r.methodsMissing += missing;
        r.methodsBad += bad.size() + missing;
        if (gaveUp > 0 || classGaveUp) r.classesGaveUp++;
        else if (missing > 0) r.classesIncomplete++;
        else r.classesOk++;
        if (gaveUp > 0 || classGaveUp || missing > 0) r.badClasses.add(name + ": " + (gaveUp > 0 ? gaveUp + " metot çözülemedi " : classGaveUp ? "sınıf düzeyinde hata " : "") + (missing > 0 ? missing + " metot/sınıf eksik" : ""));

        if (u.problems.isEmpty()) {
            r.measurable++;
            r.recompiled++;
            // a method like "constructor-impl" had to get another name; classes that did not compile still call the old one
            if (group.stream().flatMap(t -> t.methods.keySet().stream()).allMatch(SourceVersion::isName)) {
                recompiled.putAll(u.classes);
                replaced.add(top);
            }
            return;
        }
        Set<String> absent = Reference.missing(group, known);
        if (!absent.isEmpty()) {
            r.unmeasurable++;
            for (String s : absent) if (r.missingTypes.size() < 12 && !r.missingTypes.contains(s)) r.missingTypes.add(s);
            return;
        }
        r.measurable++;
        r.errors += u.problems.size();
        Set<String> wrong = new HashSet<>();
        for (Sources.Problem p : u.problems) if (p.method() != null) wrong.add(p.method());
        r.methodsWithErrors += wrong.size();
        wrong.removeAll(bad);
        r.methodsBad += wrong.size();
        problems(name, u);
    }

    private void problems(String name, Sources.Unit u) {
        r.notCompiled.add(name + " (" + u.problems.size() + ")");
        for (Sources.Problem p : u.problems) {
            r.errorCodes.merge(p.code(), 1, Integer::sum);
            if (r.errorSamples.size() < 400) r.errorSamples.add(name + ":" + p.line() + " " + p.code() + " " + p.message());
        }
    }

    private static int methods(List<Reference.Type> group) {
        int n = 0;
        for (Reference.Type t : group) if ((t.access & org.objectweb.asm.Opcodes.ACC_SYNTHETIC) == 0) n += t.constructors.size() * (t.local ? 0 : 1) + t.methods.values().stream().mapToInt(i -> i).sum();
        return n;
    }

    private static boolean shown(Reference.Type t) { return !t.local && (t.access & org.objectweb.asm.Opcodes.ACC_SYNTHETIC) == 0; }

    /**
     * Names Java does not accept ("walk-SeM6Ofw", "do") have to be written differently; that is not a lost method.
     * Two names that become equal this way are compared by their number.
     */
    private static String plain(String name) {
        if (name.startsWith("<")) return name;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) sb.append(Character.isJavaIdentifierPart(name.charAt(i)) ? name.charAt(i) : '_');
        while (sb.length() > 1 && sb.charAt(sb.length() - 1) == '_') sb.setLength(sb.length() - 1);
        while (sb.length() > 1 && sb.charAt(0) == '_') sb.deleteCharAt(0);
        return sb.toString();
    }

    /** @return how many methods (or whole classes) of the bytecode the source leaves out */
    private static int compare(Reference.Type t, Sources.Type s, List<String> lost) {
        String prefix = t.path.contains(".") ? t.path.substring(t.path.indexOf('.') + 1) + "." : "";
        if (s == null) {
            lost.add(prefix + "*: sınıf kaynakta yok");
            return Math.max(1, t.constructors.size() + t.methods.values().stream().mapToInt(i -> i).sum());
        }
        Map<String, Integer> have = new HashMap<>();
        for (Sources.Method m : s.methods) have.merge(plain(m.name), 1, Integer::sum);
        int n = 0;
        Map<String, Integer> want = new LinkedHashMap<>();
        for (var e : t.methods.entrySet()) if (!t.record || !t.optional.contains(e.getKey())) want.merge(plain(e.getKey()), e.getValue(), Integer::sum);
        for (var e : want.entrySet()) {
            int gone = e.getValue() - have.getOrDefault(e.getKey(), 0);
            if (gone <= 0) continue;
            n += gone;
            lost.add(prefix + e.getKey() + ": kaynakta yok");
        }
        int have0 = have.getOrDefault("<init>", 0), gone = t.constructors.size() - have0;
        if (gone > 0) {
            int smallest = t.constructors.stream().mapToInt(i -> i).min().orElse(0) - (t.inner ? 1 : 0);
            boolean implied = have0 == 0 && t.constructors.size() == 1 && smallest <= 0 || t.record && gone == 1;
            if (!implied) {
                n += gone;
                lost.add(prefix + "<init>: kaynakta yok");
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ the project as a whole

    private void projects(List<Sources.Unit> units, List<Path> libraries) throws IOException {
        Map<Path, String> files = new TreeMap<>();
        for (Sources.Unit u : units) files.put(u.file, u.text);
        if (files.isEmpty()) return;
        try (StandardJavaFileManager fm = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            fm.setLocationFromPaths(StandardLocation.CLASS_PATH, libraries);
            Map<Path, List<Sources.Problem>> p = Sources.project(files, fm);
            r.projectFiles = files.size();
            r.projectOk = files.size() - (int) p.keySet().stream().filter(files::containsKey).count();
            r.projectErrors = p.values().stream().mapToInt(List::size).sum();
        }
    }

    // ------------------------------------------------------------------ does it still do the same?

    /**
     * Only for programs of this repository. Files that do not compile are replaced by their original classes,
     * so that one bad file does not hide the state of the others.
     */
    private void behaviour(Reference ref, Map<String, Reference.Type> known, List<Path> libraries, Map<String, byte[]> recompiled, Set<String> replaced) throws Exception {
        String main = mainClass(Path.of(job.input));
        List<String> expected = execute(List.of(Path.of(job.input)), libraries, main);
        expected.removeIf(l -> l.contains("=threw ")); // what the protector already broke is not the decompiler's fault
        if (!ref.types.containsKey(main.replace('.', '/'))) main = ref.types.values().stream().filter(t -> t.methods.containsKey("main")).map(t -> t.name.replace('/', '.')).findFirst().orElse(main);
        boolean stored = job.reference.isEmpty();
        Map<String, byte[]> kept = new TreeMap<>(), all = new TreeMap<>();
        for (Reference.Type t : ref.types.values()) kept.put(t.name + ".class", stored ? Reference.runnable(t, known) : t.bytes);
        for (Reference.Type t : ref.types.values()) if (!replaced.contains(t.top)) all.put(t.name + ".class", kept.get(t.name + ".class"));
        all.putAll(recompiled);
        List<String> actual = execute(all, libraries, main);
        r.runLines = expected.size();
        r.runSame = same(expected, actual, r.runDifferences);
        r.runReplaced = ref.groups.size() - replaced.size();
        if (stored) r.runStored = same(expected, execute(kept, libraries, main), new ArrayList<>());
    }

    private static int same(List<String> expected, List<String> actual, List<String> differences) {
        Map<String, Integer> got = new HashMap<>();
        for (String l : actual) got.merge(l, 1, Integer::sum);
        int same = 0;
        for (String l : expected) {
            if (got.merge(l, -1, Integer::sum) >= 0) same++;
            else differences.add("beklenen " + l + "  |  çıkan " + actual.stream().filter(x -> x.startsWith(l.substring(0, l.indexOf('=') + 1))).findFirst().orElse("(yok)"));
        }
        return same;
    }

    private static List<String> execute(Map<String, byte[]> classes, List<Path> libraries, String main) throws Exception {
        if (classes.isEmpty()) return List.of();
        Path jar = Files.createTempFile("bench-run", ".jar"); // a jar, because "a" and "A" are one file in a Windows folder
        try {
            Files.write(jar, Zips.jar(classes));
            return execute(List.of(jar), libraries, main);
        } finally {
            Files.delete(jar);
        }
    }

    private static String mainClass(Path jar) throws IOException {
        String m = new String(Zips.read(jar).get("META-INF/MANIFEST.MF"), StandardCharsets.UTF_8);
        return m.lines().filter(l -> l.startsWith("Main-Class:")).findFirst().orElseThrow().substring(11).strip();
    }

    private static List<String> execute(List<Path> code, List<Path> libraries, String main) throws Exception {
        List<String> cp = new ArrayList<>();
        for (Path p : code) cp.add(p.toString());
        for (Path p : libraries) cp.add(p.toString());
        Path out = Files.createTempFile("bench-run", ".txt");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m", "-XX:TieredStopAtLevel=1", "-Dstdout.encoding=UTF-8",
                "-cp", String.join(System.getProperty("path.separator"), cp), main).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            p.waitFor();
        }
        List<String> lines = new ArrayList<>(new String(Files.readAllBytes(out), StandardCharsets.UTF_8).lines().toList());
        Files.delete(out);
        lines.removeIf(l -> l.indexOf('=') < 0 || l.startsWith("\tat "));
        return lines;
    }

    private void texts(List<Sources.Unit> units) throws IOException {
        Set<String> want = new HashSet<>(), have = new HashSet<>();
        for (Reference.Type t : Reference.of(List.of(Path.of(job.texts))).types.values()) for (String s : t.strings) if (s.strip().length() >= 3) want.add(s);
        for (Sources.Unit u : units) have.addAll(u.literals);
        r.texts = want.size();
        r.textsFound = (int) want.stream().filter(have::contains).count();
        want.stream().filter(s -> !have.contains(s)).sorted().limit(20).forEach(r.lostTexts::add);
    }

    private void canaries(Map<Path, String> texts) throws IOException {
        r.canaries = r.canariesFound = 0;
        for (String l : Files.readAllLines(Path.of(job.canaries))) {
            String[] c = l.split("\t");
            r.canaries++;
            if (texts.values().stream().anyMatch(t -> t.contains(c[0]))) r.canariesFound++;
            else r.lostCanaries.add(c[1]);
        }
    }
}
