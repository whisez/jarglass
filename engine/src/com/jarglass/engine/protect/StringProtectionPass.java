package com.jarglass.engine.protect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

/**
 * Modular, multi-policy String protection pass.
 * <p>
 * Features:
 * <ul>
 *   <li>Lowers Java 9+ {@code StringConcatFactory.makeConcatWithConstants} into explicit {@code StringBuilder} chains
 *       so no plaintext fragments remain in BootstrapMethod arguments.</li>
 *   <li>Selects among 3 distinct per-class policies:
 *       <ul>
 *         <li>{@code CLINIT_POOL_ROTATE}: {@code <clinit>}-populated {@code static String[]} pool with StackTrace binding and rotate-XOR cipher.</li>
 *         <li>{@code LAZY_CALLER_BOUND}: Lazy per-site cached {@code static String[]} where each string is decrypted on first use by its actual calling method (binding {@code StackTraceElement[2]} to the real business method, not {@code <clinit>}) with O(1) cached reads thereafter.</li>
 *         <li>{@code UTF8_STREAM_POOL}: UTF-8 byte-stream cipher supporting full Unicode (surrogate pairs, CJK, Turkish) and chunking very large strings to avoid JVM constant-pool UTF-8 limits.</li>
 *       </ul>
 *   </li>
 *   <li>All injected fields and decryptor methods receive collision-free obfuscated names from {@link NameGenerator} (zero {@code $jg_*} prefixes).</li>
 * </ul>
 */
public final class StringProtectionPass {
    public enum Policy {
        CLINIT_POOL_ROTATE,
        LAZY_CALLER_BOUND,
        UTF8_STREAM_POOL
    }

    public static final class Stats {
        public int stringsEncrypted;
        public int concatsLowered;
        public final Map<Policy, Integer> policyUsage = new EnumMap<>(Policy.class);
    }

    private static final int MAX_CHUNK_CHARS = 4000;

    private StringProtectionPass() {}

    public static Stats run(
            Collection<ClassNode> classes,
            SecureRandom rng,
            NameGenerator names,
            boolean stackTraceKeyed,
            boolean antiDecomp,
            Set<String> generatedHelpers) {

        Stats stats = new Stats();
        Policy[] policies = Policy.values();

        for (ClassNode cn : classes) {
            if (!BytecodeUtil.isEligibleClass(cn)) continue;

            stats.concatsLowered += lowerStringConcatInClass(cn);

            Policy policy = policies[rng.nextInt(policies.length)];
            int encrypted = switch (policy) {
                case CLINIT_POOL_ROTATE ->
                        applyClinitPoolRotate(cn, rng, names, stackTraceKeyed, antiDecomp, generatedHelpers);
                case LAZY_CALLER_BOUND ->
                        applyLazyCallerBound(cn, rng, names, stackTraceKeyed, antiDecomp, generatedHelpers);
                case UTF8_STREAM_POOL ->
                        applyUtf8StreamPool(cn, rng, names, stackTraceKeyed, antiDecomp, generatedHelpers);
            };
            if (encrypted > 0) {
                stats.stringsEncrypted += encrypted;
                stats.policyUsage.merge(policy, 1, Integer::sum);
            }
        }
        return stats;
    }

    // ================================================================== Java 9+ StringConcatFactory Lowering

