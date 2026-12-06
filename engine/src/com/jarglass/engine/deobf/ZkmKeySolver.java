package com.jarglass.engine.deobf;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

/**
 * Stage 1: ZKM 19–22+ Stateful Central Key Table Solver (Topological Fixed-Point).
 * <p>
 * Auto-detects the ZKM key provider class (e.g. {@code z}), key interface ({@code g}),
 * and stateful {@code ConcurrentHashMap} holder ({@code o}) purely from bytecode, then
 * solves every class key in topological order without corrupting the global permutation table.
 */
public final class ZkmKeySolver {
    private ZkmKeySolver() {}

    public static final class KeyProviderInfo {
        public final String providerOwner;     // e.g. org/rusherhack/client/impl/z
        public final String providerMethod;    // e.g. a  (JJLjava/lang/Object;)L<iface>;
        public final String providerKeyFactory;// e.g. d  (J)L<iface>;
        public final String ifaceOwner;        // e.g. org/rusherhack/client/impl/g
        public final String ifaceMethod;       // e.g. a  (J)J
        public final String mapHolderOwner;    // e.g. org/rusherhack/client/impl/o
        public final String mapSingletonField; // e.g. a  L<mapHolder>;
        public final String mapField;          // e.g. b  Ljava/util/concurrent/ConcurrentHashMap;

        KeyProviderInfo(String providerOwner, String providerMethod, String providerKeyFactory,
                        String ifaceOwner, String ifaceMethod,
                        String mapHolderOwner, String mapSingletonField, String mapField) {
            this.providerOwner = providerOwner;
            this.providerMethod = providerMethod;
            this.providerKeyFactory = providerKeyFactory;
            this.ifaceOwner = ifaceOwner;
            this.ifaceMethod = ifaceMethod;
            this.mapHolderOwner = mapHolderOwner;
            this.mapSingletonField = mapSingletonField;
            this.mapField = mapField;
        }
    }

    public static final class Result {
        public KeyProviderInfo provider;
        public final Map<String, Long> classKeys = new LinkedHashMap<>();
        public int total;
        public int solved;
        public int remaining;
        public int rounds;
    }

    private record KeyEntry(String className, long l1, long l2, long l3) {}

