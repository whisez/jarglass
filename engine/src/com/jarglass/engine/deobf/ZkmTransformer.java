package com.jarglass.engine.deobf;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

/**
 * Stages 2–5: ZKM Shadow-Class DES/CBC & XOR decryptor, Stack-Delta {@code invokedynamic} resolver,
 * Stage-1 & {@code <clinit>} local enum {@code String[]} inliner, and Fake {@code try-catch} / CFG cleaner.
 */
public final class ZkmTransformer {
    private ZkmTransformer() {}

    public static final class Stats {
        public int classesProcessed;
        public int shadowLoaded;
        public int shadowFailed;
        public int indyMemberResolved;
        public int indyIntResolved;
        public int indyLongResolved;
        public int indyStrResolved;
        public int indyRemaining;
        public int stage1StringsInlined;
        public int fakeTryCatchRemoved;
        public int deadInsnsRemoved;
        public int zkmMethodsCleaned;
        public int clinitsRemoved;
    }

    public static Stats run(Map<String, ClassNode> allClasses, ZkmKeySolver.Result keyResult) {
        Stats stats = new Stats();

        Set<String> knownInterfaces = new HashSet<>();
        for (ClassNode cn : allClasses.values()) {
            if ((cn.access & Opcodes.ACC_INTERFACE) != 0) {
                knownInterfaces.add(cn.name);
            }
            if (cn.interfaces != null) {
                knownInterfaces.addAll(cn.interfaces);
            }
        }

        int shadowCounter = 0;
        for (ClassNode cn : allClasses.values()) {
            try {
                boolean touched = processClass(cn, ++shadowCounter, keyResult, knownInterfaces, stats);
                if (touched) stats.classesProcessed++;
            } catch (Throwable ignored) {
                // Keep class intact on unexpected bytecode edge-case
            }
        }
        return stats;
    }

    private static boolean processClass(
            ClassNode cn, int shadowId, ZkmKeySolver.Result keyResult,
            Set<String> knownInterfaces, Stats stats) {

        ZkmKeySolver.KeyProviderInfo prov = keyResult.provider;
        boolean hasZkmKey = false;
        boolean hasDes = false;
        boolean hasZkmIndy = false;

        for (MethodNode mn : cn.methods) {
            for (AbstractInsnNode insn : mn.instructions) {
                if (prov != null && insn instanceof MethodInsnNode mi
                        && mi.owner.equals(prov.providerOwner) && mi.name.equals(prov.providerMethod)) {
                    hasZkmKey = true;
                } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s && s.startsWith("DES/")) {
                    hasDes = true;
                } else if (insn instanceof InvokeDynamicInsnNode indy && !indy.bsm.getOwner().startsWith("java/")) {
                    hasZkmIndy = true;
                }
            }
        }

        Set<String> exHelperKeys = new HashSet<>();
        for (MethodNode mn : cn.methods) {
            if (isSyntheticExceptionHelper(mn)) {
                exHelperKeys.add(mn.name + mn.desc);
            }
        }

        if (!hasZkmKey && !hasDes && !hasZkmIndy && exHelperKeys.isEmpty()) {
            return false;
        }

        // Step A: Find classKeyField & classKeyValue from <clinit>
        String classKeyField = null;
        Long classKeyValue = keyResult.classKeys.get(cn.name);
        MethodNode clinit = AsmUtils.findMethod(cn, "<clinit>", "()V");
        if (clinit != null && classKeyValue != null && prov != null) {
            for (AbstractInsnNode insn : clinit.instructions) {
                if (insn instanceof MethodInsnNode mi2
                        && mi2.owner.equals(prov.ifaceOwner) && mi2.name.equals(prov.ifaceMethod)) {
                    AbstractInsnNode after = AsmUtils.nextReal(mi2);
                    if (after != null && after.getOpcode() == Opcodes.DUP2) after = AsmUtils.nextReal(after);
                    if (after instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC
                            && fi.owner.equals(cn.name) && fi.desc.equals("J")) {
                        classKeyField = fi.name;
                    }
                    break;
                }
            }
        }

        // Step B: Identify ZKM helper methods in cn
        MethodNode intDecryptMethod = null;
        MethodNode longDecryptMethod = null;
        MethodNode strDecryptMethod = null;
        MethodNode xorMethod = null;
        MethodNode objArrayInitMethod = null;
        MethodNode utf8Method = null;
        MethodNode memberBsmHelper = null;

        for (MethodNode mn : cn.methods) {
            if ((mn.access & Opcodes.ACC_STATIC) == 0) continue;
            if (mn.desc.equals("(IJ)I") && AsmUtils.hasLdcString(mn, "DES/CBC/NoPadding")) {
                intDecryptMethod = mn;
            } else if (mn.desc.equals("(IJ)J") && AsmUtils.hasLdcString(mn, "DES/CBC/NoPadding")) {
                longDecryptMethod = mn;
            } else if (mn.desc.equals("(IJ)Ljava/lang/String;") && AsmUtils.hasLdcString(mn, "DES/CBC/PKCS5Padding")) {
                strDecryptMethod = mn;
            } else if (mn.desc.equals("(JJ)I") && AsmUtils.hasSwitchInsn(mn)) {
                xorMethod = mn;
            } else if (mn.desc.equals("()V") && !mn.name.equals("<clinit>")
                    && (AsmUtils.hasPrimitiveClassField(mn) || isObjArrayInitMethod(cn, mn))) {
                objArrayInitMethod = mn;
            } else if (mn.desc.equals("([B)Ljava/lang/String;")) {
                utf8Method = mn;
            } else if (mn.desc.equals("(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/invoke/MutableCallSite;Ljava/lang/String;Ljava/lang/invoke/MethodType;JJ)Ljava/lang/invoke/MethodHandle;")) {
                memberBsmHelper = mn;
            }
        }

        // Extract char -> opcode mapping from memberBsmHelper
        Map<Integer, Integer> charToOpcode = new HashMap<>();
        if (memberBsmHelper != null) {
            extractCharToOpcode(memberBsmHelper, charToOpcode);
        }

        // Identify xorMethod's Object[] and String[] field names
        String xorObjField = null;
        String xorStrField = null;
        if (xorMethod != null) {
            for (AbstractInsnNode insn : xorMethod.instructions) {
                if (insn instanceof FieldInsnNode fi && fi.owner.equals(cn.name) && fi.getOpcode() == Opcodes.GETSTATIC) {
                    if (fi.desc.equals("[Ljava/lang/Object;") && xorObjField == null) xorObjField = fi.name;
                    if (fi.desc.equals("[Ljava/lang/String;") && xorStrField == null) xorStrField = fi.name;
                }
            }
        }

        // Identify stage-2 encrypted backing String[] field
        String stage2EncryptedStrArrField = null;
        if (strDecryptMethod != null) {
            for (AbstractInsnNode insn : strDecryptMethod.instructions) {
                if (insn instanceof FieldInsnNode fi && fi.owner.equals(cn.name)
                        && fi.getOpcode() == Opcodes.GETSTATIC && fi.desc.equals("[Ljava/lang/String;")) {
                    AbstractInsnNode n = insn.getNext();
                    for (int k = 0; k < 6 && n != null; k++, n = n.getNext()) {
                        if (n instanceof LdcInsnNode ldc && "ISO-8859-1".equals(ldc.cst)) {
                            stage2EncryptedStrArrField = fi.name;
                            break;
                        }
                    }
                }
            }
        }

