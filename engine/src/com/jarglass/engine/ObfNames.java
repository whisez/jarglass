package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gives machine-made names ({@code a}, {@code aa}, {@code IlIl}, {@code if}) readable ones, taken from what the shrinker
 * could not remove: the SourceFile attribute, texts in {@code toString()}, enum constants, record headers, loggers,
 * super types, getters and setters, field types. What has no such hint gets a plain consistent name
 * ({@code Class_001}, {@code field_int_3}, {@code method_void_12}).
 *
 * <p>The new names go into {@link Mappings}, keyed by the names the jar uses, so code, resources and the symbol index
 * change together. Methods that override each other always share one name; methods that override something outside the
 * jar keep theirs. Nothing of the jar is loaded or run.
 */
final class ObfNames {

    /** One renamed class ("class"), method or field; owner, name and desc are the jar's own. */
    record Row(String kind, String owner, String name, String desc, String to, String why) {}

    static final class Result {
        final List<Row> rows = new ArrayList<>();
        int classes, methods, fields;
        int hinted;  // names that come from a hint, not from a counter
    }

    // ------------------------------------------------------------------ what a machine-made name looks like

    private static final Pattern SHORT = Pattern.compile("[A-Za-z]{1,2}\\d?");
    private static final Pattern JUNK = Pattern.compile("[A-Za-z]{1,2}_\\d+|_+\\d*|[Il1]{4,}|[O0oQ]{4,}|Class_\\d{4}|Inner_\\d+");
    /** Short names people really write. */
    private static final Set<String> COMMON = Set.of("x", "y", "z", "w", "h", "r", "g", "b", "u", "v", "i", "j", "k", "n", "t", "e", "id", "dx", "dy", "dz",
            "to", "of", "at", "is", "in", "on", "or", "up", "ok", "no", "go", "io", "ui", "db", "ip", "os", "mc", "ms", "ns", "lo", "hi", "pi", "op", "tx", "rx", "x1", "x2",
            "y1", "y2", "z1", "z2", "xy", "x0", "y0", "z0", "ID", "OK", "PI", "UI", "IO", "X", "Y", "Z", "T");
    private static final Set<String> EVERYDAY = Set.of("run", "get", "apply", "accept", "test", "compare", "toString", "equals", "hashCode", "values", "valueOf", "main",
            "close", "compareTo", "iterator", "next", "hasNext", "length", "charAt", "size", "clone", "finalize", "call");

    static boolean junk(String s) {
        return JUNK.matcher(s).matches() || Mappings.KEYWORDS.contains(s) && !s.equals("record") && !s.equals("var") && !s.equals("sealed") && !s.equals("permits")
                || !Mappings.ident(s).equals(s) && !Mappings.KEYWORDS.contains(s);
    }

    private static boolean shape(String s) { return SHORT.matcher(s).matches() || junk(s); }

    // ------------------------------------------------------------------ model

    private static final class M {
        final C owner; final String name, desc; final int access;
        String getter, setter;          // own field this method only returns / only stores
        String wraps;                   // readable method this one only forwards to
        String bridge;                  // name+desc of the real method behind a compiler-made bridge
        String role;                    // "values", "valueOf", "$values" of an enum
        boolean annotated;
        M parent = this;                // union-find: methods that must share a name
        M(C owner, MethodNode n) { this.owner = owner; name = n.name; desc = n.desc; access = n.access; }
        String key() { return name + desc; }
        boolean virtual() { return (access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0 && !name.startsWith("<"); }
        M root() { M r = this; while (r.parent != r) r = r.parent; for (M m = this; m != r; ) { M n = m.parent; m.parent = r; m = n; } return r; }
    }

    private static final class F {
        final C owner; final String name, desc; final int access; final Object value;
        String hint, why;
        String switchOn;    // enum whose ordinals this int[] translates (javac's $SwitchMap$)
        boolean pinned;
        F(C owner, FieldNode n) { this.owner = owner; name = n.name; desc = n.desc; access = n.access; value = n.value; }
        boolean isStatic() { return (access & Opcodes.ACC_STATIC) != 0; }
    }

    private static final class C {
        String name, superName, sourceFile, outer, hint, why, superLabel, mixinTarget;
        List<String> interfaces = List.of();
        int access;
        boolean own, natives, accessor, main, local;
        final List<M> methods = new ArrayList<>();
        final List<F> fields = new ArrayList<>();
        final List<C> children = new ArrayList<>();
        final Set<String> strings = new HashSet<>();        // texts shaped like class names: possible reflection
        final Set<String> outsideCalls = new HashSet<>();   // "owner name+desc"
        boolean is(int flag) { return (access & flag) != 0; }
        C host;             // the class this one was a compiler-made, nameless part of
        int number;         // ... as "host$number"
        String finalName;
        Set<String> methodNames, fieldNames;                // names in use once naming is done
        String simple() { return simpleOf(name); }
        F field(String n) { for (F f : fields) if (f.name.equals(n)) return f; return null; }
        M method(String key) { for (M m : methods) if (m.key().equals(key)) return m; return null; }
    }

    static String simpleOf(String internal) { return internal.substring(Math.max(internal.lastIndexOf('/'), internal.lastIndexOf('$')) + 1); }

    private final Map<String, C> pool = new TreeMap<>();
    private final Mappings map;
    private final Result result = new Result();
    private final Set<String> obfuscated = new HashSet<>();   // outermost classes whose members are obfuscated
    private int shortClasses;

    private ObfNames(Mappings map) { this.map = map; }

    /**
     * Adds names for every machine-made name of the given archives to {@code map} and sets its class pool.
     * @param archives entries of each archive; classes of the first ones win when a name occurs twice
     */
    static Result apply(List<? extends Map<String, byte[]>> archives, Mappings map) {
        ObfNames o = new ObfNames(map);
        for (Map<String, byte[]> a : archives)
            for (Map.Entry<String, byte[]> e : a.entrySet()) {
                if (!JarContents.isClass(e.getKey())) continue;
                try { o.read(e.getValue()); } catch (RuntimeException unreadable) { /* such a class is written as it is */ }
            }
        o.link();
        o.setPool();
        map.clearCaches();
        o.judge();
        o.classNames();
        o.families();
        o.fieldNames();
        o.methodNames();
        map.clearCaches();
        o.result.rows.sort(Comparator.comparing((Row r) -> r.owner).thenComparing(r -> r.kind).thenComparing(r -> r.name + r.desc));
        return o.result;
    }

