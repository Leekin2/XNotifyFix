package com.hyperos.fcm.patcher.test;

import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.hyperos.fcm.patcher.common.LinkageVerifier;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automated Multi-ROM Integration Test Runner for XNotifyFix Bytecode Patcher.
 * Verifies patcher execution, transactional commit, 4-byte DEX alignment,
 * bytecode linkage & register safety (with ported-ROM stock duplicate tolerance),
 * and semantic hook invariants across all vectors (V1-V5, V7, V8 non-regression,
 * V9, V14, V17-V20, and isGmsApp).
 */
public class PatcherIntegrationTest {

    public static class TestResult {
        public String archetypeId;
        public boolean patchSuccess;
        public boolean dex4ByteAligned;
        public boolean linkageVerified;
        public boolean semanticVerified;
        public String details = "";

        public boolean isAllPassed() {
            return patchSuccess && dex4ByteAligned && linkageVerified && semanticVerified;
        }
    }

    public static void main(String[] args) {
        System.out.println("=================================================");
        System.out.println("  XNotifyFix Multi-ROM Automated Test Suite      ");
        System.out.println("=================================================");

        String fixturesPath = args.length > 0 ? args[0] : "tests/fixtures";
        String patcherJarPath = args.length > 1 ? args[1] : "module/tools/patcher.jar";
        String outDirPath = args.length > 2 ? args[2]
            : new File(System.getProperty("java.io.tmpdir"), "fcm_test_runs").getPath();

        File fixturesDir = new File(fixturesPath);
        File patcherJar = new File(patcherJarPath);
        File outBaseDir = new File(outDirPath);
        outBaseDir.mkdirs();

        List<File> targetFixtureDirs = new ArrayList<>();
        if (fixturesDir.exists() && fixturesDir.isDirectory()) {
            discoverFixturesRecursively(fixturesDir, targetFixtureDirs);
        }

        if (targetFixtureDirs.isEmpty()) {
            System.err.println("[!] No test fixture directories found in " + fixturesDir.getAbsolutePath());
            System.exit(1);
        }

        System.out.println("[*] Discovered " + targetFixtureDirs.size() + " versioned test fixture ROM(s) to verify.");
        List<TestResult> results = new ArrayList<>();

        for (File fixDir : targetFixtureDirs) {
            String fixtureName = fixturesDir.exists() && fixDir.getAbsolutePath().startsWith(fixturesDir.getAbsolutePath()) ?
                fixDir.getAbsolutePath().substring(fixturesDir.getAbsolutePath().length()).replaceAll("^[\\\\/]+", "") :
                fixDir.getName();
            if (fixtureName.isEmpty()) {
                fixtureName = fixDir.getName();
            }

            File servicesSrc = new File(fixDir, "services.jar");
            File miuiServicesSrc = new File(fixDir, "miui-services.jar");

            if (!servicesSrc.exists() || !miuiServicesSrc.exists()) {
                continue;
            }

            System.out.println("-------------------------------------------------");
            System.out.println(">>> TESTING FIXTURE: " + fixtureName + " <<<");
            String safeOutName = fixtureName.replaceAll("[^a-zA-Z0-9_.-]", "_");
            File stageOut = new File(outBaseDir, "stage_" + safeOutName);
            stageOut.mkdirs();

            TestResult tr = runFixtureTest(fixtureName, servicesSrc, miuiServicesSrc, patcherJar, stageOut);
            results.add(tr);
        }

        // Summary Report
        System.out.println("\n=================================================");
        System.out.println("             INTEGRATION TEST REPORT             ");
        System.out.println("=================================================");
        int passed = 0;
        int failed = 0;

        for (TestResult tr : results) {
            String status = tr.isAllPassed() ? "[PASS ✓]" : "[FAIL ✗]";
            if (tr.isAllPassed()) passed++; else failed++;

            System.out.println(String.format("%-10s %-32s | Aligned: %s | Linkage: %s | Semantics: %s",
                status, tr.archetypeId,
                tr.dex4ByteAligned ? "YES" : "NO",
                tr.linkageVerified ? "PASS" : "FAIL",
                tr.semanticVerified ? "PASS" : "FAIL"));

            if (!tr.isAllPassed()) {
                System.err.println("   -> Failure details: " + tr.details);
            }
        }

        System.out.println("=================================================");
        System.out.println(" Total: " + results.size() + " | Passed: " + passed + " | Failed: " + failed);
        System.out.println("=================================================");

        if (failed > 0) {
            System.exit(1);
        }
        System.exit(0);
    }

