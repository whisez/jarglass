package com.jarglass.engine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.util.*;

/**
 * Whole-jar control-flow cleanup that runs before decompilation (ZKM / Zelix style flow obfuscation):
 * <ol>
 *   <li>fake exception handlers — {@code catch (X e) { throw a(e); }} where {@code a} returns its argument —
 *       are removed together with the code only they reach (rethrowing the same exception is what happens
 *       without the handler, so this is exact);</li>
 *   <li>opaque predicates on the protector's global flag ({@code String[] f = Flag.get(); ... if (f != null)})
 *       are folded to the flag's normal (unset) value;</li>
 *   <li>after string/number decryption ({@link #strip}): unused protector helpers, write-only pool fields and the
 *       decryption loops of static initialisers are deleted.</li>
 * </ol>
 */
final class FlowClean {
    private FlowClean() {}

    private static final boolean DEBUG = System.getenv("JARGLASS_DEBUG_DECRYPT") != null;

    static final class Stats {
        int fakeHandlers, opaque, methodsRemoved, fieldsRemoved, clinitInsns, lambdas;
    }

    // ================================================================== pass 1: before decryption

    static void apply(Map<String, byte[]> entries, Stats stats) {
        Map<String, ClassNode> classes = parse(entries);
        if (classes.isEmpty()) return;
        Set<String> identity = identityMethods(classes);
        Map<String, String> flagGetters = new HashMap<>();
        Set<String> flags = flagFields(classes, flagGetters);
        Set<ClassNode> changed = new HashSet<>();
        Set<String> lambdaBootstraps = lambdaBootstraps(classes);
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods) {
                if (m.instructions.size() == 0) continue;
                boolean c = false;
                try {
                    if (!lambdaBootstraps.isEmpty()) c |= restoreLambdas(m, lambdaBootstraps, stats);
                    c |= dropHandlerNullChecks(m, stats);
                    c |= removeUncatchableHandlers(m, classes, stats);
                    c |= removeFakeHandlers(m, identity, stats);
                    c |= foldFlagPredicates(m, flags, flagGetters, stats);
                } catch (Throwable ignored) {}
                if (c) changed.add(cn);
            }
        write(entries, classes, changed);
    }

    static final String METAFACTORY_DESC = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
            + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
    static final String ALT_METAFACTORY_DESC = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;";

    /**
     * Bootstrap methods in the jar that only forward to LambdaMetafactory (protectors route every lambda through
     * their own bootstrap so decompilers cannot show it): same signature as metafactory/altMetafactory, and the
     * body names LambdaMetafactory.
     */
    private static Set<String> lambdaBootstraps(Map<String, ClassNode> classes) {
        Set<String> out = new HashSet<>();
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods) {
                if ((m.access & Opcodes.ACC_STATIC) == 0 || !(m.desc.equals(METAFACTORY_DESC) || m.desc.equals(ALT_METAFACTORY_DESC))) continue;
                boolean names = false;
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof LdcInsnNode l && l.cst instanceof Type t && t.getInternalName().equals("java/lang/invoke/LambdaMetafactory")) names = true;
                    if (in instanceof MethodInsnNode mi && mi.owner.equals("java/lang/invoke/LambdaMetafactory")) names = true;
                }
                if (names) out.add(cn.name + "." + m.name + m.desc);
            }
        return out;
    }

    private static boolean restoreLambdas(MethodNode m, Set<String> bootstraps, Stats stats) {
        boolean any = false;
        for (AbstractInsnNode in : m.instructions) {
            if (!(in instanceof InvokeDynamicInsnNode d)) continue;
            org.objectweb.asm.Handle b = d.bsm;
            if (!bootstraps.contains(b.getOwner() + "." + b.getName() + b.getDesc())) continue;
            boolean alt = b.getDesc().equals(ALT_METAFACTORY_DESC);
            if (!alt && (d.bsmArgs.length != 3 || !(d.bsmArgs[0] instanceof Type) || !(d.bsmArgs[1] instanceof org.objectweb.asm.Handle) || !(d.bsmArgs[2] instanceof Type)))
                continue;
            d.bsm = new org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", alt ? "altMetafactory" : "metafactory",
                    alt ? ALT_METAFACTORY_DESC : METAFACTORY_DESC, false);
            stats.lambdas++;
            any = true;
        }
        return any;
    }

    /**
     * A handler starts with the caught exception on the stack, which is never null; protectors test it anyway
     * ({@code L: dup; ifnull L}) to create loops decompilers cannot structure. The test is removed. Only applied when
     * every path into that DUP is the handler entry (or a GOTO chain from it).
     */
    private static boolean dropHandlerNullChecks(MethodNode m, Stats stats) {
        if (m.tryCatchBlocks.isEmpty()) return false;
        boolean any = false;
        Set<AbstractInsnNode> done = Collections.newSetFromMap(new IdentityHashMap<>());
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            AbstractInsnNode p = nextReal(t.handler);
            int hops = 0;
            while (p != null && p.getOpcode() == Opcodes.GOTO && hops++ < 4) p = nextReal(((JumpInsnNode) p).label);
            if (p == null || p.getOpcode() != Opcodes.DUP || done.contains(p)) continue;
            AbstractInsnNode j = after(p);
            if (j == null || j.getOpcode() != Opcodes.IFNULL) continue;
            // the IFNULL target may only loop back to this check (the protector's pattern) — then the exception
            // value reaching it is always the caught one
            AbstractInsnNode target = nextReal(((JumpInsnNode) j).label);
            int h2 = 0;
            while (target != null && target.getOpcode() == Opcodes.GOTO && h2++ < 4) target = nextReal(((JumpInsnNode) target).label);
            if (target != p) continue;
            done.add(p);
            m.instructions.remove(p);
            m.instructions.remove(j);
            stats.fakeHandlers++;
            any = true;
        }
        if (any) removeUnreachable(m);
        return any;
    }

    /** Exceptions the JVM itself raises from ordinary instructions (plus every Error, which can happen anywhere). */
    private static final List<Class<?>> VM_EXCEPTIONS = List.of(NullPointerException.class, ClassCastException.class,
            ArrayIndexOutOfBoundsException.class, ArrayStoreException.class, ArithmeticException.class,
            NegativeArraySizeException.class, IllegalMonitorStateException.class);

    /**
     * Try ranges that contain no call and no throw can only raise the JVM's own exceptions. A handler whose type
     * cannot catch any of those is unreachable — protectors wrap plain stores in such catches to break decompilers.
     */
    private static boolean removeUncatchableHandlers(MethodNode m, Map<String, ClassNode> classes, Stats stats) {
        if (m.tryCatchBlocks.isEmpty()) return false;
        // a compiler splits one try into several ranges; a quiet range of a handler that others can reach is not a fake
        Set<LabelNode> real = new HashSet<>();
        for (TryCatchBlockNode t : m.tryCatchBlocks) if (t.type == null || canCatchVmException(t.type, classes) || raises(t)) real.add(t.handler);
        int before = m.tryCatchBlocks.size();
        boolean any = m.tryCatchBlocks.removeIf(t -> !real.contains(t.handler));
        stats.fakeHandlers += before - m.tryCatchBlocks.size();
        if (any) removeUnreachable(m);
        return any;
    }

    private static boolean raises(TryCatchBlockNode t) {
        for (AbstractInsnNode p = t.start; p != null && p != t.end; p = p.getNext())
            if (p instanceof MethodInsnNode || p.getOpcode() == Opcodes.INVOKEDYNAMIC || p.getOpcode() == Opcodes.ATHROW) return true;
        return false;
    }

    private static boolean canCatchVmException(String type, Map<String, ClassNode> classes) {
        // a class of the jar: walk up to the first JDK class
        String t = type;
        int guard = 0;
        while (classes.containsKey(t) && guard++ < 32) {
            String sup = classes.get(t).superName;
            if (sup == null) return true;
            // a jar class extending a JDK exception is a *subtype* of it: it cannot catch NPE & co
            if (!classes.containsKey(sup)) return false;
            t = sup;
        }
        try {
            Class<?> c = Class.forName(type.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            if (c.isAssignableFrom(Error.class) || Error.class.isAssignableFrom(c)) return true;
            for (Class<?> vm : VM_EXCEPTIONS) if (c.isAssignableFrom(vm)) return true;
            return false;
        } catch (Throwable e) {
            return true; // unknown type: assume it can
        }
    }

    /** Static {@code (T)T} methods whose body is {@code aload_0; areturn}. */
    private static Set<String> identityMethods(Map<String, ClassNode> classes) {
        Set<String> out = new HashSet<>();
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods) {
                if ((m.access & Opcodes.ACC_STATIC) == 0) continue;
                Type[] at = Type.getArgumentTypes(m.desc);
                if (at.length != 1 || at[0].getSort() != Type.OBJECT || !Type.getReturnType(m.desc).equals(at[0])) continue;
                List<AbstractInsnNode> real = real(m);
                if (real.size() == 2 && real.get(0) instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == 0
                        && real.get(1).getOpcode() == Opcodes.ARETURN)
                    out.add(cn.name + "." + m.name + m.desc);
            }
        return out;
    }

    private static List<AbstractInsnNode> real(MethodNode m) {
        List<AbstractInsnNode> r = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) if (in.getOpcode() >= 0) r.add(in);
        return r;
    }

    private static AbstractInsnNode nextReal(AbstractInsnNode in) {
        AbstractInsnNode p = in;
        while (p != null && p.getOpcode() < 0) p = p.getNext();
        return p;
    }

    private static AbstractInsnNode after(AbstractInsnNode in) {
        return in == null ? null : nextReal(in.getNext());
    }

    /** {@code catch (X e) { throw identity(e); }} or {@code catch (X e) { throw e; }}: a no-op handler. */
    private static boolean removeFakeHandlers(MethodNode m, Set<String> identity, Stats stats) {
        if (m.tryCatchBlocks.isEmpty()) return false;
        Set<TryCatchBlockNode> fake = Collections.newSetFromMap(new IdentityHashMap<>());
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            AbstractInsnNode h = nextReal(t.handler);
            int hops = 0;
            while (h != null && hops++ < 8) {
                int op = h.getOpcode();
                if (op == Opcodes.GOTO) { h = nextReal(((JumpInsnNode) h).label); continue; }
                if (op == Opcodes.NOP || op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2) { h = after(h); continue; }
                break;
            }
            if (h == null) continue;
            if (h.getOpcode() == Opcodes.ATHROW
                    || h instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC && identity.contains(mi.owner + "." + mi.name + mi.desc)
                    && after(h) != null && after(h).getOpcode() == Opcodes.ATHROW)
                fake.add(t);
        }
        if (fake.isEmpty()) return false;
        // Without the handler, an exception from the range goes to the next matching entry that covers the throw
        // site; with it, to the next one covering the handler. Equal only if every later real entry overlapping the
        // range also covers the handler (javac's "catch (A e) { throw e; } catch (B e) {...}" does not).
        InsnList insns = m.instructions;
        List<TryCatchBlockNode> list = m.tryCatchBlocks;
        Set<TryCatchBlockNode> removable = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < list.size(); i++) {
            TryCatchBlockNode t = list.get(i);
            if (!fake.contains(t)) continue;
            int s = insns.indexOf(t.start), e = insns.indexOf(t.end), h = insns.indexOf(t.handler);
            boolean safe = true;
            for (int k = i + 1; k < list.size() && safe; k++) {
                TryCatchBlockNode o = list.get(k);
                if (fake.contains(o)) continue;
                int os = insns.indexOf(o.start), oe = insns.indexOf(o.end);
                boolean overlaps = os < e && s < oe;
                boolean coversHandler = os <= h && h < oe;
                if (overlaps && !coversHandler) safe = false;
            }
            if (safe) removable.add(t);
        }
        if (removable.isEmpty()) return false;
        list.removeIf(removable::contains);
        stats.fakeHandlers += removable.size();
        removeUnreachable(m);
        return true;
    }

    static void removeUnreachable(MethodNode m) {
        Frame<BasicValue>[] frames;
        try {
            m.maxStack += 16;
            frames = new org.objectweb.asm.tree.analysis.Analyzer<>(new BasicInterpreter()).analyze("x", m);
        } catch (Exception e) {
            return;
        }
        AbstractInsnNode[] insns = m.instructions.toArray();
        for (int i = 0; i < insns.length; i++)
            if (frames[i] == null && insns[i].getOpcode() >= 0) m.instructions.remove(insns[i]);
        m.tryCatchBlocks.removeIf(t -> {
            for (AbstractInsnNode p = t.start; p != null && p != t.end; p = p.getNext()) if (p.getOpcode() >= 0) return false;
            return true;
        });
    }

    /**
     * The protector's global flag: a static array/int field that is only ever written by a trivial setter (never in
     * the class initialiser), read through a trivial getter or directly, and checked in many methods.
     */
    private static Set<String> flagFields(Map<String, ClassNode> classes, Map<String, String> getters) {
        Map<String, Integer> writes = new HashMap<>(), setterWrites = new HashMap<>();
        Map<String, String> getterOf = new HashMap<>();
        // Which setter method(s) write a given field — so we can verify, below, that the setter is
        // never actually CALLED anywhere. "Every write happens inside a trivial setter" alone does NOT
        // prove the field stays at its JVM default: if that setter is invoked somewhere with a real
        // value, the field stops being always-null/zero and folding on that assumption would be wrong.
        Map<String, Set<String>> settersOf = new HashMap<>();
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods) {
                List<AbstractInsnNode> r = real(m);
                // getter: getstatic F; areturn/ireturn
                if ((m.access & Opcodes.ACC_STATIC) != 0 && m.desc.startsWith("()") && r.size() == 2 && r.get(0).getOpcode() == Opcodes.GETSTATIC
                        && (r.get(1).getOpcode() == Opcodes.ARETURN || r.get(1).getOpcode() == Opcodes.IRETURN)) {
                    FieldInsnNode f = (FieldInsnNode) r.get(0);
                    getterOf.put(cn.name + "." + m.name + m.desc, f.owner + "." + f.name);
                }
                boolean setter = (m.access & Opcodes.ACC_STATIC) != 0 && r.size() == 3 && r.get(0) instanceof VarInsnNode
                        && r.get(1).getOpcode() == Opcodes.PUTSTATIC && r.get(2).getOpcode() == Opcodes.RETURN;
                for (AbstractInsnNode in : r)
                    if (in.getOpcode() == Opcodes.PUTSTATIC) {
                        FieldInsnNode f = (FieldInsnNode) in;
                        String k = f.owner + "." + f.name;
                        writes.merge(k, 1, Integer::sum);
                        if (setter) {
                            setterWrites.merge(k, 1, Integer::sum);
                            settersOf.computeIfAbsent(k, x -> new HashSet<>()).add(cn.name + "." + m.name + m.desc);
                        }
                    }
            }
        // A candidate's setter(s) must never be called anywhere: otherwise the "always unset" premise
        // below can be false at runtime for a legitimate reason, not just protector noise.
        Set<String> calledMethods = new HashSet<>();
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods)
                for (AbstractInsnNode in : m.instructions)
                    if (in instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC)
                        calledMethods.add(mi.owner + "." + mi.name + mi.desc);
        // uses: "value -> local, local only ever tested against null/zero"
        Map<String, Integer> usingMethods = new HashMap<>();
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods) {
                Set<String> seen = new HashSet<>();
                for (AbstractInsnNode in : m.instructions) {
                    String f = flagSource(in, getterOf);
                    if (f == null) continue;
                    AbstractInsnNode n = after(in);
                    if (n instanceof VarInsnNode v && (v.getOpcode() == Opcodes.ASTORE || v.getOpcode() == Opcodes.ISTORE) && seen.add(f))
                        usingMethods.merge(f, 1, Integer::sum);
                }
            }
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, Integer> e : usingMethods.entrySet()) {
            String f = e.getKey();
            if (e.getValue() < 5) continue;
            int w = writes.getOrDefault(f, 0);
            if (w != setterWrites.getOrDefault(f, 0)) continue; // written somewhere real: a real variable
            int dot = f.lastIndexOf('.');
            ClassNode owner = classes.get(f.substring(0, dot));
            if (owner == null) continue;
            FieldNode fn = null;
            for (FieldNode x : owner.fields) if (x.name.equals(f.substring(dot + 1))) fn = x;
            if (fn == null || (fn.access & Opcodes.ACC_STATIC) == 0 || fn.value != null) continue;
            // ZKM's flag is an array with an obfuscated name; a real "static boolean enabled" never qualifies
            if (!fn.desc.startsWith("[")) continue;
            String simple = fn.name;
            if (simple.length() > 3 && !simple.matches("[_$]?[0-9][0-9A-Za-z]{0,3}")) continue;
            // The setter writing this field must itself be dead code — if it's actually called anywhere,
            // the field isn't provably stuck at its JVM default, so folding reads of it to "always unset"
            // would silently change real program behavior instead of just removing protector noise.
            Set<String> setters = settersOf.get(f);
            if (setters != null && setters.stream().anyMatch(calledMethods::contains)) continue;
            out.add(f);
        }
        for (Map.Entry<String, String> g : getterOf.entrySet()) if (out.contains(g.getValue())) getters.put(g.getKey(), g.getValue());
        return out;
    }

    private static String flagSource(AbstractInsnNode in, Map<String, String> getterOf) {
        if (in.getOpcode() == Opcodes.GETSTATIC) {
            FieldInsnNode f = (FieldInsnNode) in;
            return f.owner + "." + f.name;
        }
        if (in.getOpcode() == Opcodes.INVOKESTATIC) {
            MethodInsnNode mi = (MethodInsnNode) in;
            return getterOf.get(mi.owner + "." + mi.name + mi.desc);
        }
        return null;
    }

    /** {@code f = Flag.get(); ... if (f != null)} with the flag unset: the condition is constant. */
    private static boolean foldFlagPredicates(MethodNode m, Set<String> flags, Map<String, String> getters, Stats stats) {
        if (flags.isEmpty()) return false;
        Map<String, String> getterToFlag = getters;
        // locals that hold the flag
        Map<Integer, AbstractInsnNode[]> flagLocals = new HashMap<>(); // var -> {source, store}
        Map<Integer, Integer> stores = new HashMap<>();
        for (AbstractInsnNode in : m.instructions)
            if (in instanceof VarInsnNode v && v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE) stores.merge(v.var, 1, Integer::sum);
        for (AbstractInsnNode in : m.instructions) {
            String f = in.getOpcode() == Opcodes.GETSTATIC ? ((FieldInsnNode) in).owner + "." + ((FieldInsnNode) in).name
                    : in.getOpcode() == Opcodes.INVOKESTATIC ? getterToFlag.get(((MethodInsnNode) in).owner + "." + ((MethodInsnNode) in).name + ((MethodInsnNode) in).desc) : null;
            if (f == null || !flags.contains(f)) continue;
            AbstractInsnNode n = after(in);
            if (n instanceof VarInsnNode v && (v.getOpcode() == Opcodes.ASTORE || v.getOpcode() == Opcodes.ISTORE) && stores.get(v.var) == 1)
                flagLocals.put(v.var, new AbstractInsnNode[]{in, n});
        }
        boolean any = false;
        // copies "String[] b = a;" of a flag local are flag locals too
        for (boolean grew = true; grew; ) {
            grew = false;
            for (AbstractInsnNode in : m.instructions) {
                if (!(in instanceof VarInsnNode v) || !flagLocals.containsKey(v.var) || (v.getOpcode() != Opcodes.ALOAD && v.getOpcode() != Opcodes.ILOAD)) continue;
                AbstractInsnNode n = after(in);
                if (n instanceof VarInsnNode s && (s.getOpcode() == Opcodes.ASTORE || s.getOpcode() == Opcodes.ISTORE) && s.var != v.var
                        && stores.get(s.var) == 1 && !flagLocals.containsKey(s.var)) {
                    flagLocals.put(s.var, new AbstractInsnNode[]{in, n});
                    grew = true;
                    break;
                }
            }
        }
        // every load of a flag local must be a direct null/zero test or such a copy
        Set<AbstractInsnNode> copyLoads = Collections.newSetFromMap(new IdentityHashMap<>());
        for (AbstractInsnNode[] p : flagLocals.values()) if (p[0] instanceof VarInsnNode) copyLoads.add(p[0]);
        boolean valid = true;
        for (int var : flagLocals.keySet())
            for (AbstractInsnNode in : m.instructions)
                if (in instanceof VarInsnNode v && v.var == var && (v.getOpcode() == Opcodes.ALOAD || v.getOpcode() == Opcodes.ILOAD) && !copyLoads.contains(in)) {
                    AbstractInsnNode j = after(in);
                    if (j == null || !isZeroTest(j.getOpcode())) valid = false;
                }
        if (!valid) flagLocals.clear(); // all or nothing: copies make the locals depend on each other
        for (Map.Entry<Integer, AbstractInsnNode[]> e : flagLocals.entrySet()) {
            int var = e.getKey();
            for (AbstractInsnNode in : m.instructions.toArray()) {
                if (!(in instanceof VarInsnNode v) || v.var != var || (v.getOpcode() != Opcodes.ALOAD && v.getOpcode() != Opcodes.ILOAD) || copyLoads.contains(in)) continue;
                JumpInsnNode j = (JumpInsnNode) after(in);
                foldZeroTest(m, in, j);
                stats.opaque++;
                any = true;
            }
            // the source and the store are now useless (getter/getstatic have no side effects)
            m.instructions.remove(e.getValue()[0]);
            m.instructions.remove(e.getValue()[1]);
        }
        // direct "getstatic flag; ifnull" tests
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (in.getOpcode() != Opcodes.GETSTATIC && in.getOpcode() != Opcodes.INVOKESTATIC) continue;
            String f = in.getOpcode() == Opcodes.GETSTATIC ? ((FieldInsnNode) in).owner + "." + ((FieldInsnNode) in).name
                    : getterToFlag.get(((MethodInsnNode) in).owner + "." + ((MethodInsnNode) in).name + ((MethodInsnNode) in).desc);
            if (f == null || !flags.contains(f)) continue;
            AbstractInsnNode j = after(in);
            if (j == null || !isZeroTest(j.getOpcode())) continue;
            foldZeroTest(m, in, (JumpInsnNode) j);
            stats.opaque++;
            any = true;
        }
        if (any) removeUnreachable(m);
        return any;
    }

    private static boolean isZeroTest(int op) {
        return op == Opcodes.IFNULL || op == Opcodes.IFNONNULL || op == Opcodes.IFEQ || op == Opcodes.IFNE;
    }

    /** The tested value is null / 0. */
    private static void foldZeroTest(MethodNode m, AbstractInsnNode load, JumpInsnNode j) {
        boolean taken = j.getOpcode() == Opcodes.IFNULL || j.getOpcode() == Opcodes.IFEQ;
        m.instructions.remove(load);
        if (taken) m.instructions.set(j, new JumpInsnNode(Opcodes.GOTO, j.label));
        else m.instructions.remove(j);
    }

    // ================================================================== pass 2: after decryption

    /**
     * Deletes what decryption left behind: protector helpers nobody calls any more, pool fields nobody reads, and
     * the parts of static initialisers that only computed those pools.
     */
    static void strip(Map<String, byte[]> entries, Stats stats) { strip(entries, null, stats); }

    /** @param touched entries an earlier step rewrote (null for all): only those can hold leftovers */
    static void strip(Map<String, byte[]> entries, Set<String> touched, Stats stats) {
        Map<String, ClassNode> classes = parse(entries);
        if (classes.isEmpty()) return;
        Set<ClassNode> eligible = new HashSet<>();
        for (ClassNode cn : classes.values()) if (touched == null || touched.contains(ENTRY.get(cn))) eligible.add(cn);
        Set<ClassNode> changed = new HashSet<>();
        Set<String> strings = new HashSet<>();          // names possibly used reflectively
        for (ClassNode cn : classes.values())
            for (MethodNode m : cn.methods) {
                boolean reflective = false;
                for (AbstractInsnNode in : m.instructions)
                    if (in instanceof MethodInsnNode mi && (mi.owner.equals("java/lang/Class") && (mi.name.startsWith("get") && (mi.name.contains("Method") || mi.name.contains("Field")))
                            || mi.owner.equals("java/lang/invoke/MethodHandles$Lookup") || mi.owner.startsWith("sun/misc/Unsafe")))
                        reflective = true;
                if (!reflective) continue;
                for (AbstractInsnNode in : m.instructions)
                    if (in instanceof LdcInsnNode l && l.cst instanceof String s && s.length() < 64) strings.add(s);
            }
        // leftovers of folded pool reads: "String[] p = pool;" where p is never used again
        for (ClassNode cn : eligible)
            for (MethodNode m : cn.methods) {
                boolean poolRead = false;
                for (AbstractInsnNode in : m.instructions)
                    if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.owner.equals(cn.name) && poolType(f.desc)) { poolRead = true; break; }
                if (!poolRead || m.instructions.size() > 20_000) continue;
                try {
                    int[] before = opcodes(m);
                    deadStores(m);
                    StringDecrypt.cleanPops(m);
                    if (!Arrays.equals(before, opcodes(m))) changed.add(cn);
                } catch (Throwable ignored) {}
            }
        Emulator emu = new Emulator(classes);
        for (ClassNode cn : eligible) if (dropIdleCalls(cn, emu)) changed.add(cn);
        for (int round = 0; round < 6; round++) {
            boolean again = false;
            Set<String> calledMethods = new HashSet<>(), readFields = new HashSet<>();
            for (ClassNode cn : classes.values())
                for (MethodNode m : cn.methods)
                    for (AbstractInsnNode in : m.instructions) {
                        if (in instanceof MethodInsnNode mi) calledMethods.add(mi.owner + "." + mi.name + mi.desc);
                        else if (in instanceof InvokeDynamicInsnNode d) {
                            for (Object a : d.bsmArgs) if (a instanceof org.objectweb.asm.Handle h) calledMethods.add(h.getOwner() + "." + h.getName() + h.getDesc());
                            calledMethods.add(d.bsm.getOwner() + "." + d.bsm.getName() + d.bsm.getDesc());
                        } else if (in instanceof FieldInsnNode f && (f.getOpcode() == Opcodes.GETSTATIC || f.getOpcode() == Opcodes.GETFIELD)
                                && !(m.name.equals("<clinit>") && f.owner.equals(cn.name)))
                            readFields.add(f.owner + "." + f.name);
                        else if (in instanceof LdcInsnNode l && l.cst instanceof org.objectweb.asm.Handle h) calledMethods.add(h.getOwner() + "." + h.getName() + h.getDesc());
                    }
            for (ClassNode cn : classes.values()) {
                // unused private static protector helpers
                if (eligible.contains(cn)) for (Iterator<MethodNode> it = cn.methods.iterator(); it.hasNext(); ) {
                    MethodNode m = it.next();
                    if ((m.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) != (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC) || m.name.startsWith("<")) continue;
                    if (m.name.startsWith("lambda$") || m.visibleAnnotations != null || m.invisibleAnnotations != null) continue;
                    if (calledMethods.contains(cn.name + "." + m.name + m.desc) || strings.contains(m.name)) continue;
                    boolean orphan = (m.access & Opcodes.ACC_SYNTHETIC) != 0 && m.name.indexOf('$') < 0 && !m.desc.contains("SerializedLambda");
                    if (!orphan && !protectorHelper(m)) continue;
                    it.remove();
                    stats.methodsRemoved++;
                    changed.add(cn);
                    again = true;
                }
                // pool fields only the initialiser touches
                Set<String> dead = new HashSet<>();
                boolean itf = (cn.access & Opcodes.ACC_INTERFACE) != 0;
                for (FieldNode f : cn.fields) {
                    if ((f.access & Opcodes.ACC_STATIC) == 0) continue;
                    // private pools; protector pools planted in interfaces or under obfuscated names are public
                    if ((f.access & Opcodes.ACC_PRIVATE) == 0 && !itf && f.name.length() > 2) continue;
                    if (readFields.contains(cn.name + "." + f.name) || strings.contains(f.name)) continue;
                    if (f.visibleAnnotations != null || f.invisibleAnnotations != null) continue;
                    if (!poolType(f.desc) || !eligible.contains(cn) && f.name.length() > 2) continue;
                    dead.add(f.name);
                }
                if (!dead.isEmpty() && dropFields(cn, dead, stats)) { changed.add(cn); again = true; }
            }
            if (!again) break;
        }
        for (ClassNode cn : changed) {
            for (MethodNode m : cn.methods) Opaque.dropIdleJumps(m);
            cn.methods.removeIf(m -> m.name.equals("<clinit>") && real(m).size() == 1); // only the return
        }
        write(entries, classes, changed);
    }

    /**
     * Decoys: a generated method without arguments that calls nothing and touches no field, whose result is thrown away.
     * It computes the same thing every time; when the sandbox sees it return normally, calling it means nothing.
     */
    private static boolean dropIdleCalls(ClassNode cn, Emulator emu) {
        Set<String> idle = new HashSet<>();
        for (MethodNode m : cn.methods) {
            int want = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
            if ((m.access & want) != want || !m.desc.startsWith("()") || m.instructions.size() == 0) continue;
            boolean closed = true;
            for (AbstractInsnNode in : m.instructions)
                closed &= !(in instanceof FieldInsnNode) && !(in instanceof InvokeDynamicInsnNode) && !(in instanceof MethodInsnNode mi && !mi.name.equals("<init>"));
            if (!closed) continue;
            try {
                emu.call(cn.name, m.name, m.desc, new Object[0], null);
                idle.add(m.name + m.desc);
            } catch (RuntimeException ignored) {}
        }
        if (idle.isEmpty()) return false;
        boolean any = false;
        for (MethodNode m : cn.methods)
            for (AbstractInsnNode in : m.instructions.toArray()) {
                if (!(in instanceof MethodInsnNode mi) || !mi.owner.equals(cn.name) || !idle.contains(mi.name + mi.desc)) continue;
                AbstractInsnNode then = after(in);
                int size = Type.getReturnType(mi.desc).getSize();
                if (size > 0 && (then == null || then.getOpcode() != (size == 2 ? Opcodes.POP2 : Opcodes.POP))) continue;
                if (size > 0) m.instructions.remove(then);
                m.instructions.remove(in);
                any = true;
            }
        return any;
    }

    private static int[] opcodes(MethodNode m) {
        int[] r = new int[m.instructions.size()];
        int n = 0;
        for (AbstractInsnNode in : m.instructions) r[n++] = in.getOpcode();
        return r;
    }

    private static boolean isMixin(ClassNode cn) {
        for (List<org.objectweb.asm.tree.AnnotationNode> l : Arrays.asList(cn.visibleAnnotations, cn.invisibleAnnotations))
            if (l != null) for (var a : l) if (a.desc.startsWith("Lorg/spongepowered/asm/mixin/")) return true;
        return false;
    }

    /** Identity helpers, number/string ciphers: no field writes besides caches, nothing an app method would be. */
    private static boolean protectorHelper(MethodNode m) {
        Type rt = Type.getReturnType(m.desc);
        List<AbstractInsnNode> r = real(m);
        if (r.size() == 2 && r.get(0).getOpcode() == Opcodes.ALOAD && r.get(1).getOpcode() == Opcodes.ARETURN) return true;
        boolean xor = false;
        for (AbstractInsnNode in : r) {
            int op = in.getOpcode();
            if (op == Opcodes.IXOR || op == Opcodes.LXOR) xor = true;
            if (op == Opcodes.PUTFIELD || op == Opcodes.GETFIELD || op == Opcodes.INVOKEDYNAMIC) return false;
            if (in instanceof MethodInsnNode mi && !mi.owner.startsWith("java/")) return false;
        }
        return xor && (rt.getSort() == Type.INT || rt.getSort() == Type.LONG || rt.getDescriptor().equals("Ljava/lang/String;"));
    }

    private static boolean poolType(String d) {
        return d.equals("[Ljava/lang/String;") || d.equals("[J") || d.equals("[I") || d.equals("[Ljava/lang/Integer;")
                || d.equals("[Ljava/lang/Long;") || d.equals("[Ljava/lang/Object;") || d.equals("[B") || d.equals("[C");
    }

    /** Removes write-only fields; their initialiser code goes with them when it is a self-contained pure block. */
    private static boolean dropFields(ClassNode cn, Set<String> dead, Stats stats) {
        MethodNode clinit = null;
        for (MethodNode m : cn.methods) if (m.name.equals("<clinit>")) clinit = m;
        // a write outside the initialiser would leave a dangling PUTSTATIC: keep such fields
        for (MethodNode m : cn.methods) {
            if (m == clinit) continue;
            for (AbstractInsnNode in : m.instructions)
                if (in instanceof FieldInsnNode f && f.owner.equals(cn.name) && dead.contains(f.name)) dead.remove(f.name);
        }
        if (dead.isEmpty()) return false;
        if (clinit != null) {
            // transactional: work on a copy, keep it only if no read of a removed field survives
            MethodNode work = copy(clinit);
            Set<AbstractInsnNode> markers = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<AbstractInsnNode> reads = Collections.newSetFromMap(new IdentityHashMap<>());
            for (AbstractInsnNode in : work.instructions.toArray()) {
                if (!(in instanceof FieldInsnNode f) || !f.owner.equals(cn.name) || !dead.contains(f.name)) continue;
                if (f.getOpcode() == Opcodes.PUTSTATIC) {
                    InsnNode pop = new InsnNode(Type.getType(f.desc).getSize() == 2 ? Opcodes.POP2 : Opcodes.POP);
                    work.instructions.set(in, pop);
                    markers.add(pop);
                } else if (f.getOpcode() == Opcodes.GETSTATIC) {
                    InsnNode nul = new InsnNode(Opcodes.ACONST_NULL); // placeholder: must be sliced away with its block
                    work.instructions.set(in, nul);
                    reads.add(nul);
                    markers.add(nul);
                }
            }
            deadStores(work);
            int removed = sliceInitialiser(cn.name, work, markers);
            boolean readsLeft = false;
            for (AbstractInsnNode in : work.instructions) if (reads.contains(in)) readsLeft = true;
            if (readsLeft) {
                // the initialiser still needs some of them: keep those fields, drop only the never-read ones
                Set<String> readByInit = new HashSet<>();
                for (AbstractInsnNode in : clinit.instructions)
                    if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.owner.equals(cn.name)) readByInit.add(f.name);
                dead.removeAll(readByInit);
                if (dead.isEmpty()) return false;
                for (AbstractInsnNode in : clinit.instructions.toArray())
                    if (in instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTSTATIC && f.owner.equals(cn.name) && dead.contains(f.name))
                        clinit.instructions.set(in, new InsnNode(Type.getType(f.desc).getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
            } else {
                cn.methods.set(cn.methods.indexOf(clinit), work);
                stats.clinitInsns += removed;
            }
        }
        int before = cn.fields.size();
        cn.fields.removeIf(f -> dead.contains(f.name));
        stats.fieldsRemoved += before - cn.fields.size();
        return true;
    }

    // ------------------------------------------------------------------ initialiser slicing

    private static final Set<String> PURE_OWNERS = Set.of("java/lang/String", "java/lang/StringBuilder", "java/lang/Character",
            "java/lang/Integer", "java/lang/Long", "java/lang/Math", "java/util/Arrays", "java/lang/System");

    /**
     * Deletes maximal blocks of the initialiser that end in a discarded value (a former pool assignment), use only
     * pure operations, are entered only from the top and leave nothing live behind.
     */
    /** The store that names a caught exception. Unused or not, it is how every compiler starts a catch block. */
    static boolean catches(MethodNode m, AbstractInsnNode store) {
        if (store.getOpcode() != Opcodes.ASTORE || m.tryCatchBlocks.isEmpty()) return false;
        for (AbstractInsnNode p = store.getPrevious(); p != null && p.getOpcode() < 0; p = p.getPrevious())
            for (TryCatchBlockNode t : m.tryCatchBlocks) if (t.handler == p) return true;
        return false;
    }

    /** Stores into locals that are dead right after (by liveness) become pops. */
    static void deadStores(MethodNode m) {
        AbstractInsnNode[] insns = m.instructions.toArray();
        Map<AbstractInsnNode, Integer> index = new IdentityHashMap<>();
        for (int i = 0; i < insns.length; i++) index.put(insns[i], i);
        Set<Integer>[] live = liveness(m, insns, index);
        for (int i = 0; i < insns.length; i++) {
            // "i += 5" on a counter nobody reads
            // (liveness already follows exception edges, so a handler that reads a local keeps it alive)
            if (insns[i] instanceof IincInsnNode ii && i + 1 < insns.length && !live[i + 1].contains(ii.var) && !liveInHandlers(m, index, live, i, ii.var)) {
                m.instructions.remove(insns[i]);
                continue;
            }
            if (!(insns[i] instanceof VarInsnNode v) || v.getOpcode() < Opcodes.ISTORE || v.getOpcode() > Opcodes.ASTORE) continue;
            Set<Integer> after = new HashSet<>();
            int op = insns[i].getOpcode();
            if (i + 1 < insns.length) after = live[i + 1];
            if (after.contains(v.var) || liveInHandlers(m, index, live, i, v.var) || catches(m, v)) continue;
            m.instructions.set(insns[i], new InsnNode(op == Opcodes.LSTORE || op == Opcodes.DSTORE ? Opcodes.POP2 : Opcodes.POP));
        }
    }

    /**
     * Undoes "goto spaghetti": blocks are laid out in execution order, so a block entered only by a GOTO follows it
     * directly and the GOTO disappears. Methods with exception ranges are left alone (ranges depend on layout).
     * @return whether the layout changed
     */
    static boolean linearize(MethodNode m) {
        if (!m.tryCatchBlocks.isEmpty() || m.instructions.size() == 0) return false;
        int gotos = 0;
        for (AbstractInsnNode in : m.instructions) if (in.getOpcode() == Opcodes.GOTO) gotos++;
        if (gotos < 3) return false;
        // every block starts with a label (so a moved fall-through successor can always be jumped to)
        for (AbstractInsnNode in : m.instructions.toArray()) {
            int op = in.getOpcode();
            if ((in instanceof JumpInsnNode || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH || op == Opcodes.ATHROW
                    || op >= Opcodes.IRETURN && op <= Opcodes.RETURN) && in.getNext() != null && !(in.getNext() instanceof LabelNode))
                m.instructions.insert(in, new LabelNode());
        }
        if (!(m.instructions.getFirst() instanceof LabelNode)) m.instructions.insertBefore(m.instructions.getFirst(), new LabelNode());
        AbstractInsnNode[] insns = m.instructions.toArray();
        int n = insns.length;
        Map<AbstractInsnNode, Integer> index = new IdentityHashMap<>();
        for (int i = 0; i < n; i++) index.put(insns[i], i);
        // leaders
        boolean[] leader = new boolean[n];
        leader[0] = true;
        for (int i = 0; i < n; i++) {
            AbstractInsnNode in = insns[i];
            for (LabelNode l : targets(in)) leader[index.get(l)] = true;
            int op = in.getOpcode();
            if ((in instanceof JumpInsnNode || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH || op == Opcodes.ATHROW
                    || op >= Opcodes.IRETURN && op <= Opcodes.RETURN) && i + 1 < n) leader[i + 1] = true;
        }
        List<int[]> blocks = new ArrayList<>(); // {start, endExclusive}
        int[] blockOf = new int[n];
        for (int i = 0, s = 0; i <= n; i++) {
            if (i == n || i > s && leader[i]) {
                blocks.add(new int[]{s, i});
                s = i;
            }
            if (i < n) blockOf[i] = blocks.size();
        }
        int nb = blocks.size();
        // successor helpers
        boolean[] placed = new boolean[nb];
        List<Integer> order = new ArrayList<>();
        Deque<Integer> pending = new ArrayDeque<>();
        pending.push(0);
        while (!pending.isEmpty()) {
            int b = pending.pop();
            while (b >= 0 && b < nb && !placed[b]) {
                placed[b] = true;
                order.add(b);
                int[] blk = blocks.get(b);
                AbstractInsnNode last = lastReal(insns, blk[0], blk[1]);
                int op = last == null ? -1 : last.getOpcode();
                for (LabelNode l : targets(last)) if (op != Opcodes.GOTO) pending.push(blockOf[index.get(l)]);
                if (op == Opcodes.GOTO) b = blockOf[index.get(((JumpInsnNode) last).label)];
                else if (op == Opcodes.ATHROW || op >= Opcodes.IRETURN && op <= Opcodes.RETURN || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH) b = -1;
                else b = b + 1; // falls through
            }
        }
        // unreached blocks keep their place at the end (removeUnreachable deletes them)
        for (int b = 0; b < nb; b++) if (!placed[b]) order.add(b);
        boolean same = true;
        for (int i = 0; i < order.size(); i++) if (order.get(i) != i) { same = false; break; }
        if (same) return false;
        InsnList out = new InsnList();
        for (int k = 0; k < order.size(); k++) {
            int b = order.get(k);
            int[] blk = blocks.get(b);
            AbstractInsnNode last = lastReal(insns, blk[0], blk[1]);
            for (int i = blk[0]; i < blk[1]; i++) {
                AbstractInsnNode in = insns[i];
                m.instructions.remove(in);
                // a GOTO to the block placed right after it is redundant
                if (in == last && in.getOpcode() == Opcodes.GOTO && k + 1 < order.size()
                        && blockOf[index.get(((JumpInsnNode) in).label)] == order.get(k + 1)) continue;
                out.add(in);
            }
            // a block that used to fall through now needs an explicit jump if its successor moved
            int op = last == null ? -1 : last.getOpcode();
            boolean falls = !(op == Opcodes.GOTO || op == Opcodes.ATHROW || op >= Opcodes.IRETURN && op <= Opcodes.RETURN
                    || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH);
            if (falls && b + 1 < nb && (k + 1 >= order.size() || order.get(k + 1) != b + 1)) {
                out.add(new JumpInsnNode(Opcodes.GOTO, (LabelNode) insns[blocks.get(b + 1)[0]]));
            }
        }
        m.instructions = out;
        m.localVariables = null; // ranges no longer match the layout
        return true;
    }

    private static AbstractInsnNode lastReal(AbstractInsnNode[] insns, int from, int to) {
        for (int i = to - 1; i >= from; i--) if (insns[i].getOpcode() >= 0) return insns[i];
        return null;
    }

    /** A handler covering instruction {@code i} reads {@code var}: the value written at {@code i} can reach it. */
    private static boolean liveInHandlers(MethodNode m, Map<AbstractInsnNode, Integer> index, Set<Integer>[] live, int i, int var) {
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            Integer s = index.get(t.start), e = index.get(t.end), h = index.get(t.handler);
            if (s == null || e == null || h == null) return true;
            if (i >= s && i < e && live[h].contains(var)) return true;
        }
        return false;
    }

    private static MethodNode copy(MethodNode m) {
        MethodNode c = new MethodNode(Opcodes.ASM9, m.access, m.name, m.desc, m.signature, m.exceptions.toArray(new String[0]));
        m.accept(c);
        return c;
    }

    /**
     * Cuts single-entry/single-exit regions of the initialiser made of pure statements that contain a marker (a
     * discarded pool assignment or a read of a removed pool): every path from the region's entry leaves it at one
     * statement, nothing outside jumps into its middle, and no local it writes is read afterwards. The region is
     * replaced by a jump to that exit statement. Repeats while regions are found.
     */
    private static int sliceInitialiser(String owner, MethodNode m, Set<AbstractInsnNode> markers) {
        int total = 0;
        for (int round = 0; round < 32; round++) {
            int r = sliceOnce(owner, m, markers);
            if (r <= 0) break;
            total += r;
        }
        return total;
    }

    private static int sliceOnce(String owner, MethodNode m, Set<AbstractInsnNode> markers) {
        m.maxStack += 16;
        Frame<BasicValue>[] frames;
        try {
            frames = new org.objectweb.asm.tree.analysis.Analyzer<>(new BasicInterpreter()).analyze(owner, m);
        } catch (Exception e) {
            return 0;
        }
        AbstractInsnNode[] insns = m.instructions.toArray();
        int n = insns.length;
        Map<AbstractInsnNode, Integer> index = new IdentityHashMap<>();
        for (int i = 0; i < n; i++) index.put(insns[i], i);
        List<Integer>[] succ = successors(m, insns, index);
        boolean[] inTry = new boolean[n];
        for (TryCatchBlockNode t : m.tryCatchBlocks)
            for (int i = index.get(t.start); i < index.get(t.end); i++) inTry[i] = true;
        // exit points: the start of the straight-line statement of every impure instruction
        Set<Integer> jumpTargets = new HashSet<>();
        for (int i = 0; i < n; i++) for (LabelNode l : targets(insns[i])) jumpTargets.add(index.get(l));
        boolean[] exitPoint = new boolean[n];
        boolean[] covered = new boolean[n]; // impure instructions whose statement start is an exit point
        for (int x = 0; x < n; x++) {
            if (frames[x] == null || pure(insns[x])) continue;
            int k = x;
            boolean straight = true;
            while (k >= 0 && (frames[k] == null || frames[k].getStackSize() != 0)) {
                k--;
                if (k < 0 || !targets(insns[k]).isEmpty() || jumpTargets.contains(k + 1) && k + 1 != x && frames[k + 1] != null && frames[k + 1].getStackSize() != 0) {
                    straight = false;
                    break;
                }
            }
            if (!straight || k < 0) continue;
            for (int y = k; y < x; y++) if (!targets(insns[y]).isEmpty()) straight = false;
            if (!straight) continue;
            exitPoint[k] = true;
            for (int y = k; y <= x; y++) covered[y] = true;
        }
        Set<Integer>[] live = null;
        for (int s = 0; s < n; s++) {
            if (frames[s] == null || frames[s].getStackSize() != 0 || exitPoint[s] || inTry[s] || insns[s].getOpcode() < 0 && s + 1 < n && exitPoint[s + 1]) continue;
            // grow the region from s; exit points end it
            Set<Integer> region = new HashSet<>();
            Set<Integer> exits = new HashSet<>();
            Deque<Integer> work = new ArrayDeque<>();
            work.add(s);
            boolean ok = true;
            while (!work.isEmpty() && ok) {
                int i = work.poll();
                if (region.contains(i) || exits.contains(i)) continue;
                if (i != s && exitPoint[i]) { exits.add(i); continue; }
                if (frames[i] == null || inTry[i] || !pure(insns[i])) {
                    if (DEBUG && s == 0) System.err.println("[slice] " + owner + " s=0 stops at " + i + " op=" + insns[i].getOpcode()
                            + (insns[i] instanceof MethodInsnNode mi ? " " + mi.owner + "." + mi.name : insns[i] instanceof FieldInsnNode fi ? " " + fi.name : "")
                            + " stack=" + (frames[i] == null ? "dead" : frames[i].getStackSize()) + " try=" + inTry[i]);
                    ok = false;
                    break;
                }
                region.add(i);
                if (region.size() > 20_000) { ok = false; break; }
                for (int x : succ[i]) work.add(x);
            }
            boolean marked = false;
            for (int i : region) if (markers.contains(insns[i])) { marked = true; break; }
            if (DEBUG && (marked || s < 40)) System.err.println("[slice] " + owner + " s=" + s + " ok=" + ok + " region=" + region.size() + " exits=" + exits);
            if (!ok || exits.size() != 1) continue;
            int exit = exits.iterator().next();
            if (!marked) continue;
            // nothing outside may jump into the region's interior
            for (int i = 0; i < n && ok; i++) {
                if (region.contains(i)) continue;
                for (int x : succ[i]) if (x != s && region.contains(x)) { ok = false; if (DEBUG) System.err.println("[slice]  entry from " + i + " into " + x); break; }
            }
            if (!ok) continue;
            if (live == null) live = liveness(m, insns, index);
            for (int v : live[exit]) {
                for (int i : region)
                    if (insns[i] instanceof VarInsnNode vi && vi.var == v && vi.getOpcode() >= Opcodes.ISTORE && vi.getOpcode() <= Opcodes.ASTORE
                            || insns[i] instanceof IincInsnNode ii && ii.var == v) { ok = false; if (DEBUG) System.err.println("[slice]  live var " + v); break; }
                if (!ok) break;
            }
            if (!ok) continue;
            // cut: entry jumps straight to the exit statement
            LabelNode exitLabel = new LabelNode();
            m.instructions.insertBefore(insns[exit], exitLabel);
            m.instructions.insertBefore(insns[s], new JumpInsnNode(Opcodes.GOTO, exitLabel));
            int removed = 0;
            for (int i : region) if (insns[i].getOpcode() >= 0) { m.instructions.remove(insns[i]); removed++; }
            removeUnreachable(m);
            return removed;
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private static List<Integer>[] successors(MethodNode m, AbstractInsnNode[] insns, Map<AbstractInsnNode, Integer> index) {
        int n = insns.length;
        List<Integer>[] succ = new List[n];
        for (int i = 0; i < n; i++) {
            List<Integer> s = new ArrayList<>();
            int op = insns[i].getOpcode();
            boolean falls = !(op == Opcodes.GOTO || op == Opcodes.ATHROW || op >= Opcodes.IRETURN && op <= Opcodes.RETURN
                    || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH);
            if (falls && i + 1 < n) s.add(i + 1);
            for (LabelNode l : targets(insns[i])) s.add(index.get(l));
            succ[i] = s;
        }
        return succ;
    }

    private static boolean pure(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op < 0) return true;
        switch (op) {
            case Opcodes.PUTSTATIC, Opcodes.PUTFIELD, Opcodes.GETFIELD, Opcodes.MONITORENTER, Opcodes.MONITOREXIT, Opcodes.ATHROW,
                 Opcodes.RETURN, Opcodes.ARETURN, Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.INVOKEDYNAMIC -> {
                return false;
            }
            case Opcodes.GETSTATIC -> { return true; }
            case Opcodes.NEW -> {
                String t = ((TypeInsnNode) in).desc;
                return t.equals("java/lang/String") || t.equals("java/lang/StringBuilder");
            }
            default -> {
                if (in instanceof MethodInsnNode mi) {
                    if (mi.owner.equals("java/lang/Class") && mi.name.equals("getName")) return true;
                    if (!PURE_OWNERS.contains(mi.owner)) return false;
                    return !mi.owner.equals("java/lang/System") || mi.name.equals("arraycopy");
                }
                return true;
            }
        }
    }

    /** No jumps from outside into (start, end], no jumps out of it, no exception handlers around it. */
    private static boolean selfContained(MethodNode m, AbstractInsnNode[] insns, Map<AbstractInsnNode, Integer> index, int start, int end) {
        for (int i = 0; i < insns.length; i++) {
            List<LabelNode> targets = targets(insns[i]);
            if (targets.isEmpty()) continue;
            boolean inside = i >= start && i <= end;
            for (LabelNode l : targets) {
                int t = index.get(l);
                boolean tIn = t > start && t <= end;
                if (inside && !(t >= start && t <= end + 1)) return false;
                if (!inside && tIn) return false;
            }
        }
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            int s = index.get(t.start), e = index.get(t.end), h = index.get(t.handler);
            if (s <= end && e > start) return false;
            if (h >= start && h <= end) return false;
        }
        return true;
    }

    /** The instruction before this one in the same straight run of code. */
    static AbstractInsnNode prev(AbstractInsnNode in) {
        AbstractInsnNode p = in.getPrevious();
        while (p != null && p.getOpcode() < 0) p = p instanceof LabelNode ? null : p.getPrevious();
        return p;
    }

    static Integer intConst(AbstractInsnNode in) {
        int op = in.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH) return ((IntInsnNode) in).operand;
        return op == Opcodes.LDC && ((LdcInsnNode) in).cst instanceof Integer i ? i : null;
    }

    static List<LabelNode> targets(AbstractInsnNode in) {
        if (in instanceof JumpInsnNode j) return List.of(j.label);
        if (in instanceof TableSwitchInsnNode t) { List<LabelNode> l = new ArrayList<>(t.labels); l.add(t.dflt); return l; }
        if (in instanceof LookupSwitchInsnNode t) { List<LabelNode> l = new ArrayList<>(t.labels); l.add(t.dflt); return l; }
        return List.of();
    }

    private static boolean storedIn(AbstractInsnNode[] insns, int start, int end, int var) {
        for (int i = start; i <= end; i++) {
            if (insns[i] instanceof VarInsnNode v && v.var == var && v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE) return true;
            if (insns[i] instanceof IincInsnNode ii && ii.var == var) return true;
        }
        return false;
    }

    /** Live local variables before each instruction (backward data flow). */
    @SuppressWarnings("unchecked")
    private static Set<Integer>[] liveness(MethodNode m, AbstractInsnNode[] insns, Map<AbstractInsnNode, Integer> index) {
        int n = insns.length;
        Set<Integer>[] in = new Set[n + 1];
        for (int i = 0; i <= n; i++) in[i] = new HashSet<>();
        List<Integer>[] succ = new List[n];
        for (int i = 0; i < n; i++) {
            List<Integer> s = new ArrayList<>();
            int op = insns[i].getOpcode();
            boolean falls = !(op == Opcodes.GOTO || op == Opcodes.ATHROW || op >= Opcodes.IRETURN && op <= Opcodes.RETURN
                    || op == Opcodes.TABLESWITCH || op == Opcodes.LOOKUPSWITCH);
            if (falls && i + 1 < n) s.add(i + 1);
            for (LabelNode l : targets(insns[i])) s.add(index.get(l));
            for (TryCatchBlockNode t : m.tryCatchBlocks)
                if (i >= index.get(t.start) && i < index.get(t.end)) s.add(index.get(t.handler));
            succ[i] = s;
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = n - 1; i >= 0; i--) {
                Set<Integer> out = new HashSet<>();
                for (int s : succ[i]) out.addAll(in[s]);
                AbstractInsnNode x = insns[i];
                if (x instanceof VarInsnNode v) {
                    if (v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE) out.remove(v.var);
                    else if (v.getOpcode() != Opcodes.RET) out.add(v.var);
                } else if (x instanceof IincInsnNode ii) out.add(ii.var);
                if (!out.equals(in[i])) { in[i] = out; changed = true; }
            }
        }
        return in;
    }

    // ------------------------------------------------------------------ io

    private static Map<String, ClassNode> parse(Map<String, byte[]> entries) {
        Map<String, ClassNode> out = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!JarContents.isClass(e.getKey())) continue;
            try {
                ClassNode cn = new ClassNode();
                new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                if (out.putIfAbsent(cn.name, cn) == null) ENTRY.put(cn, e.getKey());
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static final Map<ClassNode, String> ENTRY = Collections.synchronizedMap(new WeakHashMap<>());

    private static void write(Map<String, byte[]> entries, Map<String, ClassNode> classes, Set<ClassNode> changed) {
        for (ClassNode cn : changed) {
            String entry = ENTRY.get(cn);
            if (entry == null) continue;
            try {
                ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                cn.accept(cw);
                entries.put(entry, cw.toByteArray());
            } catch (Throwable ignored) {
                // keep the original bytes
            }
        }
    }
}