    // ------------------------------------------------------------------ reading

    private static final Pattern TO_STRING_CLASS = Pattern.compile("^([A-Z][A-Za-z0-9_]{2,40}) ?[\\[({]");
    private static final Pattern TO_STRING_LABEL = Pattern.compile("([A-Za-z_$][\\w$]*) ?[=:] ?['\"\\[]?$");
    private static final Pattern CLASS_TEXT = Pattern.compile("[A-Za-z_$][\\w$]*(?:[./][A-Za-z_$][\\w$]*)+");
    private static final Pattern WORDS = Pattern.compile("[A-Za-z][A-Za-z0-9]*(?:[ _-][A-Za-z0-9]+){0,4}");

    private void read(byte[] bytes) {
        ClassNode n = new ClassNode();
        new ClassReader(bytes).accept(n, ClassReader.SKIP_FRAMES);
        if (n.name.endsWith("-info") || pool.containsKey(n.name)) return;
        C c = new C();
        c.name = n.name;
        c.superName = n.superName;
        c.interfaces = n.interfaces;
        c.access = n.access;
        c.sourceFile = n.sourceFile;
        c.local = n.outerClass != null;
        for (InnerClassNode i : n.innerClasses) if (i.name.equals(n.name)) { c.outer = i.outerName; c.access |= i.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE); c.local |= i.outerName == null; }
        if (n.outerClass != null && c.outer == null) c.outer = n.outerClass;
        if ("java/lang/Enum".equals(n.superName)) c.access |= Opcodes.ACC_ENUM;
        if ("java/lang/Record".equals(n.superName)) c.access |= Opcodes.ACC_RECORD;
        for (List<AnnotationNode> l : Arrays.asList(n.invisibleAnnotations, n.visibleAnnotations)) if (l != null) for (AnnotationNode a : l) if (a.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;")) mixin(c, a);
        for (FieldNode f : n.fields) {
            F x = new F(c, f);
            x.pinned = c.mixinTarget != null && annotated(f.visibleAnnotations, f.invisibleAnnotations);
            c.fields.add(x);
        }
        for (MethodNode m : n.methods) {
            M x = new M(c, m);
            x.annotated = c.mixinTarget != null && annotated(m.visibleAnnotations, m.invisibleAnnotations);
            c.natives |= (m.access & Opcodes.ACC_NATIVE) != 0;
            c.main |= m.name.equals("main") && m.desc.equals("([Ljava/lang/String;)V") && (m.access & Opcodes.ACC_STATIC) != 0;
            c.methods.add(x);
            scan(c, x, m);
        }
        pool.put(c.name, c);
    }

    private static final Set<String> MIXIN_NAMED = Set.of("Shadow", "Overwrite", "Accessor", "Invoker", "Intrinsic");

    /** Members a mixin declares only to stand for a member of its target: the name is not the mod's own. */
    @SafeVarargs
    private static boolean annotated(List<AnnotationNode>... lists) {
        for (List<AnnotationNode> l : lists) if (l != null) for (AnnotationNode a : l) if (a.desc.startsWith("Lorg/spongepowered/asm/mixin/") && MIXIN_NAMED.contains(simpleOf(a.desc.substring(0, a.desc.length() - 1)))) return true;
        return false;
    }

    private static void mixin(C c, AnnotationNode a) {
        c.mixinTarget = "";
        for (int i = 0; a.values != null && i < a.values.size(); i += 2) {
            if (!(a.values.get(i + 1) instanceof List<?> l) || l.isEmpty() || !Set.of("value", "targets").contains(a.values.get(i))) continue;
            c.mixinTarget = l.get(0) instanceof Type t ? t.getInternalName() : String.valueOf(l.get(0)).replace('.', '/');
        }
    }

    private static boolean straight(AbstractInsnNode i) { return !(i instanceof JumpInsnNode || i instanceof TableSwitchInsnNode || i instanceof LookupSwitchInsnNode); }
    private static boolean isReturn(AbstractInsnNode i) { return i.getOpcode() >= Opcodes.IRETURN && i.getOpcode() <= Opcodes.RETURN; }