        // Step C: Build & load Shadow class if DES or xorMethod exists
        Class<?> shadowClass = null;
        Method shadowIntDecrypt = null;
        Method shadowLongDecrypt = null;
        Method shadowStrDecrypt = null;
        Method shadowXor = null;
        Object[] shadowXorObjArr = null;
        String[] shadowXorStrArr = null;
        Map<String, String[]> stage1StringArrays = new HashMap<>();
        Map<String, String> stage1SingleStrings = new HashMap<>();
        Map<Integer, String[]> clinitLocalStringArrays = new HashMap<>();
        Map<Integer, String> clinitLocalSingleStrings = new HashMap<>();

        if (hasDes || xorMethod != null) {
            try {
                try {
                    shadowClass = buildAndLoadShadow(cn, shadowId, prov, classKeyValue, clinit,
                            intDecryptMethod, longDecryptMethod, strDecryptMethod, xorMethod,
                            objArrayInitMethod, utf8Method, false);
                } catch (Throwable firstErr) {
                    shadowClass = buildAndLoadShadow(cn, shadowId, prov, classKeyValue, clinit,
                            intDecryptMethod, longDecryptMethod, strDecryptMethod, xorMethod,
                            objArrayInitMethod, utf8Method, true);
                }
                stats.shadowLoaded++;

                if (intDecryptMethod != null) {
                    shadowIntDecrypt = shadowClass.getDeclaredMethod(intDecryptMethod.name, int.class, long.class);
                    shadowIntDecrypt.setAccessible(true);
                }
                if (longDecryptMethod != null) {
                    shadowLongDecrypt = shadowClass.getDeclaredMethod(longDecryptMethod.name, int.class, long.class);
                    shadowLongDecrypt.setAccessible(true);
                }
                if (strDecryptMethod != null) {
                    shadowStrDecrypt = shadowClass.getDeclaredMethod(strDecryptMethod.name, int.class, long.class);
                    shadowStrDecrypt.setAccessible(true);
                }
                if (xorMethod != null) {
                    shadowXor = shadowClass.getDeclaredMethod(xorMethod.name, long.class, long.class);
                    shadowXor.setAccessible(true);
                    if (xorObjField != null) {
                        Field f = shadowClass.getDeclaredField(xorObjField);
                        f.setAccessible(true);
                        shadowXorObjArr = (Object[]) f.get(null);
                    }
                    if (xorStrField != null) {
                        Field f = shadowClass.getDeclaredField(xorStrField);
                        f.setAccessible(true);
                        shadowXorStrArr = (String[]) f.get(null);
                    }
                }

                // Captured <clinit> local String[] (used by enums via ALOAD var; ICONST; AALOAD)
                try {
                    Field lf = shadowClass.getDeclaredField("__zkm_local_str_arr");
                    Field lv = shadowClass.getDeclaredField("__zkm_local_str_var");
                    String[] larr = (String[]) lf.get(null);
                    int lvar = lv.getInt(null);
                    if (larr != null && lvar >= 0 && larr.length > 0 && larr[0] != null && strDecryptMethod == null) {
                        clinitLocalStringArrays.put(lvar, larr);
                    }
                } catch (Throwable ignored) {}

                // Captured <clinit> single local String (used when DES decrypts 1 string into ASTORE var)
                try {
                    Field sf = shadowClass.getDeclaredField("__zkm_local_str_single");
                    Field sv = shadowClass.getDeclaredField("__zkm_local_str_single_var");
                    String lstr = (String) sf.get(null);
                    int svar = sv.getInt(null);
                    if (lstr != null && svar >= 0 && strDecryptMethod == null) {
                        clinitLocalSingleStrings.put(svar, lstr);
                    }
                } catch (Throwable ignored) {}

                // Collect decrypted Stage-1 String[] and single String fields
                for (Field f : shadowClass.getDeclaredFields()) {
                    f.setAccessible(true);
                    String fn = f.getName();
                    if (fn.equals("__zkm_local_str_arr") || fn.equals("__zkm_local_str_var")
                            || fn.equals("__zkm_local_str_single") || fn.equals("__zkm_local_str_single_var")
                            || fn.equals(xorStrField) || fn.equals(stage2EncryptedStrArrField)) {
                        continue;
                    }
                    if (f.getType() == String[].class) {
                        String[] arr = (String[]) f.get(null);
                        if (arr != null && arr.length > 0 && arr[0] != null) {
                            stage1StringArrays.put(fn, arr);
                        }
                    } else if (f.getType() == String.class) {
                        String s = (String) f.get(null);
                        if (s != null) {
                            stage1SingleStrings.put(fn, s);
                        }
                    }
                }
            } catch (Throwable t) {
                stats.shadowFailed++;
            }
        }

        Set<MethodNode> zkmHelperMethods = new HashSet<>();
        if (intDecryptMethod != null) zkmHelperMethods.add(intDecryptMethod);
        if (longDecryptMethod != null) zkmHelperMethods.add(longDecryptMethod);
        if (strDecryptMethod != null) zkmHelperMethods.add(strDecryptMethod);
        if (xorMethod != null) zkmHelperMethods.add(xorMethod);
        if (objArrayInitMethod != null) zkmHelperMethods.add(objArrayInitMethod);
        if (utf8Method != null) zkmHelperMethods.add(utf8Method);
        if (memberBsmHelper != null) zkmHelperMethods.add(memberBsmHelper);
        for (MethodNode mn : cn.methods) {
            if (isZkmBootstrapOrReflectionHelper(mn)) {
                zkmHelperMethods.add(mn);
            }
        }

        // Step D: Transform all real methods in cn
        int remainingIndyInClass = 0;
        for (MethodNode mn : cn.methods) {
            if (zkmHelperMethods.contains(mn)) continue;

            Map<Integer, Long> longVarValues = computeMethodLongKeys(cn, mn, prov, classKeyField, classKeyValue);

            if (shadowClass != null) {
                List<AbstractInsnNode> insns = new ArrayList<>();
                for (AbstractInsnNode i : mn.instructions) insns.add(i);

                for (AbstractInsnNode insn : insns) {
                    if (!(insn instanceof InvokeDynamicInsnNode indy)) continue;
                    if (indy.bsm.getOwner().startsWith("java/")) continue;

                    boolean resolved = false;
                    try {
                        if (indy.desc.equals("(IJ)I") && shadowIntDecrypt != null) {
                            resolved = resolveIntOrLongOrStrIndy(mn, indy, longVarValues, classKeyField, classKeyValue, shadowIntDecrypt, 0);
                            if (resolved) stats.indyIntResolved++;
                        } else if (indy.desc.equals("(IJ)J") && shadowLongDecrypt != null) {
                            resolved = resolveIntOrLongOrStrIndy(mn, indy, longVarValues, classKeyField, classKeyValue, shadowLongDecrypt, 1);
                            if (resolved) stats.indyLongResolved++;
                        } else if (indy.desc.equals("(IJ)Ljava/lang/String;") && shadowStrDecrypt != null) {
                            resolved = resolveIntOrLongOrStrIndy(mn, indy, longVarValues, classKeyField, classKeyValue, shadowStrDecrypt, 2);
                            if (resolved) stats.indyStrResolved++;
                        } else if (indy.desc.contains("JJ)") && shadowXor != null && shadowXorObjArr != null && shadowXorStrArr != null) {
                            resolved = resolveMemberIndy(mn, indy, longVarValues, classKeyField, classKeyValue,
                                    shadowXor, shadowXorObjArr, shadowXorStrArr, charToOpcode, knownInterfaces);
                            if (resolved) stats.indyMemberResolved++;
                        }
                    } catch (Throwable ignored) {
                        resolved = false;
                    }
                    if (!resolved) {
                        stats.indyRemaining++;
                        remainingIndyInClass++;
                    }
                }
            }

            // Stage 4: Inline Stage-1 String[]/String fields and <clinit> local enum String[]
            if (!stage1StringArrays.isEmpty() || !stage1SingleStrings.isEmpty()) {
                stats.stage1StringsInlined += inlineStage1Strings(cn, mn, stage1StringArrays, stage1SingleStrings);
            }
            if (mn.name.equals("<clinit>") && !clinitLocalStringArrays.isEmpty()) {
                stats.stage1StringsInlined += inlineClinitLocalStrings(mn, clinitLocalStringArrays);
            }
            if (mn.name.equals("<clinit>") && !clinitLocalSingleStrings.isEmpty()) {
                stats.stage1StringsInlined += inlineClinitLocalSingleStrings(mn, clinitLocalSingleStrings);
            }

            // Stage 5: Remove fake ZKM try-catch blocks & unreachable dead blocks
            if (!mn.tryCatchBlocks.isEmpty()) {
                removeFakeTryCatch(cn, mn, exHelperKeys, stats);
            }
        }

