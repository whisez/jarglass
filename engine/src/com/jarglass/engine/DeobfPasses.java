package com.jarglass.engine;

import com.jarglass.engine.deobf.DeobfPipeline;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.util.*;

/**
 * The deobfuscation steps in the order they run. Every step works on the whole archive and is checked afterwards: a
 * class that could be analysed before and cannot be any more, or a call that has lost its target, is put back to what
 * it was before the step. No step loads or runs a class of the archive.
 */
final class DeobfPasses {
    /** Everything the steps count, for the report. */
    static final class Totals {
        final Deobf.Stats strings = new Deobf.Stats();
        final FlowClean.Stats flow = new FlowClean.Stats();
        final HiddenCalls.Stats calls = new HiddenCalls.Stats();
        final Devirt.Stats vm = new Devirt.Stats();
        final DeobfPipeline.Report pipeline = new DeobfPipeline.Report();
        final Map<String, Outcome> passes = new LinkedHashMap<>();
        final Opaque.Stats opaque = new Opaque.Stats();
        final Unflatten.Stats flat = new Unflatten.Stats();
        final Reflection.Stats reflect = new Reflection.Stats();
        final Bridges.Stats bridges = new Bridges.Stats();
        /** Entries an earlier step rewrote. */
        final Set<String> touched = new HashSet<>();
        /** Encrypted archives that were found and could not be opened. */
        final List<String> closedVaults = new ArrayList<>();