    private void scan(C c, M m, MethodNode n) {
        List<AbstractInsnNode> code = new ArrayList<>();
        for (AbstractInsnNode i : n.instructions) if (i.getOpcode() >= 0) code.add(i);
        if (code.isEmpty()) return;
        boolean isStatic = (n.access & Opcodes.ACC_STATIC) != 0;
        int size = code.size(), args = Type.getArgumentTypes(n.desc).length;
        AbstractInsnNode last = code.get(size - 1);

        // ---- getters, setters, plain forwarders
        if (args == 0 && isReturn(last) && size == (isStatic ? 2 : 3) && code.get(size - 2) instanceof FieldInsnNode f && f.owner.equals(c.name)
                && f.getOpcode() == (isStatic ? Opcodes.GETSTATIC : Opcodes.GETFIELD)) m.getter = f.name;
        int put = isStatic ? 1 : 2;
        if (args == 1 && size > put && code.get(put) instanceof FieldInsnNode f && f.owner.equals(c.name) && code.get(put - 1) instanceof VarInsnNode
                && f.getOpcode() == (isStatic ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD)
                && (size == put + 2 && last.getOpcode() == Opcodes.RETURN || size == put + 3 && last.getOpcode() == Opcodes.ARETURN && code.get(put + 1) instanceof VarInsnNode v && v.var == 0)) m.setter = f.name;
        if (size <= 14 && isReturn(last) && code.stream().allMatch(i -> straight(i) && i.getOpcode() != Opcodes.NEW && !(i instanceof InvokeDynamicInsnNode))) {
            List<MethodInsnNode> calls = new ArrayList<>();
            boolean stores = false;
            for (AbstractInsnNode i : code) { if (i instanceof MethodInsnNode k && !boxing(k)) calls.add(k); stores |= i.getOpcode() == Opcodes.PUTFIELD || i.getOpcode() == Opcodes.PUTSTATIC; }
            if (calls.size() == 1 && !stores && !calls.get(0).name.startsWith("<") && Type.getReturnType(calls.get(0).desc).equals(Type.getReturnType(n.desc))) m.wraps = calls.get(0).name;
            if ((n.access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0 && !isStatic && calls.size() == 1 && size <= 3 + 3 * args) {
                MethodInsnNode k = calls.get(0);
                if (k.owner.equals(c.name) && k.getOpcode() != Opcodes.INVOKESTATIC && !k.desc.equals(n.desc) && Type.getArgumentTypes(k.desc).length == args) m.bridge = k.name + k.desc;
            }
        }

        // ---- enum helpers
        String self = "L" + c.name + ";";
        if (c.is(Opcodes.ACC_ENUM) && isStatic && n.desc.equals("()[" + self))
            m.role = code.stream().anyMatch(i -> i instanceof MethodInsnNode k && k.name.equals("clone") || i instanceof MethodInsnNode a && a.name.equals("arraycopy")) ? "values" : "$values";
        if (c.is(Opcodes.ACC_ENUM) && isStatic && n.desc.equals("(Ljava/lang/String;)" + self)
                && code.stream().anyMatch(i -> i instanceof MethodInsnNode k && k.owner.equals("java/lang/Enum") && k.name.equals("valueOf"))) m.role = "valueOf";

        // ---- texts
        boolean toString = n.name.equals("toString") && args == 0;
        String label = null, text = null, constant = null, values = null;
        List<String> read = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            AbstractInsnNode in = code.get(i);
            if (in instanceof LdcInsnNode l && l.cst instanceof String s) {
                if (s.length() < 200 && CLASS_TEXT.matcher(s).matches()) c.strings.add(s.replace('.', '/'));
                if (toString) { className(c, s); Matcher k = TO_STRING_LABEL.matcher(s); label = k.find() ? k.group(1) : null; }
                if (text == null) text = s;
                if (c.is(Opcodes.ACC_ENUM) && i > 1 && code.get(i - 1).getOpcode() == Opcodes.DUP && code.get(i - 2).getOpcode() == Opcodes.NEW) constant = s;
                if (i + 1 < size && code.get(i + 1) instanceof MethodInsnNode k && k.name.equals("getLogger") && k.desc.startsWith("(Ljava/lang/String;)")) {
                    String t = s.substring(s.lastIndexOf('.') + 1);
                    if (t.matches("[A-Z][A-Za-z0-9]{2,40}") && !shape(t)) offer(c, t, "logger adı");
                }
            } else if (in instanceof FieldInsnNode f) {
                if (f.owner.equals(c.name)) {
                    if (toString && f.getOpcode() == Opcodes.GETFIELD) { read.add(f.name); if (label != null) hint(c, f.name, label, "toString metni"); }
                    if (f.getOpcode() == Opcodes.PUTSTATIC && values != null && f.desc.equals("[I") && c.field(f.name) != null) { c.field(f.name).switchOn = values; values = null; }
                    if (f.getOpcode() == Opcodes.PUTSTATIC && constant != null && f.desc.equals(self)) { hint(c, f.name, constant, "enum sabiti"); constant = null; }
                } else c.outsideCalls.add(f.owner + " " + f.name);
                label = null;
            } else if (in instanceof MethodInsnNode k) {
                if (n.name.equals("<clinit>") && k.desc.equals("()[L" + k.owner + ";") && i + 1 < size && code.get(i + 1).getOpcode() == Opcodes.ARRAYLENGTH) values = k.owner;
                c.outsideCalls.add(k.owner + " " + k.name + k.desc);
                if (n.name.equals("<init>") && k.getOpcode() == Opcodes.INVOKESPECIAL && k.name.equals("<init>") && k.owner.equals(c.superName) && c.superLabel == null
                        && text != null && !k.owner.startsWith("java/") && WORDS.matcher(text).matches() && text.length() <= 32) c.superLabel = text;
            } else if (in instanceof InvokeDynamicInsnNode d) {
                for (Object a : d.bsmArgs) if (a instanceof Handle h) c.outsideCalls.add(h.getOwner() + " " + h.getName() + (h.getTag() <= Opcodes.H_PUTSTATIC ? "" : h.getDesc()));
                if (d.bsm.getOwner().equals("java/lang/runtime/ObjectMethods") && d.bsmArgs.length > 1 && d.bsmArgs[1] instanceof String names) {
                    String[] parts = names.isEmpty() ? new String[0] : names.split(";");
                    for (int p = 0; p < parts.length && p + 2 < d.bsmArgs.length; p++) if (d.bsmArgs[p + 2] instanceof Handle h) hint(c, h.getName(), parts[p], "record başlığı");
                } else if (toString && d.name.equals("makeConcatWithConstants") && d.bsmArgs.length > 0 && d.bsmArgs[0] instanceof String recipe) {
                    className(c, recipe);
                    String[] parts = recipe.split("\u0001", -1);
                    if (parts.length - 1 == read.size()) for (int p = 0; p < read.size(); p++) { Matcher k = TO_STRING_LABEL.matcher(parts[p]); if (k.find()) hint(c, read.get(p), k.group(1), "toString metni"); }
                }
            }
        }
    }

    private static boolean boxing(MethodInsnNode k) {
        return k.owner.startsWith("java/lang/") && (k.name.equals("valueOf") || k.name.endsWith("Value")) || k.owner.equals("java/util/Objects") && k.name.equals("requireNonNull");
    }

    private static void className(C c, String text) {
        Matcher k = TO_STRING_CLASS.matcher(text);
        if (k.find()) offer(c, k.group(1), "toString metni");
    }

    private static void offer(C c, String name, String why) {
        if (c.hint == null || why.equals("toString metni") && c.why.equals("logger adı")) { c.hint = name; c.why = why; }
    }

    private static void hint(C c, String field, String name, String why) {
        F f = c.field(field);
        if (f == null || f.hint != null || !name.matches("[A-Za-z_$][\\w$]*") || !Mappings.ident(name).equals(name)) return;
        f.hint = name;
        f.why = why;
    }

    private void link() {
        for (C c : pool.values()) {
            if (c.superName != null && pool.containsKey(c.superName)) pool.get(c.superName).children.add(c);
            for (String i : c.interfaces) if (pool.containsKey(i)) pool.get(i).children.add(c);
        }
    }

    private void setPool() {
        Map<String, ClassInfo> infos = new HashMap<>();
        for (C c : pool.values()) {
            ClassInfo i = new ClassInfo();
            i.name = c.name;
            i.superName = c.superName;
            i.interfaces = c.interfaces.toArray(new String[0]);
            i.access = c.access;
            for (F f : c.fields) i.fields.add(new ClassInfo.Member(f.name, f.desc, f.access));
            for (M m : c.methods) i.methods.add(new ClassInfo.Member(m.name, m.desc, m.access));
            infos.put(c.name, i);
        }
        map.pool = infos;
    }

