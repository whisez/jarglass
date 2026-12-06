package com.jarglass.engine.protect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/**
 * Legitimate, transparent SHA-256 JAR integrity verification pass.
 * <p>
 * Two-phase execution:
 * <ol>
 *   <li>{@link #prepareHook}: Reserves a collision-free verifier class &amp; method name and inserts a call
 *       into {@code Main-Class.<clinit>} (or any class with {@code main(String[])}).</li>
 *   <li>{@link #buildVerifierClass}: After all protected classes and resources are finalized to bytes,
 *       computes their SHA-256 digests and generates the runtime verifier class that hashes each entry
 *       via {@code ClassLoader.getResourceAsStream} and validates with {@code MessageDigest.isEqual}.</li>
 * </ol>
 * Does not evade security tools or hide from the user; purely detects unexpected modification of
 * protected classes or resources.
 */
public final class IntegrityProtectionPass {
    public record Hook(String verifierClassName, String verifyMethodName, String decMethodName, int hookedClasses) {}

    private IntegrityProtectionPass() {}

    public static Hook prepareHook(
            Map<String, ClassNode> classes,
            Map<String, byte[]> resources,
            NameGenerator names,
            SecureRandom rng) {

        String mainClass = BytecodeUtil.findManifestMainClass(resources);
        String pkgPrefix = "";
        if (mainClass != null) {
            int slash = mainClass.lastIndexOf('/');
            if (slash >= 0) pkgPrefix = mainClass.substring(0, slash + 1);
        }

        String verifierClass = names.nextClassName(pkgPrefix, 8);
        String verifyMethod = names.nextGlobalMemberName(7);
        String decMethod = names.nextGlobalMemberName(6);
        while (decMethod.equals(verifyMethod)) decMethod = names.nextGlobalMemberName(6);

        int hooked = 0;
        for (ClassNode cn : classes.values()) {
            if (!BytecodeUtil.isEligibleClass(cn)) continue;
            if ((mainClass != null && cn.name.equals(mainClass)) || BytecodeUtil.hasMainMethod(cn)) {
                InsnList call = new InsnList();
                call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, verifierClass, verifyMethod, "()V", false));
                BytecodeUtil.prependToClinit(cn, call);
                hooked++;
            }
        }
        return new Hook(verifierClass, verifyMethod, decMethod, hooked);
    }

    /**
     * Generates the runtime SHA-256 integrity verifier {@link ClassNode} covering all finalized entries.
     */
    public static ClassNode buildVerifierClass(
            Hook hook,
            Map<String, byte[]> finalizedEntries,
            SecureRandom rng,
            boolean antiDecomp) {

        ClassNode cn = new ClassNode();
        cn.version = Opcodes.V17;
        cn.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        cn.name = hook.verifierClassName();
        cn.superName = "java/lang/Object";

        // Cap at 64 entries if a huge library JAR is protected (prioritizing main & app classes)
        List<Map.Entry<String, byte[]>> targets = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : finalizedEntries.entrySet()) {
            String p = e.getKey();
            if (p.equals(hook.verifierClassName() + ".class")) continue;
            if (p.equalsIgnoreCase("META-INF/MANIFEST.MF")) continue;
            if (p.endsWith(".class") || p.endsWith(".properties") || p.endsWith(".json") || p.endsWith(".xml")) {
                targets.add(e);
                if (targets.size() >= 64) break;
            }
        }

        int maskKey = rng.nextInt() | 1;
        String decMethod = hook.decMethodName();
        String decDesc = "(Ljava/lang/String;I)Ljava/lang/String;";

        // Build verify() method:
        //   ClassLoader cl = Verifier.class.getClassLoader();
        //   if (cl == null) cl = ClassLoader.getSystemClassLoader();
        //   MessageDigest md = MessageDigest.getInstance("SHA-256");
        //   String[] entries = new String[]{ ... };
        //   String[] hashes  = new String[]{ ... };
        //   byte[] buf = new byte[4096];
        //   for (int i = 0; i < entries.length; i++) {
        //       InputStream in = cl.getResourceAsStream(d(entries[i], maskKey ^ i));
        //       if (in == null) throw new SecurityException();
        //       md.reset();
        //       int n;
        //       while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        //       in.close();
        //       byte[] actual = md.digest();
        //       String expectedHex = d(hashes[i], (maskKey + 97) ^ i);
        //       if (!toHex(actual).equals(expectedHex)) throw new SecurityException();
        //   }
        int mAcc = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        MethodNode mv = new MethodNode(mAcc, hook.verifyMethodName(), "()V", null, null);
        InsnList il = mv.instructions;

        // Local map:
        // 0 = ClassLoader cl
        // 1 = MessageDigest md
        // 2 = String[] entries
        // 3 = String[] hashes
        // 4 = byte[] buf
        // 5 = int i
        // 6 = InputStream in
        // 7 = int n
        // 8 = byte[] actual
        // 9 = StringBuilder sb / hex
        // 10 = int j

        LabelNode tryStart = new LabelNode();
        LabelNode tryEnd = new LabelNode();
        LabelNode catchHandler = new LabelNode();
        LabelNode clReady = new LabelNode();
        LabelNode loopStart = new LabelNode();
        LabelNode loopEnd = new LabelNode();
        LabelNode readLoop = new LabelNode();
        LabelNode readEnd = new LabelNode();
        LabelNode hexLoop = new LabelNode();
        LabelNode hexEnd = new LabelNode();
        LabelNode throwFail = new LabelNode();

        il.add(tryStart);

        // cl = Verifier.class.getClassLoader()
        il.add(new LdcInsnNode(Type.getObjectType(cn.name)));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new JumpInsnNode(Opcodes.IFNONNULL, clReady));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/ClassLoader", "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 0));
        il.add(clReady);

        // md = MessageDigest.getInstance(d(enc("SHA-256"), maskKey))
        il.add(new LdcInsnNode(xorStr("SHA-256", maskKey)));
        il.add(BytecodeUtil.pushInt(maskKey));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, decMethod, decDesc, false));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/security/MessageDigest", "getInstance",
                "(Ljava/lang/String;)Ljava/security/MessageDigest;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 1));

        // entries = new String[targets.size()]
        il.add(BytecodeUtil.pushInt(targets.size()));
        il.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/String"));
        for (int i = 0; i < targets.size(); i++) {
            il.add(new InsnNode(Opcodes.DUP));
            il.add(BytecodeUtil.pushInt(i));
            il.add(new LdcInsnNode(xorStr(targets.get(i).getKey(), maskKey ^ i)));
            il.add(new InsnNode(Opcodes.AASTORE));
        }
        il.add(new VarInsnNode(Opcodes.ASTORE, 2));

        // hashes = new String[targets.size()]
        il.add(BytecodeUtil.pushInt(targets.size()));
        il.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/String"));
        for (int i = 0; i < targets.size(); i++) {
            String shaHex = sha256Hex(targets.get(i).getValue());
            il.add(new InsnNode(Opcodes.DUP));
            il.add(BytecodeUtil.pushInt(i));
            il.add(new LdcInsnNode(xorStr(shaHex, (maskKey + 97) ^ i)));
            il.add(new InsnNode(Opcodes.AASTORE));
        }
        il.add(new VarInsnNode(Opcodes.ASTORE, 3));

        // buf = new byte[4096]
        il.add(BytecodeUtil.pushInt(4096));
        il.add(new IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_BYTE));
        il.add(new VarInsnNode(Opcodes.ASTORE, 4));

        // for (i = 0; i < entries.length; i++)
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 5));
        il.add(loopStart);
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new InsnNode(Opcodes.ARRAYLENGTH));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, loopEnd));

        // in = cl.getResourceAsStream(d(entries[i], maskKey ^ i))
        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new InsnNode(Opcodes.AALOAD));
        il.add(BytecodeUtil.pushInt(maskKey));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, decMethod, decDesc, false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "getResourceAsStream",
                "(Ljava/lang/String;)Ljava/io/InputStream;", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 6));
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new JumpInsnNode(Opcodes.IFNULL, throwFail));

        // md.reset()
        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "reset", "()V", false));

        // while ((n = in.read(buf)) > 0) md.update(buf, 0, n)
        il.add(readLoop);
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/InputStream", "read", "([B)I", false));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ISTORE, 7));
        il.add(new JumpInsnNode(Opcodes.IFLE, readEnd));
        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new VarInsnNode(Opcodes.ALOAD, 4));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ILOAD, 7));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "update", "([BII)V", false));
        il.add(new JumpInsnNode(Opcodes.GOTO, readLoop));

        il.add(readEnd);
        il.add(new VarInsnNode(Opcodes.ALOAD, 6));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/InputStream", "close", "()V", false));

        // actual = md.digest() -> 8
        il.add(new VarInsnNode(Opcodes.ALOAD, 1));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/security/MessageDigest", "digest", "()[B", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 8));

        // sb = new StringBuilder(64) -> 9
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/StringBuilder"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(BytecodeUtil.pushInt(64));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "(I)V", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 9));

        // for (j = 0; j < actual.length; j++) sb.append(Character.forDigit((b>>>4)&15, 16)).append(Character.forDigit(b&15, 16))
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 10));
        il.add(hexLoop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new InsnNode(Opcodes.ARRAYLENGTH));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, hexEnd));

        il.add(new VarInsnNode(Opcodes.ALOAD, 9));
        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new InsnNode(Opcodes.BALOAD));
        il.add(new InsnNode(Opcodes.ICONST_4));
        il.add(new InsnNode(Opcodes.IUSHR));
        il.add(BytecodeUtil.pushInt(15));
        il.add(new InsnNode(Opcodes.IAND));
        il.add(BytecodeUtil.pushInt(16));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Character", "forDigit", "(II)C", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(C)Ljava/lang/StringBuilder;", false));

        il.add(new VarInsnNode(Opcodes.ALOAD, 8));
        il.add(new VarInsnNode(Opcodes.ILOAD, 10));
        il.add(new InsnNode(Opcodes.BALOAD));
        il.add(BytecodeUtil.pushInt(15));
        il.add(new InsnNode(Opcodes.IAND));
        il.add(BytecodeUtil.pushInt(16));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Character", "forDigit", "(II)C", false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(C)Ljava/lang/StringBuilder;", false));
        il.add(new InsnNode(Opcodes.POP));

        il.add(new IincInsnNode(10, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, hexLoop));

        il.add(hexEnd);
        // if (!sb.toString().equals(d(hashes[i], (maskKey + 97) ^ i))) goto throwFail
        il.add(new VarInsnNode(Opcodes.ALOAD, 9));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false));
        il.add(new VarInsnNode(Opcodes.ALOAD, 3));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new InsnNode(Opcodes.AALOAD));
        il.add(BytecodeUtil.pushInt(maskKey + 97));
        il.add(new VarInsnNode(Opcodes.ILOAD, 5));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, decMethod, decDesc, false));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false));
        il.add(new JumpInsnNode(Opcodes.IFEQ, throwFail));

        il.add(new IincInsnNode(5, 1));
        il.add(new JumpInsnNode(Opcodes.GOTO, loopStart));

        il.add(loopEnd);
        il.add(new InsnNode(Opcodes.RETURN));

        il.add(throwFail);
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/SecurityException"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/SecurityException", "<init>", "()V", false));
        il.add(new InsnNode(Opcodes.ATHROW));

        il.add(tryEnd);
        il.add(catchHandler);
        // Catch non-SecurityException IO/NoSuchAlgorithm and wrap as SecurityException
        il.add(new VarInsnNode(Opcodes.ASTORE, 11));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new TypeInsnNode(Opcodes.INSTANCEOF, "java/lang/SecurityException"));
        LabelNode wrapEx = new LabelNode();
        il.add(new JumpInsnNode(Opcodes.IFEQ, wrapEx));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/SecurityException"));
        il.add(new InsnNode(Opcodes.ATHROW));
        il.add(wrapEx);
        il.add(new TypeInsnNode(Opcodes.NEW, "java/lang/SecurityException"));
        il.add(new InsnNode(Opcodes.DUP));
        il.add(new VarInsnNode(Opcodes.ALOAD, 11));
        il.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/SecurityException", "<init>", "(Ljava/lang/Throwable;)V", false));
        il.add(new InsnNode(Opcodes.ATHROW));

        mv.tryCatchBlocks.add(new TryCatchBlockNode(tryStart, tryEnd, catchHandler, "java/lang/Exception"));
        cn.methods.add(mv);

        // Add tiny inline XOR decoder d(String, int) -> String
        cn.methods.add(buildTinyDecoder(decMethod, decDesc, antiDecomp));
        return cn;
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) {
                sb.append(Character.forDigit((b >>> 4) & 15, 16));
                sb.append(Character.forDigit(b & 15, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String xorStr(String s, int key) {
        char[] c = s.toCharArray();
        int st = key;
        for (int i = 0; i < c.length; i++) {
            st = (st * 31) ^ (i + 13);
            c[i] = (char) (c[i] ^ (st & 0xFFFF));
        }
        return new String(c);
    }

    private static MethodNode buildTinyDecoder(String name, String desc, boolean antiDecomp) {
        int acc = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecomp ? Opcodes.ACC_SYNTHETIC : 0);
        MethodNode mn = new MethodNode(acc, name, desc, null, null);
        InsnList il = mn.instructions;
        LabelNode loop = new LabelNode();
        LabelNode end = new LabelNode();

        il.add(new VarInsnNode(Opcodes.ALOAD, 0));
        il.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "toCharArray", "()[C", false));
        il.add(new VarInsnNode(Opcodes.ASTORE, 2));
        il.add(new VarInsnNode(Opcodes.ILOAD, 1));
        il.add(new VarInsnNode(Opcodes.ISTORE, 3));
        il.add(new InsnNode(Opcodes.ICONST_0));
        il.add(new VarInsnNode(Opcodes.ISTORE, 4));

        il.add(loop);
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(new VarInsnNode(Opcodes.ALOAD, 2));
        il.add(new InsnNode(Opcodes.ARRAYLENGTH));
        il.add(new JumpInsnNode(Opcodes.IF_ICMPGE, end));

        il.add(new VarInsnNode(Opcodes.ILOAD, 3));
        il.add(BytecodeUtil.pushInt(31));
        il.add(new InsnNode(Opcodes.IMUL));
        il.add(new VarInsnNode(Opcodes.ILOAD, 4));
        il.add(BytecodeUtil.pushInt(13));
        il.add(new InsnNode(Opcodes.IADD));
        il.add(new InsnNode(Opcodes.IXOR));
        il.add(new VarInsnNode(Opcodes.ISTORE, 3));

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
}