    /**
     * Auto-detects the ZKM central key provider and solves all class keys via a topological fixed-point loop.
     */
    public static Result solve(Map<String, ClassNode> allClasses, Map<String, byte[]> rawEntries) {
        Result res = new Result();
        KeyProviderInfo info = detectKeyProvider(allClasses);
        if (info == null) {
            return res;
        }
        res.provider = info;

        // Collect all (className, l1, l2, l3) quadruples from <clinit>
        List<KeyEntry> pending = new ArrayList<>();
        for (ClassNode cn : allClasses.values()) {
            MethodNode clinit = AsmUtils.findMethod(cn, "<clinit>", "()V");
            if (clinit == null) continue;
            for (AbstractInsnNode insn : clinit.instructions) {
                if (insn instanceof MethodInsnNode mi
                        && mi.getOpcode() == Opcodes.INVOKESTATIC
                        && mi.owner.equals(info.providerOwner)
                        && mi.name.equals(info.providerMethod)) {
                    Long l1 = null, l2 = null, l3 = null;
                    AbstractInsnNode p = insn.getPrevious();
                    for (int b = 0; p != null && b < 16; p = p.getPrevious(), b++) {
                        if (p instanceof LdcInsnNode ldc && ldc.cst instanceof Long lv) {
                            if (l2 == null) l2 = lv;
                            else {
                                l1 = lv;
                                break;
                            }
                        }
                    }
                    AbstractInsnNode n = insn.getNext();
                    for (int f = 0; n != null && f < 8; n = n.getNext(), f++) {
                        if (n instanceof LdcInsnNode ldc && ldc.cst instanceof Long lv) l3 = lv;
                        if (n instanceof MethodInsnNode mi2
                                && mi2.owner.equals(info.ifaceOwner)
                                && mi2.name.equals(info.ifaceMethod)) {
                            break;
                        }
                    }
                    if (l1 != null && l2 != null && l3 != null) {
                        pending.add(new KeyEntry(cn.name, l1, l2, l3));
                    }
                    break;
                }
            }
        }

        res.total = pending.size();
        if (pending.isEmpty()) {
            return res;
        }

        // Safety gate: unlike ZkmTransformer's Shadow mechanism (which copies hand-picked method
        // bodies into a fresh synthetic class), this loads and runs the ORIGINAL class wholesale —
        // including its real <clinit>, which the JVM runs unconditionally the moment any of its
        // static methods is invoked below. detectKeyProvider() above only confirms a loose bytecode
        // SHAPE (a specific descriptor pattern + call sequence, picked by frequency); it says nothing
        // about what the class's <clinit> or the matched methods actually DO. A hostile jar crafted
        // with a single class matching this shape — nothing else in the jar needs to — would have
        // its <clinit> and every reflectively-invoked method run for real the moment someone tries to
        // decompile it. Reject the whole attempt, leaving every class key unsolved (the caller already
        // handles that gracefully), unless every one of those method bodies — and the <clinit> of each
        // involved class — references nothing outside the tiny API surface this mechanism legitimately
        // needs (itself, the key interface, the map holder, and safe JDK crypto/collection classes).
        Set<String> trustedOwners = new HashSet<>(List.of(info.providerOwner, info.ifaceOwner));
        if (info.mapHolderOwner != null) trustedOwners.add(info.mapHolderOwner);

        ClassNode providerCn = allClasses.get(info.providerOwner);
        ClassNode mapHolderCn = info.mapHolderOwner != null ? allClasses.get(info.mapHolderOwner) : null;
        if (providerCn == null || !isClassBodySafe(providerCn, trustedOwners)
                || (mapHolderCn != null && !isClassBodySafe(mapHolderCn, trustedOwners))) {
            return res;
        }

        try {
            AsmUtils.MapClassLoader cl = new AsmUtils.MapClassLoader(rawEntries, ZkmKeySolver.class.getClassLoader());
            Class<?> providerClass = cl.loadClass(info.providerOwner.replace('/', '.'));
            Method getKeyMethod = providerClass.getDeclaredMethod(info.providerMethod, long.class, long.class, Object.class);
            getKeyMethod.setAccessible(true);

            Method keyFactory = info.providerKeyFactory != null
                    ? providerClass.getDeclaredMethod(info.providerKeyFactory, long.class)
                    : null;
            if (keyFactory != null) keyFactory.setAccessible(true);

            Map<?, ?> stateMap = null;
            if (info.mapHolderOwner != null && info.mapSingletonField != null && info.mapField != null) {
                Class<?> mapHolderClass = cl.loadClass(info.mapHolderOwner.replace('/', '.'));
                Field singletonField = mapHolderClass.getDeclaredField(info.mapSingletonField);
                singletonField.setAccessible(true);
                Object holderInst = singletonField.get(null);
                Field mapField = mapHolderClass.getDeclaredField(info.mapField);
                mapField.setAccessible(true);
                stateMap = (Map<?, ?>) mapField.get(holderInst);
            }

            if (keyFactory != null && stateMap != null) {
                // Side-effect-free topological fixed-point loop
                int round = 0;
                while (!pending.isEmpty()) {
                    round++;
                    int unlocked = 0;
                    Iterator<KeyEntry> it = pending.iterator();
                    while (it.hasNext()) {
                        KeyEntry ke = it.next();
                        Object probeKey = keyFactory.invoke(null, ke.l1);
                        if (stateMap.get(probeKey) != null) {
                            Object keyObj = getKeyMethod.invoke(null, ke.l1, ke.l2, null);
                            Method evalMethod = keyObj.getClass().getMethod(info.ifaceMethod, long.class);
                            long key = (Long) evalMethod.invoke(keyObj, ke.l3);
                            res.classKeys.put(ke.className, key);
                            it.remove();
                            unlocked++;
                        }
                    }
                    if (unlocked == 0) break;
                }
                res.rounds = round;
            } else {
                // Fallback if non-stateful variant (no mapHolder found)
                res.rounds = 1;
                Iterator<KeyEntry> it = pending.iterator();
                while (it.hasNext()) {
                    KeyEntry ke = it.next();
                    Object keyObj = getKeyMethod.invoke(null, ke.l1, ke.l2, null);
                    Method evalMethod = keyObj.getClass().getMethod(info.ifaceMethod, long.class);
                    long key = (Long) evalMethod.invoke(keyObj, ke.l3);
                    res.classKeys.put(ke.className, key);
                    it.remove();
                }
            }
        } catch (Throwable ignored) {
            // Leave remaining entries unsolved; caller reports metrics accurately
        }

        res.solved = res.classKeys.size();
        res.remaining = pending.size();
        return res;
    }

