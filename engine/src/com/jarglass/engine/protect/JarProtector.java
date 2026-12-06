package com.jarglass.engine.protect;

import com.jarglass.engine.JarContents;
import com.jarglass.engine.Out;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Modular, audit-hardened Java bytecode &amp; resource protector (Java 17+ JVM-verified, zero {@code VerifyError}).
 * <p>
 * Orchestrates independent, testable passes:
 * <ol>
 *   <li>Safe Hierarchy-Aware &amp; Reflection-Aware Renamer ({@link NameGenerator} + {@code ClassRemapper})</li>
 *   <li>Type-Aware Resource Protection &amp; Manifest Cleanup ({@link ResourceProtectionPass})</li>
 *   <li>Decoy Honeypot Validation Methods, never-triggering but indistinguishable from real logic ({@link HoneypotProtectionPass})</li>
 *   <li>Multi-Policy String Protection + Java 9+ {@code StringConcatFactory} Lowering ({@link StringProtectionPass})</li>
 *   <li>PRNG-Derived Anti-Folding Number Protection ({@link NumberProtectionPass})</li>
 *   <li>Multi-Variant {@code invokedynamic} Call Hiding including {@code INVOKEINTERFACE} ({@link InvokeProtectionPass})</li>
 *   <li>BasicBlock CFG Flattening &amp; Diverse Opaque Flow ({@link ControlFlowPass})</li>
 *   <li>Hardened, Multi-Mode, Multi-Site Anti-Tamper (debugger/agent + single-step timing probe,
 *       randomized punishment, scattered redundantly across unrelated classes)</li>
 *   <li>SHA-256 Runtime Integrity Verification ({@link IntegrityProtectionPass})</li>
 *   <li>Debug/Metadata Stripping &amp; Anti-Decompiler Flags</li>
 * </ol>
 */
public final class JarProtector {
    private JarProtector() {}

    public static final class Config {
        public String input;
        public String output;
        public int layers = 18;
        public boolean stripDebug = true;
        public boolean renameMembers = true;
        public boolean encryptStrings = true;
        public boolean stackTraceKeyedStrings = true;
        public boolean obfuscateNumbers = true;
        public boolean obfuscateInvokes = true;
        public boolean obfuscateFlow = true;
        public boolean flattenControlFlow = true;
        public boolean virtualizeMethods = true;
        public boolean antiDecompiler = true;
        public boolean antiTamper = true;
        public boolean addHoneypots = true;
        public boolean protectResources = true;
        public boolean verifyIntegrity = true;
        public boolean packVault = true;
        public boolean stripManifestMetadata = true;
        public boolean addWatermark = true;
        public boolean embedReportFile = false;
        public String watermarkText = "Hayırdır aslanım bizi mi yicen?";
        /** Internal class-name prefixes (e.g. "com/jarglass/engine/") to run through the protection
         *  pipeline. Null/empty protects every class in the jar (the normal mod-protection case).
         *  Used for self-protecting engine.jar: bundled third-party libraries (Gson, ASM, CFR, ...)
         *  are left completely untouched — mangling their bytecode (rename/string/number/invoke/flow/
         *  VM passes) broke reflection-heavy internals like Gson's TypeAdapterFactory at runtime
         *  (AbstractMethodError), and there is no IP-protection reason to obfuscate already-public
         *  open-source libraries anyway. They still end up inside the same encrypted vault unchanged. */
        public List<String> protectPrefixes;
    }

    public static final class Result {
        public String output;
        public int classesProtected;
        public int layersApplied;
        public int debugStripped;
        public int classesRenamed;
        public int membersRenamed;
        public int methodsVirtualized;
        public int stringsEncrypted;
        public int concatsLowered;
        public Map<String, Integer> stringPoliciesUsed = new LinkedHashMap<>();
        public int numbersObfuscated;
        public int invokesHidden;
        public int flowTrapsAdded;
        public int methodsFlattened;
        public int methodsSkippedFlattening;
        public Map<String, Integer> flattenSkipReasons = new LinkedHashMap<>();
        public int honeypotsAdded;
        public int resourcesProtected;
        public int resourcesSkipped;
        public Map<String, String> protectedResourceDetails = new LinkedHashMap<>();
        public Map<String, String> skippedResourceDetails = new LinkedHashMap<>();
        public int integrityEntriesHashed;
        public boolean vaultPacked;
        public int vaultEntriesPacked;
        public int antiTamperInjected;
        public long durationMs;
    }