        /** For the user interface: the steps, what they solved and what they left. */
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("deobfPasses", passes.values().stream().map(Outcome::toMap).toList());
            m.put("closedVaults", closedVaults);
            m.put("hiddenCalls", calls.resolved);
            m.put("hiddenCallsLeft", calls.left);
            m.put("decryptedStrings", strings.decrypted);
            m.put("restoredNumbers", strings.numbersFolded);
            m.put("vmMethods", vm.methods);
            m.put("vmFailed", vm.failed);
            m.put("flattened", flat.methods);
            m.put("flattenedLeft", flat.left);
            return m;
        }
    }

    static final class Outcome {
        final String id, label;
        int changed, undone;
        long ms;
        String error;
        Outcome(String id, String label) { this.id = id; this.label = label; }
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id); m.put("label", label); m.put("changed", changed); m.put("undone", undone); m.put("ms", ms);
            if (error != null) m.put("error", error);
            return m;
        }
    }

    interface Step { void run(Map<String, byte[]> entries, Totals t, Map<String, String> renames) throws Exception; }
    record Pass(String id, String label, Step step) {}

    /** id -> pass, in the default order. The ids are stored in the user's settings: never rename one. */
    private static final Map<String, Pass> ALL = new LinkedHashMap<>();
    private static void add(String id, String label, Step s) { ALL.put(id, new Pass(id, label, s)); }
    static {
        add("vm", "Sanal makine (Radon VM)", (e, t, r) -> Devirt.apply(e, t.vm));
        add("calls", "Gizlenmiş çağrılar", (e, t, r) -> HiddenCalls.apply(e, t.calls));
        add("reflect", "Yansıma (reflection) çağrıları", (e, t, r) -> Reflection.apply(e, t.reflect));
        add("zkm", "ZKM · Allatori · sabitler · Unicode adlar", (e, t, r) -> {
            DeobfPipeline.Report p = DeobfPipeline.run(e);
            t.pipeline.mergeFrom(p);
            r.putAll(p.classRenames);
        });
        add("flow", "Sahte dallar ve try/catch", (e, t, r) -> FlowClean.apply(e, t.flow));
        add("strings", "Şifreli metin ve sayılar", (e, t, r) -> StringDecrypt.apply(e, t.strings));
        add("fold", "Sabit hesap, sahte koşul ve ölü kod", (e, t, r) -> {
            Set<String> pools = new HashSet<>();
            for (Map.Entry<String, byte[]> c : e.entrySet())
                if (JarContents.isClass(c.getKey())) try { Deobf.collectExternalFieldRefs(c.getValue(), pools); } catch (RuntimeException ignored) {}
            for (Map.Entry<String, byte[]> c : e.entrySet())
                if (JarContents.isClass(c.getKey())) try { c.setValue(Deobf.apply(c.getValue(), pools, t.strings)); } catch (RuntimeException ignored) {}
            Opaque.apply(e, t.opaque);
        });
        add("flatten", "Düzleştirilmiş akış", (e, t, r) -> Unflatten.apply(e, t.flat));
        add("bridges", "Köprü metot adları", (e, t, r) -> Bridges.apply(e, t.bridges));
        add("leftovers", "Koruma kalıntıları", (e, t, r) -> FlowClean.strip(e, t.touched, t.flow));
    }

    static List<String> ids() { return new ArrayList<>(ALL.keySet()); }

    /** @param order pass ids to run, in this order; null for all in the default order. @return class renames */
    static Map<String, String> run(Map<String, byte[]> entries, List<String> order, Totals totals) {
        List<Pass> todo = new ArrayList<>();
        for (String id : order == null ? ids() : new LinkedHashSet<>(order)) if (ALL.containsKey(id)) todo.add(ALL.get(id));
        return run(entries, totals, todo);
    }

    static Map<String, String> run(Map<String, byte[]> entries, Totals totals, List<Pass> todo) {
        Map<String, String> renames = new LinkedHashMap<>();
        Shapes shapes = new Shapes();
        for (Pass p : todo) {
            Out.stage("remap", p.label + " çözülüyor");
            Outcome o = totals.passes.computeIfAbsent(p.id, k -> new Outcome(p.id, p.label));
            long t0 = System.currentTimeMillis();
            Map<String, byte[]> before = new HashMap<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) if (JarContents.isClass(e.getKey())) before.put(e.getKey(), e.getValue());
            Map<String, String> renamed = new LinkedHashMap<>();
            try {
                p.step.run(entries, totals, renamed);
                check(entries, before, renamed, o, totals.touched, shapes);
            } catch (Throwable t) {
                o.error = String.valueOf(t);
                restore(entries, before);
                renamed.clear();
                Out.warn(p.label + " adımı geri alındı: " + t);
            }
            renames.putAll(renamed);
            o.ms += System.currentTimeMillis() - t0;
        }
        return renames;
    }

    private static void restore(Map<String, byte[]> entries, Map<String, byte[]> before) {
        entries.keySet().removeIf(k -> JarContents.isClass(k) && !before.containsKey(k));
        entries.putAll(before);
    }

    private static void check(Map<String, byte[]> entries, Map<String, byte[]> before, Map<String, String> renamed, Outcome o, Set<String> touched, Shapes shapes) {
        List<String> changed = new ArrayList<>();
        List<Map.Entry<String, byte[]>> rewritten = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet())
            if (JarContents.isClass(e.getKey()) && before.get(e.getKey()) != e.getValue()) rewritten.add(e);
        List<Boolean> same = rewritten.parallelStream().map(e -> before.get(e.getKey()) != null && sameCode(before.get(e.getKey()), e.getValue())).toList();
        for (int i = 0; i < rewritten.size(); i++) {
            Map.Entry<String, byte[]> e = rewritten.get(i);
            // written again without a real difference: the original file is the better one to keep
            if (same.get(i)) e.setValue(before.get(e.getKey()));
            else changed.add(e.getKey());
        }
        if (changed.isEmpty() && entries.size() >= before.size()) return;
        Set<String> bad = new LinkedHashSet<>();
        for (String k : changed) {
            byte[] old = before.get(k), now = checked(entries.get(k));
            if (now != null) entries.put(k, now);
            else if (old == null || sound(old)) bad.add(k);
        }
        // undoing single classes only makes sense while every class still has its old name
        boolean single = renamed.isEmpty();
        Set<String> lost = shapes.dangling(entries);
        lost.removeAll(shapes.dangling(before));
        if (!lost.isEmpty() && single) for (String target : lost) { String k = target.substring(0, target.indexOf(' ')) + ".class"; if (before.containsKey(k)) bad.add(k); }
        if (!bad.isEmpty() || !lost.isEmpty()) {
            if (single) {
                for (String k : bad) entries.put(k, before.get(k));
                Set<String> still = shapes.dangling(entries);
                still.removeAll(shapes.dangling(before));
                if (!still.isEmpty()) { restore(entries, before); bad.addAll(changed); }
            } else if (!lost.isEmpty()) {
                restore(entries, before);
                renamed.clear();
                bad.addAll(changed);
            } else bad.clear(); // a renamed class that cannot be analysed is still more useful than an unreadable name
        }
        shapes.keep(entries);
        for (String k : changed) if (!bad.contains(k)) touched.add(k);
        o.undone += bad.size();
        o.changed += Math.max(0, changed.size() - bad.size());
    }

    /** Equal once the parts every rewrite drops or recomputes (stack maps, stack sizes, constant order) are left out. */
    static boolean sameCode(byte[] a, byte[] b) {
        return Arrays.equals(a, b) || Arrays.equals(bare(a), bare(b));
    }

    private static byte[] bare(byte[] b) {
        try {
            ClassNode cn = new ClassNode();
            new ClassReader(b).accept(cn, ClassReader.SKIP_FRAMES);
            for (MethodNode m : cn.methods) m.maxStack = m.maxLocals = 0;
            ClassWriter cw = new ClassWriter(0);
            cn.accept(cw);
            return cw.toByteArray();
        } catch (RuntimeException e) {
            return b;
        }
    }

    /** Every method can be walked from start to end without running out of stack or code. */
    static boolean sound(byte[] b) { return checked(b) != null; }

    /**
     * Null when a method cannot be walked. The stack size is measured on the way: ASM's COMPUTE_MAXS forgets the caught
     * exception that is already on the stack when a handler starts, so what it writes can be one too small.
     */
    private static byte[] checked(byte[] b) {
        try {
            ClassNode cn = new ClassNode();
            new ClassReader(b).accept(cn, ClassReader.SKIP_FRAMES);
            boolean small = false;
            for (MethodNode m : cn.methods) {
                if (m.instructions.size() == 0 || m.instructions.size() > 40_000) continue;
                int declared = m.maxStack, need = 0;
                m.maxStack += 16;
                for (Frame<BasicValue> f : new Analyzer<>(new BasicInterpreter()).analyze(cn.name, m)) {
                    int size = 0;
                    if (f != null) for (int i = 0; i < f.getStackSize(); i++) size += f.getStack(i).getSize();
                    // the frame is the one before the instruction; what it pushes shows up in the next one
                    need = Math.max(need, size);
                }
                m.maxStack = Math.max(declared, need);
                small |= need > declared;
            }
            if (!small) return b;
            ClassWriter cw = new ClassWriter(0);
            cn.accept(cw);
            return cw.toByteArray();
        } catch (Exception | StackOverflowError e) {
            return null;
        }
    }

    /** What a class declares and what it uses of others: {owner, member}. */
    private record Shape(String name, Set<String> own, List<String> parents, Set<List<String>> uses) {
        static Shape of(byte[] b, Map<String, String> pool) {
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(b).accept(cn, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
                Set<String> own = new HashSet<>();
                for (MethodNode m : cn.methods) own.add(once(m.name + m.desc, pool));
                for (FieldNode f : cn.fields) own.add(once(f.name + " " + f.desc, pool));
                List<String> up = new ArrayList<>(cn.interfaces);
                if (cn.superName != null) up.add(cn.superName);
                Set<List<String>> uses = new HashSet<>();
                for (MethodNode m : cn.methods)
                    for (AbstractInsnNode in : m.instructions) {
                        if (in instanceof MethodInsnNode i) uses.add(use(i.owner, i.name + i.desc, pool));
                        else if (in instanceof FieldInsnNode i) uses.add(use(i.owner, i.name + " " + i.desc, pool));
                        else if (in instanceof InvokeDynamicInsnNode d) {
                            uses.add(use(d.bsm.getOwner(), d.bsm.getName() + d.bsm.getDesc(), pool));
                            for (Object a : d.bsmArgs) if (a instanceof org.objectweb.asm.Handle h) uses.add(use(h.getOwner(), h.getName() + (h.getTag() <= Opcodes.H_PUTSTATIC ? " " : "") + h.getDesc(), pool));
                        }
                    }
                return new Shape(cn.name, own, up, uses);
            } catch (RuntimeException e) {
                return new Shape(null, Set.of(), List.of(), Set.of());
            }
        }
        private static List<String> use(String owner, String member, Map<String, String> pool) { return List.of(once(owner, pool), once(member, pool)); }
        private static String once(String s, Map<String, String> pool) { String o = pool.putIfAbsent(s, s); return o == null ? s : o; }
    }

    /** Shapes are kept from one step to the next: a step rewrites few classes, and only those are read again. */
    private static final class Shapes {
        private Map<byte[], Shape> known = new IdentityHashMap<>();
        private final Map<String, String> pool = new java.util.concurrent.ConcurrentHashMap<>();

        void keep(Map<String, byte[]> entries) {
            Map<byte[], Shape> left = new IdentityHashMap<>();
            for (byte[] b : entries.values()) { Shape s = known.get(b); if (s != null) left.put(b, s); }
            known = left;
        }

        /** "owner name+desc" of every member of the archive that is used but declared nowhere along its super types. */
        Set<String> dangling(Map<String, byte[]> entries) {
            List<byte[]> classes = new ArrayList<>(), fresh;
            for (Map.Entry<String, byte[]> e : entries.entrySet()) if (JarContents.isClass(e.getKey())) classes.add(e.getValue());
            fresh = classes.stream().filter(b -> !known.containsKey(b)).toList();
            List<Shape> read = fresh.parallelStream().map(b -> Shape.of(b, pool)).toList();
            for (int i = 0; i < read.size(); i++) known.put(fresh.get(i), read.get(i));
            Map<String, Set<String>> members = new HashMap<>();
            Map<String, List<String>> parents = new HashMap<>();
            Set<List<String>> uses = new HashSet<>();
            for (byte[] b : classes) {
                Shape s = known.get(b);
                if (s.name == null) continue;
                members.put(s.name, s.own);
                parents.put(s.name, s.parents);
                uses.addAll(s.uses);
            }
            Set<String> r = new HashSet<>();
            for (List<String> u : uses) if (members.containsKey(u.get(0)) && !declares(u.get(0), u.get(1), members, parents)) r.add(u.get(0) + " " + u.get(1));
            return r;
        }
    }

    private static boolean declares(String owner, String member, Map<String, Set<String>> members, Map<String, List<String>> parents) {
        Deque<String> q = new ArrayDeque<>(List.of(owner));
        Set<String> seen = new HashSet<>();
        while (!q.isEmpty()) {
            String c = q.poll();
            if (!seen.add(c)) continue;
            Set<String> own = members.get(c);
            if (own == null) { if (!c.equals("java/lang/Object")) return true; continue; } // may come from outside the archive
            if (own.contains(member)) return true;
            q.addAll(parents.get(c));
        }
        // methods of Object can be called on interfaces too
        for (java.lang.reflect.Method m : Object.class.getDeclaredMethods()) if ((m.getName() + Type.getMethodDescriptor(m)).equals(member)) return true;
        return false;
    }

    /**
     * An archive that carries its real classes encrypted inside a resource and defines them at run time. Opening it needs
     * the protector's key code to run, which this program never does, so it is said plainly instead of reporting success.
     */
    static String closedVault(Map<String, byte[]> entries) {
        boolean defines = false, ciphers = false;
        int classes = 0;
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            classes++;
            if (classes > 40) return null;
            ClassScan s = ClassScan.of(e.getValue());
            // the call itself is often hidden, the class loader it is made on cannot be
            defines |= s.utf8.contains("defineClass");
            if (s.valid) defines |= Set.of("java/lang/ClassLoader", "java/security/SecureClassLoader", "java/net/URLClassLoader")
                    .contains(String.valueOf(new ClassReader(e.getValue()).getSuperName()));
            ciphers |= s.utf8.contains("javax/crypto/Cipher") || s.utf8.contains("java/security/MessageDigest");
        }
        if (!defines || !ciphers) return null;
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            byte[] b = e.getValue();
            if (e.getKey().endsWith(".class") || b.length < 2048) continue;
            int[] n = new int[256];
            for (byte x : b) n[x & 0xff]++;
            double h = 0;
            for (int c : n) if (c > 0) h -= (double) c / b.length * Math.log((double) c / b.length) / Math.log(2);
            if (h > 7.7 && !compressed(b)) return e.getKey();
        }
        return null;
    }

    /** Ordinary packed files look just as random: zip, gzip, png, jpeg, webp/wav, ogg, flac, mp3, woff, xz, zstd, 7z, class. */
    private static boolean compressed(byte[] b) {
        int m = (b[0] & 0xff) << 24 | (b[1] & 0xff) << 16 | (b[2] & 0xff) << 8 | b[3] & 0xff;
        for (int k : new int[]{0x89504E47, 0x52494646, 0x4F676753, 0x664C6143, 0x774F4646, 0x774F4632, 0xFD377A58, 0x28B52FFD, 0x377ABCAF, 0xCAFEBABE, 0x47494638}) if (m == k) return true;
        return m >>> 16 == 0x504B || m >>> 16 == 0x1F8B || m >>> 16 == 0xFFD8 || m >>> 8 == 0x494433 || m >>> 20 == 0xFFF;
    }
}
