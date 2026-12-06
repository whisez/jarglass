package com.jarglass.engine.protect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/**
 * Two-Layer (VM-Mixed Stream XOR + AES-256-GCM) Encrypted In-Memory ClassLoader Vault Packer.
 * <p>
 * For executable JARs (those with a {@code Main-Class} in {@code META-INF/MANIFEST.MF}),
 * compresses and double-encrypts ALL already-protected application classes and resources into a single
 * authenticated binary vault ({@code META-INF/<obf>.bin}) and replaces the outer archive with a
 * VM-hardened, CFG-flattened bootstrap stub + in-memory {@code ClassLoader}.
 * <p>
 * The AES-256 key is stretched through {@value #KDF_ROUNDS} extra rounds of SHA-256 after the initial digest
 * (classic key-stretching, raising the cost of any attack that already has every input except the
 * VM-protected key mixer), and the GCM cipher is bound to this exact stub/loader pair via associated data, so
 * a vault lifted from one build cannot be decrypted by another build's stub even with an identical key.
 */
public final class EncryptedJarPacker {
    public record PackedVault(
            Map<String, ClassNode> outerClasses,
            Map<String, byte[]> outerResources,
            String stubMainClass,
            String vaultEntryName,
            int entriesPacked) {}

    private EncryptedJarPacker() {}

