package com.jarglass.engine.deobf;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import com.jarglass.engine.Sandbox;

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
    public static Result solve(Map<String, ClassNode> allClasses) {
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

        // The provider, its key objects and the shared table live inside the interpreter only.
        Sandbox box = new Sandbox(allClasses);
        String keyDesc = "(JJLjava/lang/Object;)L" + info.ifaceOwner + ";";
        Map<?, ?> stateMap = null;
        try {
            if (info.mapHolderOwner != null && info.mapSingletonField != null && info.mapField != null) {
                Object holder = box.staticField(info.mapHolderOwner, info.mapSingletonField);
                stateMap = Sandbox.instanceField(holder, info.mapField) instanceof Map<?, ?> m ? m : null;
            }
        } catch (Sandbox.Failed ignored) {
            // no table: every key is asked for once below
        }

        boolean stateful = info.providerKeyFactory != null && stateMap != null;
        boolean progress = true;
        while (!pending.isEmpty() && progress) {
            res.rounds++;
            progress = false;
            for (Iterator<KeyEntry> it = pending.iterator(); it.hasNext(); ) {
                KeyEntry ke = it.next();
                try {
                    if (stateful) {
                        // side-effect-free probe: asking for a key whose predecessor is missing would corrupt the table
                        Object probe = box.call(info.providerOwner, info.providerKeyFactory, "(J)L" + info.ifaceOwner + ";", new Object[]{ke.l1}, null, null);
                        if (stateMap.get(probe) == null) continue;
                    }
                    Object key = box.call(info.providerOwner, info.providerMethod, keyDesc, new Object[]{ke.l1, ke.l2, null}, null, null);
                    if (box.callVirtual(info.ifaceOwner, info.ifaceMethod, "(J)J", key, ke.l3) instanceof Long v) {
                        res.classKeys.put(ke.className, v);
                        it.remove();
                        progress = stateful;
                    }
                } catch (Sandbox.Failed | RuntimeException ignored) {
                    // stays unsolved; the caller reports it
                }
            }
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
}