    // ------------------------------------------------------------------ which names are machine-made

    private String outermost(C c) {
        String n = c.name;
        for (int d = n.lastIndexOf('$'); d > n.lastIndexOf('/') + 1; d = n.lastIndexOf('$', d - 1)) if (pool.containsKey(n.substring(0, d))) n = n.substring(0, d);
        return n;
    }

    private void judge() {
        Set<String> texts = new HashSet<>();
        for (C c : pool.values()) { texts.addAll(c.strings); if (SHORT.matcher(c.simple()).matches()) shortClasses++; }
        for (C c : pool.values()) {
            String now = map.mapClassRaw(c.name), s = simpleOf(now);
            boolean anonymous = s.isEmpty() || s.chars().allMatch(Character::isDigit);
            c.own = !anonymous && !c.natives && !texts.contains(c.name) && Libraries.match(c.name, Libraries.KNOWN.keySet()) == null
                    && (junk(s) || s.matches("[a-z]{1,2}\\d?") || SHORT.matcher(s).matches() && shortClasses > pool.size() / 5
                    || s.matches("[a-z]{3}") && shortClasses >= 300);
            if (c.own) obfuscated.add(outermost(c));
        }
        // classes that kept their name (entry points) but not their members' names
        Map<String, int[]> count = new HashMap<>();
        for (C c : pool.values()) {
            int[] n = count.computeIfAbsent(outermost(c), k -> new int[2]);
            for (M m : c.methods) if (!m.name.startsWith("<") && m.name.indexOf('$') < 0 && !EVERYDAY.contains(m.name)) { n[0]++; if (shape(m.name) && !COMMON.contains(m.name)) n[1]++; }
            for (F f : c.fields) if (f.name.indexOf('$') < 0) { n[0]++; if (shape(f.name) && !COMMON.contains(f.name)) n[1]++; }
        }
        boolean shrunk = !obfuscated.isEmpty();
        count.forEach((k, n) -> { if (n[0] >= (shrunk ? 2 : 6) && n[1] >= n[0] * (shrunk ? 0.5 : 0.75)) obfuscated.add(k); });
    }

    private boolean machineMade(C c, String name) {
        if (map.isRuntimeMethod(name) || map.isRuntimeField(name)) return false;
        return junk(name) || SHORT.matcher(name).matches() && obfuscated.contains(outermost(c))
                || name.matches("[a-z]{3}") && obfuscated.contains(outermost(c)) && c.methods.size() + c.fields.size() > 200;
    }

    // ------------------------------------------------------------------ classes

    private void classNames() {
        Set<String> used = new HashSet<>();          // final internal names, lower case: they become files
        Set<String> packages = new HashSet<>();
        for (C c : pool.values()) {
            for (int i = c.name.lastIndexOf('/'); i > 0; i = c.name.lastIndexOf('/', i - 1)) packages.add(c.name.substring(0, i).toLowerCase(Locale.ROOT));
            if (!c.own) { c.finalName = map.mapClass(c.name); used.add(c.finalName.toLowerCase(Locale.ROOT)); }
        }
        // classes without a package cannot be named from any other package in Java source
        boolean bare = false, packaged = false, keep = false;
        for (C c : pool.values()) if (c.name.indexOf('/') < 0) { bare = true; if (!c.own && c.name.indexOf('$') < 0) keep = true; } else packaged = true;
        String root = bare && packaged && !keep ? "unnamed/" : "";

        nameless();
        sourceFiles();
        for (C c : pool.values()) if (c.own && c.hint == null && c.superLabel != null) {
            String base = simpleOf(map.mapClass(c.superName));
            String label = pascal(c.superLabel);
            if (label != null && !shape(label)) offer(c, shape(base) || label.endsWith(base) ? label : label + base, "üst sınıfa verilen ad");
        }
        List<C> order = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (C c : pool.values()) parentsFirst(c, seen, order);
        int[] counter = {0};
        Map<C, String> names = new LinkedHashMap<>();
        for (int pass = 0; pass < 2; pass++)
            for (C c : order) {
                if (!c.own || names.containsKey(c)) continue;
                if (c.host != null) {
                    names.put(c, "");
                    map.nameless.put(c.name, c.host.name);
                    result.rows.add(new Row("sınıf", c.name, "", "", "", "derleyicinin ürettiği adsız sınıf"));
                    result.classes++;
                    result.hinted++;
                    continue;
                }
                if (pass == 0 && (c.hint == null || c.hint.length() > 60)) continue;
                String outer = outerOf(c);
                String prefix = outer != null ? finalOf(outer, names, root) + "$" : c.name.indexOf('/') < 0 ? root : c.name.substring(0, c.name.lastIndexOf('/') + 1);
                String base, why;
                if (pass == 0) { base = c.hint; why = c.why; }
                else { base = kind(c, names); why = base.equals("Class") || base.equals("Interface") ? "ipucu yok, sıra adı" : "türünden"; }
                String name = null;
                if (pass == 0) {
                    name = base;
                    for (int n = 2; taken(prefix + name, used, packages, outer); n++) name = base + "_" + n;
                    result.hinted++;
                } else if (base.endsWith("Mixin") || base.endsWith("Accessor") || base.equals("Main")) {
                    name = base;
                    for (int n = 2; taken(prefix + name, used, packages, outer); n++) name = base + "_" + n;
                    result.hinted++;
                } else do name = String.format(Locale.ROOT, "%s_%03d", base, ++counter[0]); while (taken(prefix + name, used, packages, outer));
                names.put(c, prefix + name);
                used.add((prefix + name).toLowerCase(Locale.ROOT));
                result.rows.add(new Row("sınıf", c.name, "", "", prefix + name, why));
                result.classes++;
            }
        // nested classes were named under their outer class; an outer class named later changes the front part
        names.forEach((c, n) -> map.classes.put(c.name, outerOf(c) != null || c.host != null ? finalOf(c.name, names, root) : n));
        if (!root.isEmpty()) for (C c : pool.values()) if (c.name.indexOf('/') < 0 && !map.classes.containsKey(c.name)) map.classes.put(c.name, finalOf(c.name, names, root));
        map.clearCaches();
        for (C c : pool.values()) c.finalName = map.mapClass(c.name);
        for (int i = 0; i < result.rows.size(); i++) { Row r = result.rows.get(i); result.rows.set(i, new Row(r.kind, r.owner, r.name, r.desc, map.mapClass(r.owner), r.why)); }
    }

