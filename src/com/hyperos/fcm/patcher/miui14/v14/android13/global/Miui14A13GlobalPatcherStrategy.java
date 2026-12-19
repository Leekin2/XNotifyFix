package com.hyperos.fcm.patcher.miui14.v14.android13.global;

import com.hyperos.fcm.patcher.common.PatcherStrategy;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;
import java.util.Locale;

/**
 * Strategy implementation for Xiaomi MIUI 14 (Android 13 / SDK 33) Global / EEA / China ROM.
 */
public class Miui14A13GlobalPatcherStrategy implements PatcherStrategy {

    private final int sdk;
    private final String osVersion;
    private final String region;

    public Miui14A13GlobalPatcherStrategy() {
        this(33, null, "Global");
    }

    public Miui14A13GlobalPatcherStrategy(int sdk) {
        this(sdk, null, "Global");
    }

    public Miui14A13GlobalPatcherStrategy(int sdk, String regionArg) {
        this(sdk, null, regionArg);
    }

    public Miui14A13GlobalPatcherStrategy(int sdk, String osArg, String regionArg) {
        this.sdk = sdk > 0 ? sdk : 33;
        this.osVersion = normalizeOsVersion(osArg);
        this.region = normalizeRegion(regionArg);
    }

    private static String normalizeOsVersion(String osArg) {
        if (osArg == null) return "MIUI 14";
        String trimmed = osArg.trim();
        if (trimmed.isEmpty()) return "MIUI 14";
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals("miui") || lower.equals("miui14") || lower.equals("miui 14")) {
            return "MIUI 14";
        }
        if (lower.startsWith("hyperos")) {
            String suffix = trimmed.substring(7).trim();
            if (suffix.isEmpty()) return "HyperOS";
            if (suffix.matches("[0-9]+")) return "HyperOS " + suffix + ".0";
            return "HyperOS " + suffix;
        }
        return trimmed;
    }

    private static String normalizeRegion(String regionArg) {
        if (regionArg == null) return "Global";
        String trimmed = regionArg.trim();
        if (trimmed.isEmpty()) return "Global";
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals("global")) return "Global";
        if (lower.equals("eea")) return "EEA";
        if (lower.equals("cn") || lower.equals("china")) return "China";
        if (lower.equals("in") || lower.equals("india")) return "India";
        if (lower.equals("ru") || lower.equals("russia")) return "Russia";
        if (lower.equals("tw") || lower.equals("taiwan")) return "Taiwan";
        if (lower.equals("id") || lower.equals("indonesia")) return "Indonesia";
        if (lower.equals("tr") || lower.equals("turkey")) return "Turkey";
        if (lower.equals("jp") || lower.equals("japan")) return "Japan";
        return trimmed;
    }

    @Override
    public String getStrategyName() {
        return osVersion + " " + region + " (" + getAndroidVersion() + ")";
    }

    @Override
    public String getTargetRomDescription() {
        return "Xiaomi " + osVersion + " " + region
            + " (ActivityManagerService + GreezeManagerService Screen-OFF Thaw)";
    }

    @Override
    public String getOsVersion() {
        return osVersion;
    }

    @Override
    public String getAndroidVersion() {
        if (sdk >= 33) return "Android " + (sdk - 20) + " (SDK " + sdk + ")";
        if (sdk == 32) return "Android 12L (SDK 32)";
        if (sdk == 31) return "Android 12 (SDK 31)";
        return "Android (SDK " + sdk + ")";
    }

    @Override
    public String getRegion() {
        return region;
    }

    @Override
    public PatchResult patchServices(File sourceJar, File destJar, File workDir, File patcherJar) {
        return Miui14A13GlobalServicesPatcher.patchServicesJar(sourceJar, destJar, workDir, patcherJar);
    }

    @Override
    public PatchResult patchMiuiServices(File sourceJar, File destJar, File workDir, File patcherJar) {
        return Miui14A13GlobalMiuiServicesPatcher.patchMiuiServicesJar(sourceJar, destJar, workDir, patcherJar);
    }
}