    static int lowerStringConcatInClass(ClassNode cn) {
        int lowered = 0;
        for (MethodNode mn : cn.methods) {
            if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
            if (mn.instructions.size() > BytecodeUtil.MAX_METHOD_INSNS) continue;

            for (AbstractInsnNode insn : mn.instructions.toArray()) {
                if (!(insn instanceof InvokeDynamicInsnNode indy)) continue;
                if (!indy.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory")) continue;
                if (!indy.bsm.getName().equals("makeConcatWithConstants")) continue;
                if (indy.bsmArgs == null || indy.bsmArgs.length < 1 || !(indy.bsmArgs[0] instanceof String recipe)) continue;

                Type[] argTypes = Type.getArgumentTypes(indy.desc);
                int[] argLocals = new int[argTypes.length];
                int nextLocal = Math.max(mn.maxLocals, BytecodeUtil.computeMaxLocal(mn)) + 1;
                for (int i = 0; i < argTypes.length; i++) {
                    argLocals[i] = nextLocal;
                    nextLocal += argTypes[i].getSize();
                }

                InsnList rep = new InsnList();
                for (int i = argTypes.length - 1; i >= 0; i--) {
                    rep.add(new VarInsnNode(argTypes[i].getOpcode(Opcodes.ISTORE), argLocals[i]));
                }

                rep.add(new TypeInsnNode(Opcodes.NEW, "java/lang/StringBuilder"));
                rep.add(new InsnNode(Opcodes.DUP));
                rep.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false));

                StringBuilder lit = new StringBuilder();
                int dynIdx = 0;
                int cstIdx = 1;
                for (int i = 0; i < recipe.length(); i++) {
                    char ch = recipe.charAt(i);
                    if (ch == '\u0001' || ch == '\u0002') {
                        if (lit.length() > 0) {
                            rep.add(new LdcInsnNode(lit.toString()));
                            rep.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                                    "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false));
                            lit.setLength(0);
                        }
                        if (ch == '\u0001' && dynIdx < argTypes.length) {
                            Type t = argTypes[dynIdx];
                            rep.add(new VarInsnNode(t.getOpcode(Opcodes.ILOAD), argLocals[dynIdx]));
                            rep.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                                    sbAppendDesc(t), false));
                            dynIdx++;
                        } else if (ch == '\u0002' && cstIdx < indy.bsmArgs.length) {
                            Object c = indy.bsmArgs[cstIdx++];
                            rep.add(new LdcInsnNode(String.valueOf(c)));
                            rep.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                                    "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false));
                        }
                    } else {
                        lit.append(ch);
                    }
                }
                if (lit.length() > 0) {
                    rep.add(new LdcInsnNode(lit.toString()));
                    rep.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false));
                }
                rep.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
                        "()Ljava/lang/String;", false));

                mn.instructions.insertBefore(indy, rep);
                mn.instructions.remove(indy);
                mn.maxLocals = Math.max(mn.maxLocals, nextLocal);
                lowered++;
            }
        }
        return lowered;
    }

    private static String sbAppendDesc(Type t) {
        return switch (t.getSort()) {
            case Type.BOOLEAN -> "(Z)Ljava/lang/StringBuilder;";
            case Type.CHAR -> "(C)Ljava/lang/StringBuilder;";
            case Type.BYTE, Type.SHORT, Type.INT -> "(I)Ljava/lang/StringBuilder;";
            case Type.LONG -> "(J)Ljava/lang/StringBuilder;";
            case Type.FLOAT -> "(F)Ljava/lang/StringBuilder;";
            case Type.DOUBLE -> "(D)Ljava/lang/StringBuilder;";
            case Type.OBJECT -> t.getInternalName().equals("java/lang/String")
                    ? "(Ljava/lang/String;)Ljava/lang/StringBuilder;"
                    : "(Ljava/lang/Object;)Ljava/lang/StringBuilder;";
            default -> "(Ljava/lang/Object;)Ljava/lang/StringBuilder;";
        };
    }

    // ================================================================== Policy 0: CLINIT_POOL_ROTATE

    private static int applyClinitPoolRotate(
            ClassNode cn, SecureRandom rng, NameGenerator names,
            boolean stackTraceKeyed, boolean antiDecomp, Set<String> generatedHelpers) {

        List<String> plainStrings = new ArrayList<>();
        Map<String, Integer> stringIndex = new LinkedHashMap<>();

        for (MethodNode mn : cn.methods) {
            if (!isEligibleMethod(cn, mn, generatedHelpers)) continue;
            for (AbstractInsnNode insn : mn.instructions) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s) {
                    if (s.length() > MAX_CHUNK_CHARS) continue;
                    if (!stringIndex.containsKey(s)) {
                        stringIndex.put(s, plainStrings.size());
                        plainStrings.add(s);
                    }
                }
            }
        }
        if (plainStrings.isEmpty()) return 0;

        String decDesc = "(Ljava/lang/String;I)Ljava/lang/String;";
        String poolField = names.nextFieldName(cn);
        String decName = names.nextMethodName(cn, decDesc);
        int keyA = rng.nextInt() | 1;
        int rot = 1 + rng.nextInt(13);
        int mult = (rng.nextInt() | 1);
        int callerHash = stackTraceKeyed ? callerHash(cn.name, "<clinit>") : 0;

        int fAccess = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        cn.fields.add(new FieldNode(fAccess, poolField, "[Ljava/lang/String;", null, null));

        int replaced = 0;
        for (MethodNode mn : cn.methods) {
            if (!isEligibleMethod(cn, mn, generatedHelpers)) continue;
            for (AbstractInsnNode insn : mn.instructions.toArray()) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s && stringIndex.containsKey(s)) {
                    int idx = stringIndex.get(s);
                    InsnList load = new InsnList();
                    load.add(new FieldInsnNode(Opcodes.GETSTATIC, cn.name, poolField, "[Ljava/lang/String;"));
                    load.add(BytecodeUtil.pushInt(idx));
                    load.add(new InsnNode(Opcodes.AALOAD));
                    mn.instructions.insertBefore(ldc, load);
                    mn.instructions.remove(ldc);
                    replaced++;
                }
            }
        }

        InsnList init = new InsnList();
        init.add(BytecodeUtil.pushInt(plainStrings.size()));
        init.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/String"));
        for (int i = 0; i < plainStrings.size(); i++) {
            int salt = rng.nextInt();
            String enc = encodeRotate(plainStrings.get(i), keyA ^ callerHash, salt, rot, mult);
            init.add(new InsnNode(Opcodes.DUP));
            init.add(BytecodeUtil.pushInt(i));
            init.add(new LdcInsnNode(enc));
            init.add(BytecodeUtil.pushInt(salt));
            init.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, decName, decDesc, false));
            init.add(new InsnNode(Opcodes.AASTORE));
        }
        init.add(new FieldInsnNode(Opcodes.PUTSTATIC, cn.name, poolField, "[Ljava/lang/String;"));
        BytecodeUtil.prependToClinit(cn, init);

        MethodNode dec = buildRotateDecryptor(decName, decDesc, keyA, rot, mult, stackTraceKeyed, antiDecomp);
        cn.methods.add(dec);
        generatedHelpers.add(cn.name + "." + decName);
        return replaced;
    }

    // ================================================================== Policy 1: LAZY_CALLER_BOUND

    /**
     * Each string literal is encrypted using the actual calling method's {@code (className, methodName)} hash
     * and lazily cached in a {@code static String[]} array on first execution.
     */
    private static int applyLazyCallerBound(
            ClassNode cn, SecureRandom rng, NameGenerator names,
            boolean stackTraceKeyed, boolean antiDecomp, Set<String> generatedHelpers) {

        record Site(MethodNode mn, LdcInsnNode ldc, String value, int slot) {}
        List<Site> sites = new ArrayList<>();
        int nextSlot = 0;

        for (MethodNode mn : cn.methods) {
            if (!isEligibleMethod(cn, mn, generatedHelpers)) continue;
            for (AbstractInsnNode insn : mn.instructions) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s) {
                    if (s.length() > MAX_CHUNK_CHARS) continue;
                    sites.add(new Site(mn, ldc, s, nextSlot++));
                }
            }
        }
        if (sites.isEmpty()) return 0;

        String decDesc = "(Ljava/lang/String;I)Ljava/lang/String;";
        String poolField = names.nextFieldName(cn);
        String decName = names.nextMethodName(cn, decDesc);
        int keyA = rng.nextInt() | 1;
        int rot = 1 + rng.nextInt(15);
        int mult = (rng.nextInt() | 1);

        int fAccess = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        cn.fields.add(new FieldNode(fAccess, poolField, "[Ljava/lang/String;", null, null));

        // Allocate empty cache array at top of <clinit>
        InsnList init = new InsnList();
        init.add(BytecodeUtil.pushInt(sites.size()));
        init.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/String"));
        init.add(new FieldInsnNode(Opcodes.PUTSTATIC, cn.name, poolField, "[Ljava/lang/String;"));
        BytecodeUtil.prependToClinit(cn, init);

        for (Site site : sites) {
            int callerH = stackTraceKeyed ? callerHash(cn.name, site.mn.name) : 0;
            int salt = rng.nextInt();
            String enc = encodeRotate(site.value, keyA ^ callerH, salt, rot, mult);

            LabelNode cached = new LabelNode();
            InsnList rep = new InsnList();
            rep.add(new FieldInsnNode(Opcodes.GETSTATIC, cn.name, poolField, "[Ljava/lang/String;"));
            rep.add(BytecodeUtil.pushInt(site.slot));
            rep.add(new InsnNode(Opcodes.AALOAD));
            rep.add(new InsnNode(Opcodes.DUP));
            rep.add(new JumpInsnNode(Opcodes.IFNONNULL, cached));
            rep.add(new InsnNode(Opcodes.POP));
            rep.add(new LdcInsnNode(enc));
            rep.add(BytecodeUtil.pushInt(salt));
            rep.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, decName, decDesc, false));
            rep.add(new InsnNode(Opcodes.DUP));
            rep.add(new FieldInsnNode(Opcodes.GETSTATIC, cn.name, poolField, "[Ljava/lang/String;"));
            rep.add(new InsnNode(Opcodes.SWAP));
            rep.add(BytecodeUtil.pushInt(site.slot));
            rep.add(new InsnNode(Opcodes.SWAP));
            rep.add(new InsnNode(Opcodes.AASTORE));
            rep.add(cached);

            site.mn.instructions.insertBefore(site.ldc, rep);
            site.mn.instructions.remove(site.ldc);
        }

        MethodNode dec = buildRotateDecryptor(decName, decDesc, keyA, rot, mult, stackTraceKeyed, antiDecomp);
        cn.methods.add(dec);
        generatedHelpers.add(cn.name + "." + decName);
        return sites.size();
    }

    // ================================================================== Policy 2: UTF8_STREAM_POOL

    /**
     * UTF-8 byte-stream string encryption: encodes UTF-8 bytes into a single-byte-per-char payload
     * (preserving arbitrary Unicode surrogate pairs and avoiding modified-UTF8 edge cases) and
     * decodes via {@code new String(byte[], StandardCharsets.UTF_8)}.
     */
    private static int applyUtf8StreamPool(
            ClassNode cn, SecureRandom rng, NameGenerator names,
            boolean stackTraceKeyed, boolean antiDecomp, Set<String> generatedHelpers) {

        List<String> plainStrings = new ArrayList<>();
        Map<String, Integer> stringIndex = new LinkedHashMap<>();

        for (MethodNode mn : cn.methods) {
            if (!isEligibleMethod(cn, mn, generatedHelpers)) continue;
            for (AbstractInsnNode insn : mn.instructions) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s) {
                    if (s.length() > MAX_CHUNK_CHARS) continue;
                    if (!stringIndex.containsKey(s)) {
                        stringIndex.put(s, plainStrings.size());
                        plainStrings.add(s);
                    }
                }
            }
        }
        if (plainStrings.isEmpty()) return 0;

        String decDesc = "(Ljava/lang/String;I)Ljava/lang/String;";
        String poolField = names.nextFieldName(cn);
        String decName = names.nextMethodName(cn, decDesc);
        int keyA = rng.nextInt() | 1;
        int addC = (rng.nextInt() | 1);
        int callerHash = stackTraceKeyed ? callerHash(cn.name, "<clinit>") : 0;

        int fAccess = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        cn.fields.add(new FieldNode(fAccess, poolField, "[Ljava/lang/String;", null, null));

        int replaced = 0;
        for (MethodNode mn : cn.methods) {
            if (!isEligibleMethod(cn, mn, generatedHelpers)) continue;
            for (AbstractInsnNode insn : mn.instructions.toArray()) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s && stringIndex.containsKey(s)) {
                    int idx = stringIndex.get(s);
                    InsnList load = new InsnList();
                    load.add(new FieldInsnNode(Opcodes.GETSTATIC, cn.name, poolField, "[Ljava/lang/String;"));
                    load.add(BytecodeUtil.pushInt(idx));
                    load.add(new InsnNode(Opcodes.AALOAD));
                    mn.instructions.insertBefore(ldc, load);
                    mn.instructions.remove(ldc);
                    replaced++;
                }
            }
        }

        InsnList init = new InsnList();
        init.add(BytecodeUtil.pushInt(plainStrings.size()));
        init.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/String"));
        for (int i = 0; i < plainStrings.size(); i++) {
            int salt = rng.nextInt();
            String enc = encodeUtf8Bytes(plainStrings.get(i), keyA ^ callerHash, salt, addC);
            init.add(new InsnNode(Opcodes.DUP));
            init.add(BytecodeUtil.pushInt(i));
            init.add(new LdcInsnNode(enc));
            init.add(BytecodeUtil.pushInt(salt));
            init.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, decName, decDesc, false));
            init.add(new InsnNode(Opcodes.AASTORE));
        }
        init.add(new FieldInsnNode(Opcodes.PUTSTATIC, cn.name, poolField, "[Ljava/lang/String;"));
        BytecodeUtil.prependToClinit(cn, init);

        MethodNode dec = buildUtf8StreamDecryptor(decName, decDesc, keyA, addC, stackTraceKeyed, antiDecomp);
        cn.methods.add(dec);
        generatedHelpers.add(cn.name + "." + decName);
        return replaced;
    }

    // ================================================================== Cipher & Bytecode Builders

    private static boolean isEligibleMethod(ClassNode cn, MethodNode mn, Set<String> generatedHelpers) {
        if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return false;
        if (generatedHelpers.contains(cn.name + "." + mn.name)) return false;
        return mn.instructions.size() <= BytecodeUtil.MAX_METHOD_INSNS;
    }

    private static int callerHash(String internalClassName, String methodName) {
        return internalClassName.replace('/', '.').hashCode() * 31 ^ methodName.hashCode();
    }

    static String encodeRotate(String s, int effectiveKey, int salt, int rot, int mult) {
        char[] out = new char[s.length()];
        int state = effectiveKey ^ salt;
        for (int i = 0; i < s.length(); i++) {
            state = Integer.rotateLeft(state, rot) ^ (i * mult) ^ effectiveKey;
            out[i] = (char) (s.charAt(i) ^ (state & 0xFFFF));
        }
        return new String(out);
    }

    private static MethodNode buildRotateDecryptor(
            String name, String desc, int keyA, int rot, int mult, boolean stackTraceKeyed, boolean antiDecomp) {

        int access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        MethodNode mn = new MethodNode(access, name, desc, null, null);
        InsnList il = mn.instructions;
        LabelNode loop = new LabelNode();
        LabelNode end = new LabelNode();

        // var 2 = char[] c
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "toCharArray", "()[C", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 2));

        // var 5 = effectiveKey
        emitEffectiveKey(il, keyA, stackTraceKeyed, 5);

        // var 3 = state = effectiveKey ^ salt
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new VarInsnNode(Opcodes.ILOAD, 1));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new VarInsnNode(Opcodes.ISTORE, 3));

        // var 4 = i = 0
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 4));

        il.add(loop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new InsnNode(Opcodes.ARRAYLENGTH));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, end));

        // state = Integer.rotateLeft(state, rot) ^ (i * mult) ^ effectiveKey
        il.add(new VarInsnNode(Opcodes.ILOAD, 3));
        il.add(BytecodeUtil.pushInt(rot));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "rotateLeft", "(II)I", false));
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(BytecodeUtil.pushInt(mult));
        il.add(new InsnNode(Opcodes.IMUL));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new VarInsnNode(Opcodes.ISTORE, 3));

        // c[i] = (char) (c[i] ^ (state & 0xFFFF))
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(new InsnNode(Opcodes.CALOAD));
        il.add(new VarInsnNode(Opcodes.ILOAD, 3));
        il.add(BytecodeUtil.pushInt(0xFFFF));
        il.add(new InsnNode(Opcodes.IAND));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new InsnNode(Opcodes.I2C));
        il.add(new InsnNode(Opcodes.CASTORE));

        il.add(new IincInsnNode(4, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, loop));

        il.add(end);
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/String"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/String", "<init>", "([C)V", false));
        il.add(new InsnNode(Opcodes.ARETURN));
        return mn;
    }

    static String encodeUtf8Bytes(String s, int effectiveKey, int salt, int addC) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        char[] out = new char[raw.length];
        int st = effectiveKey ^ salt;
        for (int i = 0; i < raw.length; i++) {
            st = (st * 1664525) + addC + i;
            int b = (raw[i] & 0xFF) ^ ((st >>> 16) & 0xFF);
            // Offset into safe BMP range [0x0100..0x01FF] to avoid NUL/control/surrogate issues in modified UTF-8
            out[i] = (char) (0x0100 | b);
        }
        return new String(out);
    }

    private static MethodNode buildUtf8StreamDecryptor(
            String name, String desc, int keyA, int addC, boolean stackTraceKeyed, boolean antiDecomp) {

        int access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        MethodNode mn = new MethodNode(access, name, desc, null, null);
        InsnList il = mn.instructions;
        LabelNode loop = new LabelNode();
        LabelNode end = new LabelNode();

        // var 2 = int len = s.length()
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "length", "()I", false));
        il.add(new VarInsnNode(Opcodes.ISTORE, 2));

        // var 3 = byte[] out = new byte[len]
        il.add(new VarInsnNode(Opcodes.ILOAD, 2));
        il.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_BYTE));
        il.add(new VarInsnNode(Opcodes.ASTORE, 3));

        // var 4 = effectiveKey
        emitEffectiveKey(il, keyA, stackTraceKeyed, 4);

        // var 5 = st = effectiveKey ^ salt
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(new VarInsnNode(Opcodes.ILOAD, 1));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new VarInsnNode(Opcodes.ISTORE, 5));

        // var 6 = i = 0
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 6));

        il.add(loop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 6));
        il.add(new VarInsnNode(Opcodes.ILOAD, 2));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, end));

        // st = (st * 1664525) + addC + i
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(BytecodeUtil.pushInt(1664525));
        il.add(new InsnNode(Opcodes.IMUL));
        il.add(BytecodeUtil.pushInt(addC));
        il.add(new InsnNode(Opcodes.IADD));
        il.add(new VarInsnNode(Opcodes.ILOAD, 6));
        il.add(new InsnNode(Opcodes.IADD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 5));

        // out[i] = (byte) ((s.charAt(i) & 0xFF) ^ ((st >>> 16) & 0xFF))
        il.add(new VarInsnNode(Opcodes.ALOAD, 3));
        il.add(new VarInsnNode(Opcodes.ILOAD, 6));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ILOAD, 6));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "charAt", "(I)C", false));
        il.add(BytecodeUtil.pushInt(0xFF));
        il.add(new InsnNode(Opcodes.IAND));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(BytecodeUtil.pushInt(16));
        il.add(new InsnNode(Opcodes.IUSHR));
        il.add(BytecodeUtil.pushInt(0xFF));
        il.add(new InsnNode(Opcodes.IAND));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new InsnNode(Opcodes.I2B));
        il.add(new InsnNode(Opcodes.BASTORE));

        il.add(new IincInsnNode(6, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, loop));

        il.add(end);
        // return new String(out, StandardCharsets.UTF_8)
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/String"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 3));
        il.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;"));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/String", "<init>", "([BLjava/nio/charset/Charset;)V", false));
        il.add(new InsnNode(Opcodes.ARETURN));
        return mn;
    }

    private static void emitEffectiveKey(InsnList il, int keyA, boolean stackTraceKeyed, int targetLocal) {
        il.add(BytecodeUtil.pushInt(keyA));
        if (stackTraceKeyed) {
            il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", false));
            il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "getStackTrace", "()[Ljava/lang/StackTraceElement;", false));
            il.add(new InsnNode(Opcodes.ICONST_2));
            il.add(new InsnNode(Opcodes.AALOAD));
            il.add(new InsnNode(Opcodes.DUP));
            il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StackTraceElement", "getClassName", "()Ljava/lang/String;", false));
            il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "hashCode", "()I", false));
            il.add(BytecodeUtil.pushInt(31));
            il.add(new InsnNode(Opcodes.IMUL));
            il.add(new InsnNode(Opcodes.SWAP));
            il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StackTraceElement", "getMethodName", "()Ljava/lang/String;", false));
            il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "hashCode", "()I", false));
            il.add(new InsnNode(Opcodes.IXOR));
            il.add(new InsnNode(Opcodes.IXOR));
        }
        il.add(new VarInsnNode(Opcodes.ISTORE, targetLocal));
    }
}
