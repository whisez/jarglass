package com.jarglass.engine.protect;

import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Unified collision-free identifier generator shared by the Renamer and all injected
 * protection helpers (string pools, decryptors, key pools, BSMs, flow flags, integrity hooks).
 * <p>
 * Produces identifiers indistinguishable from renamed application members (no fixed prefixes).
 */
public final class NameGenerator {
    private static final char[] FIRST_CHARS = {'l', 'I', 'O', 'o'};
    private static final char[] REST_CHARS = {'l', 'I', '1', 'O', '0', 'o'};

    private final SecureRandom rng;
    private final Set<String> usedClassNames = new HashSet<>();
    private final Map<String, Set<String>> usedFieldsPerClass = new HashMap<>();
    private final Map<String, Set<String>> usedMethodsPerClass = new HashMap<>();

    public NameGenerator(SecureRandom rng) {
        this.rng = rng;
    }

    public void registerExistingClasses(Iterable<ClassNode> classes) {
        for (ClassNode cn : classes) {
            usedClassNames.add(cn.name);
            registerClassMembers(cn);
        }
    }

    /** Reserves class names that exist in the jar but aren't being run through the renamer. */
    public void registerClassName(String internalName) {
        usedClassNames.add(internalName);
    }

    public void registerClassMembers(ClassNode cn) {
        Set<String> fs = usedFieldsPerClass.computeIfAbsent(cn.name, k -> new HashSet<>());
        for (FieldNode fn : cn.fields) {
            fs.add(fn.name);
        }
        Set<String> ms = usedMethodsPerClass.computeIfAbsent(cn.name, k -> new HashSet<>());
        for (MethodNode mn : cn.methods) {
            ms.add(mn.name + mn.desc);
            ms.add(mn.name);
        }
    }

    public String nextClassName(String pkgPrefix, int length) {
        String candidate;
        int len = Math.max(6, length);
        int tries = 0;
        do {
            candidate = pkgPrefix + randomIdent(len + (tries / 16));
            tries++;
        } while (!usedClassNames.add(candidate));
        return candidate;
    }

    public String nextInnerClassName(String outerInternalName, int length) {
        String candidate;
        int len = Math.max(5, length);
        int tries = 0;
        do {
            candidate = outerInternalName + "$" + randomIdent(len + (tries / 16));
            tries++;
        } while (!usedClassNames.add(candidate));
        return candidate;
    }

    public String nextFieldName(ClassNode cn) {
        registerClassMembers(cn);
        Set<String> used = usedFieldsPerClass.computeIfAbsent(cn.name, k -> new HashSet<>());
        String name;
        int tries = 0;
        do {
            name = randomIdent(6 + rng.nextInt(3) + (tries / 16));
            tries++;
        } while (!used.add(name));
        return name;
    }

    public String nextMethodName(ClassNode cn, String desc) {
        registerClassMembers(cn);
        Set<String> used = usedMethodsPerClass.computeIfAbsent(cn.name, k -> new HashSet<>());
        String name;
        int tries = 0;
        do {
            name = randomIdent(6 + rng.nextInt(3) + (tries / 16));
            tries++;
        } while (used.contains(name) || used.contains(name + desc));
        used.add(name);
        used.add(name + desc);
        return name;
    }

    public String nextGlobalMemberName(int length) {
        return randomIdent(Math.max(5, length));
    }

    public String randomIdent(int len) {
        StringBuilder sb = new StringBuilder(len);
        sb.append(FIRST_CHARS[rng.nextInt(FIRST_CHARS.length)]);
        for (int i = 1; i < len; i++) {
            sb.append(REST_CHARS[rng.nextInt(REST_CHARS.length)]);
        }
        return sb.toString();
    }
}
