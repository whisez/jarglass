package com.jarglass.engine.deobf;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Stages 6–8:
 * <ul>
 *   <li>Stage 6: Allatori String XOR decryptor (shadow-class execution + 120-step stack-delta backward search
 *       + {@link StrConstInterpreter} data-flow analysis through {@code DUP_X1}/{@code SWAP}/locals/ternaries
 *       + StackTrace-keyed decryptor spoofing) + generic {@code Base64}/{@code StringBuilder} constant folding</li>
 *   <li>Stage 7: Fixed-point constant arithmetic folding ({@code int}, {@code long}, unary/binary ops & primitive casts)</li>
 *   <li>Stage 8: Dead ZKM method long-key init removal, dead {@code <clinit>} key-fetch & DES block bypass,
 *       empty {@code <clinit>} removal, and unreferenced {@code private static} field removal</li>
 * </ul>
 */
public final class AllatoriAndCleanupPass {
    private AllatoriAndCleanupPass() {}

    public static final class Stats {
        public int allatoriDecryptorsLoaded;
        public int allatoriDecrypted;
        public int allatoriFailed;
        public int allatoriMethodsRemoved;
        public int genericStringsFolded;
        public int constantsFolded;
        public int deadKeyInitsRemoved;
        public int deadClinitsRemoved;
        public int deadDesBlocksBypassed;
        public int deadFieldsRemoved;
    }

    private record DecryptorHandle(Method method, Field callerClassField, Field callerMethodField) {
        String invoke(String encrypted, String callerInternalName, String callerMethodName) throws Exception {
            if (callerClassField != null && callerMethodField != null) {
                callerClassField.set(null, callerInternalName.replace('/', '.'));
                callerMethodField.set(null, callerMethodName);
            }
            return (String) method.invoke(null, encrypted);
        }
    }

    public static Stats run(Map<String, ClassNode> classes, ZkmKeySolver.KeyProviderInfo prov) {
        Stats stats = new Stats();

        // === Stage 6a: Allatori String XOR decryptors (standard + StackTrace-keyed) ===
        Map<String, DecryptorHandle> allatoriDecryptors = new HashMap<>();
        Map<String, MethodNode> allatoriMethodNodes = new HashMap<>();
        Map<String, ClassNode> allatoriOwnerNodes = new HashMap<>();
        int shadowId = 0;

        for (ClassNode cn : classes.values()) {
            for (MethodNode mn : cn.methods) {
                if ((mn.access & Opcodes.ACC_STATIC) == 0 || !mn.desc.equals("(Ljava/lang/String;)Ljava/lang/String;")) continue;
                int kind = classifyAllatoriDecryptor(mn);
                // classifyAllatoriDecryptor is a loose structural match (IXOR + char[] + charAt + new
                // String(char[]) ANYWHERE in the method) — trivial for a hand-crafted malicious jar to
                // satisfy while also carrying unrelated payload instructions in the same method body.
                // Unlike the sandboxed Emulator, buildAllatoriShadow below genuinely EXECUTES this
                // method's bytecode via a real ClassLoader + reflection, so gate it the same way the
                // ZKM shadow path is gated: reject outright if it references anything outside the tiny
                // API surface a real Allatori string-xor decryptor ever needs.
                if (kind > 0 && AsmUtils.isMethodBodySafeToExecute(mn, cn.name)) {
                    try {
                        DecryptorHandle h = buildAllatoriShadow(cn, mn, ++shadowId, kind == 2);
                        String key = cn.name + "." + mn.name;
                        allatoriDecryptors.put(key, h);
                        allatoriMethodNodes.put(key, mn);
                        allatoriOwnerNodes.put(key, cn);
                    } catch (Throwable ignored) {}
                }
            }
        }
        stats.allatoriDecryptorsLoaded = allatoriDecryptors.size();

        if (!allatoriDecryptors.isEmpty()) {
            Set<String> stillReferenced = new HashSet<>();
            for (ClassNode cn : classes.values()) {
                for (MethodNode mn : cn.methods) {
                    List<MethodInsnNode> calls = new ArrayList<>();
                    for (AbstractInsnNode i : mn.instructions) {
                        if (i instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC
                                && mi.desc.equals("(Ljava/lang/String;)Ljava/lang/String;")
                                && allatoriDecryptors.containsKey(mi.owner + "." + mi.name)) {
                            calls.add(mi);
                        }
                    }
                    if (calls.isEmpty()) continue;

                    List<MethodInsnNode> deferred = new ArrayList<>();
                    for (MethodInsnNode mi : calls) {
                        String key = mi.owner + "." + mi.name;
                        DecryptorHandle dec = allatoriDecryptors.get(key);
                        AbstractInsnNode prev = findStringLdcBackward(mi);
                        if (prev instanceof LdcInsnNode ldc && ldc.cst instanceof String enc) {
                            try {
                                String plain = dec.invoke(enc, cn.name, mn.name);
                                mn.instructions.insertBefore(prev, new LdcInsnNode(plain));
                                mn.instructions.remove(prev);
                                mn.instructions.remove(mi);
                                stats.allatoriDecrypted++;
                            } catch (Throwable t) {
                                deferred.add(mi);
                            }
                        } else {
                            deferred.add(mi);
                        }
                    }

                    // Data-flow StrConstInterpreter fallback: tracks LDC String through DUP_X1, DUP, SWAP, ASTORE/ALOAD, ternaries!
                    if (!deferred.isEmpty()) {
                        resolveDeferredViaDataFlow(cn, mn, deferred, allatoriDecryptors, stillReferenced, stats);
                    }
                }
            }

            for (String key : allatoriDecryptors.keySet()) {
                if (!stillReferenced.contains(key)) {
                    allatoriOwnerNodes.get(key).methods.remove(allatoriMethodNodes.get(key));
                    stats.allatoriMethodsRemoved++;
                }
            }
        }

        // === Stage 6b: Generic Base64 & constant StringBuilder folding ===
        for (ClassNode cn : classes.values()) {
            for (MethodNode mn : cn.methods) {
                stats.genericStringsFolded += foldBase64Strings(mn);
                stats.genericStringsFolded += foldConstantStringBuilders(mn);
            }
        }

        // === Stage 7: Fixed-point constant arithmetic folding (int + long + primitive casts) ===
        for (ClassNode cn : classes.values()) {
            for (MethodNode mn : cn.methods) {
                stats.constantsFolded += foldConstants(mn);
            }
        }

        // === Stage 8a: Remove unused `long var = classKey ^ CONST` in methods ===
        if (prov != null) {
            for (ClassNode cn : classes.values()) {
                String classKeyField = findClassKeyField(cn, prov);
                if (classKeyField == null) continue;
                for (MethodNode mn : cn.methods) {
                    if (mn.name.equals("<clinit>")) continue;
                    stats.deadKeyInitsRemoved += removeDeadLongKeyInits(cn, mn, classKeyField);
                }
            }
        }

        // === Stage 8b: Clean dead ZKM <clinit> key-fetch prefixes & DES blocks ===
        Set<String> fieldsUsedOutsideClinit = new HashSet<>();
        Set<String> classesWithRemainingIndy = new HashSet<>();
        for (ClassNode cn : classes.values()) {
            for (MethodNode mn : cn.methods) {
                for (AbstractInsnNode insn : mn.instructions) {
                    if (insn instanceof InvokeDynamicInsnNode indy && !indy.bsm.getOwner().startsWith("java/")) {
                        classesWithRemainingIndy.add(cn.name);
                    }
                    if (!mn.name.equals("<clinit>") && insn instanceof FieldInsnNode fi) {
                        fieldsUsedOutsideClinit.add(fi.owner + "." + fi.name + ":" + fi.desc);
                    }
                }
            }
        }

        for (ClassNode cn : classes.values()) {
            if (classesWithRemainingIndy.contains(cn.name)) continue;
            MethodNode clinit = AsmUtils.findMethod(cn, "<clinit>", "()V");
            if (clinit == null) continue;
            if (!AsmUtils.hasLdcPrefix(clinit, "DES/") && !hasZkmKeyCall(clinit, prov)) continue;

            Set<String> deadZkmFields = new HashSet<>();
            for (FieldNode fn : cn.fields) {
                if ((fn.access & Opcodes.ACC_STATIC) == 0) continue;
                if (isDeadZkmFieldDesc(fn.desc) && !fieldsUsedOutsideClinit.contains(cn.name + "." + fn.name + ":" + fn.desc)) {
                    deadZkmFields.add(fn.name + ":" + fn.desc);
                }
            }

            if (isOnlyDeadZkmClinit(cn, clinit, prov, deadZkmFields)) {
                cn.methods.remove(clinit);
                stats.deadClinitsRemoved++;
            } else {
                boolean bypassed = bypassDeadDesInClinit(cn, clinit, deadZkmFields);
                if (bypassed) {
                    stats.deadDesBlocksBypassed++;
                }
                if (prov != null) {
                    stripDeadKeyFetchInClinit(cn, clinit, prov, deadZkmFields);
                }
                if (isEmptyVoidMethod(clinit)) {
                    cn.methods.remove(clinit);
                    stats.deadClinitsRemoved++;
                }
            }
        }

        // === Stage 8c: Remove completely unreferenced private static fields across the JAR ===
        Set<String> referencedFields = new HashSet<>();
        for (ClassNode cn : classes.values()) {
            for (MethodNode mn : cn.methods) {
                for (AbstractInsnNode insn : mn.instructions) {
                    if (insn instanceof FieldInsnNode fi) {
                        referencedFields.add(fi.owner + "." + fi.name + ":" + fi.desc);
                    }
                }
            }
        }
        for (ClassNode cn : classes.values()) {
            Iterator<FieldNode> it = cn.fields.iterator();
            while (it.hasNext()) {
                FieldNode fn = it.next();
                if ((fn.access & Opcodes.ACC_PRIVATE) != 0 && (fn.access & Opcodes.ACC_STATIC) != 0) {
                    if (!referencedFields.contains(cn.name + "." + fn.name + ":" + fn.desc)) {
                        it.remove();
                        stats.deadFieldsRemoved++;
                    }
                }
            }
        }

        return stats;
    }