    private static KeyProviderInfo detectKeyProvider(Map<String, ClassNode> allClasses) {
        // Count candidate (providerOwner, providerMethod, ifaceOwner, ifaceMethod) patterns across all <clinit>
        Map<String, Integer> counts = new HashMap<>();
        Map<String, String[]> parts = new HashMap<>();

        for (ClassNode cn : allClasses.values()) {
            MethodNode clinit = AsmUtils.findMethod(cn, "<clinit>", "()V");
            if (clinit == null) continue;
            for (AbstractInsnNode insn : clinit.instructions) {
                if (!(insn instanceof MethodInsnNode mi) || mi.getOpcode() != Opcodes.INVOKESTATIC) continue;
                if (!mi.desc.startsWith("(JJLjava/lang/Object;)L") || !mi.desc.endsWith(";")) continue;
                if (!allClasses.containsKey(mi.owner)) continue;
                String iface = mi.desc.substring("(JJLjava/lang/Object;)L".length(), mi.desc.length() - 1);
                if (!allClasses.containsKey(iface)) continue;

                // Confirm followed shortly by INVOKEINTERFACE iface.m(J)J
                AbstractInsnNode n = insn.getNext();
                for (int f = 0; n != null && f < 8; n = n.getNext(), f++) {
                    if (n instanceof MethodInsnNode mi2
                            && (mi2.getOpcode() == Opcodes.INVOKEINTERFACE || mi2.getOpcode() == Opcodes.INVOKEVIRTUAL)
                            && mi2.owner.equals(iface)
                            && mi2.desc.equals("(J)J")) {
                        String sig = mi.owner + "|" + mi.name + "|" + iface + "|" + mi2.name;
                        counts.merge(sig, 1, Integer::sum);
                        parts.putIfAbsent(sig, new String[]{mi.owner, mi.name, iface, mi2.name});
                        break;
                    }
                }
            }
        }

        if (counts.isEmpty()) return null;

        String bestSig = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                bestCount = e.getValue();
                bestSig = e.getKey();
            }
        }
        String[] p = parts.get(bestSig);
        String providerOwner = p[0];
        String providerMethod = p[1];
        String ifaceOwner = p[2];
        String ifaceMethod = p[3];

        // Inspect provider.providerMethod to locate keyFactory (J)L<iface>; and mapHolder (L<iface>;L<iface>;)L<iface>;
        String keyFactory = null;
        String mapHolderOwner = null;
        ClassNode providerCn = allClasses.get(providerOwner);
        if (providerCn != null) {
            String providerDesc = "(JJLjava/lang/Object;)L" + ifaceOwner + ";";
            MethodNode m = AsmUtils.findMethod(providerCn, providerMethod, providerDesc);
            if (m != null) {
                String factoryDesc = "(J)L" + ifaceOwner + ";";
                String mapCallDesc = "(L" + ifaceOwner + ";L" + ifaceOwner + ";)L" + ifaceOwner + ";";
                for (AbstractInsnNode insn : m.instructions) {
                    if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC) {
                        if (keyFactory == null && mi.owner.equals(providerOwner) && mi.desc.equals(factoryDesc)) {
                            keyFactory = mi.name;
                        } else if (mapHolderOwner == null && !mi.owner.equals(providerOwner)
                                && mi.desc.equals(mapCallDesc) && allClasses.containsKey(mi.owner)) {
                            mapHolderOwner = mi.owner;
                        }
                    }
                }
            }
        }

        // Locate singleton field and ConcurrentHashMap/Map field on mapHolderOwner
        String singletonField = null;
        String mapField = null;
        if (mapHolderOwner != null) {
            ClassNode holderCn = allClasses.get(mapHolderOwner);
            if (holderCn != null) {
                String selfDesc = "L" + mapHolderOwner + ";";
                for (FieldNode fn : holderCn.fields) {
                    boolean isStatic = (fn.access & Opcodes.ACC_STATIC) != 0;
                    if (isStatic && singletonField == null && fn.desc.equals(selfDesc)) {
                        singletonField = fn.name;
                    } else if (!isStatic && mapField == null
                            && (fn.desc.equals("Ljava/util/concurrent/ConcurrentHashMap;") || fn.desc.equals("Ljava/util/Map;"))) {
                        mapField = fn.name;
                    }
                }
            }
        }

        return new KeyProviderInfo(providerOwner, providerMethod, keyFactory,
                ifaceOwner, ifaceMethod, mapHolderOwner, singletonField, mapField);
    }

    /** Every method (including {@code <clinit>}, which the JVM runs unconditionally on first real use) must be safe. */
    private static boolean isClassBodySafe(ClassNode cn, Set<String> trustedOwners) {
        for (MethodNode m : cn.methods) {
            if (!AsmUtils.isMethodBodySafeToExecute(m, trustedOwners)) return false;
        }
        return true;
    }
}
