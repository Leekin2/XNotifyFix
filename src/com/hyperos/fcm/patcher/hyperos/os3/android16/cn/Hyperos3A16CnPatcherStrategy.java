package com.hyperos.fcm.patcher.hyperos.os3.android16.cn;

import com.hyperos.fcm.patcher.common.PatcherStrategy;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;

/**
 * Strategy implementation for Xiaomi HyperOS (Android 14-17 / SDK 34-37) China ROM.
 */
public class Hyperos3A16CnPatcherStrategy implements PatcherStrategy {

    private final int sdk;

    public Hyperos3A16CnPatcherStrategy() {
        this(36);
    }

    public Hyperos3A16CnPatcherStrategy(int sdk) {
        this.sdk = sdk > 0 ? sdk : 36;
    }

    @Override
    public String getStrategyName() {
        return getOsVersion() + " China (" + getAndroidVersion() + ")";
    }

    @Override
    public String getTargetRomDescription() {
        return "Xiaomi " + getOsVersion() + " China (BroadcastController + DomesticPolicyManager + ModernStub)";
    }

    @Override
    public String getOsVersion() {
        if (sdk >= 37) return "HyperOS 4.0";
        if (sdk == 36) return "HyperOS 3.0";
        if (sdk == 35) return "HyperOS 2.0";
        if (sdk == 34) return "HyperOS 1.0";
        return "HyperOS";
    }

    @Override
    public String getAndroidVersion() {
        if (sdk >= 37) return "Android 17 (SDK " + sdk + ")";
        if (sdk == 36) return "Android 16 (SDK 36)";
        if (sdk == 35) return "Android 15 (SDK 35)";
        if (sdk == 34) return "Android 14 (SDK 34)";
        return "Android (SDK " + sdk + ")";
    }

    @Override
    public String getRegion() {
        return "China";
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