    public static Result protect(Config cfg) throws IOException {
        long t0 = System.currentTimeMillis();
        Path input = Paths.get(cfg.input).toAbsolutePath().normalize();
        if (!Files.isRegularFile(input)) throw new IOException("Dosya bulunamadı: " + input);

        Path output;
        if (cfg.output != null && !cfg.output.isBlank()) {
            output = Paths.get(cfg.output).toAbsolutePath().normalize();
        } else {
            String name = input.getFileName().toString();
            String base = name.replaceAll("(?i)\\.(jar|zip)$", "");
            output = input.resolveSibling(base + "-protected.jar");
        }
        if (output.getParent() != null) Files.createDirectories(output.getParent());

        int requestedLayers = Math.max(1, Math.min(20, cfg.layers));
        int numberRounds = Math.min(4, Math.max(1, (requestedLayers + 4) / 5));
        int flowRounds = Math.min(3, Math.max(1, (requestedLayers + 6) / 7));

        Out.stage("read", "JAR okunuyor");
        JarContents jar = JarContents.read(input);
        Map<String, ClassNode> classes = new LinkedHashMap<>();
        Map<String, byte[]> resources = new LinkedHashMap<>();

        List<String> protectPrefixes = cfg.protectPrefixes;
        for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
            String key = e.getKey();
            boolean inScope = protectPrefixes == null || protectPrefixes.isEmpty()
                    || protectPrefixes.stream().anyMatch(key::startsWith);
            if (inScope && key.endsWith(".class") && !key.startsWith("META-INF/versions/") && !key.equals("module-info.class")) {
                try {
                    ClassNode cn = new ClassNode();
                    new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_FRAMES);
                    classes.put(cn.name, cn);
                } catch (Throwable ignored) {
                    resources.put(key, e.getValue());
                }
            } else {
                resources.put(key, e.getValue());
            }
        }

        SecureRandom rng = new SecureRandom();
        NameGenerator names = new NameGenerator(rng);
        // Reserve every class name in the jar (protected or not) so generated names never collide
        // with an untouched passthrough class.
        for (String key : jar.entries.keySet()) {
            if (key.endsWith(".class") && !classes.containsKey(key.substring(0, key.length() - 6))) {
                names.registerClassName(key.substring(0, key.length() - 6));
            }
        }
        names.registerExistingClasses(classes.values());

        Result res = new Result();
        res.output = output.toString();

        Out.info(classes.size() + " sınıf · modüler koruma hattı başlıyor");
        Out.stage("remap", "İsimlendirme, gizleme ve koruma katmanları uygulanıyor");

        int activePasses = 0;

        // Coarse per-pass progress for the UI (the "remap" stage bundles ~15 independent
        // transforms with no other feedback in between, which on a large jar looks hung).
        int totalMajorPasses = 0;
        if (cfg.renameMembers) totalMajorPasses++;
        if (cfg.addHoneypots) totalMajorPasses++;
        if (cfg.protectResources || cfg.stripManifestMetadata) totalMajorPasses++;
        if (cfg.antiTamper) totalMajorPasses++;
        if (cfg.virtualizeMethods) totalMajorPasses++;
        if (cfg.encryptStrings) totalMajorPasses++;
        if (cfg.obfuscateNumbers) totalMajorPasses++;
        if (cfg.obfuscateInvokes) totalMajorPasses++;
        if (cfg.flattenControlFlow) totalMajorPasses++;
        if (cfg.obfuscateNumbers || cfg.obfuscateFlow) totalMajorPasses++;
        if (cfg.verifyIntegrity) totalMajorPasses++;
        if (cfg.antiDecompiler) totalMajorPasses++;
        if (cfg.stripDebug) totalMajorPasses++;
        int passIdx = 0;

        // 1. Safe Hierarchy-Aware & Reflection-Aware Renaming
        if (cfg.renameMembers) {
            renameAllSafe(classes, resources, names, res);
            names.registerExistingClasses(classes.values());
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Sınıf/metot/alan adları gizleniyor");
        }

        Map<String, String> superMap = new HashMap<>();
        for (ClassNode cn : classes.values()) {
            if (cn.superName != null) superMap.put(cn.name, cn.superName);
        }

        Set<String> generatedHelpers = new HashSet<>();

        // 1b. Decoy "license/integrity check" honeypot methods — mathematically guaranteed to never
        // fire, but byte-for-byte indistinguishable from real validation logic once run through the
        // later string/number/flow/VM passes. Wastes a reverse engineer's time chasing fakes.
        if (cfg.addHoneypots) {
            res.honeypotsAdded = HoneypotProtectionPass.run(classes.values(), rng, names, cfg.antiDecompiler);
            if (res.honeypotsAdded > 0) activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Yem/tuzak metotlar ekleniyor");
        }

        // 2. Resource Protection & Manifest Cleanup
        if (cfg.protectResources || cfg.stripManifestMetadata) {
            ResourceProtectionPass.Report rRep = cfg.protectResources
                    ? ResourceProtectionPass.run(resources, cfg.stripManifestMetadata)
                    : ResourceProtectionPass.run(new LinkedHashMap<>(), false);
            if (!cfg.protectResources && cfg.stripManifestMetadata) {
                Map<String, byte[]> onlyManifest = new LinkedHashMap<>();
                for (Map.Entry<String, byte[]> e : resources.entrySet()) {
                    if (e.getKey().equalsIgnoreCase("META-INF/MANIFEST.MF")) {
                        onlyManifest.put(e.getKey(), e.getValue());
                    }
                }
                rRep = ResourceProtectionPass.run(onlyManifest, true);
                resources.putAll(onlyManifest);
            }
            res.resourcesProtected = rRep.protectedResources.size();
            res.resourcesSkipped = rRep.skippedResources.size();
            res.protectedResourceDetails.putAll(rRep.protectedResources);
            res.skippedResourceDetails.putAll(rRep.skippedResources);
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Kaynaklar korunuyor, manifest temizleniyor");
        }

        // 3. Runtime Debugger/Agent/Tracer Check, with randomized multi-mode punishment and redundant
        // placement across extra unrelated classes (runs BEFORE String & Invoke passes so its strings
        // and interface calls are hidden!)
        if (cfg.antiTamper) {
            String mainClass = BytecodeUtil.findManifestMainClass(resources);
            Set<ClassNode> antiTamperTargets = new LinkedHashSet<>();
            for (ClassNode cn : classes.values()) {
                if (!BytecodeUtil.isEligibleClass(cn)) continue;
                if (mainClass == null || cn.name.equals(mainClass) || BytecodeUtil.hasMainMethod(cn)) {
                    antiTamperTargets.add(cn);
                }
            }
            // Redundancy: scatter extra, independently-randomized checks into unrelated classes so
            // disabling the obvious main-class hook alone does not fully defeat anti-tamper.
            List<ClassNode> pool = new ArrayList<>();
            for (ClassNode cn : classes.values()) {
                if (BytecodeUtil.isEligibleClass(cn) && !antiTamperTargets.contains(cn)) pool.add(cn);
            }
            Collections.shuffle(pool, rng);
            int extra = Math.min(5, pool.size() / 15);
            for (int i = 0; i < extra; i++) antiTamperTargets.add(pool.get(i));

            for (ClassNode cn : antiTamperTargets) {
                injectAntiTamper(cn, rng, names, cfg.antiDecompiler, generatedHelpers);
                res.antiTamperInjected++;
            }
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Anti-tamper / anti-debug kontrolleri ekleniyor");
        }

        // 3b. Custom Bytecode Virtual Machine (runs BEFORE String/Number/Flow so VM bytecode & opcodes get further encrypted!)
        if (cfg.virtualizeMethods) {
            for (ClassNode cn : classes.values()) {
                res.methodsVirtualized += VmProtectionPass.virtualizeClass(
                        cn, rng, names, cfg.antiDecompiler, generatedHelpers);
            }
            if (res.methodsVirtualized > 0) activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Metotlar özel bytecode VM'e sanallaştırılıyor");
        }

        // 4. Multi-Policy String Protection + StringConcatFactory Lowering
        if (cfg.encryptStrings) {
            StringProtectionPass.Stats sStats = StringProtectionPass.run(
                    classes.values(), rng, names, cfg.stackTraceKeyedStrings, cfg.antiDecompiler, generatedHelpers);
            res.stringsEncrypted = sStats.stringsEncrypted;
            res.concatsLowered = sStats.concatsLowered;
            for (Map.Entry<StringProtectionPass.Policy, Integer> e : sStats.policyUsage.entrySet()) {
                res.stringPoliciesUsed.put(e.getKey().name(), e.getValue());
            }
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "String sabitleri şifreleniyor");
        }

        // 5. Dynamic PRNG-Derived Number Key Pools (zero plaintext int[] key literals in <clinit>)
        Map<String, NumberProtectionPass.KeyPool> keyPools = new HashMap<>();
        if (cfg.obfuscateNumbers) {
            for (ClassNode cn : classes.values()) {
                if (!BytecodeUtil.isEligibleClass(cn)) continue;
                keyPools.put(cn.name, NumberProtectionPass.createDynamicKeyPool(cn, rng, names, cfg.antiDecompiler));
            }
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Sayı anahtar havuzları hazırlanıyor");
        }

        // 6. Multi-Variant invokedynamic Call Hiding (INVOKESTATIC, INVOKEVIRTUAL, INVOKEINTERFACE)
        if (cfg.obfuscateInvokes) {
            for (ClassNode cn : classes.values()) {
                if (!BytecodeUtil.isEligibleClass(cn)) continue;
                res.invokesHidden += InvokeProtectionPass.obfuscateInvokesInClass(
                        cn, classes, rng, names, cfg.antiDecompiler, generatedHelpers);
            }
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "invokedynamic çağrıları gizleniyor");
        }

        // 7. BasicBlock CFG Flattening (runs BEFORE opaque flow traps so branch/loop methods are flattened cleanly)
        if (cfg.flattenControlFlow) {
            ControlFlowPass.FlattenReport fRep = new ControlFlowPass.FlattenReport();
            for (ClassNode cn : classes.values()) {
                if (!BytecodeUtil.isEligibleClass(cn)) continue;
                ControlFlowPass.flattenControlFlowInClass(cn, rng, generatedHelpers, fRep);
            }
            res.methodsFlattened = fRep.flattened;
            res.methodsSkippedFlattening = fRep.totalSkipped();
            if (fRep.skippedTryCatch > 0) res.flattenSkipReasons.put("try-catch", fRep.skippedTryCatch);
            if (fRep.skippedSwitch > 0) res.flattenSkipReasons.put("switch-or-jsr", fRep.skippedSwitch);
            if (fRep.skippedSize > 0) res.flattenSkipReasons.put("size-bounds", fRep.skippedSize);
            if (fRep.skippedStack > 0) res.flattenSkipReasons.put("non-zero-stack-boundary", fRep.skippedStack);
            if (fRep.skippedLocalConflict > 0) res.flattenSkipReasons.put("local-slot-reuse", fRep.skippedLocalConflict);
            if (fRep.skippedTooFewBlocks > 0) res.flattenSkipReasons.put("too-few-blocks", fRep.skippedTooFewBlocks);
            if (fRep.skippedVerify > 0) res.flattenSkipReasons.put("verifier-rollback", fRep.skippedVerify);
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Kontrol akışı düzleştiriliyor");
        }

        // 8. Number Obfuscation Rounds & Diverse Opaque Flow Rounds
        int totalRounds = Math.max(numberRounds, flowRounds);
        for (int round = 1; round <= totalRounds; round++) {
            for (ClassNode cn : classes.values()) {
                if (!BytecodeUtil.isEligibleClass(cn)) continue;
                if (cfg.obfuscateNumbers && round <= numberRounds) {
                    NumberProtectionPass.KeyPool kp = keyPools.get(cn.name);
                    if (kp != null) {
                        res.numbersObfuscated += NumberProtectionPass.obfuscateNumbersInClass(
                                cn, kp, round, rng, generatedHelpers);
                    }
                }
                if (cfg.obfuscateFlow && round <= flowRounds) {
                    res.flowTrapsAdded += ControlFlowPass.addOpaqueFlowInClass(
                            cn, round, rng, names, cfg.antiDecompiler, generatedHelpers);
                }
            }
            Out.progress("remap", round, totalRounds, "Tur " + round + " / " + totalRounds);
        }
        if (cfg.obfuscateFlow) activePasses++;
        if (cfg.obfuscateNumbers || cfg.obfuscateFlow)
            Out.progress("remap", ++passIdx, totalMajorPasses, "Sayı/akış gizleme turları tamamlandı");

        // 9. Prepare SHA-256 Runtime Integrity Hook (call injected into Main-Class.<clinit>)
        IntegrityProtectionPass.Hook integrityHook = null;
        if (cfg.verifyIntegrity) {
            integrityHook = IntegrityProtectionPass.prepareHook(classes, resources, names, rng);
            if (integrityHook.hookedClasses() > 0) {
                activePasses++;
            }
            Out.progress("remap", ++passIdx, totalMajorPasses, "SHA-256 bütünlük kancası hazırlanıyor");
        }

        // 10. Anti-Decompiler Flags & Debug Info Stripping
        if (cfg.antiDecompiler) {
            for (ClassNode cn : classes.values()) {
                if (!BytecodeUtil.isEligibleClass(cn)) continue;
                applyAntiDecompilerFlags(cn, generatedHelpers);
            }
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Anti-decompiler bayrakları ekleniyor");
        }
        if (cfg.stripDebug) {
            for (ClassNode cn : classes.values()) {
                res.debugStripped += stripDebugInfo(cn);
            }
            activePasses++;
            Out.progress("remap", ++passIdx, totalMajorPasses, "Debug/metadata temizleniyor");
        }

        // 11. Optional Report File (disabled by default to avoid metadata leaks)
        if (cfg.embedReportFile) {
            String lockInfo = "JarGlass Protection Summary\n"
                    + "ActivePasses: " + activePasses + "\n"
                    + "RenamedClasses: " + res.classesRenamed + "\n"
                    + "RenamedMembers: " + res.membersRenamed + "\n"
                    + "MethodsVirtualized: " + res.methodsVirtualized + "\n"
                    + "StringsEncrypted: " + res.stringsEncrypted + "\n"
                    + "NumbersObfuscated: " + res.numbersObfuscated + "\n"
                    + "InvokesHidden: " + res.invokesHidden + "\n"
                    + "FlowTraps: " + res.flowTrapsAdded + "\n"
                    + "MethodsFlattened: " + res.methodsFlattened + "\n"
                    + "MethodsSkippedFlattening: " + res.methodsSkippedFlattening + "\n"
                    + "ResourcesProtected: " + res.resourcesProtected + "\n";
            resources.put("META-INF/JARGLASS_PROTECT.txt", lockInfo.getBytes(StandardCharsets.UTF_8));
        }

        // 12. Serialize all protected classes & resources into finalized entry map
        Out.stage("finish", "Korunmuş JAR yazılıyor");
        Map<String, byte[]> finalizedEntries = new LinkedHashMap<>();
        int written = 0;
        int totalWrite = classes.size();
        for (ClassNode cn : classes.values()) {
            byte[] outBytes = writeClassSafe(cn, superMap, jar.entries.get(cn.name + ".class"));
            finalizedEntries.put(cn.name + ".class", outBytes);
            written++;
            Out.progress("finish", written, totalWrite, cn.name);
        }
        for (Map.Entry<String, byte[]> e : resources.entrySet()) {
            String up = e.getKey().toUpperCase(Locale.ROOT);
            if (up.startsWith("META-INF/") && (up.endsWith(".SF") || up.endsWith(".RSA")
                    || up.endsWith(".DSA") || up.endsWith(".EC"))) {
                continue;
            }
            finalizedEntries.put(e.getKey(), e.getValue());
        }

        // 13. Build & serialize SHA-256 Runtime Integrity Verifier covering all finalized entries
        if (integrityHook != null && integrityHook.hookedClasses() > 0) {
            int hashedCount = 0;
            for (String k : finalizedEntries.keySet()) {
                if (k.equalsIgnoreCase("META-INF/MANIFEST.MF")) continue;
                if (k.endsWith(".class") || k.endsWith(".properties") || k.endsWith(".json") || k.endsWith(".xml")) {
                    hashedCount++;
                    if (hashedCount >= 64) break;
                }
            }
            res.integrityEntriesHashed = hashedCount;
            ClassNode verifierCn = IntegrityProtectionPass.buildVerifierClass(
                    integrityHook, finalizedEntries, rng, cfg.antiDecompiler);
            byte[] verifierBytes = writeClassSafe(verifierCn, superMap, null);
            finalizedEntries.put(verifierCn.name + ".class", verifierBytes);
            written++;
        }

        // 13b. Two-Layer (VM-Mixed Stream + AES-256-GCM) Encrypted In-Memory ClassLoader Vault
        String originalMain = BytecodeUtil.findManifestMainClass(resources);
        if (cfg.packVault && originalMain != null && !originalMain.isBlank()) {
            EncryptedJarPacker.PackedVault vault = EncryptedJarPacker.pack(
                    finalizedEntries, originalMain, rng, names, cfg.antiDecompiler);
            // Harden outer stub classes with Anti-Tamper + VM + CFG Flattening (BEFORE inline string/flow jumps!) + String + Number + Invoke + Opaque Flow + Debug Strip!
            Set<String> outerHelpers = new HashSet<>();
            Map<String, ClassNode> outerClasses = vault.outerClasses();
            if (cfg.antiTamper) {
                ClassNode stubCn = outerClasses.get(vault.stubMainClass());
                if (stubCn != null) injectAntiTamper(stubCn, rng, names, cfg.antiDecompiler, outerHelpers);
            }
            for (ClassNode ocn : outerClasses.values()) {
                res.methodsVirtualized += VmProtectionPass.virtualizeClass(ocn, rng, names, cfg.antiDecompiler, outerHelpers);
            }
            ControlFlowPass.FlattenReport outerFlat = new ControlFlowPass.FlattenReport();
            for (ClassNode ocn : outerClasses.values()) {
                ControlFlowPass.flattenControlFlowInClass(ocn, rng, outerHelpers, outerFlat);
            }
            res.methodsFlattened += outerFlat.flattened;
            StringProtectionPass.run(outerClasses.values(), rng, names, cfg.stackTraceKeyedStrings, cfg.antiDecompiler, outerHelpers);
            Map<String, NumberProtectionPass.KeyPool> outerKps = new HashMap<>();
            for (ClassNode ocn : outerClasses.values()) {
                outerKps.put(ocn.name, NumberProtectionPass.createDynamicKeyPool(ocn, rng, names, cfg.antiDecompiler));
            }
            for (ClassNode ocn : outerClasses.values()) {
                InvokeProtectionPass.obfuscateInvokesInClass(ocn, outerClasses, rng, names, cfg.antiDecompiler, outerHelpers);
                NumberProtectionPass.obfuscateNumbersInClass(ocn, outerKps.get(ocn.name), 1, rng, outerHelpers);
                NumberProtectionPass.obfuscateNumbersInClass(ocn, outerKps.get(ocn.name), 2, rng, outerHelpers);
                ControlFlowPass.addOpaqueFlowInClass(ocn, 1, rng, names, cfg.antiDecompiler, outerHelpers);
                ControlFlowPass.addOpaqueFlowInClass(ocn, 2, rng, names, cfg.antiDecompiler, outerHelpers);
                if (cfg.antiDecompiler) applyAntiDecompilerFlags(ocn, outerHelpers);
                if (cfg.stripDebug) stripDebugInfo(ocn);
            }
            Map<String, String> outerSuper = new HashMap<>();
            for (ClassNode ocn : outerClasses.values()) {
                if (ocn.superName != null) outerSuper.put(ocn.name, ocn.superName);
            }
            Map<String, byte[]> outerFinal = new LinkedHashMap<>();
            for (ClassNode ocn : outerClasses.values()) {
                outerFinal.put(ocn.name + ".class", writeClassSafe(ocn, outerSuper, null));
            }
            outerFinal.putAll(vault.outerResources());
            finalizedEntries = outerFinal;
            res.vaultPacked = true;
            res.vaultEntriesPacked = vault.entriesPacked();
            activePasses++;
        }

        // 13c. Optional Warning / Decoy Banner Class (placed in outer archive so Recaf/decompiler sees it immediately)
        if (cfg.addWatermark) {
            String wm = (cfg.watermarkText == null || cfg.watermarkText.isBlank())
                    ? "Hayırdır aslanım bizi mi yicen?"
                    : cfg.watermarkText.trim();
            ClassNode decoy = buildWatermarkClass(wm, activePasses);
            finalizedEntries.put(decoy.name + ".class", writeClassSafe(decoy, superMap, null));
        }

        res.layersApplied = activePasses;

        // 14. Write finalized JAR archive
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(output))) {
            zos.setLevel(6);
            for (Map.Entry<String, byte[]> e : finalizedEntries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }

        res.classesProtected = written;
        res.durationMs = System.currentTimeMillis() - t0;
        Out.ok("Koruma tamamlandı: " + written + " sınıf · " + activePasses + " aktif geçiş · "
                + res.methodsVirtualized + " VM · " + res.stringsEncrypted + " metin · "
                + res.numbersObfuscated + " sayı · " + res.invokesHidden + " indy · "
                + res.methodsFlattened + " flattened (" + res.methodsSkippedFlattening + " atlandı) · "
                + res.resourcesProtected + " kaynak · " + res.integrityEntriesHashed + " SHA-256"
                + (res.vaultPacked ? " · AES-256-GCM Vault (" + res.vaultEntriesPacked + " girdi)" : ""));
        return res;
    }

    // ================================================================== Debug Info Stripping

    private static int stripDebugInfo(ClassNode cn) {
        int removed = 0;
        if (cn.sourceFile != null) { cn.sourceFile = null; removed++; }
        if (cn.sourceDebug != null) { cn.sourceDebug = null; removed++; }
        for (MethodNode mn : cn.methods) {
            if (mn.localVariables != null && !mn.localVariables.isEmpty()) {
                removed += mn.localVariables.size();
                mn.localVariables = null;
            }
            if (mn.parameters != null && !mn.parameters.isEmpty()) {
                removed += mn.parameters.size();
                mn.parameters = null;
            }
            for (AbstractInsnNode i : mn.instructions.toArray()) {
                if (i instanceof LineNumberNode) {
                    mn.instructions.remove(i);
                    removed++;
                }
            }
        }
        return removed;
    }

    // ================================================================== Safe Hierarchy & Reflection-Aware Renamer

    private static void renameAllSafe(
            Map<String, ClassNode> classes, Map<String, byte[]> resources, NameGenerator names, Result res) {

        Set<String> protectedClasses = new HashSet<>();
        String mainClass = BytecodeUtil.findManifestMainClass(resources);
        if (mainClass != null) protectedClasses.add(mainClass);

        // AGGRESSIVE NAME HIDING: classes referenced by name in config files or string literals are NO LONGER kept
        // readable. Instead they are renamed and every exact full-name reference (string constants + config/resource
        // text) is rewritten below, so name-based lookups (Class.forName, module registries, service files) keep
        // working. Only classes that cannot be safely rewritten stay readable: the manifest Main-Class, classes with
        // a main(), mixin classes (resolved by the mixin subsystem via package-relative names + refmap), and
        // annotation types (read reflectively by name).
        for (ClassNode cn : classes.values()) {
            if (BytecodeUtil.hasMainMethod(cn)) protectedClasses.add(cn.name);
            if (cn.name.contains("/mixin/") || cn.name.startsWith("mixin/")) protectedClasses.add(cn.name);
            if ((cn.access & Opcodes.ACC_ANNOTATION) != 0) protectedClasses.add(cn.name);
        }
        // Gson deserializes/serializes these DTOs by reflecting over field names (CLI config input,
        // and the "analysis"/"protect_done" JSON events the Electron UI parses by key). Renaming
        // their fields silently breaks both: deserialization leaves every field null/zero (observed
        // as a NullPointerException deep in DecompileJob right after a self-protected engine.jar
        // read its own config back), and serialization would emit JSON keys the renderer can't match.
        protectedClasses.add("com/jarglass/engine/Analyzer$Result");
        protectedClasses.add("com/jarglass/engine/DecompileJob$Config");
        protectedClasses.add("com/jarglass/engine/protect/JarProtector$Config");
        protectedClasses.add("com/jarglass/engine/protect/JarProtector$Result");

        // Build inheritance graph
        Map<String, List<String>> children = new HashMap<>();
        Map<String, List<String>> parents = new HashMap<>();
        for (ClassNode cn : classes.values()) {
            List<String> ps = new ArrayList<>();
            if (cn.superName != null && classes.containsKey(cn.superName)) {
                ps.add(cn.superName);
                children.computeIfAbsent(cn.superName, k -> new ArrayList<>()).add(cn.name);
            }
            if (cn.interfaces != null) {
                for (String itf : cn.interfaces) {
                    if (classes.containsKey(itf)) {
                        ps.add(itf);
                        children.computeIfAbsent(itf, k -> new ArrayList<>()).add(cn.name);
                    }
                }
            }
            parents.put(cn.name, ps);
        }

        // Class rename map (outer classes before inner classes)
        Map<String, String> classMap = new HashMap<>();
        List<String> sorted = new ArrayList<>(classes.keySet());
        sorted.sort(Comparator.comparingInt(s -> s.indexOf('$') >= 0 ? 1 : 0));

        for (String name : sorted) {
            if (protectedClasses.contains(name)) continue;
            int slash = name.lastIndexOf('/');
            String pkg = slash >= 0 ? name.substring(0, slash + 1) : "";
            String simple = slash >= 0 ? name.substring(slash + 1) : name;
            String newName;
            int dollar = simple.indexOf('$');
            if (dollar > 0) {
                String outerOrig = pkg + simple.substring(0, dollar);
                String outerNew = classMap.getOrDefault(outerOrig, outerOrig);
                newName = names.nextInnerClassName(outerNew, 7);
            } else {
                newName = names.nextClassName(pkg, 8);
            }
            classMap.put(name, newName);
        }

        // Field rename map
        Map<String, String> fieldMap = new HashMap<>();
        int membersRenamed = 0;
        for (ClassNode cn : classes.values()) {
            boolean isEnum = (cn.access & Opcodes.ACC_ENUM) != 0;
            for (FieldNode fn : cn.fields) {
                if (fn.name.equals("serialVersionUID") || fn.name.startsWith("$")) continue;
                if (isEnum && (fn.access & Opcodes.ACC_ENUM) != 0) continue;
                if (protectedClasses.contains(cn.name) && (fn.access & Opcodes.ACC_PUBLIC) != 0) continue;
                String newName = names.nextFieldName(cn);
                Queue<String> q = new ArrayDeque<>();
                Set<String> vis = new HashSet<>();
                q.add(cn.name);
                vis.add(cn.name);
                while (!q.isEmpty()) {
                    String cur = q.poll();
                    fieldMap.putIfAbsent(cur + "." + fn.name + ":" + fn.desc, newName);
                    for (String ch : children.getOrDefault(cur, List.of())) {
                        if (vis.add(ch)) q.add(ch);
                    }
                }
                membersRenamed++;
            }
        }

        // Method rename map
        Map<String, String> methodMap = new HashMap<>();
        for (ClassNode cn : classes.values()) {
            boolean isEnum = (cn.access & Opcodes.ACC_ENUM) != 0;
            if ((cn.access & Opcodes.ACC_ANNOTATION) != 0) continue;
            for (MethodNode mn : cn.methods) {
                if (isProtectedMethodName(mn.name, mn.desc, isEnum)) continue;
                if ((mn.access & Opcodes.ACC_NATIVE) != 0) continue;
                if (protectedClasses.contains(cn.name) && (mn.access & Opcodes.ACC_PUBLIC) != 0) continue;
                String key = cn.name + "." + mn.name + mn.desc;
                if (methodMap.containsKey(key)) continue;

                Set<String> comp = new HashSet<>();
                Queue<String> q = new ArrayDeque<>();
                q.add(cn.name);
                comp.add(cn.name);
                while (!q.isEmpty()) {
                    String cur = q.poll();
                    for (String p : parents.getOrDefault(cur, List.of())) if (comp.add(p)) q.add(p);
                    for (String ch : children.getOrDefault(cur, List.of())) if (comp.add(ch)) q.add(ch);
                }

                boolean overridesExternal = false;
                if ((mn.access & Opcodes.ACC_PRIVATE) == 0 && (mn.access & Opcodes.ACC_STATIC) == 0) {
                    for (String cName : comp) {
                        if (overridesExternalMethod(classes.get(cName), mn.name, mn.desc, classes)) {
                            overridesExternal = true;
                            break;
                        }
                    }
                }
                if (overridesExternal) continue;

                String newName = names.nextMethodName(cn, mn.desc);
                for (String cName : comp) {
                    methodMap.put(cName + "." + mn.name + mn.desc, newName);
                }
                membersRenamed++;
            }
        }

        if (classMap.isEmpty() && fieldMap.isEmpty() && methodMap.isEmpty()) return;

        // Aggressive mode: rewrite exact full-name class references held in string constants (Class.forName,
        // module/registry name lookups) so renamed classes still resolve. Done on the original nodes before the
        // ClassRemapper copies them. Only exact full internal/dotted names are touched — simple names are left alone.
        if (!classMap.isEmpty()) {
            for (ClassNode cn : classes.values()) {
                for (MethodNode mn : cn.methods) {
                    if (mn.instructions == null) continue;
                    for (AbstractInsnNode insn : mn.instructions) {
                        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String s && !s.isEmpty()) {
                            boolean slashed = s.indexOf('/') >= 0;
                            String internal = slashed ? s : s.replace('.', '/');
                            String mapped = classMap.get(internal);
                            if (mapped != null) ldc.cst = slashed ? mapped : mapped.replace('/', '.');
                        }
                    }
                }
            }
        }

        Remapper remapper = new Remapper() {
            @Override
            public String map(String internalName) {
                return classMap.getOrDefault(internalName, internalName);
            }

            @Override
            public String mapMethodName(String owner, String name, String descriptor) {
                return methodMap.getOrDefault(owner + "." + name + descriptor, name);
            }

            @Override
            public String mapFieldName(String owner, String name, String descriptor) {
                return fieldMap.getOrDefault(owner + "." + name + ":" + descriptor, name);
            }
        };

        Map<String, ClassNode> remappedAll = new LinkedHashMap<>(classes.size());
        for (ClassNode cn : classes.values()) {
            ClassNode outCn = new ClassNode();
            cn.accept(new ClassRemapper(outCn, remapper));
            remappedAll.put(outCn.name, outCn);
        }
        classes.clear();
        classes.putAll(remappedAll);

        // Aggressive mode: rewrite exact full-name class tokens inside text resources (config json/yml/toml, service
        // files, manifest, properties) so name-based lookups into renamed classes keep resolving. Longer names are
        // replaced first to avoid a shorter name corrupting a longer one that contains it as a prefix.
        if (!classMap.isEmpty() && resources != null && !resources.isEmpty()) {
            List<Map.Entry<String, String>> repl = new ArrayList<>(classMap.entrySet());
            repl.sort((a, b) -> b.getKey().length() - a.getKey().length());
            for (Map.Entry<String, byte[]> re : new ArrayList<>(resources.entrySet())) {
                String n = re.getKey().toLowerCase(Locale.ROOT);
                boolean text = n.endsWith(".json") || n.endsWith(".yml") || n.endsWith(".yaml") || n.endsWith(".toml")
                        || n.endsWith(".cfg") || n.endsWith(".conf") || n.endsWith(".properties") || n.endsWith(".txt")
                        || n.endsWith(".mf") || n.startsWith("meta-inf/services/");
                if (!text) continue;
                String txt = new String(re.getValue(), StandardCharsets.UTF_8);
                String before = txt;
                for (Map.Entry<String, String> m : repl) {
                    String oldSlash = m.getKey(), newSlash = m.getValue();
                    txt = txt.replace(oldSlash.replace('/', '.'), newSlash.replace('/', '.')); // dotted form
                    txt = txt.replace(oldSlash, newSlash);                                     // slashed form
                }
                if (!txt.equals(before)) resources.put(re.getKey(), txt.getBytes(StandardCharsets.UTF_8));
            }
        }

        res.classesRenamed = classMap.size();
        res.membersRenamed = membersRenamed;
    }

    private static boolean isProtectedMethodName(String name, String desc, boolean isEnum) {
        if (name.equals("<init>") || name.equals("<clinit>")) return true;
        if (name.equals("main") && desc.equals("([Ljava/lang/String;)V")) return true;
        if (isEnum && (name.equals("values") || name.equals("valueOf"))) return true;
        return name.equals("toString") || name.equals("hashCode") || name.equals("equals")
                || name.equals("clone") || name.equals("finalize") || name.equals("compareTo")
                || name.equals("writeObject") || name.equals("readObject")
                || name.equals("readResolve") || name.equals("writeReplace");
    }

    private static boolean overridesExternalMethod(ClassNode cn, String name, String desc, Map<String, ClassNode> classes) {
        if (cn == null) return false;
        List<String> extTypes = new ArrayList<>();
        if (cn.superName != null && !classes.containsKey(cn.superName)) extTypes.add(cn.superName);
        if (cn.interfaces != null) {
            for (String itf : cn.interfaces) {
                if (!classes.containsKey(itf)) extTypes.add(itf);
            }
        }
        for (String ext : extTypes) {
            if (ext.equals("java/lang/Object")) continue;
            try {
                Class<?> c = Class.forName(ext.replace('/', '.'), false, JarProtector.class.getClassLoader());
                for (java.lang.reflect.Method m : c.getMethods()) {
                    if (m.getName().equals(name) && Type.getMethodDescriptor(m).equals(desc)) return true;
                }
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && Type.getMethodDescriptor(m).equals(desc)) return true;
                }
            } catch (Throwable ignored) {
                return true;
            }
        }
        return false;
    }

    // ================================================================== Anti-Decompiler & Optional Anti-Tamper

    private static void applyAntiDecompilerFlags(ClassNode cn, Set<String> generatedHelpers) {
        for (FieldNode fn : cn.fields) {
            if ((fn.access & Opcodes.ACC_PRIVATE) != 0) {
                fn.access |= Opcodes.ACC_SYNTHETIC;
            }
        }
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals("<init>") || mn.name.equals("<clinit>")) continue;
            if (mn.name.equals("main") && mn.desc.equals("([Ljava/lang/String;)V")) continue;
            if (generatedHelpers.contains(cn.name + "." + mn.name)) {
                mn.access |= Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE;
            } else if ((mn.access & Opcodes.ACC_PRIVATE) != 0) {
                mn.access |= Opcodes.ACC_SYNTHETIC;
            }
        }
    }

    /**
     * Hardened anti-tamper probe: scans JVM launch arguments for agent/debugger markers AND runs a
     * single-step/tracing timing probe, then — on either hit — hands off to a per-class, randomly
     * chosen, non-obvious punishment (see {@link #buildPunishHelper}) instead of a single easily
     * patched {@code throw}. Each injection site gets its own independently generated helper, so no
     * two classes carry an identical, greppable signature.
     */
    private static void injectAntiTamper(ClassNode cn, SecureRandom rng, NameGenerator names,
                                          boolean antiDecompiler, Set<String> generatedHelpers) {
        String punishName = buildPunishHelper(cn, rng, names, antiDecompiler, generatedHelpers);

        InsnList check = new InsnList();
        LabelNode loop = new LabelNode();
        LabelNode next = new LabelNode();
        LabelNode done = new LabelNode();
        LabelNode trigger = new LabelNode();
        LabelNode afterTiming = new LabelNode();
        LabelNode tloop = new LabelNode();
        LabelNode tdone = new LabelNode();

        MethodNode clinit = BytecodeUtil.getOrCreateClinit(cn);
        int base = Math.max(clinit.maxLocals, BytecodeUtil.computeMaxLocal(clinit)) + 2;
        int iterVar = base;
        int argVar = base + 1;
        int t0Var = base + 2;      // long -> occupies t0Var and t0Var+1
        int counterVar = base + 4;

        check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/management/ManagementFactory", "getRuntimeMXBean",
                "()Ljava/lang/management/RuntimeMXBean;", false));
        check.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/lang/management/RuntimeMXBean", "getInputArguments",
                "()Ljava/util/List;", true));
        check.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/List", "iterator", "()Ljava/util/Iterator;", true));
        check.add(new VarInsnNode(Opcodes.ASTORE, iterVar));

        check.add(loop);
        check.add(new VarInsnNode(Opcodes.ALOAD, iterVar));
        check.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true));
        check.add(new JumpInsnNode(Opcodes.IFEQ, done));

        check.add(new VarInsnNode(Opcodes.ALOAD, iterVar));
        check.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true));
        check.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/String"));
        check.add(new VarInsnNode(Opcodes.ASTORE, argVar));

        // Direct-hit markers: jump straight to the punishment trigger.
        String[] directMarkers = {"-javaagent", "-agentlib", "-Xrunjdwp", "-Xdebug", "dt_socket"};
        for (String marker : directMarkers) {
            check.add(new VarInsnNode(Opcodes.ALOAD, argVar));
            check.add(new LdcInsnNode(marker));
            check.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "contains", "(Ljava/lang/CharSequence;)Z", false));
            check.add(new JumpInsnNode(Opcodes.IFNE, trigger));
        }
        // Last marker: fallthrough into trigger, jump to "next" only when absent.
        check.add(new VarInsnNode(Opcodes.ALOAD, argVar));
        check.add(new LdcInsnNode("jdwp"));
        check.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "contains", "(Ljava/lang/CharSequence;)Z", false));
        check.add(new JumpInsnNode(Opcodes.IFEQ, next));

        check.add(trigger);
        check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, punishName, "()V", false));
        check.add(new InsnNode(Opcodes.RETURN));

        check.add(next);
        check.add(new JumpInsnNode(Opcodes.GOTO, loop));
        check.add(done);

        // Single-step / tracing-agent timing probe: a trivial counting loop that takes low single-digit
        // milliseconds natively (even cold, un-JITted, on very slow hardware) but balloons by orders of
        // magnitude under a stepping debugger or bytecode-level tracer. The threshold is deliberately
        // generous so legitimate, even heavily loaded, JVMs never trip it.
        check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false));
        check.add(new VarInsnNode(Opcodes.LSTORE, t0Var));
        check.add(BytecodeUtil.pushInt(0));
        check.add(new VarInsnNode(Opcodes.ISTORE, counterVar));

        check.add(tloop);
        check.add(new VarInsnNode(Opcodes.ILOAD, counterVar));
        check.add(BytecodeUtil.pushInt(3_000_000));
        check.add(new JumpInsnNode(Opcodes.IF_ICMPGE, tdone));
        check.add(new IincInsnNode(counterVar, 1));
        check.add(new JumpInsnNode(Opcodes.GOTO, tloop));
        check.add(tdone);

        check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false));
        check.add(new VarInsnNode(Opcodes.LLOAD, t0Var));
        check.add(new InsnNode(Opcodes.LSUB));
        check.add(new LdcInsnNode(250_000_000L)); // 250ms
        check.add(new InsnNode(Opcodes.LCMP));
        check.add(new JumpInsnNode(Opcodes.IFLE, afterTiming));
        check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, punishName, "()V", false));
        check.add(new InsnNode(Opcodes.RETURN));
        check.add(afterTiming);

        clinit.instructions.insert(check);
        clinit.maxLocals = Math.max(clinit.maxLocals, counterVar + 1);
    }

    /**
     * Builds a per-call-site punishment helper, randomly chosen from four distinct, non-signatured
     * failure modes so no two protected jars (or even two injection sites within the same jar) share
     * an identical "if debugger then X" pattern for a cracker to grep and patch out in bulk:
     * <ol>
     *   <li>Unrecoverable {@code SecurityException} (classic, but now just one of four outcomes).</li>
     *   <li>Silent permanent hang — no exception, no exit code, nothing informative to break on;
     *       the class-init lock (and usually the whole app) simply never comes back.</li>
     *   <li>Randomized-delay hard {@code System.exit}, decorrelating the crash moment from the
     *       actual check so it can't be bisected by "what ran right before the exit".</li>
     *   <li>Self-recursive stack exhaustion, which reads like an ordinary runaway-recursion bug
     *       rather than a deliberate guard.</li>
     * </ol>
     */
    private static String buildPunishHelper(ClassNode cn, SecureRandom rng, NameGenerator names,
                                             boolean antiDecompiler, Set<String> generatedHelpers) {
        String desc = "()V";
        String name = names.nextMethodName(cn, desc);
        int acc = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | (antiDecompiler ? (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE) : 0);
        MethodNode mn = new MethodNode(acc, name, desc, null, null);
        InsnList ins = mn.instructions;

        switch (rng.nextInt(4)) {
            case 0 -> {
                ins.add(new TypeInsnNode(Opcodes.NEW, "java/lang/SecurityException"));
                ins.add(new InsnNode(Opcodes.DUP));
                ins.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/SecurityException", "<init>", "()V", false));
                ins.add(new InsnNode(Opcodes.ATHROW));
            }
            case 1 -> {
                LabelNode spin = new LabelNode();
                ins.add(spin);
                ins.add(new JumpInsnNode(Opcodes.GOTO, spin));
            }
            case 2 -> {
                ins.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false));
                ins.add(new LdcInsnNode(900L));
                ins.add(new InsnNode(Opcodes.LREM));
                ins.add(new LdcInsnNode(1100L));
                ins.add(new InsnNode(Opcodes.LADD));
                ins.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Thread", "sleep", "(J)V", false));
                ins.add(BytecodeUtil.pushInt(1 + rng.nextInt(254)));
                ins.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/System", "exit", "(I)V", false));
                ins.add(new InsnNode(Opcodes.RETURN));
            }
            default -> {
                ins.add(new MethodInsnNode(Opcodes.INVOKESTATIC, cn.name, name, desc, false));
                ins.add(new InsnNode(Opcodes.RETURN));
            }
        }

        cn.methods.add(mn);
        generatedHelpers.add(cn.name + "." + name);
        return name;
    }

    private static ClassNode buildWatermarkClass(String watermark, int passes) {
        ClassNode cn = new ClassNode();
        cn.version = Opcodes.V17;
        cn.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL;
        cn.name = "HAYIRDIR_ASLANIM_BIZI_MI_YICEN";
        cn.superName = "java/lang/Object";

        cn.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "MESAJ", "Ljava/lang/String;", null, watermark));
        cn.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "KORUMA", "Ljava/lang/String;", null, "JarGlass Ultra Zirh (" + passes + " Gecis)"));

        MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null);
        m.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;"));
        m.instructions.add(new LdcInsnNode(watermark));
        m.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println", "(Ljava/lang/String;)V", false));
        m.instructions.add(new InsnNode(Opcodes.RETURN));
        cn.methods.add(m);
        return cn;
    }

    private static byte[] writeClassSafe(ClassNode cn, Map<String, String> superMap, byte[] fallbackOriginal) {
        try {
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                @Override
                protected String getCommonSuperClass(String type1, String type2) {
                    if (type1.equals(type2)) return type1;
                    try {
                        return super.getCommonSuperClass(type1, type2);
                    } catch (Throwable ignored) {
                        Set<String> ancestors = new HashSet<>();
                        String cur = type1;
                        while (cur != null && ancestors.add(cur)) cur = superMap.get(cur);
                        cur = type2;
                        while (cur != null) {
                            if (ancestors.contains(cur)) return cur;
                            cur = superMap.get(cur);
                        }
                        return "java/lang/Object";
                    }
                }
            };
            cn.accept(cw);
            return cw.toByteArray();
        } catch (Throwable t) {
            if (fallbackOriginal != null) return fallbackOriginal;
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cn.accept(cw);
            return cw.toByteArray();
        }
    }
}