        // Step E: Clean up ZKM helper methods & pure-ZKM <clinit> if 0 remaining indy in this class
        if (remainingIndyInClass == 0 && shadowClass != null) {
            // Collect methods still referenced by live calls or lambda Handles so we NEVER delete e.g. `x -> x` identity lambdas!
            Set<String> liveReferenced = new HashSet<>();
            for (MethodNode mn : cn.methods) {
                if (zkmHelperMethods.contains(mn)) continue;
                for (AbstractInsnNode insn : mn.instructions) {
                    if (insn instanceof MethodInsnNode mi && mi.owner.equals(cn.name)) {
                        liveReferenced.add(mi.name + mi.desc);
                    } else if (insn instanceof InvokeDynamicInsnNode indy) {
                        for (Object arg : indy.bsmArgs) {
                            if (arg instanceof org.objectweb.asm.Handle h && h.getOwner().equals(cn.name)) {
                                liveReferenced.add(h.getName() + h.getDesc());
                            }
                        }
                    } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof org.objectweb.asm.Handle h
                            && h.getOwner().equals(cn.name)) {
                        liveReferenced.add(h.getName() + h.getDesc());
                    }
                }
            }

            int before = cn.methods.size();
            cn.methods.removeIf(mn -> zkmHelperMethods.contains(mn)
                    || (exHelperKeys.contains(mn.name + mn.desc) && !liveReferenced.contains(mn.name + mn.desc)));
            stats.zkmMethodsCleaned += (before - cn.methods.size());