    /** The class whose name this one is written behind ("Outer$Inner"), or null. */
    private String outerOf(C c) {
        int slash = c.name.lastIndexOf('/');
        for (int d = c.name.lastIndexOf('$'); d > slash + 1; d = c.name.lastIndexOf('$', d - 1)) if (pool.containsKey(c.name.substring(0, d))) return c.name.substring(0, d);
        return null;
    }

    private String finalOf(String name, Map<C, String> names, String root) {
        C c = pool.get(name);
        if (c.host != null) return finalOf(c.host.name, names, root) + "$" + c.number;
        String outer = outerOf(c), own = names.get(c);
        if (outer != null) return finalOf(outer, names, root) + "$" + (own != null ? own.substring(own.lastIndexOf('$') + 1) : name.substring(outer.length() + 1));
        if (own != null) return own;
        return name.indexOf('/') < 0 ? root + name : map.mapClassRaw(name);
    }

    /**
     * Classes javac makes without a name: the bodies of enum constants, the empty marker of a private constructor's
     * accessor, the tables of a switch over an enum. Java has no other way to write them, so they go back where they were.
     */
    private void nameless() {
        Map<String, C> markers = new HashMap<>();
        Map<String, Set<String>> users = new HashMap<>();
        for (C c : pool.values()) {
            for (M m : c.methods) if (m.name.equals("<init>") && (m.access & Opcodes.ACC_SYNTHETIC) != 0) {
                Type[] a = Type.getArgumentTypes(m.desc);
                C last = a.length == 0 || a[a.length - 1].getSort() != Type.OBJECT ? null : pool.get(a[a.length - 1].getInternalName());
                if (last != null && last.methods.isEmpty() && last.fields.isEmpty()) markers.put(last.name, c);
            }
            for (String s : c.outsideCalls) users.computeIfAbsent(s.substring(0, s.indexOf(' ')), k -> new TreeSet<>()).add(outermost(c));
        }
        Map<String, Integer> next = new HashMap<>();
        for (C c : pool.values()) {
            if (!c.own || outerOf(c) != null) continue;
            C sup = c.superName == null ? null : pool.get(c.superName), host = markers.get(c.name);
            if (sup != null && "java/lang/Enum".equals(sup.superName)) host = sup;
            else if (host == null && !c.fields.isEmpty() && c.methods.stream().allMatch(m -> m.name.equals("<clinit>")) && c.fields.stream().allMatch(f -> f.switchOn != null)) {
                Set<String> u = users.getOrDefault(c.name, Set.of());
                if (u.size() == 1) host = pool.get(u.iterator().next());
            }
            if (host == null || host == c || host.host != null) continue;
            int n = next.getOrDefault(host.name, 0) + 1;
            while (pool.containsKey(host.name + "$" + n)) n++;
            next.put(host.name, n);
            c.host = host;
            c.number = n;
        }
    }

    private boolean taken(String full, Set<String> used, Set<String> packages, String outer) {
        String l = full.toLowerCase(Locale.ROOT), s = simpleOf(full);
        if (used.contains(l) || packages.contains(l) || Jdk.methods("java/lang/" + s) != null || !Mappings.ident(s).equals(s)) return true;
        for (String part : full.substring(full.lastIndexOf('/') + 1, Math.max(full.lastIndexOf('/') + 1, full.lastIndexOf('$'))).split("\\$")) if (part.equals(s)) return true;
        return false;
    }

    private void parentsFirst(C start, Set<String> seen, List<C> out) {
        Deque<C> stack = new ArrayDeque<>(List.of(start));
        while (!stack.isEmpty()) {
            C c = stack.peek();
            boolean ready = true;
            if (seen.add(c.name)) {
                List<String> up = new ArrayList<>(c.interfaces);
                if (c.superName != null) up.add(c.superName);
                String outer = outerOf(c);
                if (outer != null) up.add(outer);
                for (String u : up) if (pool.containsKey(u) && !seen.contains(u)) { stack.push(pool.get(u)); ready = false; }
            }
            if (ready) { stack.pop(); if (seen.add("\0" + c.name)) out.add(c); }
        }
    }

    /** The file a class was written in is normally the class itself; of several classes from one file the main one gets the name. */
    private void sourceFiles() {
        Map<String, List<C>> claims = new TreeMap<>();
        Map<String, Integer> uses = new HashMap<>();
        for (C c : pool.values()) {
            if (c.sourceFile == null) continue;
            uses.merge(c.sourceFile, 1, Integer::sum);
            Matcher m = Pattern.compile("([A-Za-z_$][\\w$]*)\\.(?:java|kt|groovy|scala)").matcher(c.sourceFile);
            if (!m.matches() || shape(m.group(1)) || Set.of("SourceFile", "Unknown", "ProGuard", "Proguard", "R8").contains(m.group(1)) || !c.own || outerOf(c) != null) continue;
            claims.computeIfAbsent(c.name.substring(0, c.name.lastIndexOf('/') + 1) + m.group(1), k -> new ArrayList<>()).add(c);
        }
        for (Map.Entry<String, List<C>> e : claims.entrySet()) {
            List<C> l = e.getValue();
            if (l.size() > 40 || uses.get(l.get(0).sourceFile) > Math.max(40, pool.size() / 5)) continue; // one text for every class: the shrinker's, not the author's
            String name = simpleOf(e.getKey());
            C best = l.get(0);
            for (C c : l) if (score(c) > score(best)) best = c;
            for (C c : l) {
                if (c == best) { c.hint = name; c.why = "SourceFile"; }
                else if (c.hint == null) { c.hint = name + "Inner"; c.why = "SourceFile"; }
            }
        }
    }

    private static int score(C c) {
        return (c.outer == null && !c.local ? 1000 : 0) + (c.is(Opcodes.ACC_PUBLIC) ? 200 : 0) - (c.is(Opcodes.ACC_SYNTHETIC) ? 2000 : 0) + Math.min(150, c.methods.size() + c.fields.size());
    }