    private static void discoverFixturesRecursively(File dir, List<File> accumulator) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File s = new File(dir, "services.jar");
        File m = new File(dir, "miui-services.jar");
        if (s.exists() && m.exists()) {
            accumulator.add(dir);
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            Arrays.sort(children);
            for (File c : children) {
                if (c.isDirectory()) {
                    discoverFixturesRecursively(c, accumulator);
                }
            }
        }
    }

    private static String extractJsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String extractJsonIntOrString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"?([0-9]+)\"?").matcher(json);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String normalizeOsArg(String rawOs, int sdk) {
        if (rawOs != null && !rawOs.isEmpty()) {
            String lower = rawOs.toLowerCase(Locale.ROOT);
            if (lower.startsWith("miui")) return "miui14";
            if (lower.startsWith("hyperos")) return "hyperos";
        }
        return sdk == 33 ? "miui14" : "hyperos";
    }

    private static TestResult runFixtureTest(String archetypeId, File servicesSrc, File miuiServicesSrc, File patcherJar, File stageOut) {
        TestResult tr = new TestResult();
        tr.archetypeId = archetypeId;

        try {
            // Infer fallback OS profile from directory path, then override with version.json
            String osArg = "hyperos";
            String regionArg = "cn";
            String sdkArg = "36";

            if (archetypeId.contains("V14") || archetypeId.contains("TKUMIXM")) {
                osArg = "miui14";
                regionArg = "global";
                sdkArg = "33";
            } else if (archetypeId.contains("OS4") || archetypeId.contains("hyperos4")) {
                osArg = "hyperos";
                regionArg = "cn";
                sdkArg = "37";
            }

            File versionMeta = new File(servicesSrc.getParentFile(), "version.json");
            if (versionMeta.exists()) {
                try {
                    String meta = new String(java.nio.file.Files.readAllBytes(versionMeta.toPath()), StandardCharsets.UTF_8);
                    String metaSdk = extractJsonIntOrString(meta, "sdk");
                    String metaOs = extractJsonString(meta, "os");
                    String metaRegion = extractJsonString(meta, "region");

                    if (metaSdk != null && !metaSdk.isEmpty()) {
                        sdkArg = metaSdk;
                    }
                    int parsedSdk = 36;
                    try {
                        parsedSdk = Integer.parseInt(sdkArg);
                    } catch (NumberFormatException ignored) {}

                    if (metaOs != null && !metaOs.isEmpty()) {
                        osArg = normalizeOsArg(metaOs, parsedSdk);
                    } else if (metaSdk != null) {
                        osArg = parsedSdk == 33 ? "miui14" : "hyperos";
                    }

                    if (metaRegion != null && !metaRegion.isEmpty()) {
                        regionArg = metaRegion.toLowerCase(Locale.ROOT);
                    }
                } catch (Exception ignored) {
                }
            }

            int sdkInt = 36;
            try {
                sdkInt = Integer.parseInt(sdkArg);
            } catch (NumberFormatException ignored) {}
            boolean isHyperos = "hyperos".equalsIgnoreCase(osArg) || sdkInt >= 34;

            // Execute patcher via Java sub-process
            List<String> cmd = new ArrayList<>();
            cmd.add("java");
            cmd.add("-cp");
            cmd.add(System.getProperty("java.class.path"));
            cmd.add("com.hyperos.fcm.patcher.Main");
            cmd.add("--services"); cmd.add(servicesSrc.getAbsolutePath());
            cmd.add("--miui-services"); cmd.add(miuiServicesSrc.getAbsolutePath());
            cmd.add("--out-dir"); cmd.add(stageOut.getAbsolutePath());
            cmd.add("--patcher"); cmd.add(patcherJar.getAbsolutePath());
            cmd.add("--os"); cmd.add(osArg);
            cmd.add("--region"); cmd.add(regionArg);
            cmd.add("--sdk"); cmd.add(sdkArg);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.inheritIO();
            Process proc = pb.start();
            int exitCode = proc.waitFor();

            if (exitCode != 0) {
                tr.patchSuccess = false;
                tr.details += "Patcher rejected transaction (exit code " + exitCode + "). ";
                return tr;
            }
            tr.patchSuccess = true;

            File patchedServices = new File(stageOut, "services.jar");
            File patchedMiuiServices = new File(stageOut, "miui-services.jar");
            File patchReport = new File(stageOut, "patch_report.json");

            if (!patchedServices.exists() || !patchedMiuiServices.exists()) {
                tr.patchSuccess = false;
                tr.details += "Output JARs missing. ";
                return tr;
            }
            if (!patchReport.exists() || patchReport.length() == 0) {
                tr.patchSuccess = false;
                tr.details += "patch_report.json missing or empty. ";
                return tr;
            }
            String reportJson = new String(java.nio.file.Files.readAllBytes(patchReport.toPath()), StandardCharsets.UTF_8).trim();
            if (!reportJson.startsWith("{") || !reportJson.endsWith("}")
                    || !reportJson.contains("\"strategy\"")
                    || !reportJson.contains("\"vectors\"")
                    || !reportJson.contains("\"v1\"")
                    || !reportJson.contains("\"v9\"")
                    || !reportJson.contains("\"v21\"")) {
                tr.patchSuccess = false;
                tr.details += "patch_report.json malformed or missing required keys. ";
                return tr;
            }

            // Verify 4-Byte DEX Offset Alignment & Uncompressed Storage in ZIP
            tr.dex4ByteAligned = checkZipDexAlignment(patchedServices) && checkZipDexAlignment(patchedMiuiServices);
            if (!tr.dex4ByteAligned) {
                tr.details += "DEX alignment/storage check failed (SIGBUS risk on ART). ";
            }

            // Verify Bytecode Linkage, Register Bounds, Stock-Aware Duplicate Classes, and 64K Tables
            tr.linkageVerified = LinkageVerifier.verifyJarLinkage(patchedServices, "Lcom/android/server/am/FcmWakeFilter", servicesSrc) &&
                                 LinkageVerifier.verifyJarLinkage(patchedMiuiServices, "Lcom/android/server/am/FcmWakeFilter", miuiServicesSrc);
            if (!tr.linkageVerified) {
                tr.details += "Bytecode linkage/structural integrity check failed. ";
            }

            // Verify Semantic Vector Hook Invariants
            tr.semanticVerified = verifySemanticInvariants(patchedServices, patchedMiuiServices, miuiServicesSrc, isHyperos, tr);
            if (!tr.semanticVerified) {
                tr.details += "Semantic vector verification failed. ";
            }

        } catch (Exception e) {
            tr.patchSuccess = false;
            tr.details += "Exception during test: " + e.getMessage() + " ";
        }

        return tr;
    }

    private static boolean readsIsInternationalBuild(Method m) {
        if (m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof FieldReference) {
                    FieldReference fr = (FieldReference) ref;
                    if ("IS_INTERNATIONAL_BUILD".equals(fr.getName()) && fr.getDefiningClass().contains("Build")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsLiteralOne(Method m) {
        if (m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if ((ins.getOpcode() == Opcode.CONST_4 || ins.getOpcode() == Opcode.CONST_16)
                    && ins instanceof NarrowLiteralInstruction
                    && ((NarrowLiteralInstruction) ins).getNarrowLiteral() == 1) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsString(Method m, String value) {
        if (m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof StringReference && value.equals(((StringReference) ref).getString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int countFcmFilterCalls(Method m, String... methodNames) {
        if (m.getImplementation() == null) return 0;
        Set<String> allowed = new HashSet<>(Arrays.asList(methodNames));
        int count = 0;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof MethodReference) {
                    MethodReference mr = (MethodReference) ref;
                    if ("Lcom/android/server/am/FcmWakeFilter;".equals(mr.getDefiningClass())
                            && (allowed.isEmpty() || allowed.contains(mr.getName()))) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static boolean callsFcmFilter(Method m, String... methodNames) {
        return countFcmFilterCalls(m, methodNames) > 0;
    }

    private static boolean isEligibleUnfoldTarget(Method m) {
        if (m.getImplementation() == null || !"Z".equals(m.getReturnType())) return false;
        String name = m.getName();
        if (!("isFoldNotification".equals(name) || "shouldFoldNotification".equals(name)
                || "isNeedFold".equals(name) || "shouldFold".equals(name)
                || "isUnimportantNotification".equals(name) || "isUnimportant".equals(name)
                || "canFold".equals(name))) {
            return false;
        }
        int strCount = 0;
        boolean hasSbnOrRec = false;
        int paramRegs = (m.getAccessFlags() & 0x0008 /* STATIC */) != 0 ? 0 : 1;
        for (CharSequence pt : m.getParameterTypes()) {
            String t = pt.toString();
            paramRegs += ("J".equals(t) || "D".equals(t)) ? 2 : 1;
            if ("Ljava/lang/String;".equals(t)) strCount++;
            else if ("Landroid/service/notification/StatusBarNotification;".equals(t)
                    || "Lcom/android/server/notification/NotificationRecord;".equals(t)) {
                hasSbnOrRec = true;
            }
        }
        int locals = m.getImplementation().getRegisterCount() - paramRegs;
        return locals >= 1 && (hasSbnOrRec || strCount == 1);
    }

    private static List<String> getPolicyManagerClinitOpcodes(File miuiJar) throws IOException {
        List<String> sig = new ArrayList<>();
        MultiDexContainer<? extends DexBackedDexFile> c = DexFileFactory.loadDexContainer(miuiJar, null);
        for (String entry : c.getDexEntryNames()) {
            DexBackedDexFile df = c.getEntry(entry).getDexFile();
            for (ClassDef cd : df.getClasses()) {
                if ("Lcom/miui/server/greeze/PolicyManager;".equals(cd.getType())) {
                    for (Method m : cd.getMethods()) {
                        if ("<clinit>".equals(m.getName()) && m.getImplementation() != null) {
                            for (Instruction ins : m.getImplementation().getInstructions()) {
                                sig.add(ins.getOpcode().name);
                            }
                            return sig;
                        }
                    }
                }
            }
        }
        return sig;
    }

    private static boolean verifySemanticInvariants(File servicesJar, File miuiServicesJar, File stockMiuiServicesJar,
                                                    boolean isHyperos, TestResult tr) {
        try {
            MultiDexContainer<? extends DexBackedDexFile> servicesContainer =
                DexFileFactory.loadDexContainer(servicesJar, null);
            MultiDexContainer<? extends DexBackedDexFile> miuiContainer =
                DexFileFactory.loadDexContainer(miuiServicesJar, null);

            boolean foundVector1 = false;
            boolean foundVector2 = false;
            boolean foundVector3 = false;
            boolean foundVector4 = false;
            boolean hasNotifAttention = false;
            boolean foundVector5 = false;
            boolean foundVector7 = false;
            boolean playSoundLeftStock = true;
            boolean hasV14Target = false;
            boolean foundVector14 = false;
            boolean hasAurogonFilter = false;
            boolean foundVector9 = false;
            boolean hasIsGmsApp = false;
            boolean foundIsGmsAppStub = false;
            boolean foundVector17 = false;
            boolean foundVector18 = false;
            boolean foundVector19 = false;
            boolean hasForceStopEnable = false;
            boolean foundVector20 = false;
            boolean hasFoldPredicate = false;
            boolean foundVector21 = false;

            // Check services.jar
            for (String entry : servicesContainer.getDexEntryNames()) {
                DexBackedDexFile df = servicesContainer.getEntry(entry).getDexFile();
                for (ClassDef cd : df.getClasses()) {
                    String type = cd.getType();
                    if ("Lcom/android/server/am/BroadcastController;".equals(type)
                            || "Lcom/android/server/am/ActivityManagerService;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            if (m.getName().startsWith("broadcastIntentLocked")
                                    && callsFcmFilter(m, "applyFlags", "shouldAllowFcmBroadcast")) {
                                foundVector1 = true;
                            }
                        }
                    } else if ("Lcom/android/server/notification/NotificationAttentionHelper;".equals(type)) {
                        hasNotifAttention = true;
                        for (Method m : cd.getMethods()) {
                            if ("shouldMuteNotificationLocked".equals(m.getName())
                                    && callsFcmFilter(m, "shouldSuppressGrouping", "filterAlertRateLimited")) {
                                foundVector5 = true;
                            } else if ("buzzBeepBlinkLocked".equals(m.getName())
                                    && countFcmFilterCalls(m, "shouldCancelEffectsOnUpdate") >= 2) {
                                foundVector7 = true;
                            } else if ("playSound".equals(m.getName()) && m.getImplementation() != null) {
                                // CRITICAL #1 non-regression: playSound must NEVER bypass Silent/Vibrate/DND/in-call focus!
                                if (callsFcmFilter(m)) {
                                    playSoundLeftStock = false;
                                }
                            } else if ("isPoliteNotificationFeatureEnabled".equals(m.getName()) && m.getImplementation() != null) {
                                hasV14Target = true;
                                if (callsFcmFilter(m, "shouldBypassAlertRateLimit")) {
                                    foundVector14 = true;
                                }
                            }
                        }
                    }
                }
            }

            // Check miui-services.jar
            for (String entry : miuiContainer.getDexEntryNames()) {
                DexBackedDexFile df = miuiContainer.getEntry(entry).getDexFile();
                for (ClassDef cd : df.getClasses()) {
                    String type = cd.getType();

                    // Vector 2, Vector 3 & isGmsApp: GreezeManagerService
                    if ("Lcom/miui/server/greeze/GreezeManagerService;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            if (("isAllowBroadcast".equals(m.getName()) || "isNeedAllowRequest".equals(m.getName()))
                                    && callsFcmFilter(m)) {
                                foundVector2 = true;
                            } else if ("triggerGMSLimitAction".equals(m.getName()) && m.getImplementation() != null) {
                                Iterator<? extends Instruction> it = m.getImplementation().getInstructions().iterator();
                                if (it.hasNext() && it.next().getOpcode() == Opcode.RETURN_VOID) {
                                    foundVector3 = true;
                                }
                            } else if ("isGmsApp".equals(m.getName()) && "Z".equals(m.getReturnType())
                                    && m.getImplementation() != null) {
                                hasIsGmsApp = true;
                                Iterator<? extends Instruction> it = m.getImplementation().getInstructions().iterator();
                                if (it.hasNext()) {
                                    Instruction first = it.next();
                                    if (first.getOpcode() == Opcode.CONST_4
                                            && first instanceof NarrowLiteralInstruction
                                            && ((NarrowLiteralInstruction) first).getNarrowLiteral() == 0
                                            && it.hasNext() && it.next().getOpcode() == Opcode.RETURN) {
                                        foundIsGmsAppStub = true;
                                    }
                                }
                            }
                        }
                    }

                    // Vector 9: AurogonFilterManager.filter(I, String, I)Z -> FcmWakeFilter.shouldShieldFromFreeze
                    if ("Lcom/miui/server/greeze/AurogonFilterManager;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            List<? extends CharSequence> params = m.getParameterTypes();
                            if ("filter".equals(m.getName()) && "Z".equals(m.getReturnType())
                                    && params.size() == 3
                                    && "I".equals(params.get(0).toString())
                                    && "Ljava/lang/String;".equals(params.get(1).toString())
                                    && "I".equals(params.get(2).toString())
                                    && m.getImplementation() != null) {
                                hasAurogonFilter = true;
                                boolean callsShield = callsFcmFilter(m, "shouldShieldFromFreeze");
                                boolean hasReasonWrite = false;
                                for (Instruction ins : m.getImplementation().getInstructions()) {
                                    if (ins instanceof ReferenceInstruction) {
                                        Reference ref = ((ReferenceInstruction) ins).getReference();
                                        if (ref instanceof FieldReference
                                                && "mContinueReason".equals(((FieldReference) ref).getName())) {
                                            hasReasonWrite = true;
                                            break;
                                        }
                                    }
                                }
                                if (callsShield && hasReasonWrite) {
                                    foundVector9 = true;
                                }
                            }
                        }
                    }

                    // Vector 4: AutoStart C2DM Permission Bypass (must NOT still read IS_INTERNATIONAL_BUILD)
                    if ("Lcom/android/server/am/BroadcastQueueModernStubImpl;".equals(type)
                            || "Lcom/android/server/am/BroadcastQueueImpl;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            if ("checkApplicationAutoStart".equals(m.getName()) && m.getImplementation() != null) {
                                if (!readsIsInternationalBuild(m)
                                        && (callsFcmFilter(m, "shouldAllowC2dmAutoStart")
                                            || containsLiteralOne(m)
                                            || containsString(m, "com.google.android.c2dm.intent.RECEIVE"))) {
                                    foundVector4 = true;
                                }
                            }
                        }
                    }

                    // Vector 17: ActivityManagerServiceImpl.checkRunningCompatibility
                    if ("Lcom/android/server/am/ActivityManagerServiceImpl;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            if ("checkRunningCompatibility".equals(m.getName())
                                    && callsFcmFilter(m, "shouldAllowRunningCompatibility")) {
                                foundVector17 = true;
                            }
                        }
                    }

                    // Vector 14 (VibRateLimiter), Vector 18 & Vector 21: NotificationManagerServiceImpl / NotificationFilterHelper
                    if ("Lcom/android/server/notification/NotificationManagerServiceImpl;".equals(type)
                            || "Lcom/android/server/notification/NotificationFilterHelper;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            if ("checkFullScreenIntent".equals(m.getName())
                                    && callsFcmFilter(m, "shouldBypassFullScreenIntent")) {
                                foundVector18 = true;
                            }
                            if ("shouldSkipFrequentlyVib".equals(m.getName()) && m.getImplementation() != null) {
                                hasV14Target = true;
                                if (callsFcmFilter(m, "shouldBypassAlertRateLimit")) {
                                    foundVector14 = true;
                                }
                            }
                            if (isEligibleUnfoldTarget(m)) {
                                hasFoldPredicate = true;
                            }
                            if (callsFcmFilter(m, "shouldPreventFold")) {
                                foundVector21 = true;
                            }
                        }
                    }

                    // Vector 19: AlarmManagerServiceStubImpl.init (must NOT still read IS_INTERNATIONAL_BUILD)
                    if ("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            if ("init".equals(m.getName()) && m.getImplementation() != null) {
                                if (!readsIsInternationalBuild(m) && containsLiteralOne(m)) {
                                    foundVector19 = true;
                                }
                            }
                        }
                    }

                    // Vector 20: ProcessManagerService.isForceStopEnable(ProcessRecord, int)Z
                    if ("Lcom/android/server/am/ProcessManagerService;".equals(type)) {
                        for (Method m : cd.getMethods()) {
                            List<? extends CharSequence> params = m.getParameterTypes();
                            if ("isForceStopEnable".equals(m.getName()) && "Z".equals(m.getReturnType())
                                    && params.size() == 2
                                    && "Lcom/android/server/am/ProcessRecord;".equals(params.get(0).toString())
                                    && "I".equals(params.get(1).toString())
                                    && m.getImplementation() != null) {
                                hasForceStopEnable = true;
                                if (callsFcmFilter(m, "shouldKeepNotificationsOnClean")) {
                                    foundVector20 = true;
                                }
                            }
                        }
                    }
                }
            }

            // Vector 8 non-regression: PolicyManager.<clinit> must remain stock (CN_MODEL preserved)
            boolean v8Preserved = true;
            if (isHyperos && stockMiuiServicesJar != null && stockMiuiServicesJar.exists()) {
                List<String> stockPm = getPolicyManagerClinitOpcodes(stockMiuiServicesJar);
                List<String> patchedPm = getPolicyManagerClinitOpcodes(miuiServicesJar);
                v8Preserved = stockPm.equals(patchedPm);
            }

            boolean ok = foundVector1 && foundVector2 && foundVector4;
            if (isHyperos) {
                ok = ok && foundVector3 && foundVector17 && foundVector18 && foundVector19 && v8Preserved && playSoundLeftStock;
                if (hasNotifAttention) {
                    ok = ok && foundVector5 && foundVector7;
                }
                if (hasV14Target) {
                    ok = ok && foundVector14;
                }
                if (hasAurogonFilter) {
                    ok = ok && foundVector9;
                }
                if (hasIsGmsApp) {
                    ok = ok && foundIsGmsAppStub;
                }
                if (hasForceStopEnable) {
                    ok = ok && foundVector20;
                }
                if (hasFoldPredicate) {
                    ok = ok && foundVector21;
                }
            }

            System.out.println("  -> Vectors: [V1=" + foundVector1 + ", V2=" + foundVector2
                + ", V3=" + foundVector3 + ", V4=" + foundVector4
                + ", V5=" + foundVector5 + ", V7=" + foundVector7
                + ", V8_untouched=" + v8Preserved + ", V9=" + foundVector9
                + ", V14=" + foundVector14 + (hasV14Target ? "" : "(n/a)")
                + ", playSoundStock=" + playSoundLeftStock
                + ", V17=" + foundVector17 + ", V18=" + foundVector18
                + ", V19=" + foundVector19 + ", V20=" + foundVector20
                + ", V21=" + foundVector21 + (hasFoldPredicate ? "" : "(n/a)")
                + ", isGmsApp=" + foundIsGmsAppStub + "]");

            if (!ok) {
                tr.details += "Semantic invariants missing: [V1=" + foundVector1 + ", V2=" + foundVector2
                    + ", V3=" + foundVector3 + ", V4=" + foundVector4
                    + ", V5=" + foundVector5 + ", V7=" + foundVector7
                    + ", V8_untouched=" + v8Preserved + ", V9=" + foundVector9
                    + ", V14=" + foundVector14 + ", playSoundStock=" + playSoundLeftStock
                    + ", V17=" + foundVector17 + ", V18=" + foundVector18
                    + ", V19=" + foundVector19 + ", V20=" + foundVector20 + ", V21=" + foundVector21
                    + ", isGmsApp=" + foundIsGmsAppStub + "]. ";
            }
            return ok;

        } catch (Exception e) {
            tr.details += "Semantic verification exception: " + e.getMessage() + ". ";
            return false;
        }
    }

    private static int readU16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static long readU32(byte[] b, int off) {
        return (b[off] & 0xffL)
            | ((b[off + 1] & 0xffL) << 8)
            | ((b[off + 2] & 0xffL) << 16)
            | ((b[off + 3] & 0xffL) << 24);
    }

    private static boolean checkZipDexAlignment(File jarFile) {
        try (RandomAccessFile raf = new RandomAccessFile(jarFile, "r")) {
            long fileLength = raf.length();
            long scanStart = Math.max(0, fileLength - 65558);
            int tailLen = (int) (fileLength - scanStart);
            byte[] tail = new byte[tailLen];
            raf.seek(scanStart);
            raf.readFully(tail);

            int eocdPos = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    eocdPos = i;
                    break;
                }
            }
            if (eocdPos < 0) {
                System.err.println("[!] ZIP EOCD not found in " + jarFile.getName());
                return false;
            }

            long cdSize = readU32(tail, eocdPos + 12);
            long cdOffset = readU32(tail, eocdPos + 16);
            byte[] cd = new byte[(int) cdSize];
            raf.seek(cdOffset);
            raf.readFully(cd);

            int p = 0;
            int dexCount = 0;
            while (p + 46 <= cd.length) {
                if (readU32(cd, p) != 0x02014b50L) break;
                int compressionMethod = readU16(cd, p + 10);
                int nameLen = readU16(cd, p + 28);
                int extraLen = readU16(cd, p + 30);
                int commentLen = readU16(cd, p + 32);
                long lfhOffset = readU32(cd, p + 42);
                String fileName = new String(cd, p + 46, nameLen, StandardCharsets.UTF_8);

                if (fileName.endsWith(".dex")) {
                    dexCount++;
                    if (compressionMethod != 0) {
                        System.err.println("[!] DEX file not STORED (uncompressed): " + fileName);
                        return false;
                    }
                    raf.seek(lfhOffset + 26);
                    int lfhNameLen = Short.reverseBytes(raf.readShort()) & 0xffff;
                    int lfhExtraLen = Short.reverseBytes(raf.readShort()) & 0xffff;
                    long dataOffset = lfhOffset + 30 + lfhNameLen + lfhExtraLen;
                    if (dataOffset % 4 != 0) {
                        System.err.println("[!] DEX file not 4-byte aligned: " + fileName + " at offset " + dataOffset);
                        return false;
                    }
                }
                p += 46 + nameLen + extraLen + commentLen;
            }
            return dexCount > 0;
        } catch (Exception e) {
            System.err.println("[!] Error checking DEX alignment: " + e.getMessage());
            return false;
        }
    }
}
