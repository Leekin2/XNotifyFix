package com.hyperos.fcm.patcher.hyperos.os3.android16.cn;

import com.hyperos.fcm.patcher.common.PatcherStrategy;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;
import java.util.Locale;

/**
 * Strategy implementation for Xiaomi HyperOS (Android 14+ / SDK 34+) China ROM.
 */
public class Hyperos3A16CnPatcherStrategy implements PatcherStrategy {

    private final int sdk;
    private final String osVersionOverride;
    private final String region;

    public Hyperos3A16CnPatcherStrategy() {
        this(36, null, "China");
    }

    public Hyperos3A16CnPatcherStrategy(int sdk) {
        this(sdk, null, "China");
    }

    public Hyperos3A16CnPatcherStrategy(int sdk, String osArg) {
        this(sdk, osArg, "China");
    }

    public Hyperos3A16CnPatcherStrategy(int sdk, String osArg, String regionArg) {
        this.sdk = sdk > 0 ? sdk : 0;
        this.osVersionOverride = normalizeOsOverride(osArg);
        this.region = normalizeRegion(regionArg);
    }

    private static String normalizeOsOverride(String osArg) {
        if (osArg == null) return null;
        String trimmed = osArg.trim();
        if (trimmed.isEmpty()) return null;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("hyperos")) {
            String suffix = trimmed.substring(7).trim();
            if (suffix.isEmpty()) return null;
            if (suffix.matches("[0-9]+")) {
                return "HyperOS " + suffix + ".0";
            }
            if (suffix.matches("[0-9]+(\\.[0-9]+)+")) {
                return "HyperOS " + suffix;
            }
            return "HyperOS " + suffix;
        }
        return null;
    }

    private static String normalizeRegion(String regionArg) {
        if (regionArg == null) return "China";
        String trimmed = regionArg.trim();
        if (trimmed.isEmpty()) return "China";
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals("cn") || lower.equals("china")) return "China";
        if (lower.equals("global")) return "Global";
        if (lower.equals("eea")) return "EEA";
        return trimmed;
    }

    @Override
    public String getStrategyName() {
        return getOsVersion() + " " + getRegion() + " (" + getAndroidVersion() + ")";
    }

    @Override
    public String getTargetRomDescription() {
        return "Xiaomi " + getOsVersion() + " " + getRegion()
            + " (BroadcastController + GreezeManagerService + ModernStub)";
    }

    @Override
    public String getOsVersion() {
        if (osVersionOverride != null) return osVersionOverride;
        if (sdk == 37) return "HyperOS 4.0";
        if (sdk == 36) return "HyperOS 3.0";
        if (sdk == 35) return "HyperOS 2.0";
        if (sdk == 34 || sdk == 33) return "HyperOS 1.0";
        return "HyperOS";
    }

    @Override
    public String getAndroidVersion() {
        if (sdk >= 33) return "Android " + (sdk - 20) + " (SDK " + sdk + ")";
        if (sdk > 0) return "Android (SDK " + sdk + ")";
        return "Android (SDK unknown)";
    }

    @Override
    public String getRegion() {
        return region;
    }

    @Override
    public PatchResult patchServices(File sourceJar, File destJar, File workDir, File patcherJar) {
        return Hyperos3A16CnServicesPatcher.patchServicesJar(sourceJar, destJar, workDir, patcherJar);
    }

    @Override
    public PatchResult patchMiuiServices(File sourceJar, File destJar, File workDir, File patcherJar) {
        return Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(sourceJar, destJar, workDir, patcherJar);
    }
}