    private String kind(C c, Map<C, String> names) {
        if (c.mixinTarget != null && !c.mixinTarget.isEmpty()) {
            String t = simpleOf(map.mapClass(c.mixinTarget));
            if (!shape(t)) return t + (c.is(Opcodes.ACC_INTERFACE) ? "Accessor" : "Mixin");
        }
        if (c.is(Opcodes.ACC_ANNOTATION)) return "Annotation";
        if (c.is(Opcodes.ACC_ENUM)) return "Enum";
        if (c.main) return "Main";
        String sup = c.superName == null || c.superName.equals("java/lang/Object") || c.superName.equals("java/lang/Record") || c.superName.equals("java/lang/Enum") ? null : readable(c.superName, names);
        if (sup != null) return sup;
        if (c.is(Opcodes.ACC_RECORD)) return "Record";
        if (c.is(Opcodes.ACC_INTERFACE)) return "Interface";
        for (String i : c.interfaces) {
            if (i.equals("java/io/Serializable") || i.equals("java/lang/Cloneable")) continue;
            String s = readable(i, names);
            if (s != null && !s.equals("Interface")) return s.endsWith("Impl") ? s : s + "Impl";
        }
        return "Class";
    }

    private String readable(String internal, Map<C, String> names) {
        C c = pool.get(internal);
        String s = simpleOf(c != null && names.containsKey(c) ? names.get(c) : map.mapClass(internal)).replaceAll("_\\d{3,}$", "");
        return s.isEmpty() || shape(s) || s.equals("Class") || Character.isDigit(s.charAt(0)) || s.length() > 40 ? null : s;
    }

    // ------------------------------------------------------------------ methods that share a name

    private void families() {
        Map<String, Map<String, M>> visible = new HashMap<>();
        List<C> order = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (C c : pool.values()) parentsFirst(c, seen, order);
        for (C c : order) {
            Map<String, M> see = new HashMap<>();
            List<String> up = new ArrayList<>(c.interfaces);
            if (c.superName != null) up.add(c.superName);
            for (String u : up) if (visible.containsKey(u)) visible.get(u).forEach((k, m) -> { M o = see.putIfAbsent(k, m); if (o != null) join(o, m); });
            for (M m : c.methods) if (m.virtual()) { M o = see.put(m.key(), m); if (o != null) join(o, m); }
            visible.put(c.name, see);
        }
    }

    private static void join(M a, M b) {
        a = a.root();
        b = b.root();
        if (a != b) b.parent = a;
    }

    /** Super types that are not in the jar. */
    private void outside(C c, Set<String> out, Set<C> seen) {
        if (!seen.add(c)) return;
        List<String> up = new ArrayList<>(c.interfaces);
        up.add(c.superName == null ? "java/lang/Object" : c.superName);
        for (String u : up) if (pool.containsKey(u)) outside(pool.get(u), out, seen); else out.add(u);
    }

    private void around(C c, Set<C> out) {
        Deque<C> down = new ArrayDeque<>(List.of(c));
        Set<C> below = new LinkedHashSet<>();
        while (!down.isEmpty() && below.size() < 3000) { C x = down.poll(); if (below.add(x)) down.addAll(x.children); }
        for (C b : below) up(b, out);
    }

    private void up(C c, Set<C> out) {
        if (!out.add(c)) return;
        if (c.superName != null && pool.containsKey(c.superName)) up(pool.get(c.superName), out);
        for (String i : c.interfaces) if (pool.containsKey(i)) up(pool.get(i), out);
    }

    // ------------------------------------------------------------------ fields

    private String current(F f) { return map.resolveField(f.owner.name, f.name, f.desc); }

    private void fieldNames() {
        List<C> order = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (C c : pool.values()) parentsFirst(c, seen, order);
        Map<F, Boolean> open = new HashMap<>();
        for (C c : order) {
            c.fieldNames = new HashSet<>();
            for (F f : c.fields) {
                String now = current(f);
                boolean mine = !f.pinned && now.equals(Mappings.ident(f.name)) && machineMade(c, f.name) && Libraries.match(c.name, Libraries.KNOWN.keySet()) == null;
                open.put(f, mine);
                if (!mine) c.fieldNames.add(now);
            }
        }
        for (C c : order) {
            Map<String, String> fromMethods = new HashMap<>();
            for (M m : c.methods) {
                if (m.name.startsWith("<") || machineMade(c, m.name)) continue;
                String now = map.resolveMethod(c.name, m.name, m.desc);
                if (m.getter != null) {
                    String s = bean(now, "get") != null ? bean(now, "get") : bean(now, "is") != null ? bean(now, "is") : c.is(Opcodes.ACC_RECORD) ? now : null;
                    if (s != null) fromMethods.putIfAbsent(m.getter, s);
                }
                if (m.setter != null && bean(now, "set") != null) fromMethods.putIfAbsent(m.setter, bean(now, "set"));
            }
            Set<C> near = new LinkedHashSet<>();
            around(c, near);
            for (F f : c.fields) {
                if (!open.get(f)) continue;
                String base = f.hint, why = f.why;
                if (f.switchOn != null) { base = "$SwitchMap$" + map.mapClass(f.switchOn).replace('/', '$'); why = "enum switch tablosu"; }
                if (base == null && fromMethods.containsKey(f.name)) { base = fromMethods.get(f.name); why = "getter/setter"; }
                if (base == null && c.is(Opcodes.ACC_ENUM) && f.desc.equals("[L" + c.name + ";") && f.isStatic() && (f.access & Opcodes.ACC_PRIVATE) != 0) { base = "$VALUES"; why = "enum dizisi"; }
                boolean constant = f.isStatic() && (f.access & Opcodes.ACC_FINAL) != 0;
                if (base == null && constant && f.value instanceof String s && WORDS.matcher(s).matches() && s.length() > 2 && s.length() <= 30) { base = upper(s); why = "sabitin metni"; }
                if (base == null) {
                    base = typeName(f.desc);
                    if (base != null) { why = "alanın türü"; if (constant) base = upper(base); }
                }
                if (base != null && (shape(base) && !(f.hint != null) || !Mappings.ident(base).equals(base))) base = null;
                String name = base;
                if (base == null) { base = "field_" + plainType(f.desc); why = "ipucu yok, sıra adı"; name = base + "_1"; }
                for (int n = 2; usedNear(near, name, false); n++) name = base + (why.startsWith("ipucu") || constant ? "_" : "") + n;
                c.fieldNames.add(name);
                map.ownerFields.put(c.name + " " + f.name + " " + f.desc, name);
                result.rows.add(new Row("alan", c.name, f.name, f.desc, name, why));
                result.fields++;
                if (!why.startsWith("ipucu")) result.hinted++;
            }
        }
        map.clearCaches();
    }