            if (clinit != null && isPureZkmClinit(cn, clinit, prov, zkmHelperMethods)) {
                // If <clinit> initialized any public/non-private Stage-1 single String fields, preserve their decrypted values cleanly!
                List<Map.Entry<String, String>> publicSingles = new ArrayList<>();
                for (FieldNode fn : cn.fields) {
                    if ((fn.access & Opcodes.ACC_STATIC) != 0 && (fn.access & Opcodes.ACC_PRIVATE) == 0
                            && fn.desc.equals("Ljava/lang/String;") && stage1SingleStrings.containsKey(fn.name)) {
                        publicSingles.add(Map.entry(fn.name, stage1SingleStrings.get(fn.name)));
                    }
                }
                if (publicSingles.isEmpty()) {
                    cn.methods.remove(clinit);
                    stats.clinitsRemoved++;
                } else {
                    clinit.instructions.clear();
                    clinit.tryCatchBlocks.clear();
                    clinit.localVariables = null;
                    for (Map.Entry<String, String> ps : publicSingles) {
                        clinit.instructions.add(new LdcInsnNode(ps.getValue()));
                        clinit.instructions.add(new FieldInsnNode(Opcodes.PUTSTATIC, cn.name, ps.getKey(), "Ljava/lang/String;"));
                    }
                    clinit.instructions.add(new InsnNode(Opcodes.RETURN));
                    stats.zkmMethodsCleaned++;
                }
            }
        }

        return true;
    }

    private static Class<?> buildAndLoadShadow(
            ClassNode cn, int shadowId, ZkmKeySolver.KeyProviderInfo prov, Long classKeyValue, MethodNode clinit,
            MethodNode intDecrypt, MethodNode longDecrypt, MethodNode strDecrypt,
            MethodNode xorMethod, MethodNode objArrayInit, MethodNode utf8Method, boolean strictDesEnd) throws Exception {

        String shadowInternalName = "zkmshadow/S_" + shadowId;
        ClassNode shadow = new ClassNode();
        shadow.version = Opcodes.V17;
        shadow.access = Opcodes.ACC_PUBLIC;
        shadow.name = shadowInternalName;
        shadow.superName = "java/lang/Object";

        shadow.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__zkm_local_str_arr", "[Ljava/lang/String;", null, null));
        shadow.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__zkm_local_str_var", "I", null, -1));
        shadow.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__zkm_local_str_single", "Ljava/lang/String;", null, null));
        shadow.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "__zkm_local_str_single_var", "I", null, -1));

        Set<String> copiedFields = new HashSet<>();
        for (FieldNode fn : cn.fields) {
            if ((fn.access & Opcodes.ACC_STATIC) == 0) continue;
            if (AsmUtils.isZkmFieldDesc(fn.desc)) {
                shadow.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, fn.name, fn.desc, null, fn.value));
                copiedFields.add(fn.name + ":" + fn.desc);
            }
        }

        SimpleRemapper remapper = new SimpleRemapper(cn.name, shadowInternalName);

        // Safety gate: these methods are only ever IDENTIFIED by a narrow descriptor + a single
        // LDC-string match (e.g. "(IJ)I" containing "DES/CBC/NoPadding") — trivial for a hand-crafted
        // malicious jar to imitate. Unlike the fully sandboxed Emulator, this Shadow class is loaded
        // and genuinely EXECUTED via a real JVM ClassLoader, so blindly trusting that narrow match
        // would let a crafted jar smuggle arbitrary bytecode (Runtime.exec, reflection, …) into
        // real execution the moment someone decompiles it. Reject the whole shadow attempt — falling
        // back to leaving the original (undeciphered) bytecode in place — if any helper references
        // anything outside the tiny API surface a real ZKM decrypt/xor/init routine ever needs.
        MethodNode[] helpers = {intDecrypt, longDecrypt, strDecrypt, xorMethod, objArrayInit, utf8Method};
        for (MethodNode h : helpers) {
            if (h == null) continue;
            if (!AsmUtils.isMethodBodySafeToExecute(h, cn.name)) {
                throw new SecurityException("zkm shadow helper references a disallowed API: " + h.name + h.desc);
            }
        }
        for (MethodNode h : helpers) {
            if (h == null) continue;
            MethodNode copy = AsmUtils.remapMethod(h, cn.name, remapper);
            copy.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
            copy.localVariables = null;
            shadow.methods.add(copy);
        }

        if (clinit != null) {
            MethodNode clinitCopy = buildTruncatedZkmClinit(cn, clinit, shadowInternalName, prov, remapper, classKeyValue, copiedFields, strictDesEnd);
            if (clinitCopy != null) {
                // Defense in depth: the truncation above already stops at the first instruction
                // isNonZkmClinitInsn() flags, but verify the surviving prefix independently too,
                // in case a truncation edge case ever let something unsafe through.
                if (!AsmUtils.isMethodBodySafeToExecute(clinitCopy, shadowInternalName)) {
                    throw new SecurityException("zkm shadow <clinit> references a disallowed API");
                }
                shadow.methods.add(clinitCopy);
            }
        }

        // Fix interface INVOKESTATIC flags (shadow is a class, not an interface)
        for (MethodNode m : shadow.methods) {
            for (AbstractInsnNode i : m.instructions) {
                if (i instanceof MethodInsnNode mi && mi.owner.equals(shadowInternalName) && mi.itf) {
                    mi.itf = false;
                }
            }
        }

        // Pure-JDK synthetic shadow class only; COMPUTE_FRAMES is required by JVM verifier for V17 defineClass
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        shadow.accept(cw);
        byte[] bytes = cw.toByteArray();

        AsmUtils.MemClassLoader mcl = new AsmUtils.MemClassLoader(ZkmTransformer.class.getClassLoader());
        Class<?> cls = mcl.define(shadowInternalName.replace('/', '.'), bytes);
        Class.forName(cls.getName(), true, mcl);
        return cls;
    }

    private static MethodNode buildTruncatedZkmClinit(
            ClassNode cn, MethodNode origClinit, String shadowInternalName,
            ZkmKeySolver.KeyProviderInfo prov, SimpleRemapper remapper,
            Long classKeyValue, Set<String> copiedFields, boolean strictDesEnd) {

        MethodNode copy = AsmUtils.remapMethod(origClinit, cn.name, remapper);

        // 1. Replace key provider sequence with LDC classKeyValue
        if (classKeyValue != null && prov != null) {
            AbstractInsnNode[] arr = copy.instructions.toArray();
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
                    int end = i;
                    for (int f = i + 1; f <= Math.min(arr.length - 1, i + 6); f++) {
                        if (arr[f] instanceof MethodInsnNode mi2
                                && mi2.owner.equals(prov.ifaceOwner) && mi2.name.equals(prov.ifaceMethod)) {
                            end = f;
                            break;
                        }
                    }
                    if (ldcFound == 2 && end > i) {
                        copy.instructions.insertBefore(arr[start], new LdcInsnNode(classKeyValue));
                        for (int k = start; k <= end; k++) {
                            if (arr[k].getOpcode() >= 0) {
                                copy.instructions.remove(arr[k]);
                            }
                        }
                    }
                }
            }
        }

        // 2. Locate last DES/CBC instruction and last DES-result PUTSTATIC
        int lastDesIdx = -1;
        AbstractInsnNode[] allInsns = copy.instructions.toArray();
        for (int i = 0; i < allInsns.length; i++) {
            if (allInsns[i] instanceof LdcInsnNode l && l.cst instanceof String s && s.startsWith("DES/")) {
                lastDesIdx = i;
            }
        }
        int desEndIdx = lastDesIdx;
        if (lastDesIdx >= 0) {
            boolean hasStrArrPut = false;
            for (int i = lastDesIdx; i < allInsns.length; i++) {
                if (allInsns[i] instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC
                        && fi.owner.equals(shadowInternalName)) {
                    if (!strictDesEnd) {
                        if (copiedFields.contains(fi.name + ":" + fi.desc)) desEndIdx = i;
                    } else {
                        if (fi.desc.equals("[J") || fi.desc.equals("[Ljava/lang/Integer;")
                                || fi.desc.equals("[Ljava/lang/Long;") || fi.desc.equals("[Ljava/lang/String;")) {
                            desEndIdx = i;
                            if (fi.desc.equals("[Ljava/lang/String;")) hasStrArrPut = true;
                        } else if (fi.desc.equals("Ljava/lang/String;") && !hasStrArrPut && desEndIdx == lastDesIdx) {
                            desEndIdx = i;
                        }
                    }
                }
            }
        }

        // Capture local String[] created right after DES/CBC/PKCS5Padding: ANEWARRAY java/lang/String; ASTORE var
        int pkcs5Idx = -1;
        for (int i = 0; i < allInsns.length; i++) {
            if (allInsns[i] instanceof LdcInsnNode l && "DES/CBC/PKCS5Padding".equals(l.cst)) {
                pkcs5Idx = i;
                break;
            }
        }
        if (pkcs5Idx >= 0) {
            boolean capturedArr = false;
            for (int i = pkcs5Idx; i < allInsns.length - 1; i++) {
                if (allInsns[i] instanceof TypeInsnNode ti && ti.getOpcode() == Opcodes.ANEWARRAY
                        && ti.desc.equals("java/lang/String")) {
                    AbstractInsnNode nxt = AsmUtils.nextReal(ti);
                    if (nxt instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.ASTORE) {
                        copy.instructions.insert(ti, new FieldInsnNode(Opcodes.PUTSTATIC, shadowInternalName, "__zkm_local_str_arr", "[Ljava/lang/String;"));
                        copy.instructions.insert(ti, new InsnNode(Opcodes.DUP));
                        copy.instructions.insert(vi, new FieldInsnNode(Opcodes.PUTSTATIC, shadowInternalName, "__zkm_local_str_var", "I"));
                        copy.instructions.insert(vi, AsmUtils.pushIntInsn(vi.var));
                        capturedArr = true;
                        break;
                    }
                }
            }
            if (!capturedArr) {
                for (int i = pkcs5Idx; i < allInsns.length; i++) {
                    if (allInsns[i] instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL
                            && mi.owner.equals("java/lang/String") && mi.name.equals("intern")) {
                        AbstractInsnNode nxt = AsmUtils.nextReal(mi);
                        while (nxt != null && (nxt.getOpcode() == Opcodes.SWAP || nxt.getOpcode() == Opcodes.POP)) {
                            nxt = AsmUtils.nextReal(nxt);
                        }
                        if (nxt instanceof JumpInsnNode ji && ji.getOpcode() == Opcodes.GOTO) {
                            nxt = AsmUtils.nextReal(ji.label);
                        }
                        if (nxt instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.ASTORE) {
                            copy.instructions.insert(vi, new FieldInsnNode(Opcodes.PUTSTATIC, shadowInternalName, "__zkm_local_str_single_var", "I"));
                            copy.instructions.insert(vi, AsmUtils.pushIntInsn(vi.var));
                            copy.instructions.insert(vi, new FieldInsnNode(Opcodes.PUTSTATIC, shadowInternalName, "__zkm_local_str_single", "Ljava/lang/String;"));
                            copy.instructions.insert(vi, new VarInsnNode(Opcodes.ALOAD, vi.var));
                            break;
                        }
                    }
                }
            }
        }

        // Neutralize interleaved non-ZKM instructions before desEndIdx
        if (desEndIdx > 0) {
            for (int i = 0; i < desEndIdx; i++) {
                AbstractInsnNode insn = allInsns[i];
                if (insn instanceof TypeInsnNode ti && ti.getOpcode() == Opcodes.ANEWARRAY
                        && !AsmUtils.isAllowedZkmOwner(ti.desc, shadowInternalName)) {
                    ti.desc = "java/lang/Object";
                } else if (insn instanceof InvokeDynamicInsnNode indy) {
                    Type[] argTypes = Type.getArgumentTypes(indy.desc);
                    for (int a = argTypes.length - 1; a >= 0; a--) {
                        copy.instructions.insertBefore(indy, new InsnNode(argTypes[a].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
                    }
                    Type ret = Type.getReturnType(indy.desc);
                    if (ret.getSort() != Type.VOID) {
                        copy.instructions.insertBefore(indy, AsmUtils.defaultValInsn(ret));
                    }
                    copy.instructions.remove(indy);
                } else if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTSTATIC
                        && isNonZkmClinitInsn(fi, shadowInternalName, copiedFields)) {
                    int sz = (fi.desc.equals("J") || fi.desc.equals("D")) ? 2 : 1;
                    copy.instructions.insertBefore(fi, new InsnNode(sz == 2 ? Opcodes.POP2 : Opcodes.POP));
                    copy.instructions.remove(fi);
                } else if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC
                        && isNonZkmClinitInsn(fi, shadowInternalName, copiedFields)) {
                    copy.instructions.insertBefore(fi, AsmUtils.defaultValInsn(Type.getType(fi.desc)));
                    copy.instructions.remove(fi);
                }
            }
        }
        copy.tryCatchBlocks.removeIf(tcb -> tcb.type != null && !tcb.type.startsWith("java/") && !tcb.type.startsWith("javax/"));

        // 3. Cut <clinit> at first non-ZKM instruction after desEndIdx
        AbstractInsnNode cutPoint = null;
        int startCutSearch = (desEndIdx >= 0) ? desEndIdx + 1 : 0;
        for (int i = startCutSearch; i < allInsns.length; i++) {
            AbstractInsnNode insn = allInsns[i];
            if (insn.getOpcode() >= 0 && copy.instructions.contains(insn)
                    && isNonZkmClinitInsn(insn, shadowInternalName, copiedFields)) {
                cutPoint = insn;
                break;
            }
        }

        if (cutPoint != null) {
            LabelNode retLabel = new LabelNode();
            Set<LabelNode> removedLabels = new HashSet<>();
            List<AbstractInsnNode> toRemove = new ArrayList<>();
            AbstractInsnNode cur = cutPoint;
            while (cur != null) {
                if (cur instanceof LabelNode ln) removedLabels.add(ln);
                toRemove.add(cur);
                cur = cur.getNext();
            }
            for (AbstractInsnNode r : toRemove) copy.instructions.remove(r);
            copy.instructions.add(retLabel);
            copy.instructions.add(new InsnNode(Opcodes.RETURN));

            for (AbstractInsnNode insn : copy.instructions) {
                if (insn instanceof JumpInsnNode ji && removedLabels.contains(ji.label)) {
                    ji.label = retLabel;
                } else if (insn instanceof TableSwitchInsnNode ts) {
                    if (removedLabels.contains(ts.dflt)) ts.dflt = retLabel;
                    for (int k = 0; k < ts.labels.size(); k++) {
                        if (removedLabels.contains(ts.labels.get(k))) ts.labels.set(k, retLabel);
                    }
                } else if (insn instanceof LookupSwitchInsnNode ls) {
                    if (removedLabels.contains(ls.dflt)) ls.dflt = retLabel;
                    for (int k = 0; k < ls.labels.size(); k++) {
                        if (removedLabels.contains(ls.labels.get(k))) ls.labels.set(k, retLabel);
                    }
                }
            }
            copy.tryCatchBlocks.removeIf(tcb ->
                    removedLabels.contains(tcb.start) || removedLabels.contains(tcb.end) || removedLabels.contains(tcb.handler));
        }

        copy.localVariables = null;
        return copy;
    }

    private static boolean isNonZkmClinitInsn(AbstractInsnNode insn, String shadowInternalName, Set<String> copiedFields) {
        if (insn instanceof InvokeDynamicInsnNode) return true;
        if (insn instanceof MethodInsnNode mi) {
            return !AsmUtils.isAllowedZkmOwner(mi.owner, shadowInternalName);
        }
        if (insn instanceof TypeInsnNode ti) {
            if (ti.getOpcode() == Opcodes.NEW && ti.desc.equals(shadowInternalName)) return true;
            return !AsmUtils.isAllowedZkmOwner(ti.desc, shadowInternalName);
        }
        if (insn instanceof FieldInsnNode fi) {
            if (fi.owner.equals(shadowInternalName)) {
                return !copiedFields.contains(fi.name + ":" + fi.desc);
            }
            return !AsmUtils.isAllowedZkmOwner(fi.owner, shadowInternalName);
        }
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type t) {
            String internal = t.getSort() == Type.OBJECT ? t.getInternalName() : "";
            return !internal.isEmpty() && !AsmUtils.isAllowedZkmOwner(internal, shadowInternalName);
        }
        return false;
    }

    private static boolean isObjArrayInitMethod(ClassNode cn, MethodNode mn) {
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof FieldInsnNode fi && fi.owner.equals(cn.name)
                    && fi.getOpcode() == Opcodes.GETSTATIC && fi.desc.equals("[Ljava/lang/Object;")) {
                return true;
            }
        }
        return false;
    }

    private static Map<Integer, Long> computeMethodLongKeys(
            ClassNode cn, MethodNode mn, ZkmKeySolver.KeyProviderInfo prov,
            String classKeyField, Long classKeyValue) {

        Map<Integer, Long> map = new HashMap<>();
        if (classKeyValue == null) return map;

        for (AbstractInsnNode insn : mn.instructions) {
            // Pattern 1: GETSTATIC classKeyField; LDC c; LXOR; [DUP2;] LSTORE var
            if (classKeyField != null && insn instanceof FieldInsnNode fi
                    && fi.getOpcode() == Opcodes.GETSTATIC && fi.owner.equals(cn.name)
                    && fi.name.equals(classKeyField) && fi.desc.equals("J")) {
                AbstractInsnNode n1 = AsmUtils.nextReal(insn);
                AbstractInsnNode n2 = AsmUtils.nextReal(n1);
                AbstractInsnNode n3 = AsmUtils.nextReal(n2);
                if (n3 != null && n3.getOpcode() == Opcodes.DUP2) n3 = AsmUtils.nextReal(n3);
                if (n1 instanceof LdcInsnNode ldc && ldc.cst instanceof Long c
                        && n2 != null && n2.getOpcode() == Opcodes.LXOR
                        && n3 instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LSTORE) {
                    map.put(vi.var, classKeyValue ^ c);
                } else if (n1 instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LSTORE) {
                    map.put(vi.var, classKeyValue);
                }
            }
            // Pattern 2 (<clinit>): iface.eval(J)J; [DUP2; PUTSTATIC ...]; LDC c; LXOR; [DUP2;] LSTORE var
            if (prov != null && insn instanceof MethodInsnNode mi
                    && mi.owner.equals(prov.ifaceOwner) && mi.name.equals(prov.ifaceMethod)) {
                AbstractInsnNode cur = AsmUtils.nextReal(insn);
                if (cur != null && cur.getOpcode() == Opcodes.DUP2) cur = AsmUtils.nextReal(cur);
                if (cur != null && cur.getOpcode() == Opcodes.PUTSTATIC) cur = AsmUtils.nextReal(cur);
                AbstractInsnNode n2 = AsmUtils.nextReal(cur);
                AbstractInsnNode n3 = AsmUtils.nextReal(n2);
                if (n3 != null && n3.getOpcode() == Opcodes.DUP2) n3 = AsmUtils.nextReal(n3);
                if (cur instanceof LdcInsnNode ldc && ldc.cst instanceof Long c
                        && n2 != null && n2.getOpcode() == Opcodes.LXOR
                        && n3 instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LSTORE) {
                    map.put(vi.var, classKeyValue ^ c);
                } else if (cur instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LSTORE) {
                    map.put(vi.var, classKeyValue);
                }
            }
        }
        return map;
    }

    private static AbstractInsnNode skipNetZeroBackward(AbstractInsnNode start) {
        int needed = 0;
        AbstractInsnNode cur = start;
        int steps = 0;
        while (cur != null && steps < 60) {
            int op = cur.getOpcode();
            if (op < 0) { cur = cur.getPrevious(); continue; }
            steps++;
            if (needed == 0 && (op == Opcodes.LXOR || op == Opcodes.LLOAD || op == Opcodes.LCONST_0 || op == Opcodes.LCONST_1
                    || (cur instanceof LdcInsnNode l && l.cst instanceof Long)
                    || (cur instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC && f.desc.equals("J")))) {
                return cur;
            }
            if (cur instanceof JumpInsnNode || cur instanceof TableSwitchInsnNode || cur instanceof LookupSwitchInsnNode
                    || op == Opcodes.ATHROW || (op >= Opcodes.IRETURN && op <= Opcodes.RETURN)) {
                return start;
            }
            int delta = AsmUtils.stackDelta(cur);
            if (delta == Integer.MIN_VALUE) return start;
            needed -= delta;
            if (needed < 0) return start;
            cur = cur.getPrevious();
        }
        return start;
    }

    private static AbstractInsnNode findIntArgBackward(AbstractInsnNode beforeInsn) {
        int needed = 0;
        AbstractInsnNode cur = beforeInsn.getPrevious();
        int steps = 0;
        while (cur != null && steps < 40) {
            int op = cur.getOpcode();
            if (op < 0) { cur = cur.getPrevious(); continue; }
            steps++;
            if (needed == 0 && AsmUtils.getIntConst(cur) != null) {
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

    private static Long evalLongBackward(
            AbstractInsnNode end, Map<Integer, Long> longVarValues,
            String classKeyField, Long classKeyValue, List<AbstractInsnNode> consumed) {

        while (end != null && end.getOpcode() < 0) end = end.getPrevious();
        if (end == null) return null;

        if (end instanceof LdcInsnNode ldc && ldc.cst instanceof Long lv) {
            consumed.add(end);
            return lv;
        }
        if (end.getOpcode() == Opcodes.LCONST_0) { consumed.add(end); return 0L; }
        if (end.getOpcode() == Opcodes.LCONST_1) { consumed.add(end); return 1L; }
        if (end instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.LLOAD) {
            Long v = longVarValues.get(vi.var);
            if (v != null) { consumed.add(end); return v; }
            return null;
        }
        if (end instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC
                && classKeyField != null && fi.name.equals(classKeyField) && fi.desc.equals("J") && classKeyValue != null) {
            consumed.add(end);
            return classKeyValue;
        }
        if (end.getOpcode() == Opcodes.LXOR) {
            List<AbstractInsnNode> rightConsumed = new ArrayList<>();
            Long right = evalLongBackward(end.getPrevious(), longVarValues, classKeyField, classKeyValue, rightConsumed);
            if (right == null) return null;
            AbstractInsnNode beforeRight = rightConsumed.get(rightConsumed.size() - 1).getPrevious();
            List<AbstractInsnNode> leftConsumed = new ArrayList<>();
            Long left = evalLongBackward(beforeRight, longVarValues, classKeyField, classKeyValue, leftConsumed);
            if (left == null) return null;
            consumed.add(end);
            consumed.addAll(rightConsumed);
            consumed.addAll(leftConsumed);
            return left ^ right;
        }
        return null;
    }

    private static boolean resolveIntOrLongOrStrIndy(
            MethodNode mn, InvokeDynamicInsnNode indy,
            Map<Integer, Long> longVarValues, String classKeyField, Long classKeyValue,
            Method decryptMethod, int kind) throws Exception {

        List<AbstractInsnNode> consumed = new ArrayList<>();
        AbstractInsnNode arg2End = skipNetZeroBackward(indy.getPrevious());
        Long arg2 = evalLongBackward(arg2End, longVarValues, classKeyField, classKeyValue, consumed);
        if (arg2 == null) return false;

        AbstractInsnNode arg1Insn = findIntArgBackward(consumed.get(consumed.size() - 1));
        Integer arg1 = AsmUtils.getIntConst(arg1Insn);
        if (arg1 == null) return false;
        consumed.add(arg1Insn);

        Object result = decryptMethod.invoke(null, arg1, arg2);
        AbstractInsnNode replacement;
        if (kind == 0) {
            replacement = AsmUtils.pushIntInsn((Integer) result);
        } else if (kind == 1) {
            replacement = new LdcInsnNode((Long) result);
        } else {
            replacement = new LdcInsnNode((String) result);
        }

        mn.instructions.insertBefore(indy, replacement);
        mn.instructions.remove(indy);
        for (AbstractInsnNode c : consumed) mn.instructions.remove(c);
        return true;
    }

    private static boolean resolveMemberIndy(
            MethodNode mn, InvokeDynamicInsnNode indy,
            Map<Integer, Long> longVarValues, String classKeyField, Long classKeyValue,
            Method shadowXor, Object[] shadowXorObjArr, String[] shadowXorStrArr,
            Map<Integer, Integer> charToOpcode, Set<String> knownInterfaces) throws Exception {

        List<AbstractInsnNode> consumed = new ArrayList<>();
        AbstractInsnNode key2End = skipNetZeroBackward(indy.getPrevious());
        Long key2 = evalLongBackward(key2End, longVarValues, classKeyField, classKeyValue, consumed);
        if (key2 == null) return false;

        AbstractInsnNode beforeKey2 = skipNetZeroBackward(consumed.get(consumed.size() - 1).getPrevious());
        Long key1 = evalLongBackward(beforeKey2, longVarValues, classKeyField, classKeyValue, consumed);
        if (key1 == null) return false;

        int ch = indy.name.charAt(0);
        int idx = (Integer) shadowXor.invoke(null, key1, key2);
        String descStr = shadowXorStrArr[idx];
        if (descStr == null) return false;

        boolean isFieldDesc = !descStr.endsWith("\u0008");
        Integer opcode = charToOpcode.get(ch);
        if (opcode == null) {
            opcode = isFieldDesc ? Opcodes.PUTSTATIC : Opcodes.INVOKESPECIAL;
        }

        AbstractInsnNode replacement;
        if (isFieldDesc) {
            int j = descStr.indexOf(8);
            String ownerName = resolveClassName(Long.parseLong(descStr.substring(0, j), 36), shadowXor, shadowXorStrArr);
            int k = descStr.indexOf(8, j + 1);
            String fieldName = descStr.substring(j + 1, k);
            String fieldType = resolveClassDescriptor(Long.parseLong(descStr.substring(k + 1), 36), shadowXor, shadowXorObjArr, shadowXorStrArr);
            replacement = new FieldInsnNode(opcode, ownerName, fieldName, fieldType);
        } else {
            int j = descStr.indexOf(8);
            String ownerName = resolveClassName(Long.parseLong(descStr.substring(0, j), 36), shadowXor, shadowXorStrArr);
            int k = descStr.indexOf(8, j + 1);
            String methodName = descStr.substring(j + 1, k);

            List<String> types = new ArrayList<>();
            int pos = k + 1;
            int sep;
            while ((sep = descStr.indexOf(8, pos)) != -1) {
                long tk = Long.parseLong(descStr.substring(pos, sep), 36);
                types.add(resolveClassDescriptor(tk, shadowXor, shadowXorObjArr, shadowXorStrArr));
                pos = sep + 1;
            }
            if (types.isEmpty()) return false;
            String retType = types.remove(types.size() - 1);
            StringBuilder md = new StringBuilder("(");
            for (String pt : types) md.append(pt);
            md.append(")").append(retType);

            boolean isItf = false;
            if (opcode == Opcodes.INVOKEVIRTUAL && isInterfaceOwner(ownerName, knownInterfaces)) {
                opcode = Opcodes.INVOKEINTERFACE;
                isItf = true;
            }
            replacement = new MethodInsnNode(opcode, ownerName, methodName, md.toString(), isItf);
        }

        mn.instructions.insertBefore(indy, replacement);
        mn.instructions.remove(indy);
        for (AbstractInsnNode c : consumed) mn.instructions.remove(c);
        return true;
    }

    private static String resolveClassName(long key, Method shadowXor, String[] strArr) throws Exception {
        int idx = (Integer) shadowXor.invoke(null, key, 0L);
        return strArr[idx].replace('.', '/');
    }

    private static String resolveClassDescriptor(long key, Method shadowXor, Object[] objArr, String[] strArr) throws Exception {
        int idx = (Integer) shadowXor.invoke(null, key, 0L);
        Object obj = objArr[idx];
        if (obj instanceof Class<?> c && c.isPrimitive()) {
            return Type.getDescriptor(c);
        }
        String name = strArr[idx];
        if (name.startsWith("[")) {
            return name.replace('.', '/');
        }
        return "L" + name.replace('.', '/') + ";";
    }

    private static boolean isInterfaceOwner(String internalName, Set<String> knownInterfaces) {
        if (knownInterfaces.contains(internalName)) return true;
        if (internalName.startsWith("java/") || internalName.startsWith("javax/")) {
            try {
                return Class.forName(internalName.replace('/', '.')).isInterface();
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static void extractCharToOpcode(MethodNode bsmHelper, Map<Integer, Integer> map) {
        AbstractInsnNode[] insns = bsmHelper.instructions.toArray();
        List<Integer> fieldChars = new ArrayList<>();
        for (int i = 0; i < insns.length - 2; i++) {
            Integer ch = AsmUtils.getIntConst(insns[i]);
            if (ch != null && ch > 0 && ch < 65536 && insns[i + 1] instanceof JumpInsnNode ji) {
                int op = ji.getOpcode();
                if (op == Opcodes.IF_ICMPEQ || op == Opcodes.IF_ICMPNE) {
                    int targetOp = -1;
                    int start = (op == Opcodes.IF_ICMPNE) ? i + 2 : indexOfLabel(insns, ji.label);
                    if (start >= 0) {
                        for (int k = start; k < Math.min(insns.length, start + 18); k++) {
                            if (insns[k] instanceof MethodInsnNode mi && mi.owner.equals("java/lang/invoke/MethodHandles$Lookup")) {
                                targetOp = lookupNameToOpcode(mi.name);
                                break;
                            }
                            if (insns[k] instanceof JumpInsnNode && k > start + 2) break;
                        }
                    }
                    if (targetOp != -1) {
                        map.putIfAbsent(ch, targetOp);
                    }
                    if (fieldChars.size() < 4 && op == Opcodes.IF_ICMPEQ) {
                        fieldChars.add(ch);
                    }
                }
            }
        }
        for (int fc : fieldChars) {
            if (!map.containsKey(fc)) {
                map.put(fc, Opcodes.PUTSTATIC);
            }
        }
    }

    private static int indexOfLabel(AbstractInsnNode[] insns, LabelNode target) {
        for (int i = 0; i < insns.length; i++) {
            if (insns[i] == target) return i;
        }
        return -1;
    }

    private static int lookupNameToOpcode(String name) {
        return switch (name) {
            case "findGetter" -> Opcodes.GETFIELD;
            case "findSetter" -> Opcodes.PUTFIELD;
            case "findStaticGetter" -> Opcodes.GETSTATIC;
            case "findStaticSetter" -> Opcodes.PUTSTATIC;
            case "findVirtual" -> Opcodes.INVOKEVIRTUAL;
            case "findStatic" -> Opcodes.INVOKESTATIC;
            case "findSpecial" -> Opcodes.INVOKESPECIAL;
            default -> -1;
        };
    }

    private static int inlineClinitLocalSingleStrings(MethodNode mn, Map<Integer, String> localSingles) {
        int count = 0;
        Map<Integer, Integer> storeCounts = new HashMap<>();
        for (AbstractInsnNode i : mn.instructions) {
            if (i instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.ASTORE && localSingles.containsKey(vi.var)) {
                storeCounts.merge(vi.var, 1, Integer::sum);
            }
        }
        List<AbstractInsnNode> insns = new ArrayList<>();
        for (AbstractInsnNode i : mn.instructions) insns.add(i);
        for (AbstractInsnNode insn : insns) {
            if (insn instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.ALOAD
                    && localSingles.containsKey(vi.var) && storeCounts.getOrDefault(vi.var, 0) == 1) {
                mn.instructions.insertBefore(insn, new LdcInsnNode(localSingles.get(vi.var)));
                mn.instructions.remove(insn);
                count++;
            }
        }
        return count;
    }

    private static int inlineClinitLocalStrings(MethodNode mn, Map<Integer, String[]> localArrs) {
        int count = 0;
        List<AbstractInsnNode> insns = new ArrayList<>();
        for (AbstractInsnNode i : mn.instructions) insns.add(i);
        for (AbstractInsnNode insn : insns) {
            if (insn instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.ALOAD && localArrs.containsKey(vi.var)) {
                AbstractInsnNode n1 = AsmUtils.nextReal(insn);
                AbstractInsnNode n2 = AsmUtils.nextReal(n1);
                if (n1 != null && n2 != null && n2.getOpcode() == Opcodes.AALOAD) {
                    Integer idx = AsmUtils.getIntConst(n1);
                    String[] arr = localArrs.get(vi.var);
                    if (idx != null && idx >= 0 && idx < arr.length && arr[idx] != null) {
                        mn.instructions.insertBefore(insn, new LdcInsnNode(arr[idx]));
                        mn.instructions.remove(insn);
                        mn.instructions.remove(n1);
                        mn.instructions.remove(n2);
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static int inlineStage1Strings(ClassNode cn, MethodNode mn, Map<String, String[]> arrs, Map<String, String> singles) {
        int count = 0;
        List<AbstractInsnNode> insns = new ArrayList<>();
        for (AbstractInsnNode i : mn.instructions) insns.add(i);
        for (AbstractInsnNode insn : insns) {
            if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETSTATIC && fi.owner.equals(cn.name)) {
                if (fi.desc.equals("[Ljava/lang/String;") && arrs.containsKey(fi.name)) {
                    AbstractInsnNode n1 = AsmUtils.nextReal(insn);
                    AbstractInsnNode n2 = AsmUtils.nextReal(n1);
                    if (n1 != null && n2 != null && n2.getOpcode() == Opcodes.AALOAD) {
                        Integer idx = AsmUtils.getIntConst(n1);
                        String[] arr = arrs.get(fi.name);
                        if (idx != null && idx >= 0 && idx < arr.length && arr[idx] != null) {
                            mn.instructions.insertBefore(insn, new LdcInsnNode(arr[idx]));
                            mn.instructions.remove(insn);
                            mn.instructions.remove(n1);
                            mn.instructions.remove(n2);
                            count++;
                        }
                    }
                } else if (fi.desc.equals("Ljava/lang/String;") && singles.containsKey(fi.name)) {
                    mn.instructions.insertBefore(insn, new LdcInsnNode(singles.get(fi.name)));
                    mn.instructions.remove(insn);
                    count++;
                }
            }
        }
        return count;
    }

    private static void removeFakeTryCatch(ClassNode cn, MethodNode mn, Set<String> exHelperKeys, Stats stats) {
        Iterator<TryCatchBlockNode> it = mn.tryCatchBlocks.iterator();
        boolean removedAny = false;
        while (it.hasNext()) {
            TryCatchBlockNode tcb = it.next();
            if (isFakeHandler(cn, tcb.handler, exHelperKeys) || isNopOnlyTryRange(tcb)) {
                it.remove();
                stats.fakeTryCatchRemoved++;
                removedAny = true;
            }
        }
        // Collapse GOTO -> GOTO trampoline chains so decompilers see clean CFG
        boolean collapsedJumps = false;
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof JumpInsnNode ji) {
                LabelNode dest = ji.label;
                int hops = 0;
                while (hops++ < 16) {
                    AbstractInsnNode first = AsmUtils.nextReal(dest);
                    if (first instanceof JumpInsnNode nextJump && nextJump.getOpcode() == Opcodes.GOTO
                            && nextJump.label != dest) {
                        dest = nextJump.label;
                    } else {
                        break;
                    }
                }
                if (dest != ji.label) {
                    ji.label = dest;
                    collapsedJumps = true;
                }
            }
        }
        if (removedAny || collapsedJumps) {
            try {
                Analyzer<BasicValue> analyzer = new Analyzer<>(new BasicInterpreter());
                Frame<BasicValue>[] frames = analyzer.analyze(cn.name, mn);
                AbstractInsnNode[] insns = mn.instructions.toArray();
                for (int i = 0; i < insns.length; i++) {
                    if (frames[i] == null && insns[i].getOpcode() >= 0) {
                        mn.instructions.remove(insns[i]);
                        stats.deadInsnsRemoved++;
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isFakeHandler(ClassNode cn, LabelNode handler, Set<String> exHelperKeys) {
        AbstractInsnNode cur = AsmUtils.nextReal(handler);
        int hops = 0;
        while (cur != null && hops++ < 8) {
            int op = cur.getOpcode();
            if (op == Opcodes.GOTO) {
                cur = AsmUtils.nextReal(((JumpInsnNode) cur).label);
                continue;
            }
            if (op == Opcodes.NOP || op == Opcodes.DUP || op == Opcodes.DUP_X1 || op == Opcodes.DUP_X2) {
                cur = AsmUtils.nextReal(cur);
                continue;
            }
            if (op == Opcodes.ATHROW) return true;
            if (cur instanceof MethodInsnNode mi && op == Opcodes.INVOKESTATIC
                    && mi.owner.equals(cn.name) && exHelperKeys.contains(mi.name + mi.desc)) {
                AbstractInsnNode next = AsmUtils.nextReal(cur);
                if (next != null && next.getOpcode() == Opcodes.ATHROW) return true;
            }
            return false;
        }
        return false;
    }

    private static boolean isNopOnlyTryRange(TryCatchBlockNode tcb) {
        AbstractInsnNode p = tcb.start;
        while (p != null && p != tcb.end) {
            int op = p.getOpcode();
            if (op >= 0 && op != Opcodes.NOP && op != Opcodes.RETURN) {
                return false;
            }
            p = p.getNext();
        }
        return true;
    }

    private static boolean isSyntheticExceptionHelper(MethodNode mn) {
        if ((mn.access & Opcodes.ACC_STATIC) == 0) return false;
        if (!mn.desc.startsWith("(L") || !mn.desc.endsWith(";")) return false;
        int mid = mn.desc.indexOf(')');
        if (mid <= 2 || !mn.desc.substring(1, mid).equals(mn.desc.substring(mid + 1))) return false;
        int count = 0;
        AbstractInsnNode first = null, second = null;
        for (AbstractInsnNode i : mn.instructions) {
            if (i.getOpcode() >= 0) {
                count++;
                if (first == null) first = i;
                else if (second == null) second = i;
            }
        }
        return count == 2 && first.getOpcode() == Opcodes.ALOAD && second.getOpcode() == Opcodes.ARETURN;
    }

    private static boolean isZkmBootstrapOrReflectionHelper(MethodNode mn) {
        if ((mn.access & Opcodes.ACC_STATIC) == 0) return false;
        String d = mn.desc;
        return d.equals("(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;")
                || d.equals("(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/invoke/MutableCallSite;Ljava/lang/String;Ljava/lang/invoke/MethodType;[Ljava/lang/Object;)Ljava/lang/Object;")
                || d.equals("(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/invoke/MutableCallSite;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;")
                || d.equals("(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/invoke/MutableCallSite;Ljava/lang/String;[Ljava/lang/Object;)I")
                || d.equals("(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/invoke/MutableCallSite;Ljava/lang/String;[Ljava/lang/Object;)J")
                || d.equals("(JJ)Ljava/lang/Class;")
                || d.equals("(JJ)Ljava/lang/reflect/Field;")
                || d.equals("(JJ)Ljava/lang/reflect/Method;")
                || d.equals("(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/reflect/Field;")
                || d.equals("(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;I[Ljava/lang/Class;)Ljava/lang/reflect/Method;");
    }

    private static boolean isPureZkmClinit(
            ClassNode cn, MethodNode clinit, ZkmKeySolver.KeyProviderInfo prov, Set<MethodNode> zkmHelpers) {
        Set<String> helperKeys = new HashSet<>();
        for (MethodNode h : zkmHelpers) helperKeys.add(h.name + h.desc);
        for (AbstractInsnNode insn : clinit.instructions) {
            if (insn instanceof InvokeDynamicInsnNode) return false;
            if (insn instanceof MethodInsnNode mi) {
                if (prov != null && (mi.owner.equals(prov.providerOwner) || mi.owner.equals(prov.ifaceOwner))) continue;
                if (mi.owner.equals(cn.name) && helperKeys.contains(mi.name + mi.desc)) continue;
                if (!AsmUtils.isAllowedZkmOwner(mi.owner, cn.name)) return false;
                if (mi.owner.equals(cn.name)) return false;
            }
            if (insn instanceof TypeInsnNode ti && !AsmUtils.isAllowedZkmOwner(ti.desc, cn.name)) return false;
            if (insn instanceof FieldInsnNode fi) {
                if (fi.owner.equals(cn.name)) {
                    if (!AsmUtils.isZkmFieldDesc(fi.desc)) return false;
                } else if (!AsmUtils.isAllowedZkmOwner(fi.owner, cn.name)) {
                    return false;
                }
            }
        }
        return true;
    }
}