    public static PackedVault pack(
            Map<String, byte[]> innerEntries,
            String originalMainInternalName,
            SecureRandom rng,
            NameGenerator names,
            boolean antiDecomp) throws IOException {

        // 1. Serialize all inner entries into GZIP-compressed binary stream
        ByteArrayOutputStream rawBaos = new ByteArrayOutputStream();
        int count = 0;
        try (GZIPOutputStream gz = new GZIPOutputStream(rawBaos);
             DataOutputStream dos = new DataOutputStream(gz)) {
            List<Map.Entry<String, byte[]>> list = new ArrayList<>();
            for (Map.Entry<String, byte[]> e : innerEntries.entrySet()) {
                if (e.getKey().equalsIgnoreCase("META-INF/MANIFEST.MF")) continue;
                list.add(e);
            }
            dos.writeInt(list.size());
            for (Map.Entry<String, byte[]> e : list) {
                dos.writeUTF(e.getKey());
                byte[] data = e.getValue();
                dos.writeInt(data.length);
                dos.write(data);
                count++;
            }
        }
        byte[] plainVault = rawBaos.toByteArray();

        // 2. Choose obfuscated stub class name, inner ClassLoader name, key-mixer name, and vault path
        String stubClass = names.nextClassName("", 8);
        String loaderClass = names.nextInnerClassName(stubClass, 6);
        String mixMethod = names.nextGlobalMemberName(7);
        String vaultPath = "META-INF/" + names.randomIdent(10) + ".bin";

        // 3. Random key-mixing parameters (executed inside VM-virtualized mixMethod at runtime!)
        int seedA = rng.nextInt() | 1;
        int seedB = rng.nextInt() | 1;
        int mixMult = (rng.nextInt() | 1);
        int mixAdd = (rng.nextInt() | 1);
        int mixRounds = 16 + rng.nextInt(16); // 16..31
        int mixOut = computeKeyMix(seedA, seedB, mixMult, mixAdd, mixRounds);

        // 4. Derive 32-byte AES-256 key via SHA-256(stubName : loaderName : keySalt : mixOut)
        byte[] iv = new byte[12];
        rng.nextBytes(iv);
        String keySalt = Base64.getEncoder().encodeToString(randomBytes(rng, 24));
        byte[] aesKey = deriveAesKey(stubClass.replace('/', '.'), loaderClass.replace('/', '.'), keySalt, mixOut);

        // Binds the ciphertext to this exact stub/loader pair as GCM associated data: a vault lifted from one
        // build cannot be loaded by another build's stub even if the AES key were somehow recovered.
        byte[] aad = (stubClass.replace('/', '.') + ":" + loaderClass.replace('/', '.')).getBytes(StandardCharsets.UTF_8);

        byte[] cipherVault;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(aad);
            byte[] ct = cipher.doFinal(plainVault);
            cipherVault = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, cipherVault, 0, iv.length);
            System.arraycopy(ct, 0, cipherVault, iv.length, ct.length);
        } catch (Exception e) {
            throw new IOException("AES-256-GCM vault encryption failed", e);
        }

        // 5. Outer stream XOR layer keyed from VM-computed mixOut
        applyStreamMask(cipherVault, mixOut);

        // 6. Build outer ClassNodes: stub (with VM-eligible mixMethod) + in-memory ClassLoader
        ClassNode loaderCn = buildMemoryClassLoader(loaderClass, antiDecomp);
        ClassNode stubCn = buildStubClass(
                stubClass, loaderClass, mixMethod, vaultPath, keySalt,
                seedA, seedB, mixMult, mixAdd, mixRounds,
                originalMainInternalName.replace('/', '.'), antiDecomp);

        Map<String, ClassNode> outerClasses = new LinkedHashMap<>();
        outerClasses.put(loaderCn.name, loaderCn);
        outerClasses.put(stubCn.name, stubCn);

        Map<String, byte[]> outerResources = new LinkedHashMap<>();
        String manifest = "Manifest-Version: 1.0\r\nMain-Class: " + stubClass.replace('/', '.') + "\r\n\r\n";
        outerResources.put("META-INF/MANIFEST.MF", manifest.getBytes(StandardCharsets.UTF_8));
        outerResources.put(vaultPath, cipherVault);

        return new PackedVault(outerClasses, outerResources, stubClass, vaultPath, count);
    }

    private static int computeKeyMix(int a, int b, int mult, int add, int rounds) {
        int acc = a ^ b;
        for (int i = 0; i < rounds; i++) {
            acc = (acc * mult) + add;
            acc ^= (acc >>> 11) ^ (i * 31 + b);
        }
        return acc;
    }

    private static void applyStreamMask(byte[] data, int seed) {
        int st = seed;
        for (int i = 0; i < data.length; i++) {
            st = (st * 1664525) + 1013904223;
            data[i] = (byte) (data[i] ^ ((st >>> 16) & 0xFF));
        }
    }

    private static byte[] randomBytes(SecureRandom rng, int n) {
        byte[] b = new byte[n];
        rng.nextBytes(b);
        return b;
    }

    /** Rounds of SHA-256 key stretching applied after the initial digest (must match {@code buildStubClass}). */
    private static final int KDF_ROUNDS = 10_000;

    private static byte[] deriveAesKey(String stubBinaryName, String loaderBinaryName, String salt, int mixOut) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(stubBinaryName.getBytes(StandardCharsets.UTF_8));
            md.update((byte) ':');
            md.update(loaderBinaryName.getBytes(StandardCharsets.UTF_8));
            md.update((byte) ':');
            md.update(salt.getBytes(StandardCharsets.UTF_8));
            md.update((byte) ((mixOut >>> 24) & 0xFF));
            md.update((byte) ((mixOut >>> 16) & 0xFF));
            md.update((byte) ((mixOut >>> 8) & 0xFF));
            md.update((byte) (mixOut & 0xFF));
            byte[] key = md.digest();
            // key stretching: raises the cost of any attack that already knows everything above except the
            // VM-protected mixOut, without changing what the runtime stub has to compute
            for (int i = 0; i < KDF_ROUNDS; i++) {
                md.reset();
                md.update(key);
                key = md.digest();
            }
            return key;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static ClassNode buildMemoryClassLoader(String loaderClass, boolean antiDecomp) {
        ClassNode cn = new ClassNode();
        cn.version = Opcodes.V17;
        cn.access = Opcodes.ACC_FINAL | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        cn.name = loaderClass;
        cn.superName = "java/lang/ClassLoader";

        cn.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "e", "Ljava/util/Map;", null, null));

        MethodNode init = new MethodNode(0, "<init>", "(Ljava/util/Map;Ljava/lang/ClassLoader;)V", null, null);
        InsnList il = init.instructions;
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/ClassLoader", "<init>", "(Ljava/lang/ClassLoader;)V", false));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new FieldInsnNode(Opcodes.PUTFIELD, loaderClass, "e", "Ljava/util/Map;"));
        il.add(new InsnNode(Opcodes.RETURN));
        cn.methods.add(init);

        MethodNode fc = new MethodNode(Opcodes.ACC_PROTECTED, "findClass", "(Ljava/lang/String;)Ljava/lang/Class;",
                null, new String[]{"java/lang/ClassNotFoundException"});
        InsnList fil = fc.instructions;
        LabelNode notFound = new LabelNode();
        fil.add(new VarInsnNode(Opcodes.ALOAD, 0));
        fil.add(new FieldInsnNode(Opcodes.GETFIELD, loaderClass, "e", "Ljava/util/Map;"));
        fil.add(new TypeInsnNode(Opcodes.NEW, "java/lang/StringBuilder"));
        fil.add(new InsnNode(Opcodes.DUP));
        fil.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false));
        fil.add(new VarInsnNode(Opcodes.ALOAD, 1));
        fil.add(BytecodeUtil.pushInt('.'));
        fil.add(BytecodeUtil.pushInt('/'));
        fil.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "replace", "(CC)Ljava/lang/String;", false));
        fil.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false));
        fil.add(new LdcInsnNode(".class"));
        fil.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false));
        fil.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false));
        fil.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true));
        fil.add(new TypeInsnNode(Opcodes.CHECKCAST, "[B"));
        fil.add(new VarInsnNode(Opcodes.ASTORE, 2));
        fil.add(new VarInsnNode(Opcodes.ALOAD, 2));
        fil.add(new JumpInsnNode(Opcodes.IFNULL, notFound));

        fil.add(new VarInsnNode(Opcodes.ALOAD, 0));
        fil.add(new VarInsnNode(Opcodes.ALOAD, 1));
        fil.add(new VarInsnNode(Opcodes.ALOAD, 2));
        fil.add(new InsnNode(Opcodes.ICONST_0));
        fil.add(new VarInsnNode(Opcodes.ALOAD, 2));
        fil.add(new InsnNode(Opcodes.ARRAYLENGTH));
        fil.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, loaderClass, "defineClass", "(Ljava/lang/String;[BII)Ljava/lang/Class;", false));
        fil.add(new InsnNode(Opcodes.ARETURN));

        fil.add(notFound);
        fil.add(new VarInsnNode(Opcodes.ALOAD, 0));
        fil.add(new VarInsnNode(Opcodes.ALOAD, 1));
        fil.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/ClassLoader", "findClass", "(Ljava/lang/String;)Ljava/lang/Class;", false));
        fil.add(new InsnNode(Opcodes.ARETURN));
        cn.methods.add(fc);

        MethodNode gr = new MethodNode(Opcodes.ACC_PUBLIC, "getResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", null, null);
        InsnList gil = gr.instructions;
        LabelNode noSlash = new LabelNode();
        LabelNode fallback = new LabelNode();
        gil.add(new VarInsnNode(Opcodes.ALOAD, 1));
        gil.add(new LdcInsnNode("/"));
        gil.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "startsWith", "(Ljava/lang/String;)Z", false));
        gil.add(new JumpInsnNode(Opcodes.IFEQ, noSlash));
        gil.add(new VarInsnNode(Opcodes.ALOAD, 1));
        gil.add(new InsnNode(Opcodes.ICONST_1));
        gil.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "substring", "(I)Ljava/lang/String;", false));
        gil.add(new VarInsnNode(Opcodes.ASTORE, 1));
        gil.add(noSlash);

        gil.add(new VarInsnNode(Opcodes.ALOAD, 0));
        gil.add(new FieldInsnNode(Opcodes.GETFIELD, loaderClass, "e", "Ljava/util/Map;"));
        gil.add(new VarInsnNode(Opcodes.ALOAD, 1));
        gil.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true));
        gil.add(new TypeInsnNode(Opcodes.CHECKCAST, "[B"));
        gil.add(new VarInsnNode(Opcodes.ASTORE, 2));
        gil.add(new VarInsnNode(Opcodes.ALOAD, 2));
        gil.add(new JumpInsnNode(Opcodes.IFNULL, fallback));

        gil.add(new TypeInsnNode(Opcodes.NEW, "java/io/ByteArrayInputStream"));
        gil.add(new InsnNode(Opcodes.DUP));
        gil.add(new VarInsnNode(Opcodes.ALOAD, 2));
        gil.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/io/ByteArrayInputStream", "<init>", "([B)V", false));
        gil.add(new InsnNode(Opcodes.ARETURN));

        gil.add(fallback);
        gil.add(new VarInsnNode(Opcodes.ALOAD, 0));
        gil.add(new VarInsnNode(Opcodes.ALOAD, 1));
        gil.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/ClassLoader", "getResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", false));
        gil.add(new InsnNode(Opcodes.ARETURN));
        cn.methods.add(gr);

        return cn;
    }

    private static ClassNode buildStubClass(
            String stubClass,
            String loaderClass,
            String mixMethod,
            String vaultPath,
            String keySalt,
            int seedA,
            int seedB,
            int mixMult,
            int mixAdd,
            int mixRounds,
            String realMainBinaryName,
            boolean antiDecomp) {

        ClassNode cn = new ClassNode();
        cn.version = Opcodes.V17;
        cn.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL;
        cn.name = stubClass;
        cn.superName = "java/lang/Object";

        // Pure int -> int key-mixing method (automatically virtualized by VmProtectionPass!)
        MethodNode mix = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, mixMethod, "(II)I", null, null);
        InsnList mil = mix.instructions;
        LabelNode mLoop = new LabelNode();
        LabelNode mDone = new LabelNode();
        // local 0 = a, local 1 = b, local 2 = acc = a ^ b, local 3 = i = 0
        mil.add(new VarInsnNode(Opcodes.ILOAD, 0));
        mil.add(new VarInsnNode(Opcodes.ILOAD, 1));
        mil.add(new InsnNode(Opcodes.IXOR));
        mil.add(new VarInsnNode(Opcodes.ISTORE, 2));
        mil.add(new InsnNode(Opcodes.ICONST_0));
        mil.add(new VarInsnNode(Opcodes.ISTORE, 3));
        mil.add(mLoop);
        mil.add(new VarInsnNode(Opcodes.ILOAD, 3));
        mil.add(BytecodeUtil.pushInt(mixRounds));
        mil.add(new JumpInsnNode(Opcodes.IF_ICMPGE, mDone));
        mil.add(new VarInsnNode(Opcodes.ILOAD, 2));
        mil.add(BytecodeUtil.pushInt(mixMult));
        mil.add(new InsnNode(Opcodes.IMUL));
        mil.add(BytecodeUtil.pushInt(mixAdd));
        mil.add(new InsnNode(Opcodes.IADD));
        mil.add(new VarInsnNode(Opcodes.ISTORE, 2));
        mil.add(new VarInsnNode(Opcodes.ILOAD, 2));
        mil.add(new VarInsnNode(Opcodes.ILOAD, 2));
        mil.add(BytecodeUtil.pushInt(11));
        mil.add(new InsnNode(Opcodes.IUSHR));
        mil.add(new VarInsnNode(Opcodes.ILOAD, 3));
        mil.add(BytecodeUtil.pushInt(31));
        mil.add(new InsnNode(Opcodes.IMUL));
        mil.add(new VarInsnNode(Opcodes.ILOAD, 1));
        mil.add(new InsnNode(Opcodes.IADD));
        mil.add(new InsnNode(Opcodes.IXOR));
        mil.add(new InsnNode(Opcodes.IXOR));
        mil.add(new VarInsnNode(Opcodes.ISTORE, 2));
        mil.add(new IincInsnNode(3, 1));
        mil.add(new JumpInsnNode(Opcodes.GOTO, mLoop));
        mil.add(mDone);
        mil.add(new VarInsnNode(Opcodes.ILOAD, 2));
        mil.add(new InsnNode(Opcodes.IRETURN));
        cn.methods.add(mix);

        // Main bootstrap method. No try-catch (flattening-friendly). Slot 18 is intentionally reused for two
        // different types in sequential, non-overlapping ranges (a String in the anti-debug block when
        // antiDecomp is on, later an int KDF-round counter) — this is valid bytecode, but ControlFlowPass's
        // own local-slot-conflict check (ASTORE vs ISTORE on the same slot) will correctly skip flattening
        // this method rather than mis-handle it; that's expected, not a bug.
        MethodNode main = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main",
                "([Ljava/lang/String;)V", null, new String[]{"java/lang/Throwable"});
        InsnList il = main.instructions;

        // Anti-debug / anti-instrumentation guard (runs before anything is decrypted): if this JVM was started
        // with a debugger (JDWP) or an instrumentation/native agent attached — the usual way a protected app is
        // dumped at runtime — halt immediately, so the vault is never decrypted in an observed process. Uses only
        // java.management (bundled in the jlink JRE and standard on any SE JVM). Gated on antiDecomp.
        if (antiDecomp) {
            // String j = String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()).toLowerCase();
            il.add(new LdcInsnNode(" "));
            il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/management/ManagementFactory", "getRuntimeMXBean", "()Ljava/lang/management/RuntimeMXBean;", false));
            il.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/lang/management/RuntimeMXBean", "getInputArguments", "()Ljava/util/List;", true));
            il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/String", "join", "(Ljava/lang/CharSequence;Ljava/lang/Iterable;)Ljava/lang/String;", false));
            il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "toLowerCase", "()Ljava/lang/String;", false));
            il.add(new VarInsnNode(Opcodes.ASTORE, 18));
            for (String needle : new String[]{"jdwp", "-agentlib", "-agentpath", "-javaagent", "-xdebug", "-xrunjdwp"}) {
                LabelNode skip = new LabelNode();
                il.add(new VarInsnNode(Opcodes.ALOAD, 18));
                il.add(new LdcInsnNode(needle));
                il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "contains", "(Ljava/lang/CharSequence;)Z", false));
                il.add(new JumpInsnNode(Opcodes.IFEQ, skip));
                il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Runtime", "getRuntime", "()Ljava/lang/Runtime;", false));
                il.add(new InsnNode(Opcodes.ICONST_0));
                il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Runtime", "halt", "(I)V", false));
                il.add(skip);
            }
        }

        // Locals:
        // 0 = String[] args
        // 1 = InputStream is
        // 2 = byte[] blob
        // 3 = int mixOut
        // 4 = int st / streamIdx
        // 5 = int k (stream loop idx)
        // 6 = MessageDigest md
        // 7 = byte[] key
        // 8 = Cipher cipher
        // 9 = byte[] plain
        // 10 = DataInputStream dis
        // 11 = HashMap map
        // 12 = int count
        // 13 = int i
        // 14 = String entryName
        // 15 = byte[] entryBytes
        // 16 = ClassLoader loader
        // 17 = Class<?> mainCls

        LabelNode missing = new LabelNode();
        LabelNode maskLoop = new LabelNode();
        LabelNode maskDone = new LabelNode();
        LabelNode readLoop = new LabelNode();
        LabelNode readDone = new LabelNode();

        il.add(new LdcInsnNode(Type.getObjectType(stubClass)));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false));
        il.add(new LdcInsnNode(vaultPath));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "getResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new JumpInsnNode(Opcodes.IFNULL, missing));

        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/InputStream", "readAllBytes", "()[B", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 2));
        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/InputStream", "close", "()V", false));

        // mixOut = mixMethod(seedA, seedB) -> 3
        il.add(BytecodeUtil.pushInt(seedA));
        il.add(BytecodeUtil.pushInt(seedB));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, stubClass, mixMethod, "(II)I", false));
        il.add(new VarInsnNode(Opcodes.ISTORE, 3));

        // Unmask outer stream XOR layer on blob[]
        il.add(new VarInsnNode(Opcodes.ILOAD, 3));
        il.add(new VarInsnNode(Opcodes.ISTORE, 4)); // st
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 5)); // k
        il.add(maskLoop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new InsnNode(Opcodes.ARRAYLENGTH));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, maskDone));
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(BytecodeUtil.pushInt(1664525));
        il.add(new InsnNode(Opcodes.IMUL));
        il.add(BytecodeUtil.pushInt(1013904223));
        il.add(new InsnNode(Opcodes.IADD));
        il.add(new VarInsnNode(Opcodes.ISTORE, 4));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new InsnNode(Opcodes.BALOAD));
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(BytecodeUtil.pushInt(16));
        il.add(new InsnNode(Opcodes.IUSHR));
        il.add(BytecodeUtil.pushInt(0xFF));
        il.add(new InsnNode(Opcodes.IAND));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new InsnNode(Opcodes.I2B));
        il.add(new InsnNode(Opcodes.BASTORE));
        il.add(new IincInsnNode(5, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, maskLoop));
        il.add(maskDone);

        // md = MessageDigest.getInstance("SHA-256") -> 6
        il.add(new LdcInsnNode("SHA-256"));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/security/MessageDigest", "getInstance", "(Ljava/lang/String;)Ljava/security/MessageDigest;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 6));

        // md.update(stubName); md.update(':'); md.update(loaderName); md.update(':'); md.update(keySalt); md.update(mixOut bytes)
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new LdcInsnNode(Type.getObjectType(stubClass)));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;", false));
        il.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;"));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "getBytes", "(Ljava/nio/charset/Charset;)[B", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "([B)V", false));

        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(BytecodeUtil.pushInt(':'));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "(B)V", false));

        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new LdcInsnNode(Type.getObjectType(loaderClass)));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;", false));
        il.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;"));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "getBytes", "(Ljava/nio/charset/Charset;)[B", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "([B)V", false));

        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(BytecodeUtil.pushInt(':'));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "(B)V", false));

        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new LdcInsnNode(keySalt));
        il.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;"));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "getBytes", "(Ljava/nio/charset/Charset;)[B", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "([B)V", false));

        for (int shift : new int[]{24, 16, 8, 0}) {
            il.add(new VarInsnNode(Opcodes.ALOAD, 6));
            il.add(new VarInsnNode(Opcodes.ILOAD, 3));
            if (shift > 0) {
                il.add(BytecodeUtil.pushInt(shift));
                il.add(new InsnNode(Opcodes.IUSHR));
            }
            il.add(new InsnNode(Opcodes.I2B));
            il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "(B)V", false));
        }

        // key = md.digest() -> 7
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "digest", "()[B", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 7));

        // key stretching: for (i18 = 0; i18 < KDF_ROUNDS; i18++) { md.reset(); md.update(key); key = md.digest(); }
        LabelNode kdfLoop = new LabelNode();
        LabelNode kdfDone = new LabelNode();
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 18));
        il.add(kdfLoop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 18));
        il.add(BytecodeUtil.pushInt(KDF_ROUNDS));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, kdfDone));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "reset", "()V", false));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ALOAD, 7));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "([B)V", false));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "digest", "()[B", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 7));
        il.add(new IincInsnNode(18, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, kdfLoop));
        il.add(kdfDone);

        // cipher = Cipher.getInstance("AES/GCM/NoPadding") -> 8
        il.add(new LdcInsnNode("AES/GCM/NoPadding"));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "javax/crypto/Cipher", "getInstance", "(Ljava/lang/String;)Ljavax/crypto/Cipher;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 8));

        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new InsnNode(Opcodes.ICONST_2));
        il.add(new TypeInsnNode(Opcodes.NEW, "javax/crypto/spec/SecretKeySpec"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 7));
        il.add(new LdcInsnNode("AES"));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "javax/crypto/spec/SecretKeySpec", "<init>", "([BLjava/lang/String;)V", false));
        il.add(new TypeInsnNode(Opcodes.NEW, "javax/crypto/spec/GCMParameterSpec"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(BytecodeUtil.pushInt(128));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(BytecodeUtil.pushInt(12));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "javax/crypto/spec/GCMParameterSpec", "<init>", "(I[BII)V", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "javax/crypto/Cipher", "init",
                "(ILjava/security/Key;Ljava/security/spec/AlgorithmParameterSpec;)V", false));

        // cipher.updateAAD(aad) — binds decryption to this exact stub/loader pair, must match pack()'s aad
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new LdcInsnNode(stubClass.replace('/', '.') + ":" + loaderClass.replace('/', '.')));
        il.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;"));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "getBytes", "(Ljava/nio/charset/Charset;)[B", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "javax/crypto/Cipher", "updateAAD", "([B)V", false));

        // plain = cipher.doFinal(blob, 12, blob.length - 12) -> 9
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(BytecodeUtil.pushInt(12));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new InsnNode(Opcodes.ARRAYLENGTH));
        il.add(BytecodeUtil.pushInt(12));
        il.add(new InsnNode(Opcodes.ISUB));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "javax/crypto/Cipher", "doFinal", "([BII)[B", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 9));

        // dis -> 10
        il.add(new TypeInsnNode(Opcodes.NEW, "java/io/DataInputStream"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new TypeInsnNode(Opcodes.NEW, "java/util/zip/GZIPInputStream"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new TypeInsnNode(Opcodes.NEW, "java/io/ByteArrayInputStream"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 9));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/io/ByteArrayInputStream", "<init>", "([B)V", false));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/zip/GZIPInputStream", "<init>", "(Ljava/io/InputStream;)V", false));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/io/DataInputStream", "<init>", "(Ljava/io/InputStream;)V", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 10));

        // map -> 11
        il.add(new TypeInsnNode(Opcodes.NEW, "java/util/HashMap"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 11));

        // count -> 12, i -> 13
        il.add(new VarInsnNode(Opcodes.ALOAD, 10));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/DataInputStream", "readInt", "()I", false));
        il.add(new VarInsnNode(Opcodes.ISTORE, 12));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 13));

        il.add(readLoop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 13));
        il.add(new VarInsnNode(Opcodes.ILOAD, 12));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, readDone));

        il.add(new VarInsnNode(Opcodes.ALOAD, 10));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/DataInputStream", "readUTF", "()Ljava/lang/String;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 14));
        il.add(new VarInsnNode(Opcodes.ALOAD, 10));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/DataInputStream", "readInt", "()I", false));
        il.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_BYTE));
        il.add(new VarInsnNode(Opcodes.ASTORE, 15));
        il.add(new VarInsnNode(Opcodes.ALOAD, 10));
        il.add(new VarInsnNode(Opcodes.ALOAD, 15));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/DataInputStream", "readFully", "([B)V", false));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new VarInsnNode(Opcodes.ALOAD, 14));
        il.add(new VarInsnNode(Opcodes.ALOAD, 15));
        il.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
        il.add(new InsnNode(Opcodes.POP));

        il.add(new IincInsnNode(13, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, readLoop));

        il.add(readDone);
        il.add(new VarInsnNode(Opcodes.ALOAD, 10));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/DataInputStream", "close", "()V", false));

        // loader -> 16
        il.add(new TypeInsnNode(Opcodes.NEW, loaderClass));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new LdcInsnNode(Type.getObjectType(stubClass)));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, loaderClass, "<init>", "(Ljava/util/Map;Ljava/lang/ClassLoader;)V", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 16));

        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", false));
        il.add(new VarInsnNode(Opcodes.ALOAD, 16));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "setContextClassLoader", "(Ljava/lang/ClassLoader;)V", false));

        // mainCls -> 17
        il.add(new VarInsnNode(Opcodes.ALOAD, 16));
        il.add(new LdcInsnNode(realMainBinaryName));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 17));

        il.add(new VarInsnNode(Opcodes.ALOAD, 17));
        il.add(new LdcInsnNode("main"));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Class"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new LdcInsnNode(Type.getType("[Ljava/lang/String;")));
        il.add(new InsnNode(Opcodes.AASTORE));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false));
        il.add(new InsnNode(Opcodes.ACONST_NULL));
        il.add(new InsnNode(Opcodes.ICONST_1));
        il.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new InsnNode(Opcodes.AASTORE));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false));
        il.add(new InsnNode(Opcodes.POP));
        il.add(new InsnNode(Opcodes.RETURN));

        il.add(missing);
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/SecurityException"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/SecurityException", "<init>", "()V", false));
        il.add(new InsnNode(Opcodes.ATHROW));

        cn.methods.add(main);
        return cn;
    }
}
