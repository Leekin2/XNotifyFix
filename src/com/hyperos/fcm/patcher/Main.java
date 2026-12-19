package com.hyperos.fcm.patcher;

import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.LinkageVerifier;
import com.hyperos.fcm.patcher.common.PatchResult;
import com.hyperos.fcm.patcher.common.PatcherStrategy;
import com.hyperos.fcm.patcher.hyperos.os3.android16.cn.Hyperos3A16CnPatcherStrategy;
import com.hyperos.fcm.patcher.miui14.v14.android13.global.Miui14A13GlobalPatcherStrategy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.SyncFailedException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class Main {

    private static final String CLS_BROADCAST_CONTROLLER = "Lcom/android/server/am/BroadcastController;";
    private static final String CLS_DOMESTIC_POLICY = "Lcom/miui/server/greeze/DomesticPolicyManager;";
    private static final String CLS_AMS = "Lcom/android/server/am/ActivityManagerService;";

    private static final Set<String> KNOWN_OPTIONS = new HashSet<>(Arrays.asList(
        "services", "miui-services", "out-dir", "patcher", "sdk", "os", "region"
    ));

    private static void printUsage() {
        System.err.println("Usage: dalvikvm -cp patcher.jar com.hyperos.fcm.patcher.Main " +
            "--services <services.jar> --miui-services <miui-services.jar> --out-dir <staging_dir> " +
            "[--patcher <patcher.jar>] [--sdk <api_level>] [--os <hyperos|miui14>] [--region <cn|global>]");
    }

    private static boolean isSameFile(File a, File b) {
        if (a == null || b == null) return false;
        try {
            return a.getCanonicalFile().equals(b.getCanonicalFile());
        } catch (IOException e) {
            return a.getAbsoluteFile().equals(b.getAbsoluteFile());
        }
    }

    private static boolean isChinaRegion(String regionNorm) {
        if (regionNorm == null || regionNorm.isEmpty()) return false;
        return "cn".equals(regionNorm)
            || "china".equals(regionNorm)
            || "cn_model".equals(regionNorm)
            || regionNorm.endsWith("cnxm");
    }

    private static int inferSdkFromOsArg(String osNorm) {
        if (osNorm == null || osNorm.isEmpty()) return 0;
        if ("miui14".equals(osNorm)) return 33;
        if (osNorm.startsWith("hyperos4")) return 37;
        if (osNorm.startsWith("hyperos3")) return 36;
        if (osNorm.startsWith("hyperos2")) return 35;
        if (osNorm.startsWith("hyperos1")) return 34;
        return 0;
    }

    public static void main(String[] args) {
        if (System.getProperty("os.name") == null) {
            System.setProperty("os.name", "Linux");
        }
        if (System.getProperty("os.arch") == null) {
            System.setProperty("os.arch", "aarch64");
        }

        System.out.println("=================================================");
        System.out.println("  Universal HyperOS FCM Multi-DEX Patcher        ");
        System.out.println("  Auto-Aligning On-Device Transactional Engine   ");
        System.out.println("=================================================");

        Map<String, String> params = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null || !arg.startsWith("--") || arg.length() <= 2) {
                System.err.println("[!] ERROR: Unexpected argument: " + arg);
                printUsage();
                System.exit(2);
            }
            String key;
            String value;
            int eq = arg.indexOf('=');
            if (eq > 2) {
                key = arg.substring(2, eq);
                value = arg.substring(eq + 1);
            } else {
                key = arg.substring(2);
                if (!KNOWN_OPTIONS.contains(key)) {
                    System.err.println("[!] ERROR: Unknown option: --" + key);
                    printUsage();
                    System.exit(2);
                }
                if (i + 1 >= args.length || (args[i + 1] != null && args[i + 1].startsWith("--"))) {
                    System.err.println("[!] ERROR: Missing value for option: --" + key);
                    printUsage();
                    System.exit(2);
                }
                value = args[++i];
            }
            if (!KNOWN_OPTIONS.contains(key)) {
                System.err.println("[!] ERROR: Unknown option: --" + key);
                printUsage();
                System.exit(2);
            }
            params.put(key, value);
        }

        String servicesPath = params.get("services");
        String miuiServicesPath = params.get("miui-services");
        String outDirPath = params.get("out-dir");
        String patcherJarPath = params.get("patcher");
        String sdkArg = params.get("sdk");
        String osArg = params.get("os");
        String regionArg = params.get("region");

        if (servicesPath == null || servicesPath.trim().isEmpty()
                || miuiServicesPath == null || miuiServicesPath.trim().isEmpty()
                || outDirPath == null || outDirPath.trim().isEmpty()) {
            printUsage();
            System.exit(2);
        }

        File servicesSrc = new File(servicesPath.trim());
        File miuiServicesSrc = new File(miuiServicesPath.trim());
        File outDir = new File(outDirPath.trim());
        File patcherJar = null;
        if (params.containsKey("patcher")) {
            if (patcherJarPath == null || patcherJarPath.trim().isEmpty()) {
                System.err.println("[!] ERROR: --patcher path must not be empty.");
                System.exit(2);
            }
            patcherJar = new File(patcherJarPath.trim());
            if (!patcherJar.exists() || !patcherJar.isFile()) {
                System.err.println("[!] ERROR: Specified --patcher JAR does not exist: " + patcherJarPath);
                System.exit(2);
            }
        }

        if (!servicesSrc.exists() || !servicesSrc.isFile()) {
            System.err.println("[!] ERROR: Source services.jar does not exist: " + servicesPath);
            System.exit(2);
        }

        if (!miuiServicesSrc.exists() || !miuiServicesSrc.isFile()) {
            System.err.println("[!] ERROR: Source miui-services.jar does not exist: " + miuiServicesPath);
            System.exit(2);
        }

        if (outDir.exists() && !outDir.isDirectory()) {
            System.err.println("[!] ERROR: --out-dir is not a directory: " + outDirPath);
            System.exit(2);
        }
        if (!outDir.exists() && !outDir.mkdirs() && !outDir.isDirectory()) {
            System.err.println("[!] ERROR: Failed to create --out-dir directory: " + outDirPath);
            System.exit(2);
        }

        File stagedServicesDest = new File(outDir, "services.jar");
        File stagedMiuiDest = new File(outDir, "miui-services.jar");
        File patchReportFile = new File(outDir, "patch_report.json");

        // Canonical source==dest guard before touching any destination path so stock JARs are never deleted.
        if (isSameFile(servicesSrc, stagedServicesDest)
                || isSameFile(servicesSrc, stagedMiuiDest)
                || isSameFile(miuiServicesSrc, stagedServicesDest)
                || isSameFile(miuiServicesSrc, stagedMiuiDest)) {
            System.err.println("[!] ERROR: --out-dir overlaps source JAR path(s); refusing to delete or overwrite stock JARs.");
            System.exit(2);
        }

        if (stagedServicesDest.exists()) stagedServicesDest.delete();
        if (stagedMiuiDest.exists()) stagedMiuiDest.delete();
        if (patchReportFile.exists()) patchReportFile.delete();

        System.out.println("[*] Staging Directory: " + outDir.getAbsolutePath());
        System.out.println("[*] Target 1 (AOSP Framework): " + servicesSrc.getAbsolutePath() + " (" + (servicesSrc.length() / 1024 / 1024) + " MB)");
        System.out.println("[*] Target 2 (MIUI Framework): " + miuiServicesSrc.getAbsolutePath() + " (" + (miuiServicesSrc.length() / 1024 / 1024) + " MB)");

        // 1. Resolve Patcher Strategy
        String osNorm = osArg != null ? osArg.trim().toLowerCase(Locale.ROOT) : "";
        String regionNorm = regionArg != null ? regionArg.trim().toLowerCase(Locale.ROOT) : "";
        int parsedSdk = parseSdk(sdkArg);
        PatcherStrategy strategy = resolveStrategy(servicesSrc, miuiServicesSrc, sdkArg, osArg, regionArg);
        boolean isMiui14 = (strategy instanceof Miui14A13GlobalPatcherStrategy)
            || "MIUI 14".equalsIgnoreCase(strategy.getOsVersion());
        String effectiveRegion = (isMiui14 && isChinaRegion(regionNorm)) ? "China" : strategy.getRegion();

        System.out.println("[*] Detected OS:      " + strategy.getOsVersion() + " (" + strategy.getAndroidVersion() + ")");
        System.out.println("[*] Detected Region:  " + effectiveRegion);
        System.out.println("[*] Active Strategy:  " + strategy.getStrategyName());
        System.out.println("[*] Profile Target:   " + strategy.getTargetRomDescription());
        System.out.println("-------------------------------------------------");

        // 2. Execute Phase 1: services.jar
        System.out.println("[*] Phase 1/2: Processing services.jar...");
        PatchResult v1Result = strategy.patchServices(servicesSrc, stagedServicesDest, outDir, patcherJar);

        // 3. Execute Phase 2: miui-services.jar
        System.out.println("-------------------------------------------------");
        System.out.println("[*] Phase 2/2: Processing miui-services.jar...");
        PatchResult miuiResult = strategy.patchMiuiServices(miuiServicesSrc, stagedMiuiDest, outDir, patcherJar);

        // 4. Multi-Vector Verification Checklist
        System.out.println("=================================================");
        System.out.println("      TRANSACTION VERIFICATION CHECKLIST         ");
        System.out.println("=================================================");
        System.out.println("  [Vector 1] Dynamic FCM Wake Filter (0x20):    " + (v1Result.v1_wake_flag ? "PASS ✓" : "FAIL ✗") +
            (v1Result.v1_note.isEmpty() ? "" : "  (" + v1Result.v1_note + ")"));
        System.out.println("  [Vector 2] Screen-OFF Greeze Thaw Engine:     " + (miuiResult.v2_screenoff_thaw ? "PASS ✓" : "FAIL ✗") +
            (miuiResult.v2_note.isEmpty() ? "" : "  (" + miuiResult.v2_note + ")"));
        System.out.println("  [Vector 3] GMS Quick-Freeze Neutralizer:       " + (miuiResult.v3_gms_quickfreeze ? "PASS ✓" : "FAIL ✗") +
            (miuiResult.v3_note.isEmpty() ? "" : "  (" + miuiResult.v3_note + ")"));
        System.out.println("  [Vector 4] AutoStart C2DM Permission Bypass:   " + (miuiResult.v4_autostart_bypass ? "PASS ✓" : "FAIL ✗") +
            (miuiResult.v4_note.isEmpty() ? "" : "  (" + miuiResult.v4_note + ")"));
        String v5Note = optionalVectorNote(v1Result.v5_group_alert_fix, v1Result.v5_note, isMiui14);
        String v7Note = optionalVectorNote(v1Result.v7_anti_mute_update, v1Result.v7_note, isMiui14);
        String v8DisabledNote = isMiui14 ? "N/A on MIUI 14" : "Preserved CN_MODEL";
        String v9Note = optionalVectorNote(miuiResult.v9_aurogon_filter, miuiResult.v9_note, isMiui14);
        boolean v14Passed = v1Result.v14_playsound_unthrottle || miuiResult.v14_playsound_unthrottle;
        String v14Note = optionalVectorNote(v14Passed, combineNotes(v1Result.v14_note, miuiResult.v14_note), isMiui14);
        String v17Note = optionalVectorNote(miuiResult.v17_running_compat, miuiResult.v17_note, isMiui14);
        String v18Note = optionalVectorNote(miuiResult.v18_fullscreen_intent, miuiResult.v18_note, isMiui14);
        String v19Note = optionalVectorNote(miuiResult.v19_alarm_whitelist, miuiResult.v19_note, isMiui14);
        String v20Note = optionalVectorNote(miuiResult.v20_keep_notifications, miuiResult.v20_note, isMiui14);
        String v21Note = optionalVectorNote(miuiResult.v21_unfold_notif, miuiResult.v21_note, isMiui14);

        printOptionalVector("Vector 5",  "Group & Rate-Limit Alert Filter",  v1Result.v5_group_alert_fix,       v5Note);
        printOptionalVector("Vector 7",  "Anti-Mute On Update Engine",       v1Result.v7_anti_mute_update,      v7Note);
        System.out.println("  [Vector 8] International Policy Mode:         " + (miuiResult.v8_policy_intl ? "PASS ✓  (" + miuiResult.v8_note + ")" : "DISABLED (" + v8DisabledNote + ")"));
        printOptionalVector("Vector 9",  "Aurogon GMS Freeze Shield",        miuiResult.v9_aurogon_filter,      v9Note);
        printOptionalVector("Vector 14", "Alert Rate-Limit Unthrottle",      v14Passed,                         v14Note);
        printOptionalVector("Vector 17", "Running Compatibility Filter",     miuiResult.v17_running_compat,     v17Note);
        printOptionalVector("Vector 18", "FullScreenIntent VoIP Filter",     miuiResult.v18_fullscreen_intent,  v18Note);
        printOptionalVector("Vector 19", "AlarmManager Global Whitelist",    miuiResult.v19_alarm_whitelist,    v19Note);
        printOptionalVector("Vector 20", "Keep Notifications On Clean",      miuiResult.v20_keep_notifications, v20Note);
        printOptionalVector("Vector 21", "Unimportant Notif Fold Shield",    miuiResult.v21_unfold_notif,       v21Note);
        System.out.println("-------------------------------------------------");

        boolean allPassed = v1Result.success && miuiResult.success &&
                            v1Result.v1_wake_flag && miuiResult.isAllMiuiServicesSuccess();

        if (!allPassed) {
            System.err.println("[!] TRANSACTION REJECTED: Not all patch checkpoints passed.");
            if (!v1Result.success || !v1Result.v1_wake_flag) System.err.println("    [V1] " + v1Result.details);
            if (!miuiResult.success || !miuiResult.isAllMiuiServicesSuccess()) System.err.println("    [V2-4] " + miuiResult.details);
            System.err.println("[!] Cleaning up staged files. Stock system remains 100% untouched.");

            if (stagedServicesDest.exists()) stagedServicesDest.delete();
            if (stagedMiuiDest.exists()) stagedMiuiDest.delete();

            System.exit(1);
        }

        // 5. Validate output files exist and are non-empty (>1MB)
        if (!stagedServicesDest.exists() || stagedServicesDest.length() < 1000000 ||
            !stagedMiuiDest.exists() || stagedMiuiDest.length() < 1000000) {
            System.err.println("[!] ERROR: Output JAR files are missing or incomplete (< 1MB).");
            if (stagedServicesDest.exists()) stagedServicesDest.delete();
            if (stagedMiuiDest.exists()) stagedMiuiDest.delete();
            System.exit(1);
        }

        // 6. Bytecode Linkage & Referential Integrity Verification
        System.out.println("-------------------------------------------------");
        System.out.println("[*] Phase 3/3: Verifying Bytecode Linkage & Referential Integrity...");
        boolean servicesLinkageOk = LinkageVerifier.verifyJarLinkage(stagedServicesDest, "Lcom/android/server/am/FcmWakeFilter", servicesSrc);
        boolean miuiLinkageOk = LinkageVerifier.verifyJarLinkage(stagedMiuiDest, "Lcom/android/server/am/FcmWakeFilter", miuiServicesSrc);

        if (!servicesLinkageOk || !miuiLinkageOk) {
            System.err.println("[!] TRANSACTION REJECTED: Bytecode linkage failure detected.");
            System.err.println("    Prevented bootloop by aborting commit. Cleaning up staged files.");
            if (stagedServicesDest.exists()) stagedServicesDest.delete();
            if (stagedMiuiDest.exists()) stagedMiuiDest.delete();
            System.exit(1);
        }

        int reportSdk;
        if (isMiui14) {
            reportSdk = 33;
        } else if (parsedSdk > 0) {
            reportSdk = parsedSdk;
        } else {
            int inferred = inferSdkFromOsArg(osNorm);
            reportSdk = inferred > 0 ? inferred : 36;
        }
        writePatchReport(patchReportFile, strategy, effectiveRegion, reportSdk, isMiui14, v1Result, miuiResult);

        System.out.println("[✓] TRANSACTION COMMITTED: 100% Patches Verified & Ready for Atomic Swap.");
        System.out.println("    - Staged services.jar: " + stagedServicesDest.length() + " bytes");
        System.out.println("    - Staged miui-services.jar: " + stagedMiuiDest.length() + " bytes");
        if (patchReportFile.exists()) {
            System.out.println("    - Patch Report: " + patchReportFile.getAbsolutePath());
        }
        System.out.println("=================================================");
        System.exit(0);
    }

    private static String optionalVectorNote(boolean passed, String rawNote, boolean isMiui14) {
        if (rawNote != null && !rawNote.isEmpty()) {
            return rawNote;
        }
        if (!passed && isMiui14) {
            return "N/A on MIUI 14";
        }
        return "";
    }

    private static void printOptionalVector(String id, String title, boolean passed, String note) {
        String label = String.format(Locale.ROOT, "  [%s] %-35s ", id, title + ":");
        String suffix = (note != null && !note.isEmpty()) ? "  (" + note + ")" : "";
        if (passed) {
            System.out.println(label + "PASS ✓" + suffix);
        } else {
            System.out.println(label + "SKIP" + suffix);
        }
    }

    private static String combineNotes(String a, String b) {
        boolean hasA = a != null && !a.isEmpty();
        boolean hasB = b != null && !b.isEmpty();
        if (hasA && hasB) return a + " + " + b;
        return hasA ? a : (hasB ? b : "");
    }

    private static int parseSdk(String sdkArg) {
        if (sdkArg == null) return 0;
        String trimmed = sdkArg.trim();
        if (trimmed.isEmpty()) return 0;
        try {
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void writePatchReport(File reportFile, PatcherStrategy strategy, String effectiveRegion,
            int sdk, boolean isMiui14, PatchResult v1Result, PatchResult miuiResult) {
        File tmpFile = null;
        try {
            File parent = reportFile.getParentFile();
            tmpFile = File.createTempFile("." + reportFile.getName() + ".", ".tmp",
                parent != null ? parent : new File("."));

            StringBuilder sb = new StringBuilder(1024);
            sb.append("{\n");
            sb.append("  \"strategy\": \"").append(jsonEscape(strategy.getStrategyName())).append("\",\n");
            sb.append("  \"sdk\": ").append(sdk).append(",\n");
            sb.append("  \"os\": \"").append(jsonEscape(strategy.getOsVersion())).append("\",\n");
            sb.append("  \"region\": \"").append(jsonEscape(effectiveRegion)).append("\",\n");
            sb.append("  \"vectors\": {\n");
            appendVectorJson(sb, "v1", v1Result.v1_wake_flag ? "pass" : "skip", v1Result.v1_note, true);
            appendVectorJson(sb, "v2", miuiResult.v2_screenoff_thaw ? "pass" : "skip", miuiResult.v2_note, true);
            appendVectorJson(sb, "v3", miuiResult.v3_gms_quickfreeze ? "pass" : "skip", miuiResult.v3_note, true);
            appendVectorJson(sb, "v4", miuiResult.v4_autostart_bypass ? "pass" : "skip", miuiResult.v4_note, true);
            appendVectorJson(sb, "v5", v1Result.v5_group_alert_fix ? "pass" : "skip",
                optionalVectorNote(v1Result.v5_group_alert_fix, v1Result.v5_note, isMiui14), true);
            appendVectorJson(sb, "v7", v1Result.v7_anti_mute_update ? "pass" : "skip",
                optionalVectorNote(v1Result.v7_anti_mute_update, v1Result.v7_note, isMiui14), true);
            String v8Note = miuiResult.v8_policy_intl ? miuiResult.v8_note
                : (isMiui14 ? "N/A on MIUI 14" : "Preserved CN_MODEL");
            appendVectorJson(sb, "v8", miuiResult.v8_policy_intl ? "pass" : "disabled", v8Note, true);
            boolean v14Passed = v1Result.v14_playsound_unthrottle || miuiResult.v14_playsound_unthrottle;
            String v14Note = optionalVectorNote(v14Passed, combineNotes(v1Result.v14_note, miuiResult.v14_note), isMiui14);
            appendVectorJson(sb, "v9", miuiResult.v9_aurogon_filter ? "pass" : "skip",
                optionalVectorNote(miuiResult.v9_aurogon_filter, miuiResult.v9_note, isMiui14), true);
            appendVectorJson(sb, "v14", v14Passed ? "pass" : "skip", v14Note, true);
            appendVectorJson(sb, "v17", miuiResult.v17_running_compat ? "pass" : "skip",
                optionalVectorNote(miuiResult.v17_running_compat, miuiResult.v17_note, isMiui14), true);
            appendVectorJson(sb, "v18", miuiResult.v18_fullscreen_intent ? "pass" : "skip",
                optionalVectorNote(miuiResult.v18_fullscreen_intent, miuiResult.v18_note, isMiui14), true);
            appendVectorJson(sb, "v19", miuiResult.v19_alarm_whitelist ? "pass" : "skip",
                optionalVectorNote(miuiResult.v19_alarm_whitelist, miuiResult.v19_note, isMiui14), true);
            appendVectorJson(sb, "v20", miuiResult.v20_keep_notifications ? "pass" : "skip",
                optionalVectorNote(miuiResult.v20_keep_notifications, miuiResult.v20_note, isMiui14), true);
            appendVectorJson(sb, "v21", miuiResult.v21_unfold_notif ? "pass" : "skip",
                optionalVectorNote(miuiResult.v21_unfold_notif, miuiResult.v21_note, isMiui14), false);
            sb.append("  }\n");
            sb.append("}\n");

            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (SyncFailedException ignored) {
                }
            }
            tmpFile.setReadable(true, false);
            if (!tmpFile.renameTo(reportFile)) {
                Files.move(tmpFile.toPath(), reportFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            reportFile.setReadable(true, false);
        } catch (Exception e) {
            System.err.println("  -> [WARNING] Failed to write patch_report.json: " + e.getMessage());
            if (tmpFile != null && tmpFile.exists()) {
                tmpFile.delete();
            }
        }
    }

    private static void appendVectorJson(StringBuilder sb, String key, String status, String note, boolean comma) {
        sb.append("    \"").append(key).append("\": {\"status\": \"")
          .append(jsonEscape(status)).append("\", \"note\": \"")
          .append(jsonEscape(note == null ? "" : note)).append("\"}")
          .append(comma ? ",\n" : "\n");
    }

    private static String jsonEscape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }

    private static PatcherStrategy resolveStrategy(File servicesJar, File miuiServicesJar, String sdkArg, String osArg, String regionArg) {
        int sdk = parseSdk(sdkArg);
        if (sdk > 0 && sdk < 33) {
            System.err.println("[!] ERROR: Unsupported Android SDK level " + sdk + " (minimum supported: Android 13 / SDK 33).");
            System.exit(1);
        }

        String osNorm = osArg != null ? osArg.trim().toLowerCase(Locale.ROOT) : "";
        String regionNorm = regionArg != null ? regionArg.trim().toLowerCase(Locale.ROOT) : "";
        boolean hasRegion = !regionNorm.isEmpty();

        boolean isExplicitHyperOSArg = osNorm.startsWith("hyperos");
        boolean isExplicitMIUI14Arg = "miui14".equals(osNorm);
        boolean isExplicitHyperOS = isExplicitHyperOSArg || (sdk >= 34);
        boolean isExplicitMIUI14 = isExplicitMIUI14Arg || (sdk == 33);
        boolean isChina = isChinaRegion(regionNorm);
        // Any explicit non-China region code (global, eea, eu, in, tr, ru, tw, id, jp, mixm, euxm, etc.)
        boolean isGlobal = hasRegion && !isChina;

        // 0. Fast-path explicit CLI combinations without allocating 100MB+ scanning JARs unnecessarily.
        if (isExplicitMIUI14Arg) {
            return new Miui14A13GlobalPatcherStrategy();
        }
        if (isExplicitHyperOS) {
            if (isGlobal) {
                System.err.println("[!] ERROR: HyperOS Global patcher is not available for region '" + regionArg.trim()
                    + "' (only HyperOS China is currently supported).");
                System.exit(1);
            }
            if (!hasRegion && !DexUtils.containerHasClass(miuiServicesJar, CLS_DOMESTIC_POLICY)) {
                System.err.println("[!] ERROR: HyperOS Global patcher is not available (DomesticPolicyManager absent; "
                    + "only HyperOS China is currently supported).");
                System.exit(1);
            }
            int effectiveSdk = sdk > 0 ? sdk : inferSdkFromOsArg(osNorm);
            return new Hyperos3A16CnPatcherStrategy(effectiveSdk);
        }

        // 1. Lazy single-pass streaming scan of services.jar when OS/SDK is omitted or SDK == 33.
        Set<String> servicesClasses = DexUtils.findPresentClasses(
            servicesJar, Arrays.asList(CLS_BROADCAST_CONTROLLER, CLS_AMS));
        boolean hasBroadcastController = servicesClasses.contains(CLS_BROADCAST_CONTROLLER);
        boolean hasAms = servicesClasses.contains(CLS_AMS);

        // SDK 33 without BroadcastController is always MIUI 14 (Global or China)
        if (sdk == 33 && !hasBroadcastController) {
            return new Miui14A13GlobalPatcherStrategy();
        }

        // Pure bytecode heuristic: Android 13 MIUI 14 (including MIUI 14 CN which may also contain
        // DomesticPolicyManager) lacks BroadcastController but has ActivityManagerService.
        if (!hasBroadcastController && hasAms) {
            return new Miui14A13GlobalPatcherStrategy();
        }

        // 2. HyperOS Evaluation (BroadcastController present on Android 14+ / HyperOS)
        if (hasBroadcastController) {
            if (isGlobal) {
                System.err.println("[!] ERROR: HyperOS Global patcher is not available for region '" + regionArg.trim()
                    + "' (only HyperOS China is currently supported).");
                System.exit(1);
            }
            if (!isChina && !DexUtils.containerHasClass(miuiServicesJar, CLS_DOMESTIC_POLICY)) {
                System.err.println("[!] ERROR: HyperOS Global patcher is not available (DomesticPolicyManager absent; "
                    + "only HyperOS China is currently supported).");
                System.exit(1);
            }
            return new Hyperos3A16CnPatcherStrategy(sdk);
        }

        // 3. Fallback when services.jar lacked both BroadcastController and AMS
        if (isExplicitMIUI14) {
            return new Miui14A13GlobalPatcherStrategy();
        }
        if (DexUtils.containerHasClass(miuiServicesJar, CLS_DOMESTIC_POLICY)) {
            if (isGlobal) {
                System.err.println("[!] ERROR: HyperOS Global patcher is not available for region '" + regionArg.trim()
                    + "' (only HyperOS China is currently supported).");
                System.exit(1);
            }
            return new Hyperos3A16CnPatcherStrategy(sdk);
        }

        System.err.println("[!] ERROR: Unrecognized framework structure. Supported targets: HyperOS China / MIUI 14.");
        System.exit(1);
        return null;
    }
}
