package com.jarglass.engine.deobf;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import java.util.*;

/**
 * 9-stage bytecode-level deobfuscation pipeline (ZKM 19–22+ + Allatori + CFG/Flow + Constant Folding + Unicode Renamer).
 * <p>
 * Always reads with {@link ClassReader#SKIP_FRAMES} and writes with {@link ClassWriter#COMPUTE_MAXS}
 * so external Minecraft / mod dependencies are never required on the classpath.
 */
public final class DeobfPipeline {
    private DeobfPipeline() {}

    public static final class Snapshot {
        public int classes;
        public int methods;
        public int fields;
        public int instructions;
        public int nonJdkIndy;
        public int tryCatchBlocks;
        public int unicodeClasses;
        public int unicodeMembers;

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("classes", classes);
            m.put("methods", methods);
            m.put("fields", fields);
            m.put("instructions", instructions);
            m.put("nonJdkIndy", nonJdkIndy);
            m.put("tryCatchBlocks", tryCatchBlocks);
            m.put("unicodeClasses", unicodeClasses);
            m.put("unicodeMembers", unicodeMembers);
            return m;
        }
    }

    public static final class Report {
        public Snapshot before;
        public Snapshot after;
        public int zkmKeysTotal;
        public int zkmKeysSolved;
        public int zkmKeysRemaining;
        public int zkmKeyRounds;

        public int zkmClassesProcessed;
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

        public int unicodeClassesRenamed;
        public int unicodeFieldsRenamed;
        public int unicodeMethodsRenamed;

        public final Map<String, String> classRenames = new LinkedHashMap<>();
        public final List<SecurityScanner.Finding> securityFindings = new ArrayList<>();

        public int totalIndyResolved() {
            return indyMemberResolved + indyIntResolved + indyLongResolved + indyStrResolved;
        }

        public double allatoriSuccessRate() {
            int total = allatoriDecrypted + allatoriFailed;
            return total == 0 ? 100.0 : (allatoriDecrypted * 100.0) / total;
        }

        public boolean hasActivity() {
            return zkmKeysTotal > 0 || zkmClassesProcessed > 0 || shadowLoaded > 0
                    || totalIndyResolved() > 0 || stage1StringsInlined > 0
                    || fakeTryCatchRemoved > 0 || allatoriDecryptorsLoaded > 0
                    || constantsFolded > 0 || deadClinitsRemoved > 0 || deadDesBlocksBypassed > 0
                    || unicodeClassesRenamed > 0 || unicodeFieldsRenamed > 0 || unicodeMethodsRenamed > 0;
        }

        public void mergeFrom(Report o) {
            if (o == null) return;
            if (o.before != null) {
                if (before == null) before = new Snapshot();
                before.classes += o.before.classes;
                before.methods += o.before.methods;
                before.fields += o.before.fields;
                before.instructions += o.before.instructions;
                before.nonJdkIndy += o.before.nonJdkIndy;
                before.tryCatchBlocks += o.before.tryCatchBlocks;
                before.unicodeClasses += o.before.unicodeClasses;
                before.unicodeMembers += o.before.unicodeMembers;
            }
            if (o.after != null) {
                if (after == null) after = new Snapshot();
                after.classes += o.after.classes;
                after.methods += o.after.methods;
                after.fields += o.after.fields;
                after.instructions += o.after.instructions;
                after.nonJdkIndy += o.after.nonJdkIndy;
                after.tryCatchBlocks += o.after.tryCatchBlocks;
                after.unicodeClasses += o.after.unicodeClasses;
                after.unicodeMembers += o.after.unicodeMembers;
            }
            zkmKeysTotal += o.zkmKeysTotal;
            zkmKeysSolved += o.zkmKeysSolved;
            zkmKeysRemaining += o.zkmKeysRemaining;
            zkmKeyRounds = Math.max(zkmKeyRounds, o.zkmKeyRounds);
            zkmClassesProcessed += o.zkmClassesProcessed;
            shadowLoaded += o.shadowLoaded;
            shadowFailed += o.shadowFailed;
            indyMemberResolved += o.indyMemberResolved;
            indyIntResolved += o.indyIntResolved;
            indyLongResolved += o.indyLongResolved;
            indyStrResolved += o.indyStrResolved;
            indyRemaining += o.indyRemaining;
            stage1StringsInlined += o.stage1StringsInlined;
            fakeTryCatchRemoved += o.fakeTryCatchRemoved;
            deadInsnsRemoved += o.deadInsnsRemoved;
            zkmMethodsCleaned += o.zkmMethodsCleaned;
            allatoriDecryptorsLoaded += o.allatoriDecryptorsLoaded;
            allatoriDecrypted += o.allatoriDecrypted;
            allatoriFailed += o.allatoriFailed;
            allatoriMethodsRemoved += o.allatoriMethodsRemoved;
            genericStringsFolded += o.genericStringsFolded;
            constantsFolded += o.constantsFolded;
            deadKeyInitsRemoved += o.deadKeyInitsRemoved;
            deadClinitsRemoved += o.deadClinitsRemoved;
            deadDesBlocksBypassed += o.deadDesBlocksBypassed;
            deadFieldsRemoved += o.deadFieldsRemoved;
            unicodeClassesRenamed += o.unicodeClassesRenamed;
            unicodeFieldsRenamed += o.unicodeFieldsRenamed;
            unicodeMethodsRenamed += o.unicodeMethodsRenamed;
            securityFindings.addAll(o.securityFindings);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("zkmKeysTotal", zkmKeysTotal);
            m.put("zkmKeysSolved", zkmKeysSolved);
            m.put("zkmKeysRemaining", zkmKeysRemaining);
            m.put("zkmKeyRounds", zkmKeyRounds);
            m.put("zkmClassesProcessed", zkmClassesProcessed);
            m.put("shadowLoaded", shadowLoaded);
            m.put("shadowFailed", shadowFailed);
            m.put("indyResolved", totalIndyResolved());
            m.put("indyMemberResolved", indyMemberResolved);
            m.put("indyIntResolved", indyIntResolved);
            m.put("indyLongResolved", indyLongResolved);
            m.put("indyStrResolved", indyStrResolved);
            m.put("indyRemaining", indyRemaining);
            m.put("stage1StringsInlined", stage1StringsInlined);
            m.put("fakeTryCatchRemoved", fakeTryCatchRemoved);
            m.put("deadInsnsRemoved", deadInsnsRemoved);
            m.put("zkmMethodsCleaned", zkmMethodsCleaned);
            m.put("allatoriDecryptorsLoaded", allatoriDecryptorsLoaded);
            m.put("allatoriDecrypted", allatoriDecrypted);
            m.put("allatoriFailed", allatoriFailed);
            m.put("allatoriSuccessRate", Math.round(allatoriSuccessRate() * 100.0) / 100.0);
            m.put("allatoriMethodsRemoved", allatoriMethodsRemoved);
            m.put("genericStringsFolded", genericStringsFolded);
            m.put("constantsFolded", constantsFolded);
            m.put("deadKeyInitsRemoved", deadKeyInitsRemoved);
            m.put("deadClinitsRemoved", deadClinitsRemoved);
            m.put("deadDesBlocksBypassed", deadDesBlocksBypassed);
            m.put("deadFieldsRemoved", deadFieldsRemoved);
            m.put("unicodeClassesRenamed", unicodeClassesRenamed);
            m.put("unicodeFieldsRenamed", unicodeFieldsRenamed);
            m.put("unicodeMethodsRenamed", unicodeMethodsRenamed);
            m.put("securityFindingsCount", securityFindings.size());
            if (before != null) m.put("before", before.toMap());
            if (after != null) m.put("after", after.toMap());
            return m;
        }
    }

    /**
     * Runs all 9 stages in-place on {@code entries} (JAR entry path -> raw bytes).
     * Non-class entries are preserved untouched; class entries are rewritten only if the pipeline modified them.
     */
    public static Report run(Map<String, byte[]> entries) {
        Report report = new Report();
        if (entries == null || entries.isEmpty()) return report;

        Map<String, ClassNode> classes = new LinkedHashMap<>();
        Map<String, byte[]> resources = new LinkedHashMap<>();
        Map<String, String> origEntryPath = new LinkedHashMap<>();

        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            String key = e.getKey();
            if (key.endsWith(".class") && !key.startsWith("META-INF/versions/")) {
                try {
                    ClassNode cn = new ClassNode();
                    new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                    if (classes.putIfAbsent(cn.name, cn) == null) {
                        origEntryPath.put(cn.name, key);
                    }
                } catch (Throwable ignored) {
                    // Malformed class: leave untouched in entries
                }
            } else {
                resources.put(key, e.getValue());
            }
        }
        if (classes.isEmpty()) return report;

        report.before = captureSnapshot(classes);

        // Stage 1: ZKM Stateful Central Key Table (Topological Fixed-Point)
        ZkmKeySolver.Result keyResult = ZkmKeySolver.solve(classes, entries);
        report.zkmKeysTotal = keyResult.total;
        report.zkmKeysSolved = keyResult.solved;
        report.zkmKeysRemaining = keyResult.remaining;
        report.zkmKeyRounds = keyResult.rounds;

        // Stages 2–5: ZKM Shadow DES/XOR, Stack-Delta Indy, Stage-1/Enum String[] Inline, Fake try-catch & CFG
        ZkmTransformer.Stats zkmStats = ZkmTransformer.run(classes, keyResult);
        report.zkmClassesProcessed = zkmStats.classesProcessed;
        report.shadowLoaded = zkmStats.shadowLoaded;
        report.shadowFailed = zkmStats.shadowFailed;
        report.indyMemberResolved = zkmStats.indyMemberResolved;
        report.indyIntResolved = zkmStats.indyIntResolved;
        report.indyLongResolved = zkmStats.indyLongResolved;
        report.indyStrResolved = zkmStats.indyStrResolved;
        report.indyRemaining = zkmStats.indyRemaining;
        report.stage1StringsInlined = zkmStats.stage1StringsInlined;
        report.fakeTryCatchRemoved = zkmStats.fakeTryCatchRemoved;
        report.deadInsnsRemoved = zkmStats.deadInsnsRemoved;
        report.zkmMethodsCleaned = zkmStats.zkmMethodsCleaned;
        report.deadClinitsRemoved += zkmStats.clinitsRemoved;

        // Stages 6–8: Allatori String XOR, Constant Arithmetic Folding, Dead ZKM <clinit>/Field Cleanup
        AllatoriAndCleanupPass.Stats acStats = AllatoriAndCleanupPass.run(classes, keyResult.provider);
        report.allatoriDecryptorsLoaded = acStats.allatoriDecryptorsLoaded;
        report.allatoriDecrypted = acStats.allatoriDecrypted;
        report.allatoriFailed = acStats.allatoriFailed;
        report.allatoriMethodsRemoved = acStats.allatoriMethodsRemoved;
        report.genericStringsFolded = acStats.genericStringsFolded;
        report.constantsFolded = acStats.constantsFolded;
        report.deadKeyInitsRemoved = acStats.deadKeyInitsRemoved;
        report.deadClinitsRemoved += acStats.deadClinitsRemoved;
        report.deadDesBlocksBypassed = acStats.deadDesBlocksBypassed;
        report.deadFieldsRemoved = acStats.deadFieldsRemoved;

        // Stage 9: Hierarchy-Aware Unicode Renamer + Smart Class Name Inference
        UnicodeRenamerPass.Result renRes = UnicodeRenamerPass.run(classes, resources);
        report.unicodeClassesRenamed = renRes.classesRenamed;
        report.unicodeFieldsRenamed = renRes.fieldsRenamed;
        report.unicodeMethodsRenamed = renRes.methodsRenamed;
        report.classRenames.putAll(renRes.classMap);

        // Post-pipeline Security / Behavior Scan (Spec Section 10.6)
        try {
            report.securityFindings.addAll(SecurityScanner.scan(classes));
        } catch (Throwable ignored) {}

        report.after = captureSnapshot(classes);

        if (!report.hasActivity()) {
            return report;
        }

        // Write transformed classes back to entries with ClassWriter.COMPUTE_MAXS (no COMPUTE_FRAMES!)
        // Remove old entry keys for renamed classes first
        for (String oldInternal : renRes.classMap.keySet()) {
            String oldPath = origEntryPath.get(oldInternal);
            if (oldPath != null) {
                entries.remove(oldPath);
            } else {
                entries.remove(oldInternal + ".class");
            }
        }

        for (ClassNode cn : classes.values()) {
            try {
                ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                cn.accept(cw);
                entries.put(cn.name + ".class", cw.toByteArray());
            } catch (Throwable ignored) {
                // Keep original bytes if write fails
            }
        }

        return report;
    }

    private static Snapshot captureSnapshot(Map<String, ClassNode> classes) {
        Snapshot s = new Snapshot();
        s.classes = classes.size();
        for (ClassNode cn : classes.values()) {
            if (UnicodeRenamerPass.hasNonAscii(cn.name)) s.unicodeClasses++;
            if (cn.fields != null) {
                s.fields += cn.fields.size();
                for (FieldNode fn : cn.fields) {
                    if (UnicodeRenamerPass.hasNonAscii(fn.name)) s.unicodeMembers++;
                }
            }
            if (cn.methods != null) {
                s.methods += cn.methods.size();
                for (MethodNode mn : cn.methods) {
                    if (UnicodeRenamerPass.hasNonAscii(mn.name)) s.unicodeMembers++;
                    if (mn.tryCatchBlocks != null) s.tryCatchBlocks += mn.tryCatchBlocks.size();
                    for (AbstractInsnNode i : mn.instructions) {
                        if (i.getOpcode() >= 0) s.instructions++;
                        if (i instanceof InvokeDynamicInsnNode indy && !indy.bsm.getOwner().startsWith("java/")) {
                            s.nonJdkIndy++;
                        }
                    }
                }
            }
        }
        return s;
    }
}