    // ================================================================== Data-Flow StrConstInterpreter

    private static final class StrConstValue extends BasicValue {
        final Set<LdcInsnNode> sources; // non-null => every reaching producer is an LDC String

        StrConstValue(Type type, Set<LdcInsnNode> sources) {
            super(type);
            this.sources = sources;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof StrConstValue other)) return false;
            return Objects.equals(sources, other.sources) && super.equals(other);
        }

        @Override
        public int hashCode() {
            return Objects.hash(super.hashCode(), sources);
        }
    }

    /**
     * Propagates {@link LdcInsnNode} String constants cleanly through {@code DUP}, {@code DUP_X1},
     * {@code DUP_X2}, {@code SWAP}, {@code ASTORE}/{@code ALOAD}, and control-flow merges (ternaries/switches).
     */
    private static final class StrConstInterpreter extends BasicInterpreter {
        StrConstInterpreter() {
            super(Opcodes.ASM9);
        }

        @Override
        public BasicValue newOperation(AbstractInsnNode insn) throws AnalyzerException {
            if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String) {
                Set<LdcInsnNode> set = Collections.newSetFromMap(new IdentityHashMap<>());
                set.add(ldc);
                return new StrConstValue(Type.getObjectType("java/lang/String"), set);
            }
            return super.newOperation(insn);
        }

        @Override
        public BasicValue copyOperation(AbstractInsnNode insn, BasicValue value) throws AnalyzerException {
            return value; // Preserve StrConstValue across DUP, DUP_X1, DUP_X2, SWAP, ASTORE, ALOAD!
        }

        @Override
        public BasicValue naryOperation(AbstractInsnNode insn, List<? extends BasicValue> values) throws AnalyzerException {
            if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && mi.owner.equals("java/lang/String") && mi.name.equals("intern")
                    && mi.desc.equals("()Ljava/lang/String;") && values.size() == 1
                    && values.get(0) instanceof StrConstValue sc) {
                return sc;
            }
            return super.naryOperation(insn, values);
        }

        @Override
        public BasicValue merge(BasicValue v1, BasicValue v2) {
            if (v1 instanceof StrConstValue s1 && v2 instanceof StrConstValue s2) {
                if (s1.sources.equals(s2.sources)) return s1;
                Set<LdcInsnNode> merged = Collections.newSetFromMap(new IdentityHashMap<>());
                merged.addAll(s1.sources);
                merged.addAll(s2.sources);
                if (merged.size() <= 32) {
                    return new StrConstValue(Type.getObjectType("java/lang/String"), merged);
                }
            }
            return super.merge(v1, v2);
        }
    }

    private static void resolveDeferredViaDataFlow(
            ClassNode cn, MethodNode mn, List<MethodInsnNode> deferred,
            Map<String, DecryptorHandle> allatoriDecryptors,
            Set<String> stillReferenced, Stats stats) {

        Frame<BasicValue>[] frames;
        Map<AbstractInsnNode, Integer> indexMap;
        try {
            frames = new Analyzer<>(new StrConstInterpreter()).analyze(cn.name, mn);
            AbstractInsnNode[] arr = mn.instructions.toArray();
            indexMap = new IdentityHashMap<>(arr.length * 2);
            for (int i = 0; i < arr.length; i++) indexMap.put(arr[i], i);
        } catch (Throwable t) {
            for (MethodInsnNode mi : deferred) {
                stats.allatoriFailed++;
                stillReferenced.add(mi.owner + "." + mi.name);
            }
            return;
        }

        // Track which LdcInsnNodes are mutated in-place (to avoid double-decrypting if somehow shared)
        Set<LdcInsnNode> decryptedInPlace = Collections.newSetFromMap(new IdentityHashMap<>());

        for (MethodInsnNode mi : deferred) {
            String key = mi.owner + "." + mi.name;
            DecryptorHandle dec = allatoriDecryptors.get(key);
            boolean ok = false;

            Integer idx = indexMap.get(mi);
            if (idx != null && idx < frames.length && frames[idx] != null && frames[idx].getStackSize() > 0) {
                BasicValue top = frames[idx].getStack(frames[idx].getStackSize() - 1);
                if (top instanceof StrConstValue sc && !sc.sources.isEmpty()) {
                    if (sc.sources.size() == 1) {
                        LdcInsnNode ldc = sc.sources.iterator().next();
                        if (ldc.cst instanceof String enc && !decryptedInPlace.contains(ldc)) {
                            try {
                                String plain = dec.invoke(enc, cn.name, mn.name);
                                // Check if this LDC is consumed by any other instruction besides `mi`
                                if (isSingleConsumer(ldc, mi, mn, frames)) {
                                    ldc.cst = plain;
                                    decryptedInPlace.add(ldc);
                                    mn.instructions.remove(mi);
                                } else {
                                    mn.instructions.insertBefore(mi, new InsnNode(Opcodes.POP));
                                    mn.instructions.insertBefore(mi, new LdcInsnNode(plain));
                                    mn.instructions.remove(mi);
                                }
                                stats.allatoriDecrypted++;
                                ok = true;
                            } catch (Throwable ignored) {}
                        }
                    } else {
                        // Multi-producer ternary/switch: all reaching producers are LDC Strings!
                        boolean allExclusive = true;
                        for (LdcInsnNode ldc : sc.sources) {
                            if (decryptedInPlace.contains(ldc) || !(ldc.cst instanceof String) || !isSingleConsumer(ldc, mi, mn, frames)) {
                                allExclusive = false;
                                break;
                            }
                        }
                        if (allExclusive) {
                            try {
                                Map<LdcInsnNode, String> results = new IdentityHashMap<>();
                                for (LdcInsnNode ldc : sc.sources) {
                                    results.put(ldc, dec.invoke((String) ldc.cst, cn.name, mn.name));
                                }
                                for (Map.Entry<LdcInsnNode, String> e : results.entrySet()) {
                                    e.getKey().cst = e.getValue();
                                    decryptedInPlace.add(e.getKey());
                                }
                                mn.instructions.remove(mi);
                                stats.allatoriDecrypted++;
                                ok = true;
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            }
            if (!ok) {
                stats.allatoriFailed++;
                stillReferenced.add(key);
            }
        }
    }

    /** Returns true if no instruction other than {@code targetCall} consumes {@code ldc} from the stack. */
    private static boolean isSingleConsumer(LdcInsnNode ldc, MethodInsnNode targetCall, MethodNode mn, Frame<BasicValue>[] frames) {
        AbstractInsnNode[] arr = mn.instructions.toArray();
        for (int i = 0; i < arr.length; i++) {
            AbstractInsnNode insn = arr[i];
            if (insn == targetCall || insn == ldc) continue;
            int op = insn.getOpcode();
            if (op < 0 || op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2
                    || op == Opcodes.SWAP || op == Opcodes.ASTORE || op == Opcodes.ALOAD) {
                continue;
            }
            Frame<BasicValue> f = i < frames.length ? frames[i] : null;
            if (f == null) continue;
            // Check how many stack slots `insn` consumes
            int pops = consumedStackSlots(insn);
            int stackSize = f.getStackSize();
            for (int s = Math.max(0, stackSize - pops); s < stackSize; s++) {
                BasicValue v = f.getStack(s);
                if (v instanceof StrConstValue sc && sc.sources.contains(ldc)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static int consumedStackSlots(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (insn instanceof MethodInsnNode mi) {
            int args = (Type.getArgumentsAndReturnSizes(mi.desc) >> 2);
            return op == Opcodes.INVOKESTATIC ? args - 1 : args;
        }
        if (insn instanceof InvokeDynamicInsnNode indy) {
            return (Type.getArgumentsAndReturnSizes(indy.desc) >> 2) - 1;
        }
        if (insn instanceof FieldInsnNode) {
            return switch (op) {
                case Opcodes.GETSTATIC -> 0;
                case Opcodes.PUTSTATIC, Opcodes.GETFIELD -> 1;
                case Opcodes.PUTFIELD -> 2;
                default -> 1;
            };
        }
        if (op == Opcodes.ARETURN || op == Opcodes.ATHROW || op == Opcodes.POP
                || op == Opcodes.IFNULL || op == Opcodes.IFNONNULL || op == Opcodes.CHECKCAST
                || op == Opcodes.INSTANCEOF || op == Opcodes.MONITORENTER || op == Opcodes.MONITOREXIT) {
            return 1;
        }
        if (op == Opcodes.IF_ACMPEQ || op == Opcodes.IF_ACMPNE || op == Opcodes.POP2) return 2;
        if (op == Opcodes.AASTORE) return 3;
        return 0;
    }

    // ================================================================== Allatori Classification & Shadow

    /**
     * Returns 0 if not Allatori, 1 if standard Allatori String XOR, 2 if StackTrace-keyed Allatori/Stringer XOR.
     */
    private static int classifyAllatoriDecryptor(MethodNode mn) {
        boolean hasCharAt = false, hasIxor = false, hasNewCharArr = false, hasNewStr = false;
        boolean usesStackTrace = false;
        for (AbstractInsnNode i : mn.instructions) {
            if (i.getOpcode() == Opcodes.IXOR) hasIxor = true;
            if (i instanceof IntInsnNode ii && ii.getOpcode() == Opcodes.NEWARRAY && ii.operand == Opcodes.T_CHAR) hasNewCharArr = true;
            if (i instanceof MethodInsnNode mi && mi.owner.equals("java/lang/String") && mi.name.equals("charAt")) hasCharAt = true;
            if (i instanceof MethodInsnNode mi && mi.owner.equals("java/lang/String") && mi.name.equals("<init>") && mi.desc.equals("([C)V")) hasNewStr = true;
            if (i instanceof MethodInsnNode mi && (mi.name.equals("getStackTrace") || mi.owner.contains("StackTrace"))) usesStackTrace = true;
        }
        if (!(hasCharAt && hasIxor && hasNewCharArr && hasNewStr)) return 0;
        return usesStackTrace ? 2 : 1;
    }

    private static DecryptorHandle buildAllatoriShadow(ClassNode cn, MethodNode mn, int id, boolean spoofStackTrace) throws Exception {
        String shadowName = "allatorishadow/A_" + id;
        ClassNode shadow = new ClassNode();
        shadow.version = Opcodes.V17;
        shadow.access = Opcodes.ACC_PUBLIC;
        shadow.name = shadowName;
        shadow.superName = "java/lang/Object";

        if (spoofStackTrace) {
            shadow.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__caller_cls", "Ljava/lang/String;", null, ""));
            shadow.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__caller_mth", "Ljava/lang/String;", null, ""));
            // Helper method: public static StackTraceElement[] __fakeStack()
            MethodNode fakeStack = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__fakeStack", "()[Ljava/lang/StackTraceElement;", null, null);
            fakeStack.instructions.add(new InsnNode(Opcodes.ICONST_3));
            fakeStack.instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/StackTraceElement"));
            for (int idx = 0; idx < 3; idx++) {
                fakeStack.instructions.add(new InsnNode(Opcodes.DUP));
                fakeStack.instructions.add(new InsnNode(Opcodes.ICONST_0 + idx));
                fakeStack.instructions.add(new TypeInsnNode(Opcodes.NEW, "java/lang/StackTraceElement"));
                fakeStack.instructions.add(new InsnNode(Opcodes.DUP));
                if (idx == 0) {
                    fakeStack.instructions.add(new LdcInsnNode(cn.name.replace('/', '.')));
                    fakeStack.instructions.add(new LdcInsnNode(mn.name));
                } else {
                    fakeStack.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, shadowName, "__caller_cls", "Ljava/lang/String;"));
                    fakeStack.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, shadowName, "__caller_mth", "Ljava/lang/String;"));
                }
                fakeStack.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
                fakeStack.instructions.add(new InsnNode(Opcodes.ICONST_M1));
                fakeStack.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/StackTraceElement", "<init>",
                        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V", false));
                fakeStack.instructions.add(new InsnNode(Opcodes.AASTORE));
            }
            fakeStack.instructions.add(new InsnNode(Opcodes.ARETURN));
            shadow.methods.add(fakeStack);
        }

        ClassNode tmpIn = new ClassNode();
        tmpIn.version = Opcodes.V17;
        tmpIn.name = cn.name;
        tmpIn.superName = "java/lang/Object";
        tmpIn.methods.add(mn);

        ClassNode tmpOut = new ClassNode();
        tmpIn.accept(new ClassRemapper(tmpOut, new SimpleRemapper(cn.name, shadowName)));
        MethodNode copy = tmpOut.methods.get(0);
        copy.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
        copy.name = "decrypt";
        copy.localVariables = null;

        for (AbstractInsnNode insn : copy.instructions.toArray()) {
            // Replace any dead ZKM GETSTATIC <classKey> J with LCONST_0
            if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC && fi.desc.equals("J")) {
                copy.instructions.insertBefore(fi, new InsnNode(Opcodes.LCONST_0));
                copy.instructions.remove(fi);
            } else if (spoofStackTrace && insn instanceof MethodInsnNode mi
                    && mi.name.equals("getStackTrace") && mi.desc.equals("()[Ljava/lang/StackTraceElement;")) {
                copy.instructions.insertBefore(mi, new InsnNode(Opcodes.POP));
                copy.instructions.insertBefore(mi, new MethodInsnNode(Opcodes.INVOKESTATIC, shadowName, "__fakeStack", "()[Ljava/lang/StackTraceElement;", false));
                copy.instructions.remove(mi);
            }
        }
        shadow.methods.add(copy);

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        shadow.accept(cw);
        AsmUtils.MemClassLoader mcl = new AsmUtils.MemClassLoader(AllatoriAndCleanupPass.class.getClassLoader());
        Class<?> cls = mcl.define(shadowName.replace('/', '.'), cw.toByteArray());
        Method m = cls.getDeclaredMethod("decrypt", String.class);
        m.setAccessible(true);
        Field fCls = spoofStackTrace ? cls.getDeclaredField("__caller_cls") : null;
        Field fMth = spoofStackTrace ? cls.getDeclaredField("__caller_mth") : null;
        return new DecryptorHandle(m, fCls, fMth);
    }

    // ================================================================== Generic Base64 & StringBuilder Folding

    /** Folds {@code new String(Base64.getDecoder().decode("..."), [UTF_8])} into a plain {@code LDC String}. */
    private static int foldBase64Strings(MethodNode mn) {
        int count = 0;
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (!(insn instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKEVIRTUAL) continue;
            if (!mi.owner.equals("java/util/Base64$Decoder") || !mi.name.equals("decode") || !mi.desc.equals("(Ljava/lang/String;)[B")) continue;
            AbstractInsnNode arg = AsmUtils.prevReal(mi);
            AbstractInsnNode getDec = AsmUtils.prevReal(arg);
            if (!(arg instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String b64)) continue;
            if (!(getDec instanceof MethodInsnNode gm) || !gm.owner.equals("java/util/Base64") || !gm.name.equals("getDecoder")) continue;
            if (AsmUtils.hasJumpTargetBetween(getDec, mi)) continue;

            // Check if wrapped in `NEW java/lang/String; DUP; ...; INVOKESPECIAL String.<init>([B)V` or `([BLjava/nio/charset/Charset;)V`
            AbstractInsnNode dup = AsmUtils.prevReal(getDec);
            AbstractInsnNode nw = AsmUtils.prevReal(dup);
            AbstractInsnNode after = AsmUtils.nextReal(mi);
            if (nw instanceof TypeInsnNode ti && ti.getOpcode() == Opcodes.NEW && ti.desc.equals("java/lang/String")
                    && dup != null && dup.getOpcode() == Opcodes.DUP && !AsmUtils.hasJumpTargetBetween(nw, getDec)) {
                Charset cs = StandardCharsets.UTF_8;
                AbstractInsnNode charsetInsn = null;
                AbstractInsnNode initInsn = after;
                if (after instanceof FieldInsnNode fi && fi.owner.equals("java/nio/charset/StandardCharsets") && fi.name.equals("UTF_8")) {
                    charsetInsn = after;
                    initInsn = AsmUtils.nextReal(after);
                }
                if (initInsn instanceof MethodInsnNode init && init.getOpcode() == Opcodes.INVOKESPECIAL
                        && init.owner.equals("java/lang/String") && init.name.equals("<init>")
                        && (init.desc.equals("([B)V") || (charsetInsn != null && init.desc.equals("([BLjava/nio/charset/Charset;)V")))
                        && !AsmUtils.hasJumpTargetBetween(mi, initInsn)) {
                    try {
                        String decoded = new String(Base64.getDecoder().decode(b64), cs);
                        mn.instructions.insertBefore(nw, new LdcInsnNode(decoded));
                        mn.instructions.remove(nw);
                        mn.instructions.remove(dup);
                        mn.instructions.remove(getDec);
                        mn.instructions.remove(arg);
                        mn.instructions.remove(mi);
                        if (charsetInsn != null) mn.instructions.remove(charsetInsn);
                        mn.instructions.remove(initInsn);
                        count++;
                    } catch (IllegalArgumentException ignored) {}
                }
            }
        }
        return count;
    }

    /** Folds constant-only {@code new StringBuilder().append(...).toString()} chains into a single {@code LDC String}. */
    private static int foldConstantStringBuilders(MethodNode mn) {
        int count = 0;
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (!(insn instanceof TypeInsnNode nw) || nw.getOpcode() != Opcodes.NEW || !nw.desc.equals("java/lang/StringBuilder")) continue;
            AbstractInsnNode dup = AsmUtils.nextReal(nw);
            if (dup == null || dup.getOpcode() != Opcodes.DUP) continue;
            AbstractInsnNode init = AsmUtils.nextReal(dup);
            if (!(init instanceof MethodInsnNode im) || im.getOpcode() != Opcodes.INVOKESPECIAL
                    || !im.owner.equals("java/lang/StringBuilder") || !im.name.equals("<init>")) continue;

            List<AbstractInsnNode> chain = new ArrayList<>();
            chain.add(nw);
            chain.add(dup);
            StringBuilder sb = new StringBuilder();
            AbstractInsnNode cur;
            if (im.desc.equals("()V")) {
                chain.add(init);
                cur = AsmUtils.nextReal(init);
            } else {
                continue;
            }

            boolean ok = false;
            int appends = 0;
            while (cur != null && chain.size() < 200) {
                if (cur instanceof MethodInsnNode tm && tm.getOpcode() == Opcodes.INVOKEVIRTUAL
                        && tm.owner.equals("java/lang/StringBuilder") && tm.name.equals("toString") && tm.desc.equals("()Ljava/lang/String;")) {
                    chain.add(tm);
                    ok = appends >= 2;
                    break;
                }
                AbstractInsnNode app = AsmUtils.nextReal(cur);
                if (app instanceof MethodInsnNode am && am.getOpcode() == Opcodes.INVOKEVIRTUAL
                        && am.owner.equals("java/lang/StringBuilder") && am.name.equals("append")
                        && !AsmUtils.hasJumpTargetBetween(cur, app)) {
                    if (am.desc.equals("(Ljava/lang/String;)Ljava/lang/StringBuilder;") && cur instanceof LdcInsnNode l && l.cst instanceof String s) {
                        sb.append(s);
                    } else if (am.desc.equals("(C)Ljava/lang/StringBuilder;") && AsmUtils.getIntConst(cur) != null) {
                        sb.append((char) (int) AsmUtils.getIntConst(cur));
                    } else if (am.desc.equals("(I)Ljava/lang/StringBuilder;") && AsmUtils.getIntConst(cur) != null) {
                        sb.append(AsmUtils.getIntConst(cur));
                    } else {
                        break;
                    }
                    chain.add(cur);
                    chain.add(app);
                    appends++;
                    cur = AsmUtils.nextReal(app);
                } else {
                    break;
                }
            }
            if (ok && !AsmUtils.hasJumpTargetBetween(nw, chain.get(chain.size() - 1))) {
                mn.instructions.insertBefore(nw, new LdcInsnNode(sb.toString()));
                for (AbstractInsnNode c : chain) mn.instructions.remove(c);
                count++;
            }
        }
        return count;
    }

    // ================================================================== Stage 7: Constant Folding

    private static int foldConstants(MethodNode mn) {
        int totalFolded = 0;
        boolean changed = true;
        while (changed) {
            changed = false;
            AbstractInsnNode cur = mn.instructions.getFirst();
            while (cur != null) {
                int op = cur.getOpcode();

                if (op == Opcodes.INEG || op == Opcodes.I2B || op == Opcodes.I2C || op == Opcodes.I2S || op == Opcodes.I2L) {
                    AbstractInsnNode p1 = AsmUtils.prevReal(cur);
                    Integer v1 = AsmUtils.getIntConst(p1);
                    if (v1 != null && !AsmUtils.hasJumpTargetBetween(p1, cur)) {
                        AbstractInsnNode next = cur.getNext();
                        AbstractInsnNode rep = switch (op) {
                            case Opcodes.INEG -> AsmUtils.pushIntInsn(-v1);
                            case Opcodes.I2B -> AsmUtils.pushIntInsn((byte) (int) v1);
                            case Opcodes.I2C -> AsmUtils.pushIntInsn((char) (int) v1);
                            case Opcodes.I2S -> AsmUtils.pushIntInsn((short) (int) v1);
                            case Opcodes.I2L -> AsmUtils.pushLongInsn((long) v1);
                            default -> null;
                        };
                        if (rep != null) {
                            mn.instructions.insertBefore(p1, rep);
                            mn.instructions.remove(p1);
                            mn.instructions.remove(cur);
                            totalFolded++;
                            changed = true;
                            cur = next;
                            continue;
                        }
                    }
                }

                if (op == Opcodes.LNEG || op == Opcodes.L2I) {
                    AbstractInsnNode p1 = AsmUtils.prevReal(cur);
                    Long v1 = AsmUtils.getLongConst(p1);
                    if (v1 != null && !AsmUtils.hasJumpTargetBetween(p1, cur)) {
                        AbstractInsnNode next = cur.getNext();
                        AbstractInsnNode rep = (op == Opcodes.LNEG)
                                ? AsmUtils.pushLongInsn(-v1)
                                : AsmUtils.pushIntInsn((int) (long) v1);
                        mn.instructions.insertBefore(p1, rep);
                        mn.instructions.remove(p1);
                        mn.instructions.remove(cur);
                        totalFolded++;
                        changed = true;
                        cur = next;
                        continue;
                    }
                }

                if (op == Opcodes.IXOR || op == Opcodes.IAND || op == Opcodes.IOR
                        || op == Opcodes.ISHL || op == Opcodes.ISHR || op == Opcodes.IUSHR
                        || op == Opcodes.IADD || op == Opcodes.ISUB || op == Opcodes.IMUL) {
                    AbstractInsnNode p2 = AsmUtils.prevReal(cur);
                    Integer v2 = AsmUtils.getIntConst(p2);
                    if (v2 != null && !AsmUtils.hasJumpTargetBetween(p2, cur)) {
                        AbstractInsnNode p1 = AsmUtils.prevReal(p2);
                        Integer v1 = AsmUtils.getIntConst(p1);
                        if (v1 != null && !AsmUtils.hasJumpTargetBetween(p1, p2)) {
                            int res = switch (op) {
                                case Opcodes.IXOR -> v1 ^ v2;
                                case Opcodes.IAND -> v1 & v2;
                                case Opcodes.IOR -> v1 | v2;
                                case Opcodes.ISHL -> v1 << v2;
                                case Opcodes.ISHR -> v1 >> v2;
                                case Opcodes.IUSHR -> v1 >>> v2;
                                case Opcodes.IADD -> v1 + v2;
                                case Opcodes.ISUB -> v1 - v2;
                                case Opcodes.IMUL -> v1 * v2;
                                default -> 0;
                            };
                            AbstractInsnNode next = cur.getNext();
                            mn.instructions.insertBefore(p1, AsmUtils.pushIntInsn(res));
                            mn.instructions.remove(p1);
                            mn.instructions.remove(p2);
                            mn.instructions.remove(cur);
                            totalFolded++;
                            changed = true;
                            cur = next;
                            continue;
                        }
                    }
                }

                if (op == Opcodes.LXOR || op == Opcodes.LAND || op == Opcodes.LOR
                        || op == Opcodes.LADD || op == Opcodes.LSUB || op == Opcodes.LMUL) {
                    AbstractInsnNode p2 = AsmUtils.prevReal(cur);
                    Long v2 = AsmUtils.getLongConst(p2);
                    if (v2 != null && !AsmUtils.hasJumpTargetBetween(p2, cur)) {
                        AbstractInsnNode p1 = AsmUtils.prevReal(p2);
                        Long v1 = AsmUtils.getLongConst(p1);
                        if (v1 != null && !AsmUtils.hasJumpTargetBetween(p1, p2)) {
                            long res = switch (op) {
                                case Opcodes.LXOR -> v1 ^ v2;
                                case Opcodes.LAND -> v1 & v2;
                                case Opcodes.LOR -> v1 | v2;
                                case Opcodes.LADD -> v1 + v2;
                                case Opcodes.LSUB -> v1 - v2;
                                case Opcodes.LMUL -> v1 * v2;
                                default -> 0L;
                            };
                            AbstractInsnNode next = cur.getNext();
                            mn.instructions.insertBefore(p1, AsmUtils.pushLongInsn(res));
                            mn.instructions.remove(p1);
                            mn.instructions.remove(p2);
                            mn.instructions.remove(cur);
                            totalFolded++;
                            changed = true;
                            cur = next;
                            continue;
                        }
                    }
                }

                if (op == Opcodes.LSHL || op == Opcodes.LSHR || op == Opcodes.LUSHR) {
                    AbstractInsnNode p2 = AsmUtils.prevReal(cur);
                    Integer v2 = AsmUtils.getIntConst(p2);
                    if (v2 != null && !AsmUtils.hasJumpTargetBetween(p2, cur)) {
                        AbstractInsnNode p1 = AsmUtils.prevReal(p2);
                        Long v1 = AsmUtils.getLongConst(p1);
                        if (v1 != null && !AsmUtils.hasJumpTargetBetween(p1, p2)) {
                            long res = switch (op) {
                                case Opcodes.LSHL -> v1 << v2;
                                case Opcodes.LSHR -> v1 >> v2;
                                case Opcodes.LUSHR -> v1 >>> v2;
                                default -> 0L;
                            };
                            AbstractInsnNode next = cur.getNext();
                            mn.instructions.insertBefore(p1, AsmUtils.pushLongInsn(res));
                            mn.instructions.remove(p1);
                            mn.instructions.remove(p2);
                            mn.instructions.remove(cur);
                            totalFolded++;
                            changed = true;
                            cur = next;
                            continue;
                        }
                    }
                }

                cur = cur.getNext();
            }
        }
        return totalFolded;
    }

    // ================================================================== Stage 8: Dead ZKM Cleanup

    private static String findClassKeyField(ClassNode cn, ZkmKeySolver.KeyProviderInfo prov) {
        MethodNode clinit = AsmUtils.findMethod(cn, "<clinit>", "()V");
        if (clinit == null) return null;
        for (AbstractInsnNode insn : clinit.instructions) {
            if (insn instanceof MethodInsnNode mi && mi.owner.equals(prov.ifaceOwner) && mi.name.equals(prov.ifaceMethod)) {
                AbstractInsnNode after = AsmUtils.nextReal(mi);
                if (after != null && after.getOpcode() == Opcodes.DUP2) after = AsmUtils.nextReal(after);
                if (after instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC
                        && fi.owner.equals(cn.name) && fi.desc.equals("J")) {
                    return fi.name;
                }
            }
        }
        return null;
    }

    private static int removeDeadLongKeyInits(ClassNode cn, MethodNode mn, String classKeyField) {
        Set<Integer> loadedLongVars = new HashSet<>();
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LLOAD) {
                loadedLongVars.add(vi.var);
            }
        }
        int removed = 0;
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC
                    && fi.owner.equals(cn.name) && fi.name.equals(classKeyField) && fi.desc.equals("J")) {
                AbstractInsnNode n1 = AsmUtils.nextReal(insn);
                AbstractInsnNode n2 = AsmUtils.nextReal(n1);
                AbstractInsnNode n3 = AsmUtils.nextReal(n2);
                if (n1 instanceof LdcInsnNode ldc && ldc.cst instanceof Long
                        && n2 != null && n2.getOpcode() == Opcodes.LXOR
                        && n3 instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LSTORE
                        && !loadedLongVars.contains(vi.var)) {
                    mn.instructions.remove(insn);
                    mn.instructions.remove(n1);
                    mn.instructions.remove(n2);
                    mn.instructions.remove(n3);
                    removed++;
                } else if (n1 instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LSTORE
                        && !loadedLongVars.contains(vi.var)) {
                    mn.instructions.remove(insn);
                    mn.instructions.remove(n1);
                    removed++;
                }
            }
        }
        return removed;
    }

    private static void stripDeadKeyFetchInClinit(
            ClassNode cn, MethodNode clinit, ZkmKeySolver.KeyProviderInfo prov, Set<String> deadZkmFields) {
        Set<String> readInClinit = new HashSet<>();
        for (AbstractInsnNode i : clinit.instructions) {
            if (i instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC && fi.owner.equals(cn.name)) {
                readInClinit.add(fi.name + ":" + fi.desc);
            }
        }

        AbstractInsnNode[] arr = clinit.instructions.toArray();
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] instanceof MethodInsnNode mi
                    && mi.owner.equals(prov.providerOwner) && mi.name.equals(prov.providerMethod)) {
                int start = i;
                int ldcFound = 0;
                for (int b = i - 1; b >= Math.max(0, i - 10); b--) {
                    if (arr[b] instanceof LdcInsnNode l && l.cst instanceof Long) {
                        ldcFound++;
                        start = b;
                        if (ldcFound == 2) break;
                    }
                }
                int end = -1;
                for (int f = i + 1; f <= Math.min(arr.length - 1, i + 6); f++) {
                    if (arr[f] instanceof MethodInsnNode mi2
                            && mi2.owner.equals(prov.ifaceOwner) && mi2.name.equals(prov.ifaceMethod)) {
                        end = f;
                        break;
                    }
                }
                if (ldcFound == 2 && end > i) {
                    AbstractInsnNode after = AsmUtils.nextReal(arr[end]);
                    if (after instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC
                            && fi.owner.equals(cn.name) && fi.desc.equals("J")
                            && deadZkmFields.contains(fi.name + ":J")
                            && !readInClinit.contains(fi.name + ":J")) {
                        for (int k = start; k <= end; k++) {
                            if (arr[k].getOpcode() >= 0) clinit.instructions.remove(arr[k]);
                        }
                        clinit.instructions.remove(after);
                    }
                }
            }
        }
    }

    private static boolean isEmptyVoidMethod(MethodNode mn) {
        int realCount = 0;
        AbstractInsnNode only = null;
        for (AbstractInsnNode i : mn.instructions) {
            if (i.getOpcode() >= 0) {
                realCount++;
                only = i;
                if (realCount > 1) return false;
            }
        }
        return realCount == 0 || (realCount == 1 && only.getOpcode() == Opcodes.RETURN);
    }

    private static boolean hasZkmKeyCall(MethodNode mn, ZkmKeySolver.KeyProviderInfo prov) {
        if (prov == null) return false;
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof MethodInsnNode mi && mi.owner.equals(prov.providerOwner) && mi.name.equals(prov.providerMethod)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDeadZkmFieldDesc(String desc) {
        return desc.equals("J") || desc.equals("[J") || desc.equals("[Ljava/lang/Integer;")
                || desc.equals("[Ljava/lang/Long;") || desc.equals("Ljava/util/Map;")
                || desc.equals("[Ljava/lang/Object;") || desc.equals("[Ljava/lang/String;")
                || desc.equals("Ljava/lang/String;");
    }

    private static boolean isOnlyDeadZkmClinit(
            ClassNode cn, MethodNode clinit, ZkmKeySolver.KeyProviderInfo prov, Set<String> deadZkmFields) {
        for (AbstractInsnNode insn : clinit.instructions) {
            if (insn instanceof InvokeDynamicInsnNode) return false;
            if (insn instanceof FieldInsnNode fi) {
                if (fi.owner.equals(cn.name)) {
                    if (!deadZkmFields.contains(fi.name + ":" + fi.desc)) return false;
                } else if (!AsmUtils.isAllowedZkmOwner(fi.owner, cn.name)) {
                    return false;
                }
            } else if (insn instanceof MethodInsnNode mi) {
                if (prov != null && (mi.owner.equals(prov.providerOwner) || mi.owner.equals(prov.ifaceOwner))) continue;
                if (!AsmUtils.isAllowedZkmOwner(mi.owner, cn.name)) return false;
                if (mi.owner.equals(cn.name)) return false;
            } else if (insn instanceof TypeInsnNode ti) {
                if (!AsmUtils.isAllowedZkmOwner(ti.desc, cn.name)) return false;
            }
        }
        return true;
    }

    private static boolean bypassDeadDesInClinit(ClassNode cn, MethodNode clinit, Set<String> deadZkmFields) {
        AbstractInsnNode[] arr = clinit.instructions.toArray();
        int firstDes = -1, lastDesPut = -1;
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] instanceof LdcInsnNode l && l.cst instanceof String s && s.startsWith("DES/")) {
                if (firstDes == -1) firstDes = i;
            }
        }
        if (firstDes == -1) return false;
        for (int i = firstDes; i < arr.length; i++) {
            if (arr[i] instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC && fi.owner.equals(cn.name)) {
                if (deadZkmFields.contains(fi.name + ":" + fi.desc)
                        && (fi.desc.equals("[J") || fi.desc.equals("[Ljava/lang/Integer;") || fi.desc.equals("[Ljava/lang/Long;")
                        || fi.desc.equals("[Ljava/lang/String;") || fi.desc.equals("Ljava/lang/String;"))) {
                    lastDesPut = i;
                }
            }
        }
        if (lastDesPut == -1) return false;

        for (int i = firstDes; i <= lastDesPut; i++) {
            if (arr[i] instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC) {
                if (!fi.owner.equals(cn.name) || !deadZkmFields.contains(fi.name + ":" + fi.desc)) return false;
            }
            if (arr[i] instanceof MethodInsnNode mi && !AsmUtils.isAllowedZkmOwner(mi.owner, cn.name)) {
                return false;
            }
            if (arr[i] instanceof InvokeDynamicInsnNode) return false;
        }

        AbstractInsnNode afterLastPut = AsmUtils.nextReal(arr[lastDesPut]);
        // Skip trailing POP/POP2 left from `DUP; PUTSTATIC; POP` before checking GOTO / fallthrough
        while (afterLastPut != null && (afterLastPut.getOpcode() == Opcodes.POP || afterLastPut.getOpcode() == Opcodes.POP2)) {
            afterLastPut = AsmUtils.nextReal(afterLastPut);
        }
        LabelNode targetAfterDes;
        if (afterLastPut instanceof JumpInsnNode ji && ji.getOpcode() == Opcodes.GOTO) {
            targetAfterDes = ji.label;
        } else if (afterLastPut != null) {
            targetAfterDes = new LabelNode();
            clinit.instructions.insertBefore(afterLastPut, targetAfterDes);
        } else {
            return false;
        }

        JumpInsnNode gotoInsn = new JumpInsnNode(Opcodes.GOTO, targetAfterDes);
        clinit.instructions.insertBefore(arr[firstDes], gotoInsn);
        try {
            Analyzer<BasicValue> analyzer = new Analyzer<>(new BasicInterpreter());
            Frame<BasicValue>[] frames = analyzer.analyze(cn.name, clinit);
            AbstractInsnNode[] updated = clinit.instructions.toArray();
            for (int i = 0; i < updated.length; i++) {
                if (frames[i] == null && updated[i].getOpcode() >= 0) {
                    clinit.instructions.remove(updated[i]);
                }
            }
            // Remove try-catch blocks whose protected region became empty
            clinit.tryCatchBlocks.removeIf(t -> {
                for (AbstractInsnNode p = t.start; p != null && p != t.end; p = p.getNext()) {
                    if (p.getOpcode() >= 0) return false;
                }
                return true;
            });
            return true;
        } catch (Throwable t) {
            // Roll back inserted GOTO so we never leave broken stack/CFG in <clinit>
            clinit.instructions.remove(gotoInsn);
            return false;
        }
    }

    private static AbstractInsnNode findStringLdcBackward(AbstractInsnNode callInsn) {
        int needed = 0;
        AbstractInsnNode cur = callInsn.getPrevious();
        int steps = 0;
        while (cur != null && steps < 120) {
            int op = cur.getOpcode();
            if (op < 0) { cur = cur.getPrevious(); continue; }
            steps++;
            if (needed == 0 && cur instanceof LdcInsnNode ldc && ldc.cst instanceof String) {
                return cur;
            }
            if (cur instanceof JumpInsnNode || cur instanceof TableSwitchInsnNode || cur instanceof LookupSwitchInsnNode
                    || op == Opcodes.ATHROW || (op >= Opcodes.IRETURN && op <= Opcodes.RETURN)) {
                return null;
            }
            int delta = AsmUtils.stackDelta(cur);
            if (delta == Integer.MIN_VALUE) return null;
            needed -= delta;
            if (needed < 0) return null;
            cur = cur.getPrevious();
        }
        return null;
    }
}
