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
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class Main {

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
            if (args[i].startsWith("--") && i + 1 < args.length) {
                params.put(args[i].substring(2), args[i + 1]);
                i++;
            }
        }

        String servicesPath = params.get("services");
        String miuiServicesPath = params.get("miui-services");
        String outDirPath = params.get("out-dir");
        String patcherJarPath = params.get("patcher");
        String sdkArg = params.get("sdk");
        String osArg = params.get("os");
        String regionArg = params.get("region");

        if (servicesPath == null || miuiServicesPath == null || outDirPath == null) {
            System.err.println("Usage: dalvikvm -cp patcher.jar com.hyperos.fcm.patcher.Main " +
                "--services <services.jar> --miui-services <miui-services.jar> --out-dir <staging_dir> " +
                "[--patcher <patcher.jar>] [--sdk <api_level>] [--os <hyperos|miui14>] [--region <cn|global>]");
            System.exit(2);
        }

        File servicesSrc = new File(servicesPath);
        File miuiServicesSrc = new File(miuiServicesPath);
        File outDir = new File(outDirPath);
        File patcherJar = patcherJarPath != null ? new File(patcherJarPath) : null;

        if (!servicesSrc.exists() || !servicesSrc.isFile()) {
            System.err.println("[!] ERROR: Source services.jar does not exist: " + servicesPath);
            System.exit(2);
        }

        if (!miuiServicesSrc.exists() || !miuiServicesSrc.isFile()) {
            System.err.println("[!] ERROR: Source miui-services.jar does not exist: " + miuiServicesPath);
            System.exit(2);
        }

        if (!outDir.exists()) {
            outDir.mkdirs();
        }

        File stagedServicesDest = new File(outDir, "services.jar");
        File stagedMiuiDest = new File(outDir, "miui-services.jar");
        File patchReportFile = new File(outDir, "patch_report.json");
        if (stagedServicesDest.exists()) stagedServicesDest.delete();
        if (stagedMiuiDest.exists()) stagedMiuiDest.delete();
        if (patchReportFile.exists()) patchReportFile.delete();

        System.out.println("[*] Staging Directory: " + outDir.getAbsolutePath());
        System.out.println("[*] Target 1 (AOSP Framework): " + servicesSrc.getAbsolutePath() + " (" + (servicesSrc.length() / 1024 / 1024) + " MB)");
        System.out.println("[*] Target 2 (MIUI Framework): " + miuiServicesSrc.getAbsolutePath() + " (" + (miuiServicesSrc.length() / 1024 / 1024) + " MB)");

        // 1. Resolve Patcher Strategy
        PatcherStrategy strategy = resolveStrategy(servicesSrc, miuiServicesSrc, sdkArg, osArg, regionArg);
        System.out.println("[*] Detected OS:      " + strategy.getOsVersion() + " (" + strategy.getAndroidVersion() + ")");
        System.out.println("[*] Detected Region:  " + strategy.getRegion());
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
        printOptionalVector("Vector 5",  "Group & Rate-Limit Alert Filter",  v1Result.v5_group_alert_fix,       v1Result.v5_note);
        printOptionalVector("Vector 7",  "Anti-Mute On Update Engine",       v1Result.v7_anti_mute_update,      v1Result.v7_note);
        System.out.println("  [Vector 8] International Policy Mode:         " + (miuiResult.v8_policy_intl ? "PASS ✓  (" + miuiResult.v8_note + ")" : "DISABLED (Preserved CN_MODEL)"));
        boolean v14Passed = v1Result.v14_playsound_unthrottle || miuiResult.v14_playsound_unthrottle;
        String v14Note = combineNotes(v1Result.v14_note, miuiResult.v14_note);
        printOptionalVector("Vector 9",  "Aurogon GMS Freeze Shield",        miuiResult.v9_aurogon_filter,      miuiResult.v9_note);
        printOptionalVector("Vector 14", "Alert Rate-Limit Unthrottle",      v14Passed,                         v14Note);
        printOptionalVector("Vector 17", "Running Compatibility Filter",     miuiResult.v17_running_compat,     miuiResult.v17_note);
        printOptionalVector("Vector 18", "FullScreenIntent VoIP Filter",     miuiResult.v18_fullscreen_intent,  miuiResult.v18_note);
        printOptionalVector("Vector 19", "AlarmManager Global Whitelist",    miuiResult.v19_alarm_whitelist,    miuiResult.v19_note);
        printOptionalVector("Vector 20", "Keep Notifications On Clean",      miuiResult.v20_keep_notifications, miuiResult.v20_note);
        printOptionalVector("Vector 21", "Unimportant Notif Fold Shield",    miuiResult.v21_unfold_notif,       miuiResult.v21_note);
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

        int reportSdk = parseSdk(sdkArg);
        if (reportSdk <= 0) {
            reportSdk = (strategy instanceof Miui14A13GlobalPatcherStrategy) ? 33 : 36;
        }
        writePatchReport(patchReportFile, strategy, reportSdk, v1Result, miuiResult);

        System.out.println("[✓] TRANSACTION COMMITTED: 100% Patches Verified & Ready for Atomic Swap.");
        System.out.println("    - Staged services.jar: " + stagedServicesDest.length() + " bytes");
        System.out.println("    - Staged miui-services.jar: " + stagedMiuiDest.length() + " bytes");
        if (patchReportFile.exists()) {
            System.out.println("    - Patch Report: " + patchReportFile.getAbsolutePath());
        }
        System.out.println("=================================================");
        System.exit(0);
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
        try {
            return Integer.parseInt(sdkArg.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void writePatchReport(File reportFile, PatcherStrategy strategy, int sdk,
            PatchResult v1Result, PatchResult miuiResult) {
        File tmpFile = new File(reportFile.getParentFile(), reportFile.getName() + ".tmp");
        try {
            StringBuilder sb = new StringBuilder(1024);
            sb.append("{\n");
            sb.append("  \"strategy\": \"").append(jsonEscape(strategy.getStrategyName())).append("\",\n");
            sb.append("  \"sdk\": ").append(sdk).append(",\n");
            sb.append("  \"os\": \"").append(jsonEscape(strategy.getOsVersion())).append("\",\n");
            sb.append("  \"region\": \"").append(jsonEscape(strategy.getRegion())).append("\",\n");
            sb.append("  \"vectors\": {\n");
            appendVectorJson(sb, "v1", v1Result.v1_wake_flag ? "pass" : "skip", v1Result.v1_note, true);
            appendVectorJson(sb, "v2", miuiResult.v2_screenoff_thaw ? "pass" : "skip", miuiResult.v2_note, true);
            appendVectorJson(sb, "v3", miuiResult.v3_gms_quickfreeze ? "pass" : "skip", miuiResult.v3_note, true);
            appendVectorJson(sb, "v4", miuiResult.v4_autostart_bypass ? "pass" : "skip", miuiResult.v4_note, true);
            appendVectorJson(sb, "v5", v1Result.v5_group_alert_fix ? "pass" : "skip", v1Result.v5_note, true);
            appendVectorJson(sb, "v7", v1Result.v7_anti_mute_update ? "pass" : "skip", v1Result.v7_note, true);
            String v8Note = miuiResult.v8_policy_intl ? miuiResult.v8_note
                : ((strategy instanceof Miui14A13GlobalPatcherStrategy) ? "N/A on MIUI 14" : "Preserved CN_MODEL");
            appendVectorJson(sb, "v8", miuiResult.v8_policy_intl ? "pass" : "disabled", v8Note, true);
            boolean v14Passed = v1Result.v14_playsound_unthrottle || miuiResult.v14_playsound_unthrottle;
            String v14Note = combineNotes(v1Result.v14_note, miuiResult.v14_note);
            appendVectorJson(sb, "v9", miuiResult.v9_aurogon_filter ? "pass" : "skip", miuiResult.v9_note, true);
            appendVectorJson(sb, "v14", v14Passed ? "pass" : "skip", v14Note, true);
            appendVectorJson(sb, "v17", miuiResult.v17_running_compat ? "pass" : "skip", miuiResult.v17_note, true);
            appendVectorJson(sb, "v18", miuiResult.v18_fullscreen_intent ? "pass" : "skip", miuiResult.v18_note, true);
            appendVectorJson(sb, "v19", miuiResult.v19_alarm_whitelist ? "pass" : "skip", miuiResult.v19_note, true);
            appendVectorJson(sb, "v20", miuiResult.v20_keep_notifications ? "pass" : "skip", miuiResult.v20_note, true);
            appendVectorJson(sb, "v21", miuiResult.v21_unfold_notif ? "pass" : "skip", miuiResult.v21_note, false);
            sb.append("  }\n");
            sb.append("}\n");

            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            tmpFile.setReadable(true, false);
            if (!tmpFile.renameTo(reportFile)) {
                if (reportFile.exists()) {
                    reportFile.delete();
                }
                if (!tmpFile.renameTo(reportFile)) {
                    throw new IOException("Failed to rename " + tmpFile.getName() + " to " + reportFile.getName());
                }
            }
            reportFile.setReadable(true, false);
        } catch (Exception e) {
            System.err.println("  -> [WARNING] Failed to write patch_report.json: " + e.getMessage());
            if (tmpFile.exists()) {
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

        boolean isExplicitHyperOSArg = osArg != null && osArg.toLowerCase(Locale.ROOT).startsWith("hyperos");
        boolean isExplicitHyperOS = isExplicitHyperOSArg || (sdk >= 34);
        boolean isExplicitMIUI14Arg = "miui14".equalsIgnoreCase(osArg);
        boolean isExplicitMIUI14 = isExplicitMIUI14Arg || (sdk == 33);
        boolean isChina = "cn".equalsIgnoreCase(regionArg) || "china".equalsIgnoreCase(regionArg);
        boolean isGlobal = "global".equalsIgnoreCase(regionArg) || "eea".equalsIgnoreCase(regionArg);

        // Bytecode signature inspection
        boolean hasBroadcastController = DexUtils.containerHasClass(servicesJar, "Lcom/android/server/am/BroadcastController;");
        boolean hasDomesticPolicy = DexUtils.containerHasClass(miuiServicesJar, "Lcom/miui/server/greeze/DomesticPolicyManager;");
        boolean hasAms = DexUtils.containerHasClass(servicesJar, "Lcom/android/server/am/ActivityManagerService;");

        // 0. Honor explicit --os miui14 (or --sdk 33 without --os hyperos*) before bytecode heuristics
        if (isExplicitMIUI14Arg || (sdk == 33 && !isExplicitHyperOSArg && !hasBroadcastController)) {
            return new Miui14A13GlobalPatcherStrategy();
        }

        // 1. HyperOS Evaluation (Only HyperOS China is implemented)
        if (isExplicitHyperOS || hasBroadcastController || hasDomesticPolicy) {
            if (isGlobal && !isChina) {
                System.err.println("[!] ERROR: HyperOS Global patcher is not available (only HyperOS China is currently supported).");
                System.exit(1);
            }
            return new Hyperos3A16CnPatcherStrategy(sdk);
        }

        // 2. Fallback Evaluation (Android 13 / Legacy Frameworks)
        if (isExplicitMIUI14 || hasAms) {
            return new Miui14A13GlobalPatcherStrategy();
        }

        System.err.println("[!] ERROR: Unrecognized framework structure. Supported target: HyperOS China.");
        System.exit(1);
        return null;
    }
}