    private boolean usedNear(Set<C> near, String name, boolean methods) {
        for (C c : near) { Set<String> s = methods ? c.methodNames : c.fieldNames; if (s != null && s.contains(name)) return true; }
        return false;
    }

    /** A field name made from its type, or null when the type says nothing. */
    private String typeName(String desc) {
        boolean array = desc.startsWith("[");
        String d = desc.substring(desc.lastIndexOf('[') + 1);
        if (d.length() == 1 || Set.of("Ljava/lang/Object;", "Ljava/lang/String;", "Ljava/lang/Integer;", "Ljava/lang/Long;", "Ljava/lang/Double;", "Ljava/lang/Float;", "Ljava/lang/Boolean;",
                "Ljava/lang/Byte;", "Ljava/lang/Short;", "Ljava/lang/Character;", "Ljava/lang/Number;").contains(d)) return null;
        String s = simpleOf(map.mapClass(d.substring(1, d.length() - 1))).replaceAll("^(?:class_)?\\d+$", "");
        if (s.isEmpty() || shape(s) || s.length() > 40) return null;
        String l = lower(s);
        if (array) l += l.endsWith("s") ? "es" : "s";
        return Mappings.ident(l).equals(l) ? l : l + (Mappings.KEYWORDS.contains(l) ? "Value" : "");
    }

    private String plainType(String desc) {
        String d = desc.substring(desc.lastIndexOf('[') + 1);
        if (d.length() == 1) return Type.getType(d).getClassName() + "Array".repeat(desc.lastIndexOf('[') + 1);
        String s = simpleOf(map.mapClass(d.substring(1, d.length() - 1))).replaceAll("_\\d{3,}$|[^A-Za-z0-9]", "");
        return (s.isEmpty() || shape(s) ? "Object" : s) + "Array".repeat(desc.lastIndexOf('[') + 1);
    }

    // ------------------------------------------------------------------ methods

    private void methodNames() {
        Map<M, List<M>> groups = new LinkedHashMap<>();
        Set<String> called = new HashSet<>();           // name+desc used on types outside the jar
        Map<String, Set<String>> outsideOf = new HashMap<>();
        for (C c : pool.values()) {
            for (M m : c.methods) if (!m.name.startsWith("<")) groups.computeIfAbsent(m.root(), k -> new ArrayList<>()).add(m);
            Set<String> out = new TreeSet<>();
            outside(c, out, new HashSet<>());
            outsideOf.put(c.name, out);
        }
        for (C c : pool.values()) for (String s : c.outsideCalls) {
            String owner = s.substring(0, s.indexOf(' ')), key = s.substring(s.indexOf(' ') + 1);
            if (!pool.containsKey(owner) || key.indexOf('(') > 0 && !declared(pool.get(owner), key, new HashSet<>())) called.add(key);
        }
        for (C c : pool.values()) c.methodNames = new HashSet<>();

        Map<M, String> fixed = new HashMap<>();         // families whose name is not ours to choose
        Set<M> open = new LinkedHashSet<>();
        for (Map.Entry<M, List<M>> g : groups.entrySet()) {
            boolean mine = true;
            for (M m : g.getValue()) {
                String now = map.resolveMethod(m.owner.name, m.name, m.desc);
                mine &= machineMade(m.owner, m.name) && now.equals(Mappings.ident(m.name)) && !m.annotated && (m.access & Opcodes.ACC_NATIVE) == 0
                        && !(m.name.equals("main") && (m.access & Opcodes.ACC_STATIC) != 0) && Libraries.match(m.owner.name, Libraries.KNOWN.keySet()) == null;
                if (mine && m.virtual()) for (String o : outsideOf.get(m.owner.name)) {
                    Set<String> known = Jdk.methods(o);
                    if (known != null ? known.contains(m.key()) : called.contains(m.key())) { mine = false; break; }
                }
            }
            M first = g.getValue().get(0);
            if (mine) open.add(g.getKey());
            else {
                String now = map.resolveMethod(first.owner.name, first.name, first.desc);
                fixed.put(g.getKey(), now);
                for (M m : g.getValue()) m.owner.methodNames.add(now);
            }
        }

        Map<M, String> names = new LinkedHashMap<>();
        Map<M, String> why = new HashMap<>();
        // the method behind a bridge must be called like the bridge, or the class no longer implements what it implements
        for (int round = 0; round < 4; round++) {
            boolean changed = false;
            for (C c : pool.values()) for (M m : c.methods) {
                M real = m.bridge == null ? null : c.method(m.bridge);
                if (real == null || !real.virtual()) continue;
                M a = m.root(), b = real.root();
                if (a == b) continue;
                String na = fixed.getOrDefault(a, names.get(a)), nb = fixed.getOrDefault(b, names.get(b));
                if (na != null && nb == null && open.contains(b)) { names.put(b, na); why.put(b, "köprü metodu"); changed = true; }
                else if (nb != null && na == null && open.contains(a)) { names.put(a, nb); why.put(a, "köprü metodu"); changed = true; }
                else if (na == null && nb == null && open.contains(a) && open.contains(b)) { groups.get(a).addAll(groups.remove(b)); open.remove(b); b.parent = a; changed = true; }
            }
            if (!changed) break;
        }
        names.forEach((r, n) -> groups.get(r).forEach(m -> m.owner.methodNames.add(n)));

        int counter = 0;
        for (M root : open) {
            List<M> members = groups.get(root);
            String name = names.get(root), reason = why.get(root);
            if (name == null) {
                Set<C> near = new LinkedHashSet<>();
                boolean unknown = false;     // a super type we cannot look into may already have a method of that name
                Set<String> library = new HashSet<>();
                for (M m : members) {
                    around(m.owner, near);
                    if (near.size() > 4000) break;
                }
                for (C c : near) for (String o : outsideOf.get(c.name)) { Set<String> k = Jdk.methods(o); if (k == null) unknown = true; else for (String s : k) library.add(s.substring(0, s.indexOf('('))); }
                String base = null;
                for (M m : members) if (m.role != null) { base = m.role; reason = "enum yardımcısı"; break; }
                boolean exact = base != null;
                if (base == null) for (M m : members) {
                    C c = m.owner;
                    if (c.is(Opcodes.ACC_RECORD) && m.getter != null && (m.access & Opcodes.ACC_STATIC) == 0) {
                        F f = c.field(m.getter);
                        if (f != null && m.desc.equals("()" + f.desc)) { base = current(f); reason = "record alanı"; exact = true; break; }
                    }
                }
                if (base == null) for (M m : members) if (m.getter != null || m.setter != null) {
                    F f = m.owner.field(m.getter != null ? m.getter : m.setter);
                    String s = f == null ? null : current(f);
                    if (s == null || s.startsWith("field_") || shape(s) || s.startsWith("$")) continue;
                    if (f.isStatic() && f.desc.equals("L" + m.owner.name + ";") && m.getter != null) { base = "getInstance"; reason = "tekil örneği döndürüyor"; break; }
                    if (s.equals(s.toUpperCase(Locale.ROOT))) s = SmartNames.camel(s);
                    if (s == null) continue;
                    base = (m.getter == null ? "set" : f.desc.equals("Z") ? "is" : "get") + Character.toUpperCase(s.charAt(0)) + s.substring(1);
                    reason = "alanı okuyor/yazıyor";
                    break;
                }
                if (base == null) for (M m : members)
                    if (m.wraps != null && m.wraps.length() > 3 && !shape(m.wraps) && !EVERYDAY.contains(m.wraps) && m.wraps.matches("[a-z][A-Za-z0-9]*") && !machineMade(m.owner, m.wraps)) { base = m.wraps; reason = "tek yaptığı çağrı"; break; }
                if (base != null && near.size() <= 4000) {
                    name = base;
                    if (!exact && (unknown || library.contains(name))) name = base + "1";
                    int n = 2;
                    while (usedNear(near, name, true) || !exact && library.contains(name)) name = base + n++;
                }
                if (name == null) {
                    reason = "ipucu yok, sıra adı";
                    String t = plainType(Type.getReturnType(root.desc).getDescriptor());
                    do name = "method_" + t + "_" + ++counter; while (usedNear(near, name, true));
                } else result.hinted++;
            }
            result.methods++;
            for (M m : members) {
                m.owner.methodNames.add(name);
                map.ownerMethods.put(m.owner.name + " " + m.name + " " + m.desc, name);
                result.rows.add(new Row("metot", m.owner.name, m.name, m.desc, name, reason));
            }
        }
    }

