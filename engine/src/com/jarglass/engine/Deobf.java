package com.jarglass.engine;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.util.*;

/**
 * Static deobfuscation passes that undo common obfuscator transformations without ever running the code:
 * <ul>
 *   <li>static-initialiser splitting ({@code static { a(); b(); }}) is inlined back into {@code <clinit>}, so enum
 *       constants and field initialisers decompile normally;</li>
 *   <li>string pools ({@code strings_xxx[3]}) are replaced by the literal strings;</li>
 *   <li>branches on constant conditions (opaque predicates) are folded and unreachable code is removed.</li>
 * </ul>
 */
final class Deobf {
    private Deobf() {}

    static final class Stats {
        int clinitInlined, poolStrings, branchesFolded, deadInsns, decrypted, numbersFolded;
    }

    /** @param externalFieldRefs "owner.name" of every field referenced from another class in the jar */
    static byte[] apply(byte[] bytes, Set<String> externalFieldRefs, Stats stats) {
        ClassNode cn = new ClassNode();
        new ClassReader(bytes).accept(cn, ClassReader.SKIP_FRAMES);
        boolean changed = false;
        changed |= inlineClinitHelpers(cn, stats);
        changed |= inlineStringPool(cn, externalFieldRefs, stats);
        for (MethodNode m : cn.methods) changed |= foldConstantBranches(m, stats);
        for (MethodNode m : cn.methods) changed |= removeDeadCode(cn.name, m, stats);
        if (!changed) return bytes;
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS); // frames are not needed by decompilers
        cn.accept(cw);
        return cw.toByteArray();
    }

    // ------------------------------------------------------------------ static initialiser splitting

    private static boolean inlineClinitHelpers(ClassNode cn, Stats stats) {
        MethodNode clinit = method(cn, "<clinit>", "()V");
        if (clinit == null) return false;
        boolean any = false;
        for (int round = 0; round < 8; round++) {
            boolean changed = false;
            for (AbstractInsnNode in : clinit.instructions.toArray()) {
                if (!(in instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKESTATIC || !mi.owner.equals(cn.name) || !mi.desc.equals("()V"))
                    continue;
                MethodNode target = method(cn, mi.name, mi.desc);
                if (target == null || target == clinit || (target.access & Opcodes.ACC_STATIC) == 0 || target.instructions.size() == 0) continue;
                if (!splitPart(target)) continue;
                if (callCount(cn, mi.name, mi.desc) != 1 || calls(target, cn.name, mi.name, mi.desc)) continue;
                inline(clinit, mi, target);
                cn.methods.remove(target);
                stats.clinitInlined++;
                changed = any = true;
            }
            if (!changed) break;
        }
        return any;
    }

    /**
     * A piece an obfuscator cut out of the initialiser, not a method somebody wrote: only this class can reach it (a
     * call from another class or a method handle would be left without a target), and either it is marked synthetic
     * or it has a name no person would choose.
     */
    private static boolean splitPart(MethodNode m) {
        if ((m.access & Opcodes.ACC_PRIVATE) == 0 || m.visibleAnnotations != null || m.invisibleAnnotations != null) return false;
        if ((m.access & Opcodes.ACC_SYNTHETIC) != 0 || m.name.length() <= 2) return true;
        if (m.name.startsWith("static_") || m.name.contains("clinit") || m.name.contains("$")) return true;
        int plain = 0;
        for (int i = 0; i < m.name.length(); i++) if (Character.isLowerCase(m.name.charAt(i)) && m.name.charAt(i) < 128) plain++;
        return m.name.matches("[Il1O0o_]+") || plain * 2 < m.name.length() || m.name.chars().filter(Character::isDigit).count() * 3 > m.name.length();
    }

    private static void inline(MethodNode into, MethodInsnNode call, MethodNode target) {
        Map<LabelNode, LabelNode> labels = new HashMap<>();
        for (AbstractInsnNode in : target.instructions) if (in instanceof LabelNode l) labels.put(l, new LabelNode());
        LabelNode end = new LabelNode();
        int shift = into.maxLocals;
        InsnList copy = new InsnList();
        for (AbstractInsnNode in : target.instructions) {
            if (in instanceof FrameNode || in instanceof LineNumberNode) continue;
            if (in.getOpcode() == Opcodes.RETURN) { copy.add(new JumpInsnNode(Opcodes.GOTO, end)); continue; }
            AbstractInsnNode c = in.clone(labels);
            if (c instanceof VarInsnNode v) v.var += shift;
            if (c instanceof IincInsnNode ii) ii.var += shift;
            copy.add(c);
        }
        copy.add(end);
        for (TryCatchBlockNode t : target.tryCatchBlocks)
            into.tryCatchBlocks.add(new TryCatchBlockNode(labels.get(t.start), labels.get(t.end), labels.get(t.handler), t.type));
        into.instructions.insert(call, copy);
        into.instructions.remove(call);
        into.maxLocals = shift + target.maxLocals;
        into.maxStack = Math.max(into.maxStack, target.maxStack);
    }

    private static int callCount(ClassNode cn, String name, String desc) {
        int n = 0;
        for (MethodNode m : cn.methods)
            for (AbstractInsnNode in : m.instructions)
                if (in instanceof MethodInsnNode mi && mi.owner.equals(cn.name) && mi.name.equals(name) && mi.desc.equals(desc)) n++;
                else if (in instanceof InvokeDynamicInsnNode d) {
                    for (Object a : d.bsmArgs) if (a instanceof Handle h && h.getOwner().equals(cn.name) && h.getName().equals(name) && h.getDesc().equals(desc)) n += 2;
                }
        return n;
    }

    private static boolean calls(MethodNode m, String owner, String name, String desc) {
        for (AbstractInsnNode in : m.instructions)
            if (in instanceof MethodInsnNode mi && mi.owner.equals(owner) && mi.name.equals(name) && mi.desc.equals(desc)) return true;
        return false;
    }

    // ------------------------------------------------------------------ string pools

    private static boolean inlineStringPool(ClassNode cn, Set<String> external, Stats stats) {
        MethodNode clinit = method(cn, "<clinit>", "()V");
        if (clinit == null) return false;
        boolean any = false;
        for (FieldNode f : new ArrayList<>(cn.fields)) {
            if ((f.access & Opcodes.ACC_STATIC) == 0 || !f.desc.equals("[Ljava/lang/String;")) continue;
            if (external.contains(cn.name + "." + f.name)) continue;
            // the fill: <n> ANEWARRAY String [CHECKCAST] PUTSTATIC f, then (GETSTATIC f, <i>, LDC s, [CHECKCAST], AASTORE)*
            Map<Integer, String> values = new HashMap<>();
            List<AbstractInsnNode> fill = new ArrayList<>();
            boolean ok = false;
            AbstractInsnNode[] code = real(clinit);
            for (int i = 0; i + 2 < code.length; i++) {
                if (intConst(code[i]) == null || !(code[i + 1] instanceof TypeInsnNode t) || t.getOpcode() != Opcodes.ANEWARRAY || !t.desc.equals("java/lang/String"))
                    continue;
                int j = i + 2;
                if (isCast(next(code, j))) j++;
                if (!(next(code, j) instanceof FieldInsnNode p) || p.getOpcode() != Opcodes.PUTSTATIC || !p.owner.equals(cn.name) || !p.name.equals(f.name))
                    continue;
                for (int k = i; k <= j; k++) fill.add(code[k]);
                j++;
                while (true) {
                    AbstractInsnNode a = next(code, j), b = next(code, j + 1), c = next(code, j + 2);
                    if (!(a instanceof FieldInsnNode g) || g.getOpcode() != Opcodes.GETSTATIC || !g.owner.equals(cn.name) || !g.name.equals(f.name)
                            || intConst(b) == null || !(c instanceof LdcInsnNode l) || !(l.cst instanceof String str)) break;
                    int e = j + 3;
                    if (isCast(next(code, e))) e++;
                    AbstractInsnNode st = next(code, e);
                    if (st == null || st.getOpcode() != Opcodes.AASTORE) break;
                    values.put(intConst(b), str);
                    for (int k = j; k <= e; k++) fill.add(code[k]);
                    j = e + 1;
                }
                ok = true;
                break;
            }
            if (!ok || values.isEmpty()) continue;
            // every other use must be a constant-index load
            List<AbstractInsnNode[]> loads = new ArrayList<>();
            boolean clean = true;
            Set<AbstractInsnNode> fillSet = Collections.newSetFromMap(new IdentityHashMap<>());
            fillSet.addAll(fill);
            for (MethodNode m : cn.methods) {
                AbstractInsnNode[] c = real(m);
                for (int i = 0; i < c.length; i++) {
                    if (!(c[i] instanceof FieldInsnNode g) || !g.owner.equals(cn.name) || !g.name.equals(f.name) || fillSet.contains(c[i])) continue;
                    AbstractInsnNode idx = i + 1 < c.length ? c[i + 1] : null, load = i + 2 < c.length ? c[i + 2] : null;
                    Integer k = intConst(idx);
                    if (g.getOpcode() == Opcodes.GETSTATIC && k != null && load != null && load.getOpcode() == Opcodes.AALOAD && values.containsKey(k)) {
                        AbstractInsnNode cast = i + 3 < c.length && isCast(c[i + 3]) ? c[i + 3] : null;
                        loads.add(new AbstractInsnNode[]{c[i], idx, load, new LdcInsnNode(values.get(k)), cast});
                    } else { clean = false; break; }
                }
                if (!clean) break;
                for (AbstractInsnNode[] l : loads) if (m.instructions.contains(l[0])) {
                    m.instructions.insert(l[2], l[3]);
                    m.instructions.remove(l[0]);
                    m.instructions.remove(l[1]);
                    m.instructions.remove(l[2]);
                    if (l[4] != null && m.instructions.contains(l[4])) m.instructions.remove(l[4]);
                }
                loads.clear();
            }
            if (!clean) continue;
            for (AbstractInsnNode in : fill) clinit.instructions.remove(in);
            cn.fields.remove(f);
            stats.poolStrings += values.size();
            any = true;
        }
        return any;
    }

    private static boolean isCast(AbstractInsnNode in) {
        return in instanceof TypeInsnNode t && t.getOpcode() == Opcodes.CHECKCAST
                && (t.desc.equals("java/lang/String") || t.desc.equals("[Ljava/lang/String;"));
    }

    /** Instructions without labels / line numbers / frames, for pattern matching. */
    private static AbstractInsnNode[] real(MethodNode m) {
        List<AbstractInsnNode> l = new ArrayList<>();
        for (AbstractInsnNode in : m.instructions) if (in.getOpcode() >= 0) l.add(in);
        return l.toArray(new AbstractInsnNode[0]);
    }

    private static AbstractInsnNode next(AbstractInsnNode[] code, int i) {
        return i < code.length ? code[i] : null;
    }

    private static Integer intConst(AbstractInsnNode in) {
        if (in == null) return null;
        int op = in.getOpcode();
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) return op - Opcodes.ICONST_0;
        if (in instanceof IntInsnNode i && (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH)) return i.operand;
        if (in instanceof LdcInsnNode l && l.cst instanceof Integer v) return v;
        return null;
    }

    // ------------------------------------------------------------------ opaque predicates

    private static boolean foldConstantBranches(MethodNode m, Stats stats) {
        boolean any = false;
        for (AbstractInsnNode in : m.instructions.toArray()) {
            if (!(in instanceof JumpInsnNode j)) continue;
            int op = j.getOpcode();
            Boolean taken = null;
            AbstractInsnNode a = prevReal(in), b = a == null ? null : prevReal(a);
            if (op >= Opcodes.IFEQ && op <= Opcodes.IFLE) {
                Integer v = intConst(a);
                if (v != null) taken = cmp(op - Opcodes.IFEQ, v, 0);
                if (taken != null) { m.instructions.remove(a); }
            } else if (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ICMPLE) {
                Integer y = intConst(a), x = intConst(b);
                if (x != null && y != null) {
                    taken = cmp(op - Opcodes.IF_ICMPEQ, x, y);
                    m.instructions.remove(a);
                    m.instructions.remove(b);
                }
            }
            if (taken == null) continue;
            if (taken) m.instructions.set(in, new JumpInsnNode(Opcodes.GOTO, j.label));
            else m.instructions.remove(in);
            stats.branchesFolded++;
            any = true;
        }
        return any;
    }

    private static Boolean cmp(int kind, int x, int y) {
        return switch (kind) {
            case 0 -> x == y;
            case 1 -> x != y;
            case 2 -> x < y;
            case 3 -> x >= y;
            case 4 -> x > y;
            case 5 -> x <= y;
            default -> null;
        };
    }

    private static AbstractInsnNode prevReal(AbstractInsnNode in) {
        AbstractInsnNode p = in.getPrevious();
        while (p != null && p.getOpcode() < 0) {
            if (p instanceof LabelNode) return null; // a jump target in between: value may come from elsewhere
            p = p.getPrevious();
        }
        return p;
    }

    /** Removes instructions no execution path reaches (left behind by folded predicates / junk code). */
    private static boolean removeDeadCode(String owner, MethodNode m, Stats stats) {
        if (m.instructions.size() == 0 || (m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return false;
        Frame<BasicValue>[] frames;
        try {
            frames = new Analyzer<>(new BasicInterpreter()).analyze(owner, m);
        } catch (Exception e) {
            return false;
        }
        AbstractInsnNode[] insns = m.instructions.toArray();
        int removed = 0;
        for (int i = 0; i < insns.length; i++) {
            if (frames[i] == null && insns[i].getOpcode() >= 0) {
                m.instructions.remove(insns[i]);
                removed++;
            }
        }
        if (removed == 0) return false;
        // try/catch ranges that became empty
        m.tryCatchBlocks.removeIf(t -> {
            for (AbstractInsnNode p = t.start; p != null && p != t.end; p = p.getNext()) if (p.getOpcode() >= 0) return false;
            return true;
        });
        stats.deadInsns += removed;
        return true;
    }

    private static MethodNode method(ClassNode cn, String name, String desc) {
        for (MethodNode m : cn.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
        return null;
    }

    /** Fields referenced from a class other than their owner (string pools used that way are left alone). */
    static void collectExternalFieldRefs(byte[] bytes, Set<String> out) {
        ClassReader cr = new ClassReader(bytes);
        String self = cr.getClassName();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int op, String owner, String name, String desc) {
                        if (!owner.equals(self) && desc.equals("[Ljava/lang/String;")) out.add(owner + "." + name);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
}
