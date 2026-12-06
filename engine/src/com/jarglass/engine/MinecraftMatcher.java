package com.jarglass.engine;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Recognises a renamed copy of vanilla Minecraft embedded in a jar (e.g. {@code minecraft/class07299}) and
 * matches every class and member back to the official game, so they can be renamed to Mojang names.
 *
 * Evidence, strongest first: leftover intermediary member names, unique string constants, the class graph
 * (super types, interfaces, field/method types, nesting) and finally structural fingerprints.
 */
final class MinecraftMatcher {
    private static final String[] HALLMARKS = {"Ticking entity", "Saving chunks for level", "Starting integrated minecraft server",
            "Exception ticking world", "Rendering entity in world", "Batching chunks for"};
    private static final Pattern INTER_MEMBER = Pattern.compile("(method|field)_\\d+");

    static final class Result {
        final Map<String, String> classes = new HashMap<>();   // jar name -> mojang name
        final Map<String, String> methods = new HashMap<>();   // "jarOwner name desc" -> mojang name
        final Map<String, String> fields = new HashMap<>();    // "jarOwner name" -> mojang name
        int candidates, matched, byIntermediary, byStrings, byGraph, byShape;
    }

    /** Cheap check: classes outside net/minecraft that contain strings only vanilla Minecraft has. */
    static boolean detect(JarContents jar) {
        int hits = 0;
        for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
            String n = e.getKey();
            if (!n.endsWith(".class") || n.startsWith("net/minecraft/") || n.startsWith("com/mojang/")) continue;
            String s = new String(e.getValue(), StandardCharsets.ISO_8859_1);
            for (String h : HALLMARKS) if (s.contains(h)) { hits++; break; }
            if (hits >= 2) return true;
        }
        return false;
    }

    private final Map<String, ClassInfo> jar;
    private final Map<String, ClassInfo> van;
    private final MappingProvider.ObfTables inter, moj;
    private final Map<String, String> o2v = new HashMap<>(), v2o = new HashMap<>();
    private final Set<String> pool = new HashSet<>();
    private final Result res = new Result();

    private final java.util.function.Function<String, byte[]> jarBytes, vanBytes;

    MinecraftMatcher(Map<String, ClassInfo> jar, Map<String, ClassInfo> van, MappingProvider.ObfTables inter, MappingProvider.ObfTables moj,
                     java.util.function.Function<String, byte[]> jarBytes, java.util.function.Function<String, byte[]> vanBytes) {
        this.jar = jar;
        this.van = van;
        this.inter = inter;
        this.moj = moj;
        this.jarBytes = jarBytes;
        this.vanBytes = vanBytes;
    }

    Result run() {
        for (ClassInfo c : jar.values()) {
            String n = c.name;
            if (n.startsWith("java/") || n.startsWith("javax/") || n.startsWith("net/minecraft/class_")) continue;
            pool.add(n);
        }
        res.candidates = pool.size();
        interMethod = new HashMap<>();
        interField = new HashMap<>();
        for (Map.Entry<String, String> e : inter.methods.entrySet()) interMethod.putIfAbsent(e.getKey().substring(0, e.getKey().indexOf(' ')) + "#" + e.getValue(), e.getKey());
        for (Map.Entry<String, String> e : inter.fields.entrySet()) interField.put(e.getKey().substring(0, e.getKey().indexOf(' ')) + "#" + e.getValue(), e.getKey());
        for (String n : pool) if (van.containsKey(n)) assign(n, n, true);
        phaseIntermediary();
        phaseStrings();
        // Only packages where strong evidence (intermediary names / unique strings) is dense hold the game copy;
        // anything matched elsewhere (client code, libraries) is a coincidence and is dropped.
        Set<String> packages = matchablePackages();
        pool.removeIf(n -> !packages.contains(pkg(n)));
        for (String o : new ArrayList<>(o2v.keySet())) {
            if (!pool.contains(o) && !o.equals(o2v.get(o))) v2o.remove(o2v.remove(o));
        }
        res.candidates = pool.size();
        for (int round = 0; round < 8; round++) {
            int before = o2v.size();
            propagate();
            fingerprint();
            if (o2v.size() == before) break;
        }
        members();
        res.matched = o2v.size();
        return res;
    }

    // ------------------------------------------------------------------ phase A: intermediary member names

    private void phaseIntermediary() {
        Map<String, Set<String>> owners = new HashMap<>(); // intermediary member name -> official owners
        for (Map.Entry<String, String> e : inter.methods.entrySet()) {
            String owner = e.getKey().substring(0, e.getKey().indexOf(' '));
            owners.computeIfAbsent(e.getValue(), k -> new HashSet<>()).add(owner);
        }
        for (Map.Entry<String, String> e : inter.fields.entrySet()) {
            String owner = e.getKey().substring(0, e.getKey().indexOf(' '));
            owners.computeIfAbsent(e.getValue(), k -> new HashSet<>()).add(owner);
        }
        Map<String, String> votes = new HashMap<>();
        Set<String> conflicted = new HashSet<>();
        for (String n : pool) {
            ClassInfo c = jar.get(n);
            Set<String> cand = null;
            List<ClassInfo.Member> all = new ArrayList<>(c.fields);
            all.addAll(c.methods);
            for (ClassInfo.Member m : all) {
                if (!INTER_MEMBER.matcher(m.name).matches()) continue;
                Set<String> o = owners.get(m.name);
                if (o == null) continue;
                if (cand == null) cand = new HashSet<>(o);
                else cand.retainAll(o);
                if (cand.isEmpty()) break;
            }
            if (cand == null || cand.size() != 1) continue;
            String v = cand.iterator().next();
            if (!van.containsKey(v)) continue;
            if (votes.containsKey(v)) conflicted.add(v);
            else votes.put(v, n);
        }
        for (Map.Entry<String, String> e : votes.entrySet()) {
            if (conflicted.contains(e.getKey())) continue;
            if (assign(e.getValue(), e.getKey(), false)) res.byIntermediary++;
        }
    }

    // ------------------------------------------------------------------ phase B: unique string constants

    private void phaseStrings() {
        Map<String, List<String>> index = new HashMap<>();
        for (ClassInfo v : van.values()) {
            if (v2o.containsKey(v.name)) continue;
            for (String s : v.strings) index.computeIfAbsent(s, k -> new ArrayList<>()).add(v.name);
        }
        Map<String, Double> vWeight = new HashMap<>();
        for (ClassInfo v : van.values()) vWeight.put(v.name, weight(v.strings, index));
        List<Object[]> proposals = new ArrayList<>(); // {o, v, sim}
        for (String n : pool) {
            if (o2v.containsKey(n)) continue;
            ClassInfo c = jar.get(n);
            if (c.strings.isEmpty()) continue;
            Map<String, Double> score = new HashMap<>();
            double wO = 0;
            for (String s : c.strings) {
                List<String> l = index.get(s);
                if (l == null || l.size() > 4) continue;
                double w = 1.0 / l.size();
                wO += w;
                for (String v : l) score.merge(v, w, Double::sum);
            }
            if (score.isEmpty()) continue;
            String best = null;
            double b = 0, s2 = 0;
            for (Map.Entry<String, Double> e : score.entrySet()) {
                double wv = vWeight.getOrDefault(e.getKey(), 0.0);
                if (wv <= 0) continue;
                double simV = e.getValue() / wv;            // share of the vanilla class's distinctive strings found
                double simO = e.getValue() / wO;            // share of ours explained by it
                double sim = simO < 0.2 ? 0 : simV;
                if (sim > b) { s2 = b; b = sim; best = e.getKey(); }
                else if (sim > s2) { s2 = sim; }
            }
            if (best != null && b >= 0.6 && b > s2 * 1.5) proposals.add(new Object[]{n, best, b});
        }
        proposals.sort((x, y) -> Double.compare((double) y[2], (double) x[2]));
        for (Object[] p : proposals) if (assign((String) p[0], (String) p[1], true)) res.byStrings++;
    }

    private static double weight(Set<String> strings, Map<String, List<String>> index) {
        double w = 0;
        for (String s : strings) {
            List<String> l = index.get(s);
            if (l != null && l.size() <= 4) w += 1.0 / l.size();
        }
        return w;
    }

    private Set<String> matchablePackages() {
        Map<String, int[]> stats = new HashMap<>();
        for (String n : pool) stats.computeIfAbsent(pkg(n), k -> new int[2])[0]++;
        for (Map.Entry<String, String> e : o2v.entrySet())
            if (!e.getKey().equals(e.getValue())) stats.computeIfAbsent(pkg(e.getKey()), k -> new int[2])[1]++;
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, int[]> e : stats.entrySet()) {
            int total = e.getValue()[0], hit = e.getValue()[1];
            if (hit >= 10 && hit * 10 >= total) out.add(e.getKey());
        }
        return out;
    }

    private static String pkg(String n) {
        int i = n.lastIndexOf('/');
        return i < 0 ? "" : n.substring(0, i);
    }

    // ------------------------------------------------------------------ phase C: class graph

    private boolean compatible(ClassInfo o, ClassInfo v) {
        return o.isInterface() == v.isInterface()
                && o.fields.size() >= v.fields.size()
                && o.methods.size() >= v.methods.size()
                && o.interfaces.length >= v.interfaces.length
                && o.fields.size() <= v.fields.size() * 3 + 12
                && o.methods.size() <= v.methods.size() * 3 + 25;
    }

    private boolean assign(String o, String v, boolean checkShape) {
        if (o == null || v == null || o2v.containsKey(o) || v2o.containsKey(v) || !pool.contains(o)) return false;
        ClassInfo co = jar.get(o), cv = van.get(v);
        if (co == null || cv == null) return false;
        if (checkShape && !compatible(co, cv)) return false;
        o2v.put(o, v);
        v2o.put(v, o);
        return true;
    }

    private void propagate() {
        Deque<String> work = new ArrayDeque<>(o2v.keySet());
        while (!work.isEmpty()) {
            String o = work.poll();
            ClassInfo co = jar.get(o), cv = van.get(o2v.get(o));
            List<String[]> pairs = new ArrayList<>();
            pairs.add(new String[]{co.superName, cv.superName});
            for (int i = 0; i < Math.min(co.interfaces.length, cv.interfaces.length); i++) pairs.add(new String[]{co.interfaces[i], cv.interfaces[i]});
            pairs.add(new String[]{co.outerClass, cv.outerClass});
            if (co.innerClasses.size() == cv.innerClasses.size())
                for (int i = 0; i < co.innerClasses.size(); i++) pairs.add(new String[]{co.innerClasses.get(i), cv.innerClasses.get(i)});
            for (Map.Entry<ClassInfo.Member, ClassInfo.Member> e : pairMembers(o, o2v.get(o), false, false, null, null).entrySet())
                typePairs(e.getKey().desc, e.getValue().desc, pairs);
            for (Map.Entry<ClassInfo.Member, ClassInfo.Member> e : pairMembers(o, o2v.get(o), true, false, null, null).entrySet())
                typePairs(e.getKey().desc, e.getValue().desc, pairs);
            for (String[] p : pairs) {
                if (p[0] == null || p[1] == null) continue;
                if (assign(p[0], p[1], true)) {
                    res.byGraph++;
                    work.add(p[0]);
                }
            }
        }
    }

    /** Pairs up the object types of two descriptors of the same shape. */
    private static void typePairs(String a, String b, List<String[]> out) {
        List<String> ta = types(a), tb = types(b);
        if (ta.size() != tb.size()) return;
        for (int i = 0; i < ta.size(); i++) {
            String x = ta.get(i), y = tb.get(i);
            if (x.length() == 1 || y.length() == 1) {
                if (!x.equals(y)) return; // primitive mismatch: different method
                continue;
            }
            out.add(new String[]{x, y});
        }
    }

    /** Element types of a field or method descriptor: primitives as one letter, objects as internal names. */
    static List<String> types(String desc) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < desc.length()) {
            char c = desc.charAt(i);
            if (c == '(' || c == ')' || c == '[') { i++; continue; }
            if (c == 'L') {
                int end = desc.indexOf(';', i);
                out.add(desc.substring(i + 1, end));
                i = end + 1;
            } else {
                out.add(String.valueOf(c));
                i++;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ phase D: structural fingerprints

    private void fingerprint() {
        Map<String, List<String>> fo = new HashMap<>(), fv = new HashMap<>();
        for (String o : pool) if (!o2v.containsKey(o)) fo.computeIfAbsent(fp(jar.get(o), true), k -> new ArrayList<>()).add(o);
        for (ClassInfo v : van.values()) if (!v2o.containsKey(v.name)) fv.computeIfAbsent(fp(v, false), k -> new ArrayList<>()).add(v.name);
        for (Map.Entry<String, List<String>> e : fo.entrySet()) {
            if (e.getValue().size() != 1) continue;
            List<String> v = fv.get(e.getKey());
            if (v == null || v.size() != 1) continue;
            if (assign(e.getValue().get(0), v.get(0), true)) res.byShape++;
        }
    }

    private String fp(ClassInfo c, boolean jarSide) {
        StringBuilder sb = new StringBuilder();
        sb.append(c.access & 0x7631).append('|').append(norm(c.superName, jarSide)).append('|');
        List<String> it = new ArrayList<>();
        for (String i : c.interfaces) it.add(norm(i, jarSide));
        Collections.sort(it);
        sb.append(it).append('|');
        List<String> f = new ArrayList<>();
        for (ClassInfo.Member m : c.fields) f.add((m.isStatic() ? "s" : "") + shape(m.desc, jarSide));
        Collections.sort(f);
        sb.append(f).append('|');
        List<String> ms = new ArrayList<>();
        for (ClassInfo.Member m : c.methods) ms.add((m.isStatic() ? "s" : "") + (m.name.startsWith("<") ? m.name : "") + shape(m.desc, jarSide));
        Collections.sort(ms);
        sb.append(ms);
        return sb.toString();
    }

    /** A type in "vanilla space": matched jar classes become their vanilla name, unknown game classes '?'. */
    private String norm(String t, boolean jarSide) {
        if (t == null) return "-";
        if (jarSide) {
            String v = o2v.get(t);
            if (v != null) return v;
            return pool.contains(t) || t.startsWith("net/minecraft/class_") ? "?" : t;
        }
        if (v2o.containsKey(t)) return t;
        return van.containsKey(t) ? "?" : t;
    }

    private String shape(String desc, boolean jarSide) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < desc.length()) {
            char c = desc.charAt(i);
            if (c == 'L') {
                int end = desc.indexOf(';', i);
                sb.append('L').append(norm(desc.substring(i + 1, end), jarSide)).append(';');
                i = end + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    private static boolean shapesCompatible(String a, String b) {
        if (a.equals(b)) return true;
        List<String> x = types(a), y = types(b);
        if (x.size() != y.size()) return false;
        for (int i = 0; i < x.size(); i++) {
            String p = x.get(i), q = y.get(i);
            if (p.equals(q) || p.equals("?") || q.equals("?")) continue;
            return false;
        }
        return a.chars().filter(ch -> ch == '[').count() == b.chars().filter(ch -> ch == '[').count();
    }

    // ------------------------------------------------------------------ phase E: members (order independent)

    /** Method body summary: normalised instruction tokens, and the sequence of own-field accesses. */
    private static final class Body {
        final Map<String, Integer> tokens = new HashMap<>();
        final List<String> ownFields = new ArrayList<>(); // field names of the declaring class, in access order
        final Map<String, Map<String, Integer>> casts = new HashMap<>(); // Object-typed own field -> cast types
        int size;
    }

    private Map<String, Body> bodies(String cls, boolean jarSide) {
        byte[] b = jarSide ? jarBytes.apply(cls) : vanBytes.apply(cls);
        Map<String, Body> out = new HashMap<>();
        if (b == null) return out;
        org.objectweb.asm.ClassReader cr = new org.objectweb.asm.ClassReader(b);
        cr.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                Body body = new Body();
                out.put(name + desc, body);
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    String pendingRead; // own Object-typed field just read; a following CHECKCAST reveals its real type
                    void t(String s) { body.tokens.merge(s, 1, Integer::sum); body.size++; }
                    @Override public void visitInsn(int op) { pendingRead = null; t("o" + op); }
                    @Override public void visitIntInsn(int op, int v) { pendingRead = null; t("i" + op + ":" + v); }
                    @Override public void visitVarInsn(int op, int v) { pendingRead = null; t("v" + op); }
                    @Override public void visitTypeInsn(int op, String type) {
                        if (op == org.objectweb.asm.Opcodes.CHECKCAST && pendingRead != null)
                            body.casts.computeIfAbsent(pendingRead, k -> new HashMap<>()).merge(type, 1, Integer::sum);
                        pendingRead = null;
                        if (op == org.objectweb.asm.Opcodes.CHECKCAST && jarSide) return; // casts are an artefact of the erased field types
                        t("t" + op + norm(type, jarSide));
                    }
                    @Override public void visitFieldInsn(int op, String owner, String fname, String fdesc) {
                        pendingRead = null;
                        // field types may be erased in the copy: compare by owner only
                        t("f" + op + norm(owner, jarSide));
                        if (owner.equals(cls)) {
                            body.ownFields.add(fname);
                            if ((op == org.objectweb.asm.Opcodes.GETFIELD || op == org.objectweb.asm.Opcodes.GETSTATIC) && fdesc.equals("Ljava/lang/Object;"))
                                pendingRead = fname;
                        }
                    }
                    @Override public void visitMethodInsn(int op, String owner, String mname, String mdesc, boolean itf) {
                        pendingRead = null;
                        // boxing/unboxing around erased fields is an obfuscation artefact
                        if (jarSide && UNBOX.containsKey(owner) && (mname.equals("valueOf") || mname.endsWith("Value"))) return;
                        String n = owner.startsWith("java/") || mname.startsWith("<") ? mname : "";
                        t("m" + op + norm(owner, jarSide) + n + shape(mdesc, jarSide));
                    }
                    @Override public void visitJumpInsn(int op, org.objectweb.asm.Label l) { pendingRead = null; t("j" + op); }
                    @Override public void visitLdcInsn(Object v) { pendingRead = null; t("c" + v); }
                    @Override public void visitIincInsn(int v, int inc) { pendingRead = null; t("+" + inc); }
                    @Override public void visitTableSwitchInsn(int min, int max, org.objectweb.asm.Label d, org.objectweb.asm.Label... l) { t("s" + (max - min)); }
                    @Override public void visitLookupSwitchInsn(org.objectweb.asm.Label d, int[] k, org.objectweb.asm.Label[] l) { t("S" + k.length); }
                };
            }
        }, org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);
        return out;
    }

    private static double similarity(Body a, Body b) {
        if (a == null || b == null) return 0;
        if (a.size == 0 && b.size == 0) return 1;
        int inter = 0, union = 0;
        Set<String> keys = new HashSet<>(a.tokens.keySet());
        keys.addAll(b.tokens.keySet());
        for (String k : keys) {
            int x = a.tokens.getOrDefault(k, 0), y = b.tokens.getOrDefault(k, 0);
            inter += Math.min(x, y);
            union += Math.max(x, y);
        }
        // injected mixin callbacks only add instructions: judge mostly by how much of vanilla is present
        double cover = b.size == 0 ? 0 : (double) inter / b.size;
        double jac = union == 0 ? 0 : (double) inter / union;
        return 0.65 * cover + 0.35 * jac;
    }

    private Map<String, Body> keyBodies; // bodies of the copy while pairing fields (effective types)

    private String key(ClassInfo.Member m, boolean jarSide) {
        String d = jarSide && keyBodies != null && m.desc.equals("Ljava/lang/Object;") ? effectiveDesc(m, keyBodies) : m.desc;
        return (m.isStatic() ? "s" : "") + (d.equals("*") ? "*" + System.identityHashCode(m) : shape(d, jarSide));
    }

    /**
     * Pairs members of a matched class: exact intermediary names first, then unique signatures, then (for
     * methods sharing a signature) bytecode similarity. Members without convincing evidence stay unpaired.
     */
    private Map<ClassInfo.Member, ClassInfo.Member> pairMembers(String o, String v, boolean methods, boolean useBodies,
                                                              Map<String, Body> bo, Map<String, Body> bv) {
        ClassInfo co = jar.get(o), cv = van.get(v);
        List<ClassInfo.Member> lo = methods ? co.renamable() : co.fields;
        List<ClassInfo.Member> lv = methods ? cv.renamable() : cv.fields;
        Map<ClassInfo.Member, ClassInfo.Member> out = new LinkedHashMap<>();
        Set<ClassInfo.Member> usedV = new HashSet<>();
        for (ClassInfo.Member m : lo) {
            if (!INTER_MEMBER.matcher(m.name).matches()) continue;
            ClassInfo.Member t = null;
            if (methods) {
                String k = interMethod.get(v + "#" + m.name);
                if (k != null) {
                    String[] p = k.split(" ");
                    t = cv.method(p[1], p[2]);
                }
            } else {
                String k = interField.get(v + "#" + m.name);
                if (k != null) t = findField(cv, k.substring(k.indexOf(' ') + 1));
            }
            if (t != null && usedV.add(t)) out.put(m, t);
        }
        Map<String, List<ClassInfo.Member>> go = new LinkedHashMap<>(), gv = new LinkedHashMap<>();
        for (ClassInfo.Member m : lo) if (!out.containsKey(m)) go.computeIfAbsent(key(m, true), k -> new ArrayList<>()).add(m);
        for (ClassInfo.Member m : lv) if (!usedV.contains(m)) gv.computeIfAbsent(key(m, false), k -> new ArrayList<>()).add(m);
        for (Map.Entry<String, List<ClassInfo.Member>> e : go.entrySet()) {
            List<ClassInfo.Member> a = e.getValue(), b = gv.get(e.getKey());
            if (b == null || b.isEmpty()) continue;
            if (a.size() == 1 && b.size() == 1) {
                // a lone signature on both sides; for methods still require the bodies not to contradict
                if (!methods || !useBodies || similarity(bo.get(a.get(0).name + a.get(0).desc), bv.get(b.get(0).name + b.get(0).desc)) >= 0.35)
                    out.put(a.get(0), b.get(0));
                continue;
            }
            if (!methods || !useBodies) continue;
            // several methods share the signature: best-first by body similarity, with a clear margin
            List<double[]> cand = new ArrayList<>();
            for (int i = 0; i < a.size(); i++)
                for (int j = 0; j < b.size(); j++)
                    cand.add(new double[]{similarity(bo.get(a.get(i).name + a.get(i).desc), bv.get(b.get(j).name + b.get(j).desc)), i, j});
            cand.sort((x, y) -> Double.compare(y[0], x[0]));
            Set<Integer> ui = new HashSet<>(), uj = new HashSet<>();
            for (double[] c : cand) {
                int i = (int) c[1], j = (int) c[2];
                if (c[0] < 0.6 || ui.contains(i) || uj.contains(j)) continue;
                double second = 0;
                for (double[] d : cand) {
                    if ((int) d[1] == i && (int) d[2] != j && !uj.contains((int) d[2])) second = Math.max(second, d[0]);
                    if ((int) d[2] == j && (int) d[1] != i && !ui.contains((int) d[1])) second = Math.max(second, d[0]);
                }
                boolean identical = c[0] >= 0.999 && second < 0.999; // the only byte-for-byte equal body
                if (c[0] - second < 0.08 && !identical) continue;
                ui.add(i);
                uj.add(j);
                out.put(a.get(i), b.get(j));
            }
        }
        return out;
    }

    private Map<String, String> interMethod, interField;

    private void members() {

        for (Map.Entry<String, String> pair : o2v.entrySet()) {
            String o = pair.getKey(), v = pair.getValue();
            String named = moj.classes.get(v);
            if (named != null && !named.equals(o)) res.classes.put(o, named);
            Map<String, Body> bo = bodies(o, true), bv = bodies(v, false);

            Map<ClassInfo.Member, ClassInfo.Member> mm = pairMembers(o, v, true, true, bo, bv);
            for (Map.Entry<ClassInfo.Member, ClassInfo.Member> e : mm.entrySet()) {
                String nn = moj.methods.get(v + " " + e.getValue().name + " " + e.getValue().desc);
                if (nn != null && !nn.equals(e.getKey().name)) res.methods.put(o + " " + e.getKey().name + " " + e.getKey().desc, nn);
            }

            keyBodies = bo;
            Map<ClassInfo.Member, ClassInfo.Member> fm = pairMembers(o, v, false, false, bo, bv);
            keyBodies = null;
            // fields sharing a type: vote using the order of field accesses inside paired methods
            Map<String, Map<String, Integer>> votes = new HashMap<>();
            ClassInfo co = jar.get(o), cv = van.get(v);
            Map<String, String> fdescO = new HashMap<>(), fdescV = new HashMap<>();
            for (ClassInfo.Member f : co.fields) fdescO.put(f.name, (f.isStatic() ? "s" : "") + shape(effectiveDesc(f, bo), true));
            for (ClassInfo.Member f : cv.fields) fdescV.put(f.name, (f.isStatic() ? "s" : "") + shape(f.desc, false));
            // constructors / static initialisers assign most fields: pair them too (never renamed, only used as evidence)
            Map<ClassInfo.Member, ClassInfo.Member> evidence = new LinkedHashMap<>(mm);
            Map<String, List<ClassInfo.Member>> ci = new HashMap<>(), cj = new HashMap<>();
            for (ClassInfo.Member m : co.methods) if (m.name.startsWith("<")) ci.computeIfAbsent(m.name + shape(m.desc, true), k -> new ArrayList<>()).add(m);
            for (ClassInfo.Member m : cv.methods) if (m.name.startsWith("<")) cj.computeIfAbsent(m.name + shape(m.desc, false), k -> new ArrayList<>()).add(m);
            for (Map.Entry<String, List<ClassInfo.Member>> e : ci.entrySet()) {
                List<ClassInfo.Member> b2 = cj.get(e.getKey());
                if (b2 == null) continue;
                if (e.getValue().size() == 1 && b2.size() == 1) { evidence.put(e.getValue().get(0), b2.get(0)); continue; }
                for (ClassInfo.Member x : e.getValue()) {
                    ClassInfo.Member best = null;
                    double bs = 0, second = 0;
                    for (ClassInfo.Member y : b2) {
                        double sc = similarity(bo.get(x.name + x.desc), bv.get(y.name + y.desc));
                        if (sc > bs) { second = bs; bs = sc; best = y; } else if (sc > second) second = sc;
                    }
                    if (best != null && bs >= 0.6 && bs - second >= 0.08) evidence.put(x, best);
                }
            }
            for (Map.Entry<ClassInfo.Member, ClassInfo.Member> e : evidence.entrySet()) {
                Body x = bo.get(e.getKey().name + e.getKey().desc), y = bv.get(e.getValue().name + e.getValue().desc);
                if (x == null || y == null || x.ownFields.isEmpty() || y.ownFields.isEmpty()) continue;
                // align the two access sequences (mixin code only inserts accesses) by type-compatible LCS
                List<String> a = x.ownFields, b = y.ownFields;
                if (a.size() > 400 || b.size() > 400) continue;
                int[][] dp = new int[a.size() + 1][b.size() + 1];
                for (int i = a.size() - 1; i >= 0; i--)
                    for (int j = b.size() - 1; j >= 0; j--)
                        dp[i][j] = fieldFits(fdescO.get(a.get(i)), fdescV.get(b.get(j)))
                                ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
                if (dp[0][0] * 10 < b.size() * 7) continue; // vanilla accesses must mostly be found
                for (int i = 0, j = 0; i < a.size() && j < b.size(); ) {
                    if (fieldFits(fdescO.get(a.get(i)), fdescV.get(b.get(j))) && dp[i][j] == dp[i + 1][j + 1] + 1) {
                        votes.computeIfAbsent(a.get(i), k -> new HashMap<>()).merge(b.get(j), 1, Integer::sum);
                        i++;
                        j++;
                    } else if (dp[i + 1][j] >= dp[i][j + 1]) i++;
                    else j++;
                }
            }
            Set<String> takenV = new HashSet<>();
            for (ClassInfo.Member t : fm.values()) takenV.add(t.name);
            for (ClassInfo.Member f : co.fields) {
                if (fm.containsKey(f)) continue;
                Map<String, Integer> vs = votes.get(f.name);
                if (vs == null) continue;
                String best = null;
                int bestN = 0, total = 0;
                for (Map.Entry<String, Integer> e : vs.entrySet()) {
                    total += e.getValue();
                    if (e.getValue() > bestN) { bestN = e.getValue(); best = e.getKey(); }
                }
                ClassInfo.Member target = best == null ? null : findField(cv, best);
                boolean convincing = bestN >= 2 ? bestN * 10 >= total * 8 : total == 1;
                if (target == null || takenV.contains(best) || !convincing) continue;
                if (target.isStatic() != f.isStatic() || !shapesCompatible(shape(f.desc, true), shape(target.desc, false))) continue;
                takenV.add(best);
                fm.put(f, target);
            }
            for (Map.Entry<ClassInfo.Member, ClassInfo.Member> e : fm.entrySet()) {
                String nn = moj.fields.get(v + " " + e.getValue().name);
                if (nn != null && !nn.equals(e.getKey().name)) res.fields.put(o + " " + e.getKey().name, nn);
            }
        }
    }

    private static final Map<String, String> UNBOX = Map.of("java/lang/Integer", "I", "java/lang/Boolean", "Z", "java/lang/Float", "F",
            "java/lang/Double", "D", "java/lang/Long", "J", "java/lang/Short", "S", "java/lang/Byte", "B", "java/lang/Character", "C");

    /**
     * Real type of a field whose type the obfuscator erased to Object: the type it is most often cast to when
     * read (boxed primitives become primitives again). Other fields keep their descriptor.
     */
    private static String effectiveDesc(ClassInfo.Member f, Map<String, Body> bodies) {
        if (!f.desc.equals("Ljava/lang/Object;")) return f.desc;
        Map<String, Integer> all = new HashMap<>();
        for (Body b : bodies.values()) {
            Map<String, Integer> c = b.casts.get(f.name);
            if (c != null) c.forEach((k, n) -> all.merge(k, n, Integer::sum));
        }
        String best = null;
        int bn = 0, total = 0;
        for (Map.Entry<String, Integer> e : all.entrySet()) {
            total += e.getValue();
            if (e.getValue() > bn) { bn = e.getValue(); best = e.getKey(); }
        }
        if (best == null || bn * 10 < total * 7) return "*";            // unknown reference type: wildcard
        if (UNBOX.containsKey(best)) return UNBOX.get(best);
        return best.startsWith("[") ? best : "L" + best + ";";
    }

    private static boolean fieldFits(String a, String b) {
        if (a == null || b == null) return false;
        if (a.startsWith("s") != b.startsWith("s")) return false;
        String x = a.startsWith("s") ? a.substring(1) : a, y = b.startsWith("s") ? b.substring(1) : b;
        if (x.equals("*")) return true; // erased type: anything (boxed primitives included)
        return shapesCompatible(x, y);
    }

    private static ClassInfo.Member findField(ClassInfo c, String name) {
        for (ClassInfo.Member f : c.fields) if (f.name.equals(name)) return f;
        return null;
    }
}