    private boolean declared(C c, String key, Set<C> seen) {
        if (!seen.add(c)) return false;
        if (c.method(key) != null) return true;
        if (c.superName != null && pool.containsKey(c.superName) && declared(pool.get(c.superName), key, seen)) return true;
        for (String i : c.interfaces) if (pool.containsKey(i) && declared(pool.get(i), key, seen)) return true;
        return false;
    }

    // ------------------------------------------------------------------ words

    private static String bean(String method, String prefix) {
        if (!method.startsWith(prefix) || method.length() <= prefix.length() || !Character.isUpperCase(method.charAt(prefix.length()))) return null;
        return lower(method.substring(prefix.length()));
    }

    /** ItemStack -> itemStack, URLMap -> urlMap */
    static String lower(String s) {
        int i = 0;
        while (i < s.length() && Character.isUpperCase(s.charAt(i))) i++;
        if (i > 1 && i < s.length()) i--;
        return s.substring(0, Math.max(1, i)).toLowerCase(Locale.ROOT) + s.substring(Math.max(1, i));
    }

    /** itemStack -> ITEM_STACK, "aim range" -> AIM_RANGE */
    static String upper(String s) {
        return s.trim().replaceAll("([a-z0-9])([A-Z])", "$1_$2").replaceAll("[^A-Za-z0-9]+", "_").toUpperCase(Locale.ROOT);
    }

    private static String pascal(String s) {
        String c = SmartNames.camel(s);
        return c == null ? null : Character.toUpperCase(c.charAt(0)) + c.substring(1);
    }

    /** eski/yeni tablo: one tab separated line per name, readable in any spreadsheet. */
    static String table(List<Row> rows, Mappings map) {
        StringBuilder b = new StringBuilder("tür\tsınıf (eski)\teski ad\timza (eski)\tsınıf (yeni)\tyeni ad\tneden\n");
        for (Row r : rows) {
            boolean cls = r.kind.equals("sınıf");
            b.append(r.kind).append('\t').append(cls ? "" : r.owner.replace('/', '.')).append('\t').append(cls ? r.owner.replace('/', '.') : r.name).append('\t').append(r.desc).append('\t')
                    .append(cls ? "" : map.mapClass(r.owner).replace('/', '.')).append('\t').append(r.to.replace('/', '.')).append('\t').append(r.why).append('\n');
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ the JDK's own classes

    /** Method tables of JDK classes, read from their class files (never loaded). */
    static final class Jdk {
        private static final Map<String, Optional<Set<String>>> CACHE = new java.util.concurrent.ConcurrentHashMap<>();

        /** name+desc of every non-private method of a JDK class and its super types; null when it is not a JDK class. */
        static Set<String> methods(String internal) {
            Optional<Set<String>> hit = CACHE.get(internal);
            if (hit != null) return hit.orElse(null);
            Set<String> out = null;
            if (internal.startsWith("java") || internal.startsWith("jdk/") || internal.startsWith("org/w3c/") || internal.startsWith("org/xml/"))
                try (java.io.InputStream in = ClassLoader.getPlatformClassLoader().getResourceAsStream(internal + ".class")) {
                    if (in != null) {
                        Set<String> own = new HashSet<>();
                        ClassReader cr = new ClassReader(in);
                        cr.accept(new ClassVisitor(Opcodes.ASM9) {
                            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                                if ((access & Opcodes.ACC_PRIVATE) == 0 && !name.startsWith("<")) own.add(name + desc);
                                return null;
                            }
                        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
                        List<String> up = new ArrayList<>(List.of(cr.getInterfaces()));
                        up.add(cr.getSuperName() != null ? cr.getSuperName() : internal.equals("java/lang/Object") ? null : "java/lang/Object");
                        for (String u : up) if (u != null && !u.equals(internal)) { Set<String> s = methods(u); if (s != null) own.addAll(s); }
                        out = own;
                    }
                } catch (java.io.IOException | RuntimeException ignored) {}
            CACHE.put(internal, Optional.ofNullable(out));
            return out;
        }
    }
}
