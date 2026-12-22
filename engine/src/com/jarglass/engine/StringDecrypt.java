package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

import java.util.*;

/**
 * Whole-jar constant recovery for protected code:
 * <ul>
 *   <li>calls to string decryptors (static String methods doing XOR/char arithmetic) with constant arguments are
 *       run in the {@link Emulator} sandbox and replaced by the plain text;</li>
 *   <li>string/number pools built by obfuscated static initialisers ({@code pool[17]}) are read back from the
 *       emulated initialiser;</li>
 *   <li>literal-only arithmetic ({@code 10 << 4735}, {@code Integer.parseInt("3", 21)}) — which javac never emits —
 *       is folded to its value.</li>
 * </ul>
 * Values are tracked by a constant-propagating data-flow analysis, so arguments computed from keys
 * ({@code key ^ 0x5A3F}, {@code (int) longKey}) are resolved too. Nothing of the jar is ever loaded or executed.
 */
final class StringDecrypt {
    private StringDecrypt() {}

    private static final long TIME_BUDGET_MS = 90_000;
    private static final boolean DEBUG = System.getenv("JARGLASS_DEBUG_DECRYPT") != null;
    private static final int MAX_METHOD_INSNS = 30_000;

    /** Rewrites the classes of {@code entries} in place. */
    static void apply(Map<String, byte[]> entries, Deobf.Stats stats) {
        Map<String, ClassNode> pristine = new HashMap<>();   // emulation source (never modified)
        Map<String, String> entryOf = new HashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                if (pristine.putIfAbsent(cn.name, cn) == null) entryOf.put(cn.name, e.getKey());
            } catch (Throwable ignored) {}
        }
        if (pristine.isEmpty()) return;
        Ctx ctx = new Ctx(pristine);
        long deadline = System.currentTimeMillis() + TIME_BUDGET_MS;
        if (ctx.keyed) specialise(ctx, pristine, deadline);
        for (Map.Entry<String, String> e : entryOf.entrySet()) {
            if (System.currentTimeMillis() > deadline) {
                Out.warn("Metin çözme süre sınırına ulaştı; kalan sınıflar olduğu gibi bırakıldı");
                break;
            }
            byte[] bytes = entries.get(e.getValue());
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(bytes).accept(cn, ClassReader.SKIP_FRAMES);
                boolean changed = false;
                for (MethodNode m : cn.methods) {
                    try {
                        changed |= foldArrayStrings(m, stats);
                    } catch (Throwable ignored) {}
                }
                for (MethodNode m : cn.methods) {
                    if (System.currentTimeMillis() > deadline) break;
                    if (m.instructions.size() == 0 || m.instructions.size() > MAX_METHOD_INSNS || !ctx.candidate(cn, m)) continue;
                    try {
                        // folding a branch removes paths, which makes more values constant: repeat until stable
                        boolean any = false;
                        for (int round = 0; round < 300; round++) {
                            if (!fold(ctx, cn, m, stats)) break;
                            changed = any = true;
                            FlowClean.removeUnreachable(m);
                            if (System.currentTimeMillis() > deadline) break;
                        }
                        if (any) {
                            // the protector's state variables ("String s = "15"; ... s = "0";") are dead now
                            FlowClean.linearize(m);
                            for (int r = 0; r < 8; r++) {
                                int before = m.instructions.size();
                                FlowClean.deadStores(m);
                                cleanPops(m);
                                removeNoOpRuns(m);
                                if (m.instructions.size() == before) break;
                            }
                        }
                    } catch (Throwable t) {
                        // analysis failed (malformed code): leave the method alone
                        if (DEBUG) System.err.println("[decrypt] " + cn.name + "." + m.name + ": " + t);
                    }
                }
                // array contents are often computed ("(byte) (17 ^ 101)"): try again once those are folded
                for (MethodNode m : cn.methods) {
                    try {
                        changed |= foldArrayStrings(m, stats);
                    } catch (Throwable ignored) {}
                }
                if (!changed) continue;
                openLazyPools(ctx, cn);
                ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                cn.accept(cw);
                entries.put(e.getValue(), cw.toByteArray());
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Branchlock adds an int key to methods and every caller passes a constant (derived from its own key). Rounds of
     * whole-jar analysis propagate those constants down the call graph; a method keeps a specialised parameter only
     * if every call site in the jar is analysed and passes the same value, and nothing references it indirectly.
     */
    private static void specialise(Ctx ctx, Map<String, ClassNode> classes, long overall) {
        // its own share of the time: decryption itself must still get its turn on big jars
        long deadline = Math.min(overall, System.currentTimeMillis() + 40_000);
        for (int round = 0; round < 12 && System.currentTimeMillis() < deadline; round++) {
            ctx.observed.clear();
            ctx.escaping.clear();
            boolean complete = true;
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods)
                    for (AbstractInsnNode in : m.instructions) {
                        if (in instanceof LdcInsnNode l && l.cst instanceof org.objectweb.asm.Handle h) escape(ctx, h.getOwner(), h.getName(), h.getDesc());
                        if (in instanceof InvokeDynamicInsnNode d)
                            for (Object a : d.bsmArgs) if (a instanceof org.objectweb.asm.Handle h) escape(ctx, h.getOwner(), h.getName(), h.getDesc());
                        if (in instanceof MethodInsnNode mi && ctx.callTargets(mi) == null && ctx.classes.containsKey(mi.owner)) escape(ctx, mi.owner, mi.name, mi.desc);
                    }
            outer:
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods) {
                    if (System.currentTimeMillis() > deadline) { complete = false; break outer; }
                    if (m.instructions.size() == 0) continue;
                    boolean ok = false;
                    if (m.instructions.size() <= MAX_METHOD_INSNS) {
                        try {
                            Interp interp = new Interp(ctx, cn.name, m.name);
                            interp.bind(m);
                            interp.observe = true;
                            interp.selfKey = ctx.methodKey(cn.name, m);
                            interp.selfUnbound = interp.paramValues == null;
                            MethodNode copy = new MethodNode(Opcodes.ASM9, m.access, m.name, m.desc, m.signature, null);
                            m.accept(copy);
                            copy.maxStack += 16;
                            new org.objectweb.asm.tree.analysis.Analyzer<>(interp).analyze(cn.name, copy);
                            ok = true;
                        } catch (Throwable ignored) {}
                    }
                    if (!ok) // its calls were not seen: their callees cannot be specialised
                        for (AbstractInsnNode in : m.instructions)
                            if (in instanceof MethodInsnNode mi) escape(ctx, mi.owner, mi.name, mi.desc);
                }
            // a round cut short saw only some callers: its observations prove nothing, keep the last complete round
            if (!complete) break;
            if (!ctx.adopt()) break;
        }
        if (!ctx.params.isEmpty()) Out.info("Anahtar parametreleri çözüldü: " + ctx.params.size() + " metot");
        if (DEBUG) {
            for (Map.Entry<String, Object[]> e : ctx.params.entrySet()) System.err.println("[param] " + e.getKey() + " = " + Arrays.deepToString(e.getValue()));
            for (Map.Entry<String, Object[]> e : ctx.observed.entrySet())
                if (!ctx.params.containsKey(e.getKey())) System.err.println("[obs] " + e.getKey() + " = " + Arrays.deepToString(e.getValue()) + (ctx.escaping.contains(e.getKey()) ? " (escaping)" : ""));
        }
    }

    /**
     * Some callers of owner.name+desc are not visible (method handle, unanalysed caller, unresolvable call): no body it
     * may reach is specialised — the resolved declaration and every override in a concrete class below owner.
     */
    private static void escape(Ctx ctx, String owner, String name, String desc) {
        String sig = "." + name + desc;
        ctx.escaping.add(owner + sig);
        String r = ctx.resolve(owner, name, desc);
        if (r != null) ctx.escaping.add(r + sig);
        for (String d : ctx.concreteBelow(owner)) {
            String impl = ctx.resolve(d, name, desc);
            if (impl != null) ctx.escaping.add(impl + sig);
        }
    }

    // ------------------------------------------------------------------ jar-wide facts

    private static final class Ctx {
        final Map<String, ClassNode> classes;
        final Emulator emu;
        final Set<String> decryptors = new HashSet<>();    // owner.name+desc
        final Set<String> instanceDecryptors = new HashSet<>(); // owner.name+desc — non-static ciphers, e.g. new Decryptor(key).decrypt(s)
        final Set<String> poolFields = new HashSet<>();    // owner.name — read back from the emulated initialiser
        final Map<String, Object> constFields = new HashMap<>(); // owner.name -> ConstantValue of never-written finals
        boolean anyLiteralArithmetic;
        final Map<String, Object> callCache = new HashMap<>();
        private final Map<String, Set<String>> gibberish = new HashMap<>(); // decryptor -> unreadable inputs seen

        /** Readable input is only decrypted by a method that has already shown it is fed with ciphertext. */
        boolean plainInput(String method, Object[] args) {
            boolean plain = false;
            for (Object a : args) {
                if (!(a instanceof String s) || s.isBlank()) continue;
                if (readable(s)) plain = true;
                else if (s.length() > 3) gibberish.computeIfAbsent(method, k -> new HashSet<>()).add(s);
            }
            return plain && gibberish.getOrDefault(method, Set.of()).size() < 3;
        }

        Ctx(Map<String, ClassNode> classes) {
            this.classes = classes;
            this.emu = new Emulator(classes);
            Set<String> suspicious = new HashSet<>();
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods) {
                    try {
                        Type.getArgumentTypes(m.desc);
                    } catch (RuntimeException junk) {
                        continue;
                    }
                    if (numberCipher(m)) {
                        suspicious.add(cn.name);
                        decryptors.add(cn.name + "." + m.name + m.desc);
                        continue;
                    }
                    boolean cipher = decryptorLike(m), reflective = reflectiveWrapper(m);
                    if (!cipher && !reflective) continue;
                    suspicious.add(cn.name);
                    if (!simpleParams(m.desc)) continue;
                    String rt = Type.getReturnType(m.desc).getDescriptor();
                    boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
                    // String ciphers; reflective wrappers around pure JDK calls ("   ".length() hidden behind Method.invoke)
                    if (rt.equals("Ljava/lang/String;") || reflective && (rt.equals("I") || rt.equals("J"))) {
                        // an instance cipher (key held in a field set by the constructor, e.g. `new Decryptor(k).decrypt(s)`)
                        // is only safe to emulate once the receiver itself can be constructed from constant arguments,
                        // so it needs no extra gate here — the call site below only fires once a resolved instance exists
                        if (isStatic) decryptors.add(cn.name + "." + m.name + m.desc);
                        else instanceDecryptors.add(cn.name + "." + m.name + m.desc);
                    }
                }
            dropPlainCallers();
            // static fields written only by their own static initialiser
            Map<String, Boolean> onlyClinit = new HashMap<>();
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods)
                    for (AbstractInsnNode in : m.instructions) {
                        if (in.getOpcode() == Opcodes.PUTSTATIC) {
                            FieldInsnNode f = (FieldInsnNode) in;
                            // the initialiser itself, or a private static helper it delegates to
                            boolean ok = f.owner.equals(cn.name) && (m.name.equals("<clinit>")
                                    || m.desc.equals("()V") && (m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE));
                            onlyClinit.merge(f.owner + "." + f.name, ok, Boolean::logicalAnd);
                        }
                        if (!anyLiteralArithmetic && isArith(in.getOpcode()) && literalOperands(in)) anyLiteralArithmetic = true;
                    }
            // keyed pools: "pool[param ^ 194]" in several methods
            int keyedReads = 0;
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods) {
                    int params = (m.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
                    try {
                        for (Type t : Type.getArgumentTypes(m.desc)) params += t.getSize();
                    } catch (RuntimeException junk) {
                        continue; // protector junk with an invalid descriptor
                    }
                    for (AbstractInsnNode in : m.instructions) {
                        if (!(in instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ILOAD || v.var >= params) continue;
                        AbstractInsnNode a = next(in), b = next(a), c = next(b);
                        if (a != null && isPush(a) && b != null && b.getOpcode() == Opcodes.IXOR && c != null && c.getOpcode() == Opcodes.AALOAD) keyedReads++;
                    }
                }
            // ZKM's packed parameters: "long key = (Long) args[0]" from a parameter array
            int packedKeys = 0;
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods)
                    for (AbstractInsnNode in : m.instructions) {
                        if (!(in instanceof VarInsnNode v) || v.getOpcode() != Opcodes.ALOAD) continue;
                        AbstractInsnNode a = next(in);
                        if (a != null && a.getOpcode() == Opcodes.DUP) a = next(a);
                        AbstractInsnNode b = next(a), c = next(b);
                        if (a != null && a.getOpcode() == Opcodes.ICONST_0 && b != null && b.getOpcode() == Opcodes.AALOAD
                                && c instanceof TypeInsnNode t && t.getOpcode() == Opcodes.CHECKCAST
                                && (t.desc.equals("java/lang/Long") || t.desc.equals("java/lang/Integer"))) packedKeys++;
                    }
            keyed = keyedReads >= 5 || packedKeys >= 3;
            // static finals with a ConstantValue attribute that nothing writes: javac would have inlined them, only
            // obfuscators read them with getstatic
            for (ClassNode cn : classes.values())
                for (FieldNode f : cn.fields)
                    if ((f.access & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) == (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL) && f.value != null
                            && !onlyClinit.containsKey(cn.name + "." + f.name))
                        constFields.put(cn.name + "." + f.name, f.value);
            for (String f : numberPools(onlyClinit)) poolFields.add(f);
            Set<String> written = changedElements();
            for (Map.Entry<String, Boolean> e : onlyClinit.entrySet()) {
                if (!e.getValue()) continue;
                String owner = e.getKey().substring(0, e.getKey().lastIndexOf('.'));
                if (!suspicious.contains(owner) || written.contains(e.getKey())) continue;
                ClassNode cn = classes.get(owner);
                String name = e.getKey().substring(owner.length() + 1);
                FieldNode fn = field(cn, name);
                if (fn == null || (fn.access & Opcodes.ACC_STATIC) == 0) continue;
                char k = fn.desc.charAt(0);
                if (fn.desc.startsWith("[") || k == 'I' || k == 'J' || (k != 'L' && obfuscatedName(name))
                        || fn.desc.equals("Ljava/lang/String;") && (fn.access & Opcodes.ACC_FINAL) != 0) poolFields.add(e.getKey());
            }
        }

        /**
         * Static arrays whose elements the program changes later ({@code counts[3]++}): their first contents say nothing
         * about a read. A cache that fills an empty slot ({@code if (pool[i] == null) pool[i] = ...}) does not count.
         */
        private Set<String> changedElements() {
            Set<String> out = new HashSet<>();
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods) {
                    if (m.name.equals("<clinit>") || m.instructions.size() == 0 || m.instructions.size() > MAX_METHOD_INSNS) continue;
                    boolean table = false, store = false, cache = false;
                    for (AbstractInsnNode in : m.instructions) {
                        int op = in.getOpcode();
                        table |= op == Opcodes.GETSTATIC && ((FieldInsnNode) in).desc.startsWith("[");
                        store |= op >= Opcodes.IASTORE && op <= Opcodes.SASTORE;
                        if (op == Opcodes.AALOAD) {
                            AbstractInsnNode n = next(in);
                            while (n != null && (n.getOpcode() == Opcodes.DUP || n.getOpcode() == Opcodes.ASTORE || n.getOpcode() == Opcodes.ALOAD)) n = next(n);
                            cache |= n != null && (n.getOpcode() == Opcodes.IFNULL || n.getOpcode() == Opcodes.IFNONNULL);
                        }
                    }
                    if (!table || !store) continue;
                    try {
                        // where an array comes from, followed through local variables
                        SourceInterpreter origin = new SourceInterpreter(Opcodes.ASM9) {
                            @Override public SourceValue copyOperation(AbstractInsnNode in, SourceValue v) { return v; }
                        };
                        MethodNode copy = new MethodNode(Opcodes.ASM9, m.access, m.name, m.desc, null, null);
                        m.accept(copy);
                        copy.maxStack += 16;
                        Frame<SourceValue>[] frames = new org.objectweb.asm.tree.analysis.Analyzer<>(origin).analyze(cn.name, copy);
                        int i = 0;
                        for (AbstractInsnNode in : copy.instructions) {
                            Frame<SourceValue> f = frames[i++];
                            int op = in.getOpcode();
                            if (f == null || op < Opcodes.IASTORE || op > Opcodes.SASTORE || op == Opcodes.AASTORE && cache) continue;
                            for (AbstractInsnNode s : f.getStack(f.getStackSize() - 3).insns)
                                if (s.getOpcode() == Opcodes.GETSTATIC) out.add(((FieldInsnNode) s).owner + "." + ((FieldInsnNode) s).name);
                        }
                    } catch (AnalyzerException | RuntimeException ignored) {}
                }
            return out;
        }

        /**
         * Hidden numbers: {@code (literal ^ pool[7])} where the pool is a private int table computed by the initialiser.
         * Real tables are also passed around, indexed by variables or filled from literals; a pool never is.
         */
        private Set<String> numberPools(Map<String, Boolean> onlyClinit) {
            Set<String> found = new HashSet<>();
            for (ClassNode cn : classes.values())
                for (FieldNode f : cn.fields) {
                    if (!f.desc.equals("[I") && !f.desc.equals("[J") || (f.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) continue;
                    if (!Boolean.TRUE.equals(onlyClinit.get(cn.name + "." + f.name))) continue;
                    int reads = 0, odd = 0, mixed = 0;
                    for (MethodNode m : cn.methods) {
                        if (m.name.equals("<clinit>")) continue;
                        for (AbstractInsnNode in : m.instructions) {
                            if (!(in instanceof FieldInsnNode g) || !g.owner.equals(cn.name) || !g.name.equals(f.name)) continue;
                            AbstractInsnNode load = constantRead(in, g), then = load == null ? null : next(load);
                            if (load == null) { odd++; continue; }
                            reads++;
                            if (then != null && (isArith(then.getOpcode()) || then.getOpcode() == Opcodes.I2L)) mixed++;
                        }
                    }
                    if (odd == 0 && reads >= 2 && mixed == reads) found.add(cn.name + "." + f.name);
                }
            return found;
        }

        /** The IALOAD/LALOAD that consumes the table, when its index is built from literals and the table itself. */
        private static AbstractInsnNode constantRead(AbstractInsnNode table, FieldInsnNode f) {
            Deque<Character> st = new ArrayDeque<>(List.of('a'));
            for (AbstractInsnNode in = next(table); in != null; in = next(in)) {
                int op = in.getOpcode();
                if (isPush(in)) st.push('n');
                else if (op == Opcodes.GETSTATIC && ((FieldInsnNode) in).owner.equals(f.owner) && ((FieldInsnNode) in).name.equals(f.name)) st.push('a');
                else if (op == Opcodes.IALOAD || op == Opcodes.LALOAD) {
                    if (st.size() < 2 || st.pop() != 'n' || st.pop() != 'a') return null;
                    if (st.isEmpty()) return in;
                    st.push('n');
                } else if (isArith(op)) {
                    if (st.size() < 3 || st.pop() != 'n' || st.pop() != 'n') return null;
                    st.push('n');
                } else if (op != Opcodes.INEG && op != Opcodes.LNEG && op != Opcodes.L2I && op != Opcodes.I2L || st.peek() != 'n') return null;
            }
            return null;
        }

        /**
         * A cipher takes in gibberish. A method whose literal arguments are mostly readable text is part of the program
         * (its own encoder, a checksum) and its calls stay as they are.
         */
        private void dropPlainCallers() {
            Map<String, int[]> seen = new HashMap<>(); // {readable, judged}
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods)
                    for (AbstractInsnNode in : m.instructions) {
                        if (!(in instanceof MethodInsnNode mi)) continue;
                        String key = mi.owner + "." + mi.name + mi.desc;
                        if (!decryptors.contains(key) && !instanceDecryptors.contains(key)) continue;
                        AbstractInsnNode a = prevReal(in);
                        for (int k = 0; k < 4 && a != null; k++, a = prevReal(a)) {
                            if (a instanceof LdcInsnNode l && l.cst instanceof String s) {
                                if (s.trim().length() < 4) continue;
                                int[] n = seen.computeIfAbsent(key, x -> new int[2]);
                                n[1]++;
                                if (readable(s)) n[0]++;
                            } else if (!isPush(a)) break;
                        }
                    }
            for (Map.Entry<String, int[]> e : seen.entrySet())
                if (e.getValue()[0] * 2 > e.getValue()[1]) { decryptors.remove(e.getKey()); instanceDecryptors.remove(e.getKey()); }
        }

        boolean candidate(ClassNode cn, MethodNode m) {
            String key = methodKey(cn.name, m);
            if (key != null && params.containsKey(key)) return true;
            for (AbstractInsnNode in : m.instructions) {
                int op = in.getOpcode();
                if (op == Opcodes.INVOKESTATIC) {
                    MethodInsnNode mi = (MethodInsnNode) in;
                    if (decryptors.contains(mi.owner + "." + mi.name + mi.desc) || jdkFoldable(mi)) return true;
                } else if (op == Opcodes.GETSTATIC) {
                    FieldInsnNode f = (FieldInsnNode) in;
                    if (poolFields.contains(f.owner + "." + f.name)) return true;
                } else if (isArith(op) && literalOperands(in)) return true;
            }
            return false;
        }

        // ---- parameter specialisation (keys every caller passes as the same constant)
        boolean keyed;
        final Map<String, Object[]> params = new HashMap<>();
        final Map<String, Object[]> observed = new HashMap<>();
        final Set<String> escaping = new HashSet<>(); // referenced by method handles / reflection: callers unknown
        final Set<String> dropped = new HashSet<>();  // assumptions that did not hold

        /**
         * The method bodies a call can execute, as "owner.name+desc" keys: the resolved declaration for static, private,
         * constructor and super calls; for virtual/interface calls every implementation selected by a concrete class of
         * the jar at or below the receiver type (class hierarchy analysis). Null when callers outside the jar may exist
         * (the method overrides a library method) or the call cannot be resolved inside the jar.
         */
        private final Map<String, List<String>> targetCache = new HashMap<>();
        private static final List<String> NO_TARGETS = new ArrayList<>(); // marker for "unresolvable" (null)

        List<String> callTargets(MethodInsnNode mi) {
            if (!classes.containsKey(mi.owner)) return null;
            int op = mi.getOpcode();
            String ck = op + " " + mi.owner + "." + mi.name + mi.desc;
            List<String> cached = targetCache.get(ck);
            if (cached != null) return cached == NO_TARGETS ? null : cached;
            List<String> t = computeTargets(mi.owner, mi.name, mi.desc, op);
            targetCache.put(ck, t == null ? NO_TARGETS : t);
            return t;
        }

        private List<String> computeTargets(String owner, String name, String desc, int op) {
            if (op == Opcodes.INVOKESTATIC || op == Opcodes.INVOKESPECIAL) {
                String impl = resolve(owner, name, desc);
                return impl == null ? null : List.of(impl + "." + name + desc);
            }
            if (name.startsWith("<") || overridesLibrary(name, desc)) return null;
            Set<String> out = new LinkedHashSet<>();
            for (String d : concreteBelow(owner)) {
                String impl = resolve(d, name, desc);
                if (impl == null) return null; // resolves outside the jar
                out.add(impl + "." + name + desc);
            }
            return new ArrayList<>(out);
        }

        private Map<String, List<String>> concreteIndex;

        /** Concrete classes of the jar that are {@code owner} or below it (index built once). */
        List<String> concreteBelow(String owner) {
            if (concreteIndex == null) {
                concreteIndex = new HashMap<>();
                for (ClassNode d : classes.values()) {
                    if ((d.access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) != 0) continue;
                    concreteIndex.computeIfAbsent(d.name, k -> new ArrayList<>()).add(d.name);
                    for (String a : ancestors(d.name)) concreteIndex.computeIfAbsent(a, k -> new ArrayList<>()).add(d.name);
                }
            }
            return concreteIndex.getOrDefault(owner, List.of());
        }

        private final Map<String, Set<String>> ancestorCache = new HashMap<>();

        /** Every supertype (classes and interfaces, inside the jar or not) of a jar class. */
        Set<String> ancestors(String of) {
            Set<String> cached = ancestorCache.get(of);
            if (cached != null) return cached;
            Set<String> out = new HashSet<>();
            ancestorCache.put(of, out); // cycle guard for malformed hierarchies
            ClassNode cn = classes.get(of);
            if (cn != null) {
                List<String> sups = new ArrayList<>(cn.interfaces);
                if (cn.superName != null) sups.add(cn.superName);
                for (String s : sups) {
                    out.add(s);
                    out.addAll(ancestors(s));
                }
            }
            return out;
        }

        /** Key for a method's own parameters (the counterpart of {@link #callTargets}). */
        String methodKey(String owner, MethodNode m) {
            boolean exactOnly = (m.access & Opcodes.ACC_STATIC) != 0 || (m.access & Opcodes.ACC_PRIVATE) != 0 || m.name.equals("<init>");
            if (!exactOnly && overridesLibrary(m.name, m.desc)) return null;
            return owner + "." + m.name + m.desc;
        }

        private final Map<String, String> resolved = new HashMap<>();

        /**
         * JVM method resolution inside the jar: the class itself, its superclasses, then the maximally specific
         * default method of its interfaces. Null when the declaration is not in the jar.
         */
        String resolve(String owner, String name, String desc) {
            return resolved.computeIfAbsent(owner + "." + name + desc, k -> {
                for (String c = owner; c != null; ) {
                    ClassNode cn = classes.get(c);
                    if (cn == null) break;
                    for (MethodNode m : cn.methods)
                        if (m.name.equals(name) && m.desc.equals(desc) && (m.access & Opcodes.ACC_ABSTRACT) == 0) return c;
                    c = cn.superName;
                }
                // default methods: the declaring interfaces none of whose sub-interfaces also declare it
                List<String> found = new ArrayList<>();
                Deque<String> q = new ArrayDeque<>();
                Set<String> seen = new HashSet<>();
                for (String c = owner; c != null; ) {
                    ClassNode cn = classes.get(c);
                    if (cn == null) break;
                    q.addAll(cn.interfaces);
                    c = cn.superName;
                }
                if (classes.containsKey(owner) && (classes.get(owner).access & Opcodes.ACC_INTERFACE) != 0) q.add(owner);
                while (!q.isEmpty()) {
                    String i = q.poll();
                    if (!seen.add(i)) continue;
                    ClassNode cn = classes.get(i);
                    if (cn == null) continue;
                    for (MethodNode m : cn.methods)
                        if (m.name.equals(name) && m.desc.equals(desc) && (m.access & Opcodes.ACC_ABSTRACT) == 0) found.add(i);
                    q.addAll(cn.interfaces);
                }
                found.removeIf(a -> found.stream().anyMatch(b -> !b.equals(a) && isAncestor(a, b)));
                return found.size() == 1 ? found.get(0) : null;
            });
        }


        boolean isAncestor(String anc, String of) {
            return ancestors(of).contains(anc);
        }

        private final Map<String, Boolean> libraryOverride = new HashMap<>();

        /** Some jar class declaring name+desc inherits it from outside the jar (the JDK or a library may call it). */
        boolean overridesLibrary(String name, String desc) {
            return libraryOverride.computeIfAbsent(name + desc, k -> {
                if (name.equals("<init>") || name.equals("<clinit>")) return false;
                for (ClassNode cn : declarers(name + desc))
                    if (outsideDeclares(cn, name, desc, new HashSet<>())) return true;
                return false;
            });
        }

        private Map<String, List<ClassNode>> declarerIndex;

        /** Jar classes declaring name+desc (index built once). */
        private List<ClassNode> declarers(String sig) {
            if (declarerIndex == null) {
                declarerIndex = new HashMap<>();
                for (ClassNode cn : classes.values())
                    for (MethodNode m : cn.methods) declarerIndex.computeIfAbsent(m.name + m.desc, x -> new ArrayList<>()).add(cn);
            }
            return declarerIndex.getOrDefault(sig, List.of());
        }

        private boolean outsideDeclares(ClassNode cn, String name, String desc, Set<String> seen) {
            List<String> sups = new ArrayList<>(cn.interfaces);
            if (cn.superName != null) sups.add(cn.superName);
            for (String s : sups) {
                if (!seen.add(s)) continue;
                ClassNode inJar = classes.get(s);
                if (inJar != null) {
                    if (outsideDeclares(inJar, name, desc, seen)) return true;
                    continue;
                }
                try {
                    Class<?> c = Class.forName(s.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
                    for (Class<?> k = c; k != null; k = k.getSuperclass())
                        for (java.lang.reflect.Method rm : k.getDeclaredMethods())
                            if (rm.getName().equals(name) && Type.getMethodDescriptor(rm).equals(desc)) return true;
                    for (Class<?> i : c.getInterfaces())
                        for (java.lang.reflect.Method rm : i.getMethods())
                            if (rm.getName().equals(name) && Type.getMethodDescriptor(rm).equals(desc)) return true;
                } catch (Throwable unknownType) {
                    return true; // a library we cannot see: assume it may call the method
                }
            }
            return false;
        }

        void observe(String key, List<? extends CV> vals, int skip) {
            int n = vals.size() - skip;
            Object[] cur = observed.get(key);
            if (cur == null) {
                cur = new Object[n];
                for (int i = 0; i < n; i++) cur[i] = snapshot(vals.get(i + skip));
                observed.put(key, cur);
                return;
            }
            for (int i = 0; i < n; i++) {
                Object v = snapshot(vals.get(i + skip));
                // packed parameter arrays merge element-wise: only slots every caller agrees on stay known
                if (v instanceof Object[] a && cur[i] instanceof Object[] c && a.length == c.length) {
                    for (int k = 0; k < c.length; k++) if (!Objects.equals(a[k], c[k])) c[k] = Emulator.UNKNOWN;
                    if (!specialValue(c)) cur[i] = Emulator.UNKNOWN;
                    continue;
                }
                if (!specialValue(v) || !Objects.deepEquals(v, cur[i])) cur[i] = Emulator.UNKNOWN;
            }
        }

        /** A known argument as a stable value (arrays are copied: the caller may still fill them). */
        private static Object snapshot(CV cv) {
            if (!cv.known()) return Emulator.UNKNOWN;
            return cv.v instanceof Object[] arr ? arr.clone() : cv.v;
        }

        /** Values a parameter may be specialised to: int/long keys, or ZKM's Object[] of constant keys. */
        static boolean specialValue(Object v) {
            if (v instanceof Integer || v instanceof Long) return true;
            if (v instanceof Object[] arr) {
                // ZKM packs the real arguments together with the key: the array qualifies when a numeric key slot is
                // known; the other slots may stay unknown (the callee then just doesn't know them)
                if (arr.length == 0 || arr.length > 64) return false;
                boolean key = false;
                for (Object e : arr) {
                    if (e instanceof Integer || e instanceof Long) key = true;
                    else if (!(e instanceof String) && e != Emulator.UNKNOWN) return false;
                }
                return key;
            }
            return false;
        }

        /** Adopts the observations: only constants every call agrees on, only for methods nothing calls indirectly. */
        boolean adopt() {
            Map<String, Object[]> next = new HashMap<>();
            for (Map.Entry<String, Object[]> e : observed.entrySet()) {
                if (escaping.contains(e.getKey()) || dropped.contains(e.getKey())) continue;
                Object[] v = e.getValue().clone();
                boolean anyKnown = false;
                for (int i = 0; i < v.length; i++) {
                    if (!specialValue(v[i])) v[i] = Emulator.UNKNOWN;
                    else anyKnown = true;
                }
                if (anyKnown) next.put(e.getKey(), v);
            }
            // an assumption withdrawn once (e.g. a recursive call disagreed) is never made again: no oscillation
            for (Map.Entry<String, Object[]> e : params.entrySet()) {
                Object[] now = next.get(e.getKey());
                if (now == null || weakened(e.getValue(), now)) {
                    dropped.add(e.getKey());
                    next.remove(e.getKey());
                }
            }
            boolean changed = !sameParams(next, params);
            params.clear();
            params.putAll(next);
            return changed;
        }

        /** Something known before is unknown or different now (learning more is not a weakening). */
        private static boolean weakened(Object before, Object now) {
            if (before == Emulator.UNKNOWN) return false;
            if (before instanceof Object[] b) {
                if (!(now instanceof Object[] n) || n.length != b.length) return true;
                for (int i = 0; i < b.length; i++) if (weakened(b[i], n[i])) return true;
                return false;
            }
            return !Objects.equals(before, now);
        }

        private static boolean sameParams(Map<String, Object[]> a, Map<String, Object[]> b) {
            if (!a.keySet().equals(b.keySet())) return false;
            for (String k : a.keySet()) if (!Arrays.deepEquals(a.get(k), b.get(k))) return false;
            return true;
        }

        Object staticValue(String owner, String name) {
            if (!poolFields.contains(owner + "." + name)) return Emulator.UNKNOWN;
            Object v = emu.staticValue(owner, name);
            return v == null ? Emulator.UNKNOWN : v;
        }
    }

    private static FieldNode field(ClassNode cn, String name) {
        if (cn == null) return null;
        for (FieldNode f : cn.fields) if (f.name.equals(name)) return f;
        return null;
    }

    private static boolean obfuscatedName(String n) {
        if (n.length() <= 2) return true;
        for (int i = 0; i < n.length(); i++) if (n.charAt(i) > 0x7e) return true;
        return false;
    }

    /** Mostly words: letters in ordinary case with a vowel in every group. */
    static boolean readable(String s) {
        int letters = 0, good = 0, other = 0;
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i);
            if (c < 32 && c != '\n' && c != '\t' && c != '\r' || c >= 0x250) return false;
            if (!Character.isLetter(c)) { if (c != ' ') other++; i++; continue; }
            int from = i, upper = 0;
            boolean vowel = false;
            for (; i < s.length() && Character.isLetter(s.charAt(i)); i++) {
                char x = s.charAt(i);
                if (Character.isUpperCase(x) && i > from) upper++;
                vowel |= "aeiouyıöüâî".indexOf(Character.toLowerCase(x)) >= 0;
            }
            int n = i - from;
            letters += n;
            if (vowel && (upper == 0 || upper == n - 1)) good += n;
        }
        return letters >= 4 && good * 10 >= letters * 8 && other * 2 <= letters;
    }

    /** "abc".length(), Integer.parseInt("12"): ordinary code too, so only folded where the number feeds a calculation. */
    private static boolean feedsMaths(AbstractInsnNode in) {
        MethodInsnNode mi = (MethodInsnNode) in;
        boolean common = mi.owner.equals("java/lang/String") && !mi.desc.startsWith("(L")
                || mi.name.equals("parseInt") && mi.desc.equals("(Ljava/lang/String;)I") || mi.name.equals("parseLong") && mi.desc.equals("(Ljava/lang/String;)J");
        if (!common) return true;
        AbstractInsnNode n = next(in);
        if (n != null && isPush(n)) n = next(n);
        if (n == null) return false;
        int op = n.getOpcode();
        return isArith(op) || op == Opcodes.POP || op == Opcodes.POP2 || op >= Opcodes.INEG && op <= Opcodes.DNEG || op >= Opcodes.I2L && op <= Opcodes.IF_ICMPLE
                || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH;
    }

    private static boolean simpleParams(String desc) {
        for (Type t : Type.getArgumentTypes(desc)) {
            int s = t.getSort();
            if (s == Type.ARRAY || s == Type.METHOD) return false;
            if (s == Type.OBJECT && !t.getInternalName().equals("java/lang/String") && !t.getInternalName().equals("java/lang/Object")) return false;
        }
        return true;
    }

    /**
     * ZKM-style number cipher: {@code static int a(int key, long seed)} that XORs the key into an index of a static
     * long table built by the class initialiser (often with a boxed cache). Only primitive parameters, a primitive
     * result, XOR and a static array read.
     */
    static boolean numberCipher(MethodNode m) {
        if ((m.access & Opcodes.ACC_STATIC) == 0) return false;
        Type rt = Type.getReturnType(m.desc);
        if (rt.getSort() != Type.INT && rt.getSort() != Type.LONG) return false;
        Type[] at = Type.getArgumentTypes(m.desc);
        if (at.length == 0 || at.length > 3) return false;
        for (Type t : at) if (t.getSort() != Type.INT && t.getSort() != Type.LONG) return false;
        boolean xor = false, table = false;
        int real = 0;
        for (AbstractInsnNode in : m.instructions) {
            int op = in.getOpcode();
            if (op < 0) continue;
            real++;
            if (op == Opcodes.IXOR || op == Opcodes.LXOR) xor = true;
            if (op == Opcodes.GETSTATIC && ((FieldInsnNode) in).desc.startsWith("[")) table = true;
            if (op == Opcodes.PUTFIELD || op == Opcodes.GETFIELD || op == Opcodes.INVOKEDYNAMIC) return false;
            if (in instanceof MethodInsnNode mi && !mi.owner.startsWith("java/lang/")) return false;
        }
        return xor && table && real <= 80;
    }

    /** {@code X.class.getMethod(..).invoke(..)} — protectors hide every JDK call behind such wrappers. */
    static boolean reflectiveWrapper(MethodNode m) {
        boolean get = false, invoke = false;
        int real = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in.getOpcode() >= 0) real++;
            if (in instanceof MethodInsnNode mi) {
                if (mi.owner.equals("java/lang/Class") && (mi.name.equals("getMethod") || mi.name.equals("getDeclaredMethod"))) get = true;
                else if (mi.owner.equals("java/lang/reflect/Method") && mi.name.equals("invoke")) invoke = true;
            }
        }
        return get && invoke && real < 80;
    }

    /** XOR plus character work (or stack-trace keyed): what string ciphers look like and normal helpers do not. */
    static boolean decryptorLike(MethodNode m) {
        boolean xor = false, chars = false;
        for (AbstractInsnNode in : m.instructions) {
            int op = in.getOpcode();
            if (op == Opcodes.IXOR || op == Opcodes.LXOR) xor |= constantStart(in) == null; // "literal ^ pool[3]" is a hidden number
            else if (op == Opcodes.CALOAD || op == Opcodes.CASTORE || op == Opcodes.I2C) chars = true;
            else if (in instanceof MethodInsnNode mi) {
                if (mi.name.equals("getStackTrace")) { xor = true; chars = true; }
                else if (mi.owner.equals("java/lang/String") && (mi.name.equals("toCharArray") || mi.name.equals("charAt"))) chars = true;
                else if (mi.name.equals("append") && mi.desc.startsWith("(C)")) chars = true;
            }
        }
        return xor && chars;
    }

    /** First instruction of the calculation ending at {@code end} when it uses nothing but literals and static number tables. */
    private static AbstractInsnNode constantStart(AbstractInsnNode end) {
        if (end == null) return null;
        if (isPush(end)) return end;
        int op = end.getOpcode();
        if (op == Opcodes.INEG || op == Opcodes.LNEG || op == Opcodes.I2L || op == Opcodes.L2I) return constantStart(prevReal(end));
        AbstractInsnNode b = isArith(op) || op == Opcodes.IALOAD || op == Opcodes.LALOAD ? constantStart(prevReal(end)) : null;
        AbstractInsnNode a = b == null ? null : prevReal(b);
        if (a == null) return null;
        if (isArith(op)) return constantStart(a);
        return a.getOpcode() == Opcodes.GETSTATIC && ((FieldInsnNode) a).desc.startsWith("[") ? a : null;
    }

    /**
     * A parameter used the way protector keys are: an int/long that is XOR-ed (directly or after a cast), or an
     * Object[] whose elements are read back as Long/Integer keys. Ordinary parameters are never specialised, so
     * normal code keeps reading its parameters even when every caller happens to pass the same constant.
     */
    static boolean keyLikeParam(MethodNode m, int slot, Type t) {
        for (AbstractInsnNode in : m.instructions) {
            if (!(in instanceof VarInsnNode v) || v.var != slot) continue;
            int op = v.getOpcode();
            if ((op == Opcodes.ILOAD || op == Opcodes.LLOAD) && (t.getSort() == Type.INT || t.getSort() == Type.LONG)) {
                AbstractInsnNode a = next(in);
                for (int k = 0; k < 4 && a != null; k++, a = next(a)) {
                    int o = a.getOpcode();
                    if (o == Opcodes.IXOR || o == Opcodes.LXOR) return true;
                    if (!(o == Opcodes.L2I || o == Opcodes.I2L || o == Opcodes.DUP || o == Opcodes.DUP2 || isPush(a))) break;
                }
            } else if (op == Opcodes.ALOAD && t.getDescriptor().equals("[Ljava/lang/Object;")) {
                AbstractInsnNode a = next(in);
                if (a != null && a.getOpcode() == Opcodes.DUP) a = next(a);
                AbstractInsnNode b = next(a), c = next(b);
                if (a != null && isPush(a) && b != null && b.getOpcode() == Opcodes.AALOAD && c instanceof TypeInsnNode tc
                        && tc.getOpcode() == Opcodes.CHECKCAST && (tc.desc.equals("java/lang/Long") || tc.desc.equals("java/lang/Integer"))) return true;
            }
        }
        return false;
    }

    private static boolean isArith(int op) {
        return op >= Opcodes.IADD && op <= Opcodes.LXOR && !(op >= Opcodes.INEG && op <= Opcodes.DNEG);
    }

    private static boolean isPush(AbstractInsnNode in) {
        int op = in.getOpcode();
        return op >= Opcodes.ICONST_M1 && op <= Opcodes.SIPUSH || op == Opcodes.LDC && !(((LdcInsnNode) in).cst instanceof Type)
                && !(((LdcInsnNode) in).cst instanceof String);
    }

    private static AbstractInsnNode next(AbstractInsnNode in) {
        if (in == null) return null;
        AbstractInsnNode p = in.getNext();
        while (p != null && p.getOpcode() < 0) p = p.getNext();
        return p;
    }

    private static AbstractInsnNode prevReal(AbstractInsnNode in) {
        AbstractInsnNode p = in.getPrevious();
        while (p != null && p.getOpcode() < 0) {
            if (p instanceof LabelNode) return null;
            p = p.getPrevious();
        }
        return p;
    }

    private static boolean literalOperands(AbstractInsnNode in) {
        AbstractInsnNode a = prevReal(in);
        if (a == null || !isPush(a)) return false;
        AbstractInsnNode b = prevReal(a);
        return b != null && isPush(b);
    }

    private static boolean jdkFoldable(MethodInsnNode mi) {
        return switch (mi.owner + "." + mi.name + mi.desc) {
            case "java/lang/Integer.parseInt(Ljava/lang/String;I)I", "java/lang/Integer.parseInt(Ljava/lang/String;)I",
                 "java/lang/Long.parseLong(Ljava/lang/String;I)J", "java/lang/Long.parseLong(Ljava/lang/String;)J",
                 "java/lang/Integer.reverse(I)I", "java/lang/Long.reverse(J)J", "java/lang/Integer.rotateLeft(II)I",
                 "java/lang/Integer.rotateRight(II)I", "java/lang/Long.rotateLeft(JI)J", "java/lang/Long.rotateRight(JI)J",
                 "java/lang/Float.intBitsToFloat(I)F", "java/lang/Double.longBitsToDouble(J)D" -> true;
            default -> false;
        };
    }

    // ------------------------------------------------------------------ data flow

    /** Abstract value: a known constant ({@link #v}) or unknown. */
    static final class CV implements Value {
        final int size;
        final Object v; // Integer/Long/Float/Double/String/array/boxed or UNKNOWN

        CV(int size, Object v) { this.size = size; this.v = v; }

        boolean known() { return v != Emulator.UNKNOWN; }

        @Override public int getSize() { return size; }

        @Override public boolean equals(Object o) {
            if (!(o instanceof CV c) || c.size != size) return false;
            if (v == c.v) return true;
            if (!known() || !c.known()) return false;
            if (v.getClass().isArray() || c.v.getClass().isArray()) return false;
            return v.equals(c.v);
        }

        @Override public int hashCode() { return size; }
    }

    private static final Object CONFLICT = new Object();

    /**
     * Tracks a {@code new T(...)} through DUP/ASTORE/ALOAD within one straight-line analysis so the later
     * {@code <init>} and instance-cipher calls on the same object can be resolved. {@link #resolved} is filled in
     * once the constructor runs with constant arguments (every DUP'd copy of the originating CV shares this same
     * mutable holder, since {@code copyOperation}/local stores never clone the value).
     */
    private static final class PendingObj {
        final String owner;
        Object resolved; // null = not yet constructed, Emulator.UNKNOWN = constructed but failed, else an EmuObject
        PendingObj(String owner) { this.owner = owner; }
    }

    private static final class Interp extends Interpreter<CV> {
        final Ctx ctx;
        final String owner, method;
        final Map<AbstractInsnNode, Object> results = new IdentityHashMap<>();

        /** Arrays made by the analysed method itself; the ones read from fields belong to the sandbox and are never written. */
        private final Set<Object> own = Collections.newSetFromMap(new IdentityHashMap<>());

        MethodNode clinit; // set when analysing the owner's static initialiser
        Object[] paramValues; // per argument: a constant every caller passes (Branchlock keys), else UNKNOWN
        Set<Integer> paramSlots = new HashSet<>();
        int[] slotToArg;
        boolean observe;  // record argument values of calls into ctx.observed
        String selfKey;   // this method's own specialisation key
        boolean selfUnbound;

        Interp(Ctx ctx, String owner, String method) {
            super(Opcodes.ASM9);
            this.ctx = ctx;
            this.owner = owner;
            this.method = method;
        }

        void bind(MethodNode m) {
            String key = ctx.methodKey(owner, m);
            Object[] pv = key == null ? null : ctx.params.get(key);
            if (pv == null) return;
            Type[] at = Type.getArgumentTypes(m.desc);
            int slot = (m.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
            slotToArg = new int[slot + at.length * 2 + 2];
            Arrays.fill(slotToArg, -1);
            Set<Integer> stored = new HashSet<>();
            for (AbstractInsnNode in : m.instructions) {
                if (in instanceof VarInsnNode v && v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE) stored.add(v.var);
                if (in instanceof IincInsnNode ii) stored.add(ii.var);
            }
            for (int i = 0; i < at.length; i++) {
                if (pv[i] != Emulator.UNKNOWN && !stored.contains(slot) && keyLikeParam(m, slot, at[i])) { slotToArg[slot] = i; paramSlots.add(slot); }
                slot += at[i].getSize();
            }
            paramValues = pv;
        }

        @Override public CV newParameterValue(boolean isInstanceMethod, int local, Type type) {
            if (paramValues != null && local < slotToArg.length && slotToArg[local] >= 0) {
                Object v = paramValues[slotToArg[local]];
                if (v instanceof Object[] arr) own.add(v = arr.clone());
                return new CV(type.getSize(), v);
            }
            return newValue(type);
        }

        /** Every assignment of {@code f} in the initialiser comes before {@code read} (straight-line order). */
        static boolean assignedBefore(MethodNode clinit, FieldInsnNode f, AbstractInsnNode read) {
            int at = clinit.instructions.indexOf(read), last = -1;
            for (AbstractInsnNode in : clinit.instructions)
                if (in.getOpcode() == Opcodes.PUTSTATIC && ((FieldInsnNode) in).owner.equals(f.owner) && ((FieldInsnNode) in).name.equals(f.name))
                    last = clinit.instructions.indexOf(in);
            return last >= 0 && last < at;
        }

        CV unknown(int size) { return new CV(size, Emulator.UNKNOWN); }

        CV record(AbstractInsnNode in, CV v) {
            Object prev = results.get(in);
            Object now = v.known() ? v.v : Emulator.UNKNOWN;
            if (prev == null && !results.containsKey(in)) results.put(in, now);
            else if (prev != CONFLICT && !same(prev, now)) results.put(in, CONFLICT);
            return v;
        }

        static boolean same(Object a, Object b) {
            if (a == b) return true;
            if (a == null || b == null || a == Emulator.UNKNOWN || b == Emulator.UNKNOWN) return false;
            return !a.getClass().isArray() && a.equals(b);
        }

        @Override public CV newValue(Type type) {
            if (type == Type.VOID_TYPE) return null;
            return unknown(type == null ? 1 : type.getSize());
        }

        @Override public CV newOperation(AbstractInsnNode in) {
            int op = in.getOpcode();
            switch (op) {
                case Opcodes.ACONST_NULL: return unknown(1);
                case Opcodes.ICONST_M1: case Opcodes.ICONST_0: case Opcodes.ICONST_1: case Opcodes.ICONST_2:
                case Opcodes.ICONST_3: case Opcodes.ICONST_4: case Opcodes.ICONST_5: return new CV(1, op - Opcodes.ICONST_0);
                case Opcodes.LCONST_0: case Opcodes.LCONST_1: return new CV(2, (long) (op - Opcodes.LCONST_0));
                case Opcodes.FCONST_0: case Opcodes.FCONST_1: case Opcodes.FCONST_2: return new CV(1, (float) (op - Opcodes.FCONST_0));
                case Opcodes.DCONST_0: case Opcodes.DCONST_1: return new CV(2, (double) (op - Opcodes.DCONST_0));
                case Opcodes.BIPUSH: case Opcodes.SIPUSH: return new CV(1, ((IntInsnNode) in).operand);
                case Opcodes.LDC: {
                    Object c = ((LdcInsnNode) in).cst;
                    int size = c instanceof Long || c instanceof Double ? 2 : 1;
                    if (c instanceof Integer || c instanceof Long || c instanceof Float || c instanceof Double || c instanceof String) return new CV(size, c);
                    return unknown(size);
                }
                case Opcodes.GETSTATIC: {
                    FieldInsnNode f = (FieldInsnNode) in;
                    int size = Type.getType(f.desc).getSize();
                    // inside the owner's own initialiser the field holds its final value only after its assignment
                    Object cv = ctx.constFields.get(f.owner + "." + f.name);
                    if (cv != null) return new CV(size, normalise(cv, Type.getType(f.desc)));
                    if (clinit != null && f.owner.equals(owner) && !assignedBefore(clinit, f, in)) return unknown(size);
                    Object v = ctx.staticValue(f.owner, f.name);
                    if (v != Emulator.UNKNOWN) v = normalise(v, Type.getType(f.desc));
                    // a decrypted String constant read from its field becomes the literal itself
                    if (v instanceof String) return record(in, new CV(size, v));
                    return new CV(size, v);
                }
                case Opcodes.NEW: {
                    String t = ((TypeInsnNode) in).desc;
                    // only tracked when the type is actually in this jar: nothing useful to do with a JDK allocation
                    return ctx.classes.containsKey(t) ? new CV(1, new PendingObj(t)) : unknown(1);
                }
                default: return unknown(1);
            }
        }

        @Override public CV copyOperation(AbstractInsnNode in, CV v) { return v; }

        @Override public CV unaryOperation(AbstractInsnNode in, CV a) {
            int op = in.getOpcode();
            Object x = a.v;
            boolean k = a.known();
            switch (op) {
                case Opcodes.INEG: return record(in, k && x instanceof Integer i ? new CV(1, -i) : unknown(1));
                case Opcodes.LNEG: return record(in, k && x instanceof Long l ? new CV(2, -l) : unknown(2));
                case Opcodes.FNEG: return record(in, k && x instanceof Float f ? new CV(1, -f) : unknown(1));
                case Opcodes.DNEG: return record(in, k && x instanceof Double d ? new CV(2, -d) : unknown(2));
                case Opcodes.IINC: {
                    int inc = ((IincInsnNode) in).incr;
                    return k && x instanceof Integer i ? new CV(1, i + inc) : unknown(1);
                }
                case Opcodes.I2L: return record(in, k && x instanceof Integer i ? new CV(2, (long) i) : unknown(2));
                case Opcodes.I2F: return record(in, k && x instanceof Integer i ? new CV(1, (float) i) : unknown(1));
                case Opcodes.I2D: return record(in, k && x instanceof Integer i ? new CV(2, (double) i) : unknown(2));
                case Opcodes.L2I: return record(in, k && x instanceof Long l ? new CV(1, (int) (long) l) : unknown(1));
                case Opcodes.L2F: return record(in, k && x instanceof Long l ? new CV(1, (float) l) : unknown(1));
                case Opcodes.L2D: return record(in, k && x instanceof Long l ? new CV(2, (double) l) : unknown(2));
                case Opcodes.F2I: return record(in, k && x instanceof Float f ? new CV(1, (int) (float) f) : unknown(1));
                case Opcodes.F2L: return record(in, k && x instanceof Float f ? new CV(2, (long) (float) f) : unknown(2));
                case Opcodes.F2D: return record(in, k && x instanceof Float f ? new CV(2, (double) f) : unknown(2));
                case Opcodes.D2I: return record(in, k && x instanceof Double d ? new CV(1, (int) (double) d) : unknown(1));
                case Opcodes.D2L: return record(in, k && x instanceof Double d ? new CV(2, (long) (double) d) : unknown(2));
                case Opcodes.D2F: return record(in, k && x instanceof Double d ? new CV(1, (float) (double) d) : unknown(1));
                case Opcodes.I2B: return record(in, k && x instanceof Integer i ? new CV(1, (int) (byte) (int) i) : unknown(1));
                case Opcodes.I2C: return record(in, k && x instanceof Integer i ? new CV(1, (int) (char) (int) i) : unknown(1));
                case Opcodes.I2S: return record(in, k && x instanceof Integer i ? new CV(1, (int) (short) (int) i) : unknown(1));
                case Opcodes.CHECKCAST: return a;
                case Opcodes.ARRAYLENGTH: return k && x != null && x.getClass().isArray() ? new CV(1, java.lang.reflect.Array.getLength(x)) : unknown(1);
                case Opcodes.GETFIELD: return unknown(Type.getType(((FieldInsnNode) in).desc).getSize());
                case Opcodes.IFEQ: case Opcodes.IFNE: case Opcodes.IFLT: case Opcodes.IFGE: case Opcodes.IFGT: case Opcodes.IFLE:
                case Opcodes.TABLESWITCH: case Opcodes.LOOKUPSWITCH: case Opcodes.IRETURN: case Opcodes.LRETURN:
                case Opcodes.FRETURN: case Opcodes.DRETURN: case Opcodes.ARETURN: case Opcodes.PUTSTATIC:
                case Opcodes.ATHROW: case Opcodes.MONITORENTER: case Opcodes.MONITOREXIT: case Opcodes.IFNULL: case Opcodes.IFNONNULL:
                    return null;
                case Opcodes.ANEWARRAY: {
                    // small Object[] built for a call (packed parameters): track its constant elements
                    if (k && x instanceof Integer len && len > 0 && len <= 64 && ((TypeInsnNode) in).desc.equals("java/lang/Object")) {
                        Object[] arr = new Object[len];
                        Arrays.fill(arr, Emulator.UNKNOWN);
                        own.add(arr);
                        return new CV(1, arr);
                    }
                    return unknown(1);
                }
                default: return unknown(1);
            }
        }

        @Override public CV binaryOperation(AbstractInsnNode in, CV a, CV b) {
            int op = in.getOpcode();
            if (op >= Opcodes.IALOAD && op <= Opcodes.SALOAD) {
                int size = op == Opcodes.LALOAD || op == Opcodes.DALOAD ? 2 : 1;
                if (a.known() && b.known() && a.v != null && a.v.getClass().isArray() && b.v instanceof Integer idx
                        && idx >= 0 && idx < java.lang.reflect.Array.getLength(a.v)) {
                    Object v = java.lang.reflect.Array.get(a.v, idx);
                    if (v == null) return record(in, unknown(size));
                    if (v instanceof Character c) v = (int) c;
                    else if (v instanceof Byte bb) v = (int) bb;
                    else if (v instanceof Short s) v = (int) s;
                    else if (v instanceof Boolean z) v = z ? 1 : 0;
                    if (op == Opcodes.AALOAD && !(v instanceof String) && !(v instanceof Number) && !v.getClass().isArray()) return record(in, unknown(1));
                    return record(in, new CV(size, v));
                }
                return record(in, unknown(size));
            }
            if (op == Opcodes.PUTFIELD || op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ACMPNE) return null;
            if (op == Opcodes.LCMP || op == Opcodes.FCMPL || op == Opcodes.FCMPG || op == Opcodes.DCMPL || op == Opcodes.DCMPG) {
                if (!a.known() || !b.known()) return unknown(1);
                return new CV(1, switch (op) {
                    case Opcodes.LCMP -> Long.compare((Long) a.v, (Long) b.v);
                    case Opcodes.FCMPL, Opcodes.FCMPG -> compare((Float) a.v, (Float) b.v, op == Opcodes.FCMPG);
                    default -> compare((Double) a.v, (Double) b.v, op == Opcodes.DCMPG);
                });
            }
            int size = switch (op) {
                case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR,
                     Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM -> 2;
                default -> 1;
            };
            if (!a.known() || !b.known()) return record(in, unknown(size));
            try {
                Object r = arith(op, a.v, b.v);
                return record(in, r == null ? unknown(size) : new CV(size, r));
            } catch (RuntimeException e) {
                return record(in, unknown(size));
            }
        }

        @Override public CV ternaryOperation(AbstractInsnNode in, CV a, CV b, CV c) {
            // filling a tracked Object[] (a call's packed arguments); anything not constant poisons that slot
            if (in.getOpcode() == Opcodes.AASTORE && a.known() && a.v instanceof Object[] arr && own.contains(arr) && b.known() && b.v instanceof Integer idx
                    && idx >= 0 && idx < arr.length)
                arr[idx] = c.known() && (c.v instanceof Integer || c.v instanceof Long || c.v instanceof String) ? c.v : Emulator.UNKNOWN;
            return null;
        }

        @Override public CV naryOperation(AbstractInsnNode in, List<? extends CV> vals) {
            int op = in.getOpcode();
            if (op == Opcodes.MULTIANEWARRAY) return unknown(1);
            if (op == Opcodes.INVOKEDYNAMIC) {
                Type rt = Type.getReturnType(((InvokeDynamicInsnNode) in).desc);
                return rt.getSort() == Type.VOID ? null : unknown(rt.getSize());
            }
            MethodInsnNode mi = (MethodInsnNode) in;
            Type rt = Type.getReturnType(mi.desc);

            // --- instance ciphers: `new Decryptor(constKey).decrypt(constArg)`. The receiver is a PendingObj
            // (see the NEW case above) that travels unchanged through DUP/ASTORE/ALOAD, so the <init> call seen
            // here first resolves it to a real emulated object, and a later cipher call on the same PendingObj
            // reuses that object instead of re-running the constructor.
            if (op == Opcodes.INVOKESPECIAL && mi.name.equals("<init>") && !vals.isEmpty()
                    && vals.get(0).known() && vals.get(0).v instanceof PendingObj po && po.owner.equals(mi.owner)) {
                boolean argsKnown = true;
                for (int i = 1; i < vals.size() && argsKnown; i++) argsKnown = vals.get(i).known();
                if (argsKnown && po.resolved == null) {
                    Object[] cargs = new Object[vals.size() - 1];
                    for (int i = 1; i < vals.size(); i++) cargs[i - 1] = vals.get(i).v;
                    try {
                        po.resolved = ctx.emu.callConstructor(mi.owner, mi.desc, cargs, new String[]{owner, method});
                    } catch (Throwable t) {
                        po.resolved = Emulator.UNKNOWN;
                    }
                } else if (po.resolved == null) {
                    po.resolved = Emulator.UNKNOWN;
                }
                return null; // <init> always returns void
            }
            if ((op == Opcodes.INVOKEVIRTUAL || op == Opcodes.INVOKEINTERFACE) && !vals.isEmpty()
                    && vals.get(0).known() && vals.get(0).v instanceof PendingObj po
                    && po.resolved != null && po.resolved != Emulator.UNKNOWN
                    && ctx.instanceDecryptors.contains(mi.owner + "." + mi.name + mi.desc)) {
                boolean argsKnown = true;
                for (int i = 1; i < vals.size() && argsKnown; i++) {
                    CV v = vals.get(i);
                    argsKnown = v.known() && (v.v == null || !v.v.getClass().isArray());
                }
                if (argsKnown) {
                    Object[] cargs = new Object[vals.size() - 1];
                    for (int i = 1; i < vals.size(); i++) cargs[i - 1] = vals.get(i).v;
                    String key = owner + "." + method + "|inst|" + mi.owner + "." + mi.name + mi.desc + Arrays.deepToString(cargs);
                    Object cached = ctx.callCache.computeIfAbsent(key, kk -> {
                        try {
                            Object o = ctx.emu.callInstance(mi.owner, mi.name, mi.desc, po.resolved, cargs, true, new String[]{owner, method});
                            Type rtt = Type.getReturnType(mi.desc);
                            if (rtt.getSort() == Type.INT && o instanceof Integer) return o;
                            if (rtt.getSort() == Type.LONG && o instanceof Long) return o;
                            return o instanceof String && rtt.getSort() == Type.OBJECT ? o : Emulator.UNKNOWN;
                        } catch (Throwable t) {
                            return Emulator.UNKNOWN;
                        }
                    });
                    return record(in, new CV(rt.getSize(), cached));
                }
            }
            if (observe) {
                List<String> targets = ctx.callTargets(mi);
                if (targets != null)
                    for (String key : targets) {
                        // a recursive call of a method not yet specialised says nothing yet (checked next round)
                        if (selfUnbound && key.equals(selfKey)) continue;
                        ctx.observe(key, vals, op == Opcodes.INVOKESTATIC ? 0 : 1);
                    }
            }
            // boxing a constant (ZKM packs keys as Long.valueOf(K) into Object[] parameters)
            if (op == Opcodes.INVOKESTATIC && mi.name.equals("valueOf") && vals.size() == 1 && vals.get(0).known()) {
                Object a0 = vals.get(0).v;
                if (mi.owner.equals("java/lang/Long") && mi.desc.equals("(J)Ljava/lang/Long;") && a0 instanceof Long) return record(in, new CV(1, a0));
                if (mi.owner.equals("java/lang/Integer") && mi.desc.equals("(I)Ljava/lang/Integer;") && a0 instanceof Integer) return record(in, new CV(1, a0));
            }
            if (rt.getSort() == Type.VOID) return null;
            CV unk = unknown(rt.getSize());
            for (CV v : vals) if (!v.known()) return record(in, unk);
            Object[] args = new Object[vals.size()];
            for (int i = 0; i < args.length; i++) args[i] = vals.get(i).v;
            if (op == Opcodes.INVOKESTATIC && ctx.decryptors.contains(mi.owner + "." + mi.name + mi.desc)) {
                for (Object a : args) if (a != null && a.getClass().isArray()) return record(in, unk);
                if (ctx.plainInput(mi.owner + "." + mi.name + mi.desc, args)) return record(in, unk);
                String key = owner + "." + method + "|" + mi.owner + "." + mi.name + mi.desc + Arrays.deepToString(args);
                Object r = ctx.callCache.computeIfAbsent(key, kk -> {
                    try {
                        Object o = ctx.emu.call(mi.owner, mi.name, mi.desc, args, new String[]{owner, method});
                        if (rt.getSort() == Type.INT && o instanceof Integer) return o;
                        if (rt.getSort() == Type.LONG && o instanceof Long) return o;
                        return o instanceof String && rt.getSort() == Type.OBJECT ? o : Emulator.UNKNOWN;
                    } catch (Throwable t) {
                        return Emulator.UNKNOWN;
                    }
                });
                return record(in, new CV(rt.getSize(), r));
            }
            if (op == Opcodes.INVOKESTATIC && jdkFoldable(mi)) {
                try {
                    Object r = switch (mi.name + mi.desc) {
                        case "parseInt(Ljava/lang/String;I)I" -> Integer.parseInt((String) args[0], (Integer) args[1]);
                        case "parseInt(Ljava/lang/String;)I" -> Integer.parseInt((String) args[0]);
                        case "parseLong(Ljava/lang/String;I)J" -> Long.parseLong((String) args[0], (Integer) args[1]);
                        case "parseLong(Ljava/lang/String;)J" -> Long.parseLong((String) args[0]);
                        case "reverse(I)I" -> Integer.reverse((Integer) args[0]);
                        case "reverse(J)J" -> Long.reverse((Long) args[0]);
                        case "rotateLeft(II)I" -> Integer.rotateLeft((Integer) args[0], (Integer) args[1]);
                        case "rotateRight(II)I" -> Integer.rotateRight((Integer) args[0], (Integer) args[1]);
                        case "rotateLeft(JI)J" -> Long.rotateLeft((Long) args[0], (Integer) args[1]);
                        case "rotateRight(JI)J" -> Long.rotateRight((Long) args[0], (Integer) args[1]);
                        case "intBitsToFloat(I)F" -> Float.intBitsToFloat((Integer) args[0]);
                        case "longBitsToDouble(J)D" -> Double.longBitsToDouble((Long) args[0]);
                        default -> null;
                    };
                    return record(in, r == null ? unk : new CV(rt.getSize(), r));
                } catch (RuntimeException e) {
                    return record(in, unk);
                }
            }
            // unboxing a known boxed number (number pools are Object[] of Long/Integer)
            if (op == Opcodes.INVOKEVIRTUAL && args.length == 1 && args[0] instanceof Number n && mi.desc.startsWith("()")) {
                Object r = switch (mi.name) {
                    case "intValue" -> n.intValue();
                    case "longValue" -> n.longValue();
                    case "floatValue" -> n.floatValue();
                    case "doubleValue" -> n.doubleValue();
                    default -> null;
                };
                return record(in, r == null ? unk : new CV(rt.getSize(), r));
            }
            if (op == Opcodes.INVOKEVIRTUAL && args.length == 1 && args[0] instanceof String s && mi.owner.equals("java/lang/String")) {
                Object r = switch (mi.name + mi.desc) {
                    case "hashCode()I" -> s.hashCode();
                    case "length()I" -> s.length();
                    case "intern()Ljava/lang/String;", "toString()Ljava/lang/String;" -> s;
                    default -> null;
                };
                return record(in, r == null ? unk : new CV(rt.getSize(), r));
            }
            return record(in, unk);
        }

        @Override public void returnOperation(AbstractInsnNode in, CV v, CV expected) {}

        @Override public CV merge(CV a, CV b) {
            if (a.equals(b)) return a;
            return unknown(Math.min(a.size, b.size));
        }
    }

    private static Object normalise(Object v, Type t) {
        if (v instanceof Character c) return (int) c;
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof Byte b) return (int) b;
        if (v instanceof Short s) return (int) s;
        return v;
    }

    /** What FCMP/DCMP leave on the stack: -0.0 equals 0.0, NaN gives the value the instruction names. */
    static int compare(double a, double b, boolean nanIsGreater) {
        return a > b ? 1 : a == b ? 0 : a < b ? -1 : nanIsGreater ? 1 : -1;
    }

    static Object arith(int op, Object a, Object b) {
        switch (op) {
            case Opcodes.IADD: return (Integer) a + (Integer) b;
            case Opcodes.ISUB: return (Integer) a - (Integer) b;
            case Opcodes.IMUL: return (Integer) a * (Integer) b;
            case Opcodes.IDIV: return (Integer) b == 0 ? null : (Integer) a / (Integer) b;
            case Opcodes.IREM: return (Integer) b == 0 ? null : (Integer) a % (Integer) b;
            case Opcodes.ISHL: return (Integer) a << (Integer) b;
            case Opcodes.ISHR: return (Integer) a >> (Integer) b;
            case Opcodes.IUSHR: return (Integer) a >>> (Integer) b;
            case Opcodes.IAND: return (Integer) a & (Integer) b;
            case Opcodes.IOR: return (Integer) a | (Integer) b;
            case Opcodes.IXOR: return (Integer) a ^ (Integer) b;
            case Opcodes.LADD: return (Long) a + (Long) b;
            case Opcodes.LSUB: return (Long) a - (Long) b;
            case Opcodes.LMUL: return (Long) a * (Long) b;
            case Opcodes.LDIV: return (Long) b == 0 ? null : (Long) a / (Long) b;
            case Opcodes.LREM: return (Long) b == 0 ? null : (Long) a % (Long) b;
            case Opcodes.LSHL: return (Long) a << (Integer) b;
            case Opcodes.LSHR: return (Long) a >> (Integer) b;
            case Opcodes.LUSHR: return (Long) a >>> (Integer) b;
            case Opcodes.LAND: return (Long) a & (Long) b;
            case Opcodes.LOR: return (Long) a | (Long) b;
            case Opcodes.LXOR: return (Long) a ^ (Long) b;
            case Opcodes.FADD: return (Float) a + (Float) b;
            case Opcodes.FSUB: return (Float) a - (Float) b;
            case Opcodes.FMUL: return (Float) a * (Float) b;
            case Opcodes.FDIV: return (Float) a / (Float) b;
            case Opcodes.FREM: return (Float) a % (Float) b;
            case Opcodes.DADD: return (Double) a + (Double) b;
            case Opcodes.DSUB: return (Double) a - (Double) b;
            case Opcodes.DMUL: return (Double) a * (Double) b;
            case Opcodes.DDIV: return (Double) a / (Double) b;
            case Opcodes.DREM: return (Double) a % (Double) b;
            default: return null;
        }
    }

    // ------------------------------------------------------------------ rewriting

    private static boolean fold(Ctx ctx, ClassNode cn, MethodNode m, Deobf.Stats stats) throws AnalyzerException {
        m.maxStack += 16; // stale after earlier rewrites; recomputed on write (COMPUTE_MAXS)
        Interp interp = new Interp(ctx, cn.name, m.name);
        if (m.name.equals("<clinit>")) interp.clinit = m;
        interp.bind(m);
        org.objectweb.asm.tree.analysis.Analyzer<CV> an = new org.objectweb.asm.tree.analysis.Analyzer<>(interp);
        Frame<CV>[] frames = an.analyze(cn.name, m);
        AbstractInsnNode[] insns = m.instructions.toArray();
        boolean changed = false;
        // specialised key parameters: every caller passes this constant, so the method reads it as one
        if (!interp.paramSlots.isEmpty())
            for (AbstractInsnNode in : insns)
                if (in instanceof VarInsnNode v && (v.getOpcode() == Opcodes.ILOAD || v.getOpcode() == Opcodes.LLOAD) && interp.paramSlots.contains(v.var)) {
                    Object val = interp.paramValues[interp.slotToArg[v.var]];
                    if (v.getOpcode() == Opcodes.ILOAD ? !(val instanceof Integer) : !(val instanceof Long)) continue;
                    m.instructions.set(in, push(val));
                    stats.numbersFolded++;
                    changed = true;
                }
        for (int i = 0; i < insns.length; i++) {
            AbstractInsnNode in = insns[i];
            Object v = interp.results.get(in);
            if (v == null || v == CONFLICT || v == Emulator.UNKNOWN || frames[i] == null) continue;
            int op = in.getOpcode();
            boolean isString = v instanceof String;
            if (op == Opcodes.AALOAD && !isString) continue; // boxed pool entries: wait for the unboxing call
            // calls returning an object (Long.valueOf ...) keep their boxed result; only primitives/strings become constants
            if (in instanceof MethodInsnNode mr && Type.getReturnType(mr.desc).getSort() == Type.OBJECT && !isString) continue;
            if (in instanceof MethodInsnNode ms && isString && !Type.getReturnType(ms.desc).getDescriptor().equals("Ljava/lang/String;")) continue;
            if (!(isString || v instanceof Integer || v instanceof Long || v instanceof Float || v instanceof Double)) continue;
            if (isString && !encodable((String) v)) continue;
            if (!isString && in instanceof MethodInsnNode && !feedsMaths(in)) continue;
            // the folded instruction's operands
            int inputs = inputCount(in);
            if (inputs < 0) continue;
            Frame<CV> f = frames[i];
            if (f.getStackSize() < inputs) continue;
            InsnList repl = new InsnList();
            for (int k = 0; k < inputs; k++)
                repl.add(new InsnNode(f.getStack(f.getStackSize() - 1 - k).getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
            repl.add(push(v));
            m.instructions.insert(in, repl);
            m.instructions.remove(in);
            changed = true;
            if (isString) stats.decrypted++;
            else stats.numbersFolded++;
        }
        // branches whose condition the data flow knows on every path (DashO's "switch (Integer.parseInt(s))" with s
        // always "0", opaque "switch (0)", key-dependent tests): fold them so the dead side disappears
        for (int i = 0; i < insns.length; i++) {
            AbstractInsnNode in = insns[i];
            Frame<CV> f = frames[i];
            if (f == null) continue;
            int op = in.getOpcode();
            int h = f.getStackSize();
            LabelNode target = null;
            int pops = 0;
            boolean decided = false;
            if ((op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH) && h >= 1 && f.getStack(h - 1).known() && f.getStack(h - 1).v instanceof Integer k) {
                if (in instanceof TableSwitchInsnNode t) target = k < t.min || k > t.max ? t.dflt : t.labels.get(k - t.min);
                else {
                    LookupSwitchInsnNode t = (LookupSwitchInsnNode) in;
                    int idx = t.keys.indexOf(k);
                    target = idx < 0 ? t.dflt : t.labels.get(idx);
                }
                pops = 1;
                decided = true;
            } else if (op >= Opcodes.IFEQ && op <= Opcodes.IFLE && h >= 1 && f.getStack(h - 1).v instanceof Integer k) {
                boolean taken = switch (op) {
                    case Opcodes.IFEQ -> k == 0; case Opcodes.IFNE -> k != 0; case Opcodes.IFLT -> k < 0;
                    case Opcodes.IFGE -> k >= 0; case Opcodes.IFGT -> k > 0; default -> k <= 0;
                };
                target = taken ? ((JumpInsnNode) in).label : null;
                pops = 1;
                decided = true;
            } else if (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ICMPLE && h >= 2
                    && f.getStack(h - 1).v instanceof Integer b && f.getStack(h - 2).v instanceof Integer a) {
                boolean taken = switch (op) {
                    case Opcodes.IF_ICMPEQ -> a.intValue() == b.intValue(); case Opcodes.IF_ICMPNE -> a.intValue() != b.intValue();
                    case Opcodes.IF_ICMPLT -> a < b; case Opcodes.IF_ICMPGE -> a >= b; case Opcodes.IF_ICMPGT -> a > b; default -> a <= b;
                };
                target = taken ? ((JumpInsnNode) in).label : null;
                pops = 2;
                decided = true;
            } else if ((op == Opcodes.IFNULL || op == Opcodes.IFNONNULL) && h >= 1 && f.getStack(h - 1).v instanceof String) {
                target = op == Opcodes.IFNONNULL ? ((JumpInsnNode) in).label : null; // a string constant is never null
                pops = 1;
                decided = true;
            }
            if (!decided) continue;
            InsnList repl = new InsnList();
            for (int k = 0; k < pops; k++) repl.add(new InsnNode(Opcodes.POP));
            if (target != null) repl.add(new JumpInsnNode(Opcodes.GOTO, target));
            m.instructions.insert(in, repl);
            m.instructions.remove(in);
            stats.branchesFolded++;
            changed = true;
        }
        if (changed) cleanPops(m);
        return changed;
    }

    // ------------------------------------------------------------------ strings decrypted on first use

    /**
     * {@code (pool[3] != null ? pool[3] : (pool[3] = "text"))}, the shape a decrypt-once cache has after its call was
     * replaced by the text. The slot is empty or holds that text, so the whole expression is the text.
     */
    private static void openLazyPools(Ctx ctx, ClassNode cn) {
        record Site(MethodNode m, List<AbstractInsnNode> code, LdcInsnNode text) {}
        for (FieldNode f : cn.fields) {
            if (!f.desc.equals("[Ljava/lang/String;") || (f.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) continue;
            Map<Integer, List<Site>> sites = new HashMap<>();
            Map<Integer, String> texts = new HashMap<>();
            Set<Integer> open = new HashSet<>(); // slots something else may fill
            boolean known = true;
            for (MethodNode m : cn.methods) {
                Set<AbstractInsnNode> done = Collections.newSetFromMap(new IdentityHashMap<>());
                for (AbstractInsnNode in : m.instructions) {
                    if (!poolRef(in, cn, f) || in.getOpcode() == Opcodes.PUTSTATIC && m.name.equals("<clinit>") || done.contains(in)) continue;
                    AbstractInsnNode at = next(in);
                    Integer k = at == null ? null : FlowClean.intConst(at);
                    List<AbstractInsnNode> code = k == null ? null : cacheSite(in, cn, f, k);
                    if (code == null) {
                        if (k == null) known = false; else open.add(k);
                        continue;
                    }
                    done.addAll(code);
                    LdcInsnNode text = (LdcInsnNode) code.get(6);
                    String before = texts.putIfAbsent(k, (String) text.cst);
                    if (before != null && !before.equals(text.cst)) open.add(k);
                    sites.computeIfAbsent(k, x -> new ArrayList<>()).add(new Site(m, code, text));
                }
            }
            if (!known || sites.isEmpty() || !(ctx.emu.staticValue(cn.name, f.name) instanceof Object[] start)) continue;
            for (Map.Entry<Integer, List<Site>> e : sites.entrySet()) {
                int k = e.getKey();
                if (open.contains(k) || k < 0 || k >= start.length || start[k] != null && !start[k].equals(texts.get(k))) continue;
                for (Site s : e.getValue()) for (AbstractInsnNode in : s.code) if (in != s.text) s.m.instructions.remove(in);
            }
        }
    }

    private static boolean poolRef(AbstractInsnNode in, ClassNode cn, FieldNode f) {
        return in instanceof FieldInsnNode g && g.owner.equals(cn.name) && g.name.equals(f.name) && g.desc.equals(f.desc);
    }

    /** getstatic, k, aaload, dup, ifnonnull L, pop, ldc, dup, getstatic, swap, k, swap, aastore, L: */
    private static List<AbstractInsnNode> cacheSite(AbstractInsnNode first, ClassNode cn, FieldNode f, int k) {
        int[] shape = {Opcodes.GETSTATIC, -1, Opcodes.AALOAD, Opcodes.DUP, Opcodes.IFNONNULL, Opcodes.POP, Opcodes.LDC, Opcodes.DUP, Opcodes.GETSTATIC,
                Opcodes.SWAP, -1, Opcodes.SWAP, Opcodes.AASTORE};
        List<AbstractInsnNode> code = new ArrayList<>();
        AbstractInsnNode in = first;
        for (int s : shape) {
            if (in == null || (s == -1 ? !Integer.valueOf(k).equals(FlowClean.intConst(in)) : in.getOpcode() != s)) return null;
            code.add(in);
            in = next(in);
        }
        if (!(((LdcInsnNode) code.get(6)).cst instanceof String) || !poolRef(code.get(8), cn, f)) return null;
        for (AbstractInsnNode p = code.get(12).getNext(); p != null && p.getOpcode() < 0; p = p.getNext())
            if (p == ((JumpInsnNode) code.get(4)).label) return code;
        return null;
    }

    // ------------------------------------------------------------------ strings assembled byte by byte

    /**
     * {@code byte[] b = new byte[32]; b[13] = 28; b[6] = 116; ... new String(b)} (Bozar and friends): the array is
     * built from constants in straight-line code, so the text is known. The whole construction is replaced by the
     * literal when the array variable is used for nothing else.
     */
    private static boolean foldArrayStrings(MethodNode m, Deobf.Stats stats) {
        boolean has = false;
        for (AbstractInsnNode in : m.instructions)
            if (in instanceof MethodInsnNode mi && mi.owner.equals("java/lang/String") && mi.name.equals("<init>")
                    && (mi.desc.equals("([B)V") || mi.desc.equals("([C)V"))) { has = true; break; }
        if (!has) return false;
        Set<LabelNode> targets = new HashSet<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof JumpInsnNode j) targets.add(j.label);
            else if (in instanceof TableSwitchInsnNode t) { targets.add(t.dflt); targets.addAll(t.labels); }
            else if (in instanceof LookupSwitchInsnNode t) { targets.add(t.dflt); targets.addAll(t.labels); }
        }
        for (TryCatchBlockNode t : m.tryCatchBlocks) { targets.add(t.start); targets.add(t.end); targets.add(t.handler); }

        record Site(int var, List<AbstractInsnNode> build, List<AbstractInsnNode> ctor, String text) {}
        List<Site> sites = new ArrayList<>();
        for (AbstractInsnNode start : m.instructions.toArray()) {
            if (start.getOpcode() != Opcodes.NEWARRAY) continue;
            int type = ((IntInsnNode) start).operand;
            if (type != Opcodes.T_BYTE && type != Opcodes.T_CHAR) continue;
            AbstractInsnNode sizeIn = prevReal(start);
            Object size = sizeIn == null ? null : constOf(sizeIn);
            if (!(size instanceof Integer n) || n < 0 || n > 20_000) continue;
            AbstractInsnNode st = nextReal(start, targets);
            if (st == null || st.getOpcode() != Opcodes.ASTORE) continue;
            int var = ((VarInsnNode) st).var;
            int[] data = new int[n];
            List<AbstractInsnNode> build = new ArrayList<>(List.of(sizeIn, start, st));
            AbstractInsnNode p = nextReal(st, targets);
            boolean ok = true;
            // ALOAD var; idx; value; BASTORE/CASTORE
            while (p != null && p.getOpcode() == Opcodes.ALOAD && ((VarInsnNode) p).var == var) {
                AbstractInsnNode a = nextReal(p, targets), b = a == null ? null : nextReal(a, targets), s = b == null ? null : nextReal(b, targets);
                if (a == null || b == null || s == null) { ok = false; break; }
                if (s.getOpcode() != Opcodes.BASTORE && s.getOpcode() != Opcodes.CASTORE) break; // e.g. the ctor's ALOAD
                Object idx = constOf(a), val = constOf(b);
                if (!(idx instanceof Integer i) || !(val instanceof Integer v) || i < 0 || i >= n) { ok = false; break; }
                data[i] = type == Opcodes.T_BYTE ? (byte) (int) v : (char) (int) v;
                build.addAll(List.of(p, a, b, s));
                p = nextReal(s, targets);
            }
            if (!ok || p == null || p.getOpcode() != Opcodes.NEW || !((TypeInsnNode) p).desc.equals("java/lang/String")) continue;
            AbstractInsnNode dup = nextReal(p, targets), load = dup == null ? null : nextReal(dup, targets), init = load == null ? null : nextReal(load, targets);
            if (dup == null || dup.getOpcode() != Opcodes.DUP || load == null || load.getOpcode() != Opcodes.ALOAD || ((VarInsnNode) load).var != var
                    || !(init instanceof MethodInsnNode mi) || !mi.owner.equals("java/lang/String") || !mi.name.equals("<init>")
                    || !mi.desc.equals(type == Opcodes.T_BYTE ? "([B)V" : "([C)V")) continue;
            String text;
            if (type == Opcodes.T_BYTE) {
                byte[] bytes = new byte[n];
                for (int i = 0; i < n; i++) bytes[i] = (byte) data[i];
                text = new String(bytes, java.nio.charset.Charset.defaultCharset());
                if (!new String(bytes, java.nio.charset.StandardCharsets.UTF_8).equals(text)) continue; // platform dependent: leave it
            } else {
                char[] cs = new char[n];
                for (int i = 0; i < n; i++) cs[i] = (char) data[i];
                text = new String(cs);
            }
            if (!encodable(text)) continue;
            sites.add(new Site(var, build, List.of(p, dup, load, init), text));
        }
        if (sites.isEmpty()) return false;
        // only when the array variable is used exclusively by these constructions
        Map<Integer, Integer> uses = new HashMap<>(), siteUses = new HashMap<>();
        for (AbstractInsnNode in : m.instructions)
            if (in instanceof VarInsnNode v && (v.getOpcode() == Opcodes.ALOAD || v.getOpcode() == Opcodes.ASTORE)) uses.merge(v.var, 1, Integer::sum);
        for (Site s : sites) {
            int c = 0;
            for (AbstractInsnNode in : s.build) if (in instanceof VarInsnNode) c++;
            siteUses.merge(s.var, c + 1, Integer::sum);
        }
        boolean changed = false;
        for (Site s : sites) {
            if (!uses.get(s.var).equals(siteUses.get(s.var))) continue;
            for (AbstractInsnNode in : s.build) m.instructions.remove(in);
            m.instructions.insert(s.ctor.get(3), new LdcInsnNode(s.text));
            for (AbstractInsnNode in : s.ctor) m.instructions.remove(in);
            stats.decrypted++;
            changed = true;
        }
        if (changed) cleanPops(m);
        return changed;
    }

    private static AbstractInsnNode nextReal(AbstractInsnNode in, Set<LabelNode> targets) {
        AbstractInsnNode p = in.getNext();
        while (p != null && p.getOpcode() < 0) {
            if (p instanceof LabelNode l && targets.contains(l)) return null;
            p = p.getNext();
        }
        return p;
    }

    private static Object constOf(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return ((IntInsnNode) in).operand;
        if (op == Opcodes.LDC && ((LdcInsnNode) in).cst instanceof Integer i) return i;
        return null;
    }

    private static int inputCount(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op == Opcodes.GETSTATIC) return 0;
        if (in instanceof MethodInsnNode mi) return Type.getArgumentTypes(mi.desc).length + (op == Opcodes.INVOKESTATIC ? 0 : 1);
        if (op >= Opcodes.IALOAD && op <= Opcodes.SALOAD) return 2;
        if (isArith(op) || op == Opcodes.LCMP) return 2;
        if (op >= Opcodes.INEG && op <= Opcodes.DNEG || op >= Opcodes.I2L && op <= Opcodes.I2S) return 1;
        return -1;
    }

    private static boolean encodable(String s) {
        if (s.length() > 20_000) return false;
        int bytes = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            bytes += c >= 1 && c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
        }
        return bytes < 65_535;
    }

    static AbstractInsnNode push(Object v) {
        if (v instanceof Integer i) {
            if (i >= -1 && i <= 5) return new InsnNode(Opcodes.ICONST_0 + i);
            if (i >= Byte.MIN_VALUE && i <= Byte.MAX_VALUE) return new IntInsnNode(Opcodes.BIPUSH, i);
            if (i >= Short.MIN_VALUE && i <= Short.MAX_VALUE) return new IntInsnNode(Opcodes.SIPUSH, i);
        }
        if (v instanceof Long l && (l == 0L || l == 1L)) return new InsnNode(Opcodes.LCONST_0 + (int) (long) l);
        return new LdcInsnNode(v);
    }

    /** Drops side-effect-free operand computations whose result is now discarded. */
    static void cleanPops(MethodNode m) {
        // stores to locals that are never read again (the pool copy "String[] p = a;" once every p[i] is folded)
        Set<Integer> loaded = new HashSet<>();
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof VarInsnNode v && (v.getOpcode() < Opcodes.ISTORE || v.getOpcode() == Opcodes.RET)) loaded.add(v.var);
            if (in instanceof IincInsnNode ii) loaded.add(ii.var);
        }
        for (AbstractInsnNode in : m.instructions.toArray())
            if (in instanceof VarInsnNode v && v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE && !loaded.contains(v.var) && !FlowClean.catches(m, in))
                m.instructions.set(in, new InsnNode(v.getOpcode() == Opcodes.LSTORE || v.getOpcode() == Opcodes.DSTORE ? Opcodes.POP2 : Opcodes.POP));
        boolean again = true;
        int guard = 0;
        while (again && guard++ < 50) {
            again = false;
            for (AbstractInsnNode in : m.instructions.toArray()) {
                int op = in.getOpcode();
                if (op != Opcodes.POP && op != Opcodes.POP2) continue;
                if (in.getPrevious() == null) continue;
                AbstractInsnNode p = prevReal(in);
                if (p == null || p.getNext() == null) continue;
                int popSize = op == Opcodes.POP2 ? 2 : 1;
                int po = p.getOpcode();
                Integer produced = pureProducerSize(p);
                if (produced != null) {
                    if (produced != popSize) continue;
                    m.instructions.remove(p);
                    m.instructions.remove(in);
                    again = true;
                    continue;
                }
                if (po == Opcodes.DUP && popSize == 1 || po == Opcodes.DUP2 && popSize == 2) {
                    m.instructions.remove(p);
                    m.instructions.remove(in);
                    again = true;
                    continue;
                }
                int[] ops = operandSizes(po);
                if (ops == null || resultSize(po) != popSize) continue;
                InsnList pops = new InsnList();
                for (int k = ops.length - 1; k >= 0; k--) pops.add(new InsnNode(ops[k] == 2 ? Opcodes.POP2 : Opcodes.POP));
                m.instructions.insert(in, pops);
                m.instructions.remove(p);
                m.instructions.remove(in);
                again = true;
            }
        }
    }

    /**
     * Deletes runs of side-effect-free stack operations whose net effect is nothing (DashO's
     * {@code bipush 10; bipush 9; pop; pop; iconst_3; dup; dup_x1; pop; pop ...}). Each run is simulated symbolically from
     * the analysed stack at its start; it is removed only when the stack afterwards holds exactly the same entries.
     */
    static void removeNoOpRuns(MethodNode m) {
        if (m.instructions.size() == 0) return;
        org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.BasicValue>[] frames;
        try {
            m.maxStack += 16;
            frames = new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.BasicInterpreter()).analyze("x", m);
        } catch (Exception e) {
            return;
        }
        AbstractInsnNode[] insns = m.instructions.toArray();
        Set<LabelNode> referenced = new HashSet<>();
        for (AbstractInsnNode in : insns) {
            if (in instanceof JumpInsnNode j) referenced.add(j.label);
            else if (in instanceof TableSwitchInsnNode t) { referenced.add(t.dflt); referenced.addAll(t.labels); }
            else if (in instanceof LookupSwitchInsnNode t) { referenced.add(t.dflt); referenced.addAll(t.labels); }
        }
        for (TryCatchBlockNode t : m.tryCatchBlocks) { referenced.add(t.start); referenced.add(t.end); referenced.add(t.handler); }
        boolean[] gone = new boolean[insns.length];
        for (int a = 0; a < insns.length; a++) {
            if (gone[a] || frames[a] == null || insns[a].getOpcode() < 0) continue;
            // symbolic stack: the real entries at the start (by identity), sizes from the frame
            List<Object[]> st = new ArrayList<>(); // {token, size}
            org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.BasicValue> f = frames[a];
            for (int i = 0; i < f.getStackSize(); i++) st.add(new Object[]{new Object(), f.getStack(i).getSize()});
            List<Object[]> initial = new ArrayList<>(st);
            int best = -1;
            for (int b = a; b < insns.length; b++) {
                AbstractInsnNode in = insns[b];
                if (in instanceof LabelNode l) { if (referenced.contains(l)) break; continue; }
                if (in.getOpcode() < 0) continue; // line numbers, frames
                if (!simulate(in, st)) break;
                if (st.size() == initial.size()) {
                    boolean same = true;
                    for (int i = 0; i < st.size(); i++) if (st.get(i) != initial.get(i)) { same = false; break; }
                    if (same) best = b;
                }
            }
            if (best < 0) continue;
            for (int k = a; k <= best; k++) if (insns[k].getOpcode() >= 0) { m.instructions.remove(insns[k]); gone[k] = true; }
            a = best;
        }
    }

    /** One pure stack instruction on the symbolic stack; false when the instruction is not pure or shapes don't fit. */
    private static boolean simulate(AbstractInsnNode in, List<Object[]> st) {
        int op = in.getOpcode();
        Integer push = pureProducerSize(in);
        if (push != null && op != Opcodes.GETSTATIC) { st.add(new Object[]{new Object(), push}); return true; }
        try {
            switch (op) {
                case Opcodes.NOP: return true;
                case Opcodes.POP: return pop(st, 1) != null;
                case Opcodes.POP2: {
                    Object[] t = st.get(st.size() - 1);
                    if ((int) t[1] == 2) { st.remove(st.size() - 1); return true; }
                    return pop(st, 1) != null && pop(st, 1) != null;
                }
                case Opcodes.DUP: {
                    Object[] t = st.get(st.size() - 1);
                    if ((int) t[1] != 1) return false;
                    st.add(t);
                    return true;
                }
                case Opcodes.DUP_X1: {
                    Object[] v1 = pop(st, 1), v2 = pop(st, 1);
                    if (v1 == null || v2 == null) return false;
                    st.add(v1); st.add(v2); st.add(v1);
                    return true;
                }
                case Opcodes.DUP_X2: {
                    Object[] v1 = pop(st, 1);
                    if (v1 == null) return false;
                    Object[] v2 = st.remove(st.size() - 1);
                    if ((int) v2[1] == 2) { st.add(v1); st.add(v2); st.add(v1); return true; }
                    Object[] v3 = pop(st, 1);
                    if (v3 == null) return false;
                    st.add(v1); st.add(v3); st.add(v2); st.add(v1);
                    return true;
                }
                case Opcodes.DUP2: {
                    Object[] v1 = st.get(st.size() - 1);
                    if ((int) v1[1] == 2) { st.add(v1); return true; }
                    Object[] v2 = st.get(st.size() - 2);
                    if ((int) v2[1] != 1) return false;
                    st.add(v2); st.add(v1);
                    return true;
                }
                case Opcodes.SWAP: {
                    Object[] v1 = pop(st, 1), v2 = pop(st, 1);
                    if (v1 == null || v2 == null) return false;
                    st.add(v1); st.add(v2);
                    return true;
                }
                default: break;
            }
        } catch (IndexOutOfBoundsException e) {
            return false;
        }
        // arithmetic/conversions without exceptions: consume operands, produce a new value
        int[] ops = operandSizesPure(op);
        if (ops == null) return false;
        for (int k = ops.length - 1; k >= 0; k--) if (pop(st, ops[k]) == null) return false;
        st.add(new Object[]{new Object(), resultSizeOf(op)});
        return true;
    }

    private static Object[] pop(List<Object[]> st, int size) {
        if (st.isEmpty()) return null;
        Object[] t = st.get(st.size() - 1);
        if ((int) t[1] != size) return null;
        return st.remove(st.size() - 1);
    }

    private static int[] operandSizesPure(int op) {
        if (op == Opcodes.IDIV || op == Opcodes.IREM || op == Opcodes.LDIV || op == Opcodes.LREM || op == Opcodes.CHECKCAST) return null; // may throw
        return operandSizes(op);
    }

    static int resultSizeOf(int op) {
        return op == Opcodes.LCMP || op == Opcodes.FCMPL || op == Opcodes.FCMPG || op == Opcodes.DCMPL || op == Opcodes.DCMPG ? 1 : resultSize(op);
    }

    private static Integer pureProducerSize(AbstractInsnNode p) {
        int op = p.getOpcode();
        if (op == Opcodes.ACONST_NULL || op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5 || op >= Opcodes.FCONST_0 && op <= Opcodes.FCONST_2
                || op == Opcodes.BIPUSH || op == Opcodes.SIPUSH || op == Opcodes.ILOAD || op == Opcodes.FLOAD || op == Opcodes.ALOAD) return 1;
        if (op == Opcodes.LCONST_0 || op == Opcodes.LCONST_1 || op == Opcodes.DCONST_0 || op == Opcodes.DCONST_1
                || op == Opcodes.LLOAD || op == Opcodes.DLOAD) return 2;
        if (op == Opcodes.LDC) {
            Object c = ((LdcInsnNode) p).cst;
            return c instanceof Long || c instanceof Double ? 2 : 1;
        }
        if (op == Opcodes.GETSTATIC) return Type.getType(((FieldInsnNode) p).desc).getSize();
        return null;
    }

    static int[] operandSizes(int op) {
        return switch (op) {
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.ISHL, Opcodes.ISHR,
                 Opcodes.IUSHR, Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM -> new int[]{1, 1};
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.DADD, Opcodes.DSUB,
                 Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM, Opcodes.LCMP, Opcodes.DCMPL, Opcodes.DCMPG -> new int[]{2, 2};
            case Opcodes.FCMPL, Opcodes.FCMPG -> new int[]{1, 1};
            case Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR -> new int[]{2, 1};
            case Opcodes.INEG, Opcodes.FNEG, Opcodes.I2B, Opcodes.I2C, Opcodes.I2S, Opcodes.I2F, Opcodes.F2I, Opcodes.I2L, Opcodes.I2D,
                 Opcodes.F2L, Opcodes.F2D, Opcodes.CHECKCAST -> new int[]{1};
            case Opcodes.LNEG, Opcodes.DNEG, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F -> new int[]{2};
            default -> null;
        };
    }

    private static int resultSize(int op) {
        return switch (op) {
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.DADD, Opcodes.DSUB,
                 Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LNEG, Opcodes.DNEG,
                 Opcodes.I2L, Opcodes.I2D, Opcodes.F2L, Opcodes.F2D, Opcodes.L2D, Opcodes.D2L -> 2;
            default -> 1;
        };
    }
}
