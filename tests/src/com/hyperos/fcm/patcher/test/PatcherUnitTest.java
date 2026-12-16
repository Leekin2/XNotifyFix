package com.hyperos.fcm.patcher.test;

import android.content.ComponentName;
import android.content.Intent;
import android.os.FileObserver;
import com.android.server.am.FcmWakeFilter;
import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodParameter;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter;
import com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21s;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction23x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
import com.hyperos.fcm.patcher.common.AlignedJarRepacker;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.LinkageVerifier;
import com.hyperos.fcm.patcher.hyperos.os3.android16.cn.Hyperos3A16CnMiuiServicesPatcher;
import com.hyperos.fcm.patcher.hyperos.os3.android16.cn.Hyperos3A16CnServicesPatcher;

import java.io.*;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicLong;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Self-contained unit tests for FcmWakeFilter, LinkageVerifier, and AlignedJarRepacker.
 * Runs locally and in CI with zero ROM fixtures or Android device required.
 */
public class PatcherUnitTest {

    private static final String C2DM = "com.google.android.c2dm.intent.RECEIVE";
    private static final String C2DM_REG = "com.google.android.c2dm.intent.REGISTRATION";
    private static final String FILTER_PREFIX = "Lcom/android/server/am/FcmWakeFilter";
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("== Patcher & FcmWakeFilter Unit Tests ==");

        testFcmWakeFilter();
        testPatcherSafetyRegressions();
        testLinkageVerifier();
        testAlignedJarRepacker();

        if (failures > 0) {
            System.err.println("\n[FAIL] " + failures + " unit test assertion(s) failed.");
            System.exit(1);
        }
        System.out.println("\n[PASS] All PatcherUnitTest assertions hold.");
        System.exit(0);
    }

    private static void installTestSnapshot(int mode, Set<String> pkgs, Set<String> fsi,
                                            int keepMode, Set<String> keepPkgs,
                                            boolean groupFix, boolean antiMute, boolean unthrottle) throws Exception {
        installTestSnapshot(mode, pkgs, fsi, keepMode, keepPkgs, groupFix, antiMute, unthrottle,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
    }

    @SuppressWarnings("unchecked")
    private static void installTestSnapshot(int mode, Set<String> pkgs, Set<String> fsi,
                                            int keepMode, Set<String> keepPkgs,
                                            boolean groupFix, boolean antiMute, boolean unthrottle,
                                            boolean wakeGrace, int unfoldMode, Set<String> unfoldPkgs) throws Exception {
        // Prevent checkConfig() from resetting sConfig against missing /data/system/fcm_wake.conf
        Field obsField = FcmWakeFilter.class.getDeclaredField("sFileObserver");
        obsField.setAccessible(true);
        if (obsField.get(null) == null) {
            obsField.set(null, new FileObserver("/tmp", FileObserver.MODIFY) {
                @Override public void onEvent(int event, String path) {}
            });
        }
        Field modField = FcmWakeFilter.class.getDeclaredField("sLastModified");
        modField.setAccessible(true);
        modField.setLong(null, 1L);

        Field graceField = FcmWakeFilter.class.getDeclaredField("sWakeGraceUntil");
        graceField.setAccessible(true);
        ((Map<String, Long>) graceField.get(null)).clear();

        Class<?> snapClass = Class.forName("com.android.server.am.FcmWakeFilter$ConfigSnapshot");
        Constructor<?> ctor = snapClass.getDeclaredConstructor(
            int.class, Set.class, Set.class, int.class, Set.class,
            int.class, Set.class, boolean.class,
            boolean.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        Object snap = ctor.newInstance(
            mode,
            normalizedSet(pkgs),
            normalizedSet(fsi),
            keepMode,
            normalizedSet(keepPkgs),
            unfoldMode,
            normalizedSet(unfoldPkgs),
            wakeGrace,
            groupFix,
            antiMute,
            unthrottle
        );
        Field cfgField = FcmWakeFilter.class.getDeclaredField("sConfig");
        cfgField.setAccessible(true);
        cfgField.set(null, snap);
    }

    private static Set<String> normalizedSet(Set<String> in) {
        Set<String> out = new HashSet<>();
        for (String s : in) {
            out.add(s);
            out.add(s.toLowerCase(Locale.ROOT));
        }
        return Collections.unmodifiableSet(out);
    }

    private static void testFcmWakeFilter() throws Exception {
        System.out.println("-- FcmWakeFilter --");

        // basePackage helper
        expectEq("basePackage strips process suffix", "com.foo.bar", FcmWakeFilter.basePackage("com.foo.bar:remote"));
        expectEq("basePackage keeps plain package", "com.foo.bar", FcmWakeFilter.basePackage("com.foo.bar"));
        expectEq("basePackage handles null", null, FcmWakeFilter.basePackage(null));

        // getTargetPackage precedence: package -> component -> selector
        Intent byComp = new Intent(C2DM).setComponent(new ComponentName("com.comp.app", ".Receiver"));
        expectEq("getTargetPackage via ComponentName", "com.comp.app", FcmWakeFilter.getTargetPackage(byComp));
        Intent bySel = new Intent(C2DM);
        bySel.setSelector(new Intent().setPackage("com.sel.app"));
        expectEq("getTargetPackage via Selector", "com.sel.app", FcmWakeFilter.getTargetPackage(bySel));

        // MODE_ALL
        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_SELECTED, Collections.emptySet(), false, true, false);
        Intent c2dm = new Intent(C2DM).setPackage("com.any.app");
        FcmWakeFilter.applyFlags(c2dm);
        expectTrue("MODE_ALL adds 0x20 to C2DM", (c2dm.getFlags() & FcmWakeFilter.FLAG_INCLUDE_STOPPED_PACKAGES) != 0);

        Intent other = new Intent("android.intent.action.VIEW").setPackage("com.any.app");
        FcmWakeFilter.applyFlags(other);
        expectTrue("MODE_ALL ignores non-C2DM intent", other.getFlags() == 0);
        expectInt("MODE_ALL checkGreezeBroadcastAllow C2DM -> 1", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.any.app"));
        expectInt("MODE_ALL checkGreezeBroadcastAllow non-C2DM -> -1", -1, FcmWakeFilter.checkGreezeBroadcastAllow("android.intent.action.BOOT", "com.any.app"));
        expectTrue("MODE_ALL FSI remains strict opt-in (false when empty)", !FcmWakeFilter.shouldBypassFullScreenIntent("com.any.app"));

        // MODE_WHITELIST + Turkish Locale.ROOT test
        Locale savedLocale = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            Set<String> wl = new HashSet<>(Arrays.asList("com.example.chat", "com.example.INSTA"));
            Set<String> fsi = new HashSet<>(Collections.singletonList("com.example.VOIP"));
            Set<String> keep = new HashSet<>(Collections.singletonList("com.example.SIGNAL"));
            installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, wl, fsi,
                FcmWakeFilter.KEEP_SELECTED, keep, true, false, true);

            Intent allowed = new Intent(C2DM).setPackage("com.example.chat");
            FcmWakeFilter.applyFlags(allowed);
            expectTrue("WHITELIST allows listed pkg", (allowed.getFlags() & FcmWakeFilter.FLAG_INCLUDE_STOPPED_PACKAGES) != 0);

            Intent turkishCase = new Intent(C2DM).setPackage("com.example.insta");
            FcmWakeFilter.applyFlags(turkishCase);
            expectTrue("WHITELIST Locale.ROOT match under tr_TR", (turkishCase.getFlags() & FcmWakeFilter.FLAG_INCLUDE_STOPPED_PACKAGES) != 0);

            Intent blocked = new Intent(C2DM).setPackage("com.example.blocked");
            FcmWakeFilter.applyFlags(blocked);
            expectTrue("WHITELIST blocks unlisted pkg", blocked.getFlags() == 0);

            expectInt("WHITELIST Greeze allows subprocess", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.example.chat:push"));
            expectInt("WHITELIST Greeze denies unlisted", 0, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.example.blocked"));

            expectTrue("shouldAllowRunningCompatibility allowed", FcmWakeFilter.shouldAllowRunningCompatibility(new ComponentName("com.example.chat", ".Svc")));
            expectTrue("shouldAllowRunningCompatibility denied", !FcmWakeFilter.shouldAllowRunningCompatibility(new ComponentName("com.example.blocked", ".Svc")));
            expectTrue("shouldAllowRunningCompatibility null", !FcmWakeFilter.shouldAllowRunningCompatibility(null));

            // FSI opt-in under tr_TR
            expectTrue("FSI allows listed pkg under tr_TR", FcmWakeFilter.shouldBypassFullScreenIntent("com.example.voip"));
            expectTrue("FSI denies unlisted pkg", !FcmWakeFilter.shouldBypassFullScreenIntent("com.example.chat"));

            // KEEP_NOTIF=SELECTED under tr_TR
            expectTrue("KEEP_SELECTED keeps listed pkg under tr_TR", FcmWakeFilter.shouldKeepNotificationsOnClean("com.example.signal"));
            expectTrue("KEEP_SELECTED ignores unlisted pkg", !FcmWakeFilter.shouldKeepNotificationsOnClean("com.example.chat"));
            expectTrue("KEEP_SELECTED ignores null/empty", !FcmWakeFilter.shouldKeepNotificationsOnClean(""));

            // Alert hooks: groupFix=true, antiMute=false, unthrottle=true
            expectTrue("GROUP_ALERT_BYPASS=1 suppresses group mute", !FcmWakeFilter.shouldSuppressGrouping(true));
            expectTrue("ANTI_MUTE_UPDATE=0 preserves stock cancel", FcmWakeFilter.shouldCancelEffectsOnUpdate(true));
            expectTrue("ANTI_MUTE_UPDATE false stockCancel stays false", !FcmWakeFilter.shouldCancelEffectsOnUpdate(false));
            expectTrue("UNTHROTTLE_ALERT=1 unthrottles allowed pkg", !FcmWakeFilter.filterAlertRateLimited(true, "com.example.chat"));
            expectTrue("UNTHROTTLE_ALERT=1 keeps rate-limit for unlisted pkg", FcmWakeFilter.filterAlertRateLimited(true, "com.example.blocked"));
            expectTrue("filterAlertRateLimited stock=false stays false", !FcmWakeFilter.filterAlertRateLimited(false, "com.example.blocked"));

            // MIUI 14 thread-local Greeze flow + greeze_thawed counter + WAKE_GRACE stamp + ThreadLocal cleanup
            long beforeMiui14Thaw = FcmWakeFilter.getGreezeThawedCount();
            FcmWakeFilter.noteGreezeCallee("com.example.chat:remote");
            expectInt("MIUI14 GMS caller + whitelisted callee -> 1", 1, FcmWakeFilter.checkGreezeAllowRequest("com.google.android.gms"));
            expectTrue("MIUI14 checkGreezeAllowRequest increments greeze_thawed", FcmWakeFilter.getGreezeThawedCount() == beforeMiui14Thaw + 1);
            expectTrue("MIUI14 checkGreezeAllowRequest also stamps WAKE_GRACE", FcmWakeFilter.shouldShieldFromFreeze("com.example.chat"));
            FcmWakeFilter.noteGreezeCallee("com.example.chat");
            FcmWakeFilter.noteGreezeCallee(null);
            expectInt("noteGreezeCallee(null) clears ThreadLocal so subsequent check returns -1", -1, FcmWakeFilter.checkGreezeAllowRequest("com.google.android.gms"));
            FcmWakeFilter.noteGreezeCallee("com.example.blocked");
            expectInt("MIUI14 GMS caller + blocked callee -> 0", 0, FcmWakeFilter.checkGreezeAllowRequest("com.google.android.gms"));
            expectTrue("MIUI14 denied callee does not increment greeze_thawed", FcmWakeFilter.getGreezeThawedCount() == beforeMiui14Thaw + 1);
            FcmWakeFilter.noteGreezeCallee("com.example.chat");
            expectInt("MIUI14 non-GMS caller -> -1", -1, FcmWakeFilter.checkGreezeAllowRequest("com.other.caller"));
        } finally {
            Locale.setDefault(savedLocale);
        }

        // MODE_BLACKLIST + KEEP_ALL / KEEP_OFF + default alert flags
        installTestSnapshot(FcmWakeFilter.MODE_BLACKLIST,
            Collections.singleton("com.spam.app"), Collections.emptySet(),
            FcmWakeFilter.KEEP_ALL, Collections.emptySet(), false, true, false);
        expectInt("BLACKLIST blocks listed pkg", 0, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.spam.app"));
        expectInt("BLACKLIST allows unlisted pkg", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.good.app"));
        expectInt("BLACKLIST allows empty callee", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, ""));
        expectTrue("KEEP_ALL keeps any pkg", FcmWakeFilter.shouldKeepNotificationsOnClean("com.any.app"));
        expectTrue("GROUP_ALERT_BYPASS=0 preserves stock group mute", FcmWakeFilter.shouldSuppressGrouping(true));
        expectTrue("ANTI_MUTE_UPDATE=1 blocks stock cancel", !FcmWakeFilter.shouldCancelEffectsOnUpdate(true));
        expectTrue("UNTHROTTLE_ALERT=0 preserves stock rate limit", FcmWakeFilter.filterAlertRateLimited(true, "com.good.app"));

        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.singleton("com.example.signal"), false, true, false);
        expectTrue("KEEP_OFF never keeps notifications", !FcmWakeFilter.shouldKeepNotificationsOnClean("com.example.signal"));

        // Phase 3: c2dm.intent.REGISTRATION (ALL / WHITELIST / BLACKLIST)
        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        Intent regAll = new Intent(C2DM_REG).setPackage("com.any.app");
        FcmWakeFilter.applyFlags(regAll);
        expectTrue("MODE_ALL REGISTRATION adds 0x20", (regAll.getFlags() & FcmWakeFilter.FLAG_INCLUDE_STOPPED_PACKAGES) != 0);
        expectInt("MODE_ALL checkGreezeBroadcastAllow REGISTRATION -> 1", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM_REG, "com.any.app"));

        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.example.chat"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        Intent regAllow = new Intent(C2DM_REG).setPackage("com.example.chat");
        FcmWakeFilter.applyFlags(regAllow);
        expectTrue("WHITELIST REGISTRATION allows listed pkg", (regAllow.getFlags() & FcmWakeFilter.FLAG_INCLUDE_STOPPED_PACKAGES) != 0);
        expectInt("WHITELIST Greeze REGISTRATION allows listed pkg", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM_REG, "com.example.chat"));

        Intent regBlock = new Intent(C2DM_REG).setPackage("com.example.blocked");
        FcmWakeFilter.applyFlags(regBlock);
        expectTrue("WHITELIST REGISTRATION blocks unlisted pkg", regBlock.getFlags() == 0);
        expectInt("WHITELIST Greeze REGISTRATION blocks unlisted pkg", 0, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM_REG, "com.example.blocked"));

        installTestSnapshot(FcmWakeFilter.MODE_BLACKLIST, Collections.singleton("com.spam.app"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        expectInt("BLACKLIST Greeze REGISTRATION blocks listed pkg", 0, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM_REG, "com.spam.app"));
        expectInt("BLACKLIST Greeze REGISTRATION allows unlisted pkg", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM_REG, "com.good.app"));

        // Phase 3: 15s Post-C2DM Wake Grace Window (WAKE_GRACE=1 vs WAKE_GRACE=0)
        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.example.chat"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        expectTrue("shouldShieldFromFreeze always protects GMS", FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms"));
        expectTrue("shouldShieldFromFreeze false before any C2DM", !FcmWakeFilter.shouldShieldFromFreeze("com.example.chat"));
        FcmWakeFilter.applyFlags(new Intent(C2DM).setPackage("com.example.chat"));
        expectTrue("shouldShieldFromFreeze true during 15s grace window", FcmWakeFilter.shouldShieldFromFreeze("com.example.chat"));
        expectTrue("shouldShieldFromFreeze matches subprocess during grace window", FcmWakeFilter.shouldShieldFromFreeze("com.example.chat:push"));
        FcmWakeFilter.applyFlags(new Intent(C2DM).setPackage("com.example.blocked"));
        expectTrue("shouldShieldFromFreeze false for blocked pkg", !FcmWakeFilter.shouldShieldFromFreeze("com.example.blocked"));

        // WAKE_GRACE=0 disables app grace window while preserving GMS (and :persistent subprocess) shield
        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.example.chat"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            false, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        FcmWakeFilter.applyFlags(new Intent(C2DM).setPackage("com.example.chat"));
        expectTrue("WAKE_GRACE=0 disables app grace window", !FcmWakeFilter.shouldShieldFromFreeze("com.example.chat"));
        expectTrue("WAKE_GRACE=0 still shields GMS", FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms"));
        expectTrue("WAKE_GRACE=0 shields GMS :persistent subprocess", FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms:persistent"));

        // WAKE_GRACE >= 64 deterministic non-destructive eviction + sMaxWakeGraceUntil fast-path
        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        Field graceMapField = FcmWakeFilter.class.getDeclaredField("sWakeGraceUntil");
        graceMapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> graceMap = (Map<String, Long>) graceMapField.get(null);
        Field maxGraceField = FcmWakeFilter.class.getDeclaredField("sMaxWakeGraceUntil");
        maxGraceField.setAccessible(true);
        try {
            long baseNow = 100_000L;
            for (int i = 0; i < 66; i++) {
                System.setProperty("xnf.test.elapsedRealtime", Long.toString(baseNow + i * 100L));
                FcmWakeFilter.applyFlags(new Intent(C2DM).setPackage("com.evict.pkg" + i));
            }
            System.setProperty("xnf.test.elapsedRealtime", Long.toString(baseNow + 6_600L));
            expectInt("WAKE_GRACE map stays bounded at exact 64", 64, graceMap.size());
            expectTrue("WAKE_GRACE deterministically evicts oldest pkg0 and pkg1",
                !graceMap.containsKey("com.evict.pkg0") && !graceMap.containsKey("com.evict.pkg1"));
            expectTrue("WAKE_GRACE retains newer pkg2..pkg65 after eviction",
                FcmWakeFilter.shouldShieldFromFreeze("com.evict.pkg2")
                && FcmWakeFilter.shouldShieldFromFreeze("com.evict.pkg64")
                && FcmWakeFilter.shouldShieldFromFreeze("com.evict.pkg65"));
            // sMaxWakeGraceUntil fast-path: expired max deadline exits false immediately
            maxGraceField.setLong(null, 1L);
            expectTrue("sMaxWakeGraceUntil expired fast-path returns false", !FcmWakeFilter.shouldShieldFromFreeze("com.evict.pkg65"));
        } finally {
            System.clearProperty("xnf.test.elapsedRealtime");
            graceMap.clear();
            maxGraceField.setLong(null, 0L);
        }

        // Phase 3: Vector 21 UNFOLD_NOTIF / UNFOLD_PKG + Locale.ROOT
        Locale savedLocale2 = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                true, FcmWakeFilter.UNFOLD_OFF, Collections.singleton("com.example.MAIL"));
            expectTrue("UNFOLD_OFF never unfolds", !FcmWakeFilter.shouldPreventFold("com.example.mail"));

            installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                true, FcmWakeFilter.UNFOLD_SELECTED, Collections.singleton("com.example.MAIL"));
            expectTrue("UNFOLD_SELECTED matches listed pkg under tr_TR", FcmWakeFilter.shouldPreventFold("com.example.mail"));
            expectTrue("UNFOLD_SELECTED ignores unlisted pkg", !FcmWakeFilter.shouldPreventFold("com.example.other"));
            expectTrue("UNFOLD_SELECTED ignores null/empty", !FcmWakeFilter.shouldPreventFold(""));

            installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                true, FcmWakeFilter.UNFOLD_ALL, Collections.emptySet());
            expectTrue("UNFOLD_ALL unfolds any third-party pkg", FcmWakeFilter.shouldPreventFold("com.any.pkg"));
            expectTrue("UNFOLD_ALL exempts core android package", !FcmWakeFilter.shouldPreventFold("android"));
            expectTrue("UNFOLD_ALL exempts com.android.systemui", !FcmWakeFilter.shouldPreventFold("com.android.systemui"));
            expectTrue("UNFOLD_ALL ignores null", !FcmWakeFilter.shouldPreventFold(null));
        } finally {
            Locale.setDefault(savedLocale2);
        }

        // Phase 3 Stability (#115, #152): Directory FileObserver mask (no MODIFY, has MOVED_FROM/MOVED_TO),
        // IN_Q_OVERFLOW (path=null), MOVED_TO, unrelated file, DELETE_SELF, IN_IGNORED
        // + fast-path checkConfig avoidance + hook null/exception safety
        int watcherMask = extractWatcherMaskFromBytecode();
        expectTrue("startConfigWatcher mask omits MODIFY (0x02) to avoid /data/system wakeup storms",
            watcherMask > 0 && (watcherMask & FileObserver.MODIFY) == 0);
        expectTrue("startConfigWatcher mask includes MOVED_FROM (0x40) and MOVED_TO (0x80)",
            watcherMask > 0 && (watcherMask & 0x40) != 0 && (watcherMask & 0x80) != 0);

        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.obs.keep"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        Field obsField = FcmWakeFilter.class.getDeclaredField("sFileObserver");
        obsField.setAccessible(true);
        Field lastModField = FcmWakeFilter.class.getDeclaredField("sLastModified");
        lastModField.setAccessible(true);
        Field cfgField = FcmWakeFilter.class.getDeclaredField("sConfig");
        cfgField.setAccessible(true);
        Class<?> watcherClass = Class.forName("com.android.server.am.FcmWakeFilter$1");
        Constructor<?> watcherCtor = watcherClass.getDeclaredConstructor(String.class, int.class);
        watcherCtor.setAccessible(true);
        FileObserver realWatcher = (FileObserver) watcherCtor.newInstance("/data/system", watcherMask);
        obsField.set(null, realWatcher);
        lastModField.setLong(null, 12345L);
        Object snapBeforeObs = cfgField.get(null);

        // Unrelated file in /data/system must be ignored (0 I/O, sLastModified & sConfig unchanged)
        realWatcher.onEvent(0x80 /* MOVED_TO */, "packages.xml");
        expectTrue("FileObserver ignores unrelated file in /data/system",
            lastModField.getLong(null) == 12345L && cfgField.get(null) == snapBeforeObs);

        // IN_Q_OVERFLOW (0x4000) with path == null must still trigger reload before filename filter
        realWatcher.onEvent(0x4000 /* IN_Q_OVERFLOW */, null);
        expectTrue("FileObserver reloads on IN_Q_OVERFLOW (0x4000) even when path is null",
            lastModField.getLong(null) != 12345L);

        // Atomic mv -f (MOVED_TO) on fcm_wake.conf must trigger syncConfigInternal(true)
        lastModField.setLong(null, 12345L);
        realWatcher.onEvent(0x80 /* MOVED_TO */, "fcm_wake.conf");
        expectTrue("FileObserver triggers reload on MOVED_TO fcm_wake.conf",
            lastModField.getLong(null) != 12345L);

        // DELETE_SELF and IN_IGNORED clear sFileObserver so watcher can self-heal
        obsField.set(null, realWatcher);
        realWatcher.onEvent(FileObserver.DELETE_SELF, null);
        expectTrue("FileObserver clears sFileObserver on DELETE_SELF", obsField.get(null) == null);
        obsField.set(null, realWatcher);
        realWatcher.onEvent(0x8000 /* IN_IGNORED */, null);
        expectTrue("FileObserver clears sFileObserver on IN_IGNORED", obsField.get(null) == null);

        // Non-forced syncConfigInternal when file already absent (sLastModified==0) preserves custom snapshot;
        // and shouldCancelEffectsOnUpdate(false) fast-path does NOT call checkConfig()
        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.persist.app"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        Object customSnap = cfgField.get(null);
        obsField.set(null, null);
        lastModField.setLong(null, -1L);
        expectTrue("shouldCancelEffectsOnUpdate(false) fast-path skips checkConfig()",
            !FcmWakeFilter.shouldCancelEffectsOnUpdate(false) && cfgField.get(null) == customSnap);

        // Hook null/exception safety guards across all public entry points
        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_SELECTED, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        FcmWakeFilter.applyFlags(null);
        expectTrue("isAllowBroadcast((Intent)null) returns false safely", !FcmWakeFilter.isAllowBroadcast((Intent) null));
        expectTrue("isAllowBroadcast((String)null, null) returns false safely", !FcmWakeFilter.isAllowBroadcast((String) null, null));
        expectInt("checkGreezeBroadcastAllow(null, null) returns -1 safely", -1, FcmWakeFilter.checkGreezeBroadcastAllow(null, null));
        expectTrue("shouldShieldFromFreeze(null) returns false safely", !FcmWakeFilter.shouldShieldFromFreeze(null));
        expectTrue("shouldKeepNotificationsOnClean(null) returns false safely", !FcmWakeFilter.shouldKeepNotificationsOnClean(null));
        expectTrue("shouldBypassFullScreenIntent(null) returns false safely", !FcmWakeFilter.shouldBypassFullScreenIntent(null));
        expectTrue("shouldAllowRunningCompatibility(null) returns false safely", !FcmWakeFilter.shouldAllowRunningCompatibility(null));
        expectTrue("isPackageAllowed(null) returns false safely", !FcmWakeFilter.isPackageAllowed(null));
        expectTrue("isPackageInFilterSet(null) returns false safely", !FcmWakeFilter.isPackageInFilterSet(null));
        expectEq("getTargetPackage(null) returns null safely", null, FcmWakeFilter.getTargetPackage(null));

        // Phase 3: Live telemetry counters & dumpStatsToFile JSON format
        expectTrue("c2dm_allowed counter > 0", FcmWakeFilter.getC2dmAllowedCount() > 0);
        expectTrue("c2dm_blocked counter > 0", FcmWakeFilter.getC2dmBlockedCount() > 0);
        expectTrue("reg_allowed counter > 0", FcmWakeFilter.getRegAllowedCount() > 0);
        expectTrue("greeze_thawed counter > 0", FcmWakeFilter.getGreezeThawedCount() > 0);
        expectTrue("wake_grace_saved counter > 0", FcmWakeFilter.getWakeGraceSavedCount() > 0);
        expectTrue("anti_mute_saved counter > 0", FcmWakeFilter.getAntiMuteSavedCount() > 0);
        expectTrue("keep_notif_saved counter > 0", FcmWakeFilter.getKeepNotifSavedCount() > 0);
        expectTrue("unfold_saved counter > 0", FcmWakeFilter.getUnfoldSavedCount() > 0);

        File statsDir = Files.createTempDirectory("xnf_stats_dir_").toFile();
        File statsFile = new File(statsDir, "fcm_stats.json");
        try {
            expectTrue("dumpStatsToFile returns true", FcmWakeFilter.dumpStatsToFile(statsFile));
            String statsJson = new String(Files.readAllBytes(statsFile.toPath()), StandardCharsets.UTF_8).trim();
            expectTrue("stats JSON starts/ends with braces", statsJson.startsWith("{") && statsJson.endsWith("}"));
            String[] expectedKeys = {
                "\"uptime_ms\":", "\"c2dm_allowed\":", "\"c2dm_blocked\":", "\"reg_allowed\":",
                "\"greeze_thawed\":", "\"wake_grace_saved\":", "\"anti_mute_saved\":",
                "\"keep_notif_saved\":", "\"unfold_saved\":"
            };
            for (String key : expectedKeys) {
                expectTrue("stats JSON contains " + key, statsJson.contains(key));
            }
            File[] leftovers = statsDir.listFiles((d, name) -> name.startsWith("fcm_stats.json.tmp."));
            expectTrue("dumpStatsToFile leaves zero fcm_stats.json.tmp.* residue",
                leftovers == null || leftovers.length == 0);
        } finally {
            deleteRecursively(statsDir);
        }

        // XNF_DUMP_STATS calling UID guard via applyFlags(Intent, int callingUid) (#152)
        Field lastDumpField = FcmWakeFilter.class.getDeclaredField("sLastStatsDumpMs");
        lastDumpField.setAccessible(true);
        AtomicLong lastDump = (AtomicLong) lastDumpField.get(null);
        try {
            lastDump.set(0L);
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS), 10123);
            expectTrue("applyFlags(Intent, 10123) rejects unprivileged UID", lastDump.get() == 0L);

            lastDump.set(0L);
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS), -1);
            expectTrue("applyFlags(Intent, -1) rejects negative UID", lastDump.get() == 0L);

            for (int privUid : new int[] { 0, 1000, 2000 }) {
                lastDump.set(0L);
                FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS), privUid);
                expectTrue("applyFlags(Intent, " + privUid + ") accepts privileged UID", lastDump.get() > 0L);
            }

            // Legacy 1-arg overload still honors Binder.getCallingUid()
            lastDump.set(0L);
            System.setProperty("xnf.test.callingUid", "10123");
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS));
            expectTrue("legacy applyFlags(Intent) ignores unprivileged Binder UID 10123", lastDump.get() == 0L);
        } finally {
            System.clearProperty("xnf.test.callingUid");
        }
    }

    private static void testPatcherSafetyRegressions() throws Exception {
        System.out.println("-- Patcher Bytecode & Liveness Regressions --");
        java.lang.reflect.Method isDeadMethod = Hyperos3A16CnServicesPatcher.class.getDeclaredMethod(
            "isRegisterDeadAt", MutableMethodImplementation.class, int.class, int.class);
        isDeadMethod.setAccessible(true);

        // 1. _2ADDR instruction reads AND writes rA -> v0 must be LIVE (false), not DEAD!
        MutableMethodImplementation mut2Addr = new MutableMethodImplementation(new ImmutableMethodImplementation(
            2,
            Arrays.asList(
                new ImmutableInstruction12x(Opcode.ADD_INT_2ADDR, 0, 1),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)),
            null, null));
        boolean dead2Addr = (Boolean) isDeadMethod.invoke(null, mut2Addr, 0, 0);
        expectTrue("isRegisterDeadAt treats ADD_INT_2ADDR rA as LIVE", !dead2Addr);

        // 2. Wide register read (ADD_LONG v2, v0, v4) reads high half v1 -> v1 must be LIVE (false)!
        MutableMethodImplementation mutWide = new MutableMethodImplementation(new ImmutableMethodImplementation(
            6,
            Arrays.asList(
                new ImmutableInstruction23x(Opcode.ADD_LONG, 2, 0, 4),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)),
            null, null));
        boolean deadWideHi = (Boolean) isDeadMethod.invoke(null, mutWide, 0, 1);
        expectTrue("isRegisterDeadAt treats wide high-half v1 in ADD_LONG as LIVE", !deadWideHi);

        // 3. Enclosing TryBlock covering non-throwing startIdx whose handler reads v0 -> v0 must be LIVE (false)!
        ImmutableExceptionHandler catchHandler = new ImmutableExceptionHandler("Ljava/lang/Throwable;", 1);
        ImmutableTryBlock tryBlock = new ImmutableTryBlock(0, 1, Collections.singletonList(catchHandler));
        MutableMethodImplementation mutTry = new MutableMethodImplementation(new ImmutableMethodImplementation(
            2,
            Arrays.asList(
                new ImmutableInstruction10x(Opcode.RETURN_VOID), // code unit 0 (covered by try)
                new ImmutableInstruction11x(Opcode.RETURN, 0)),  // code unit 1 (catch handler reads v0)
            Collections.singletonList(tryBlock), null));
        boolean deadTry = (Boolean) isDeadMethod.invoke(null, mutTry, 0, 0);
        expectTrue("isRegisterDeadAt seeds enclosing TryBlock handler on startIdx", !deadTry);

        // 4. Pure write before return -> v0 is provably DEAD (true)
        MutableMethodImplementation mutDead = new MutableMethodImplementation(new ImmutableMethodImplementation(
            2,
            Arrays.asList(
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)),
            null, null));
        boolean deadPure = (Boolean) isDeadMethod.invoke(null, mutDead, 0, 0);
        expectTrue("isRegisterDeadAt proves pure write kills v0", deadPure);

        // 5. Vector 21 hookUnfoldPredicate prioritizes StatusBarNotification over String (e.g. channelId)
        java.lang.reflect.Method hookUnfold = Hyperos3A16CnMiuiServicesPatcher.class.getDeclaredMethod(
            "hookUnfoldPredicate", Method.class);
        hookUnfold.setAccessible(true);
        List<MethodParameter> foldParams = Arrays.asList(
            new ImmutableMethodParameter("Landroid/service/notification/StatusBarNotification;", Collections.emptySet(), "sbn"),
            new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), "channelId"));
        Method mockFold = new ImmutableMethod(
            "Lcom/android/server/notification/NotificationManagerServiceImpl;", "shouldFold", foldParams, "Z",
            AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(4, Arrays.asList(
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        Method patchedFold = (Method) hookUnfold.invoke(null, mockFold);
        expectTrue("hookUnfoldPredicate hooks (StatusBarNotification, String)Z", patchedFold != null);
        boolean calledSbnGetPkg = false;
        if (patchedFold != null && patchedFold.getImplementation() != null) {
            for (Instruction ins : patchedFold.getImplementation().getInstructions()) {
                if (ins instanceof ReferenceInstruction
                        && ((ReferenceInstruction) ins).getReference().toString().contains("StatusBarNotification;->getPackageName()")) {
                    calledSbnGetPkg = true;
                    break;
                }
            }
        }
        expectTrue("hookUnfoldPredicate prefers StatusBarNotification.getPackageName over String param", calledSbnGetPkg);

        // 6. DexUtils.findCallingUidParamIndex: named debug param & stripped AOSP (Z, Z, I, I) tuple (#153)
        List<MethodParameter> namedParams = Arrays.asList(
            new ImmutableMethodParameter("Landroid/content/Intent;", Collections.emptySet(), "intent"),
            new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), "resolvedType"),
            new ImmutableMethodParameter("I", Collections.emptySet(), "callingPid"),
            new ImmutableMethodParameter("I", Collections.emptySet(), "callingUid"));
        Method mNamed = new ImmutableMethod(
            "Lcom/android/server/am/BroadcastController;", "broadcastIntentLockedTraced", namedParams, "I",
            AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(), null);
        expectInt("findCallingUidParamIndex resolves debug-named callingUid", 3,
            DexUtils.findCallingUidParamIndex(mNamed, 0));

        List<MethodParameter> strippedParams = Arrays.asList(
            new ImmutableMethodParameter("Landroid/content/Intent;", Collections.emptySet(), null),
            new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
            new ImmutableMethodParameter("Z", Collections.emptySet(), null),
            new ImmutableMethodParameter("Z", Collections.emptySet(), null),
            new ImmutableMethodParameter("I", Collections.emptySet(), null),
            new ImmutableMethodParameter("I", Collections.emptySet(), null));
        Method mStripped = new ImmutableMethod(
            "Lcom/android/server/am/BroadcastController;", "broadcastIntentLockedTraced", strippedParams, "I",
            AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(), null);
        expectInt("findCallingUidParamIndex resolves stripped AOSP (Z,Z,I,I) tuple", 5,
            DexUtils.findCallingUidParamIndex(mStripped, 0));

        List<MethodParameter> noTupleParams = Arrays.asList(
            new ImmutableMethodParameter("Landroid/content/Intent;", Collections.emptySet(), null),
            new ImmutableMethodParameter("I", Collections.emptySet(), null));
        Method mNoTuple = new ImmutableMethod(
            "Lcom/android/server/am/BroadcastController;", "broadcastIntentLockedTraced", noTupleParams, "I",
            AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(), null);
        expectInt("findCallingUidParamIndex returns -1 when tuple missing", -1,
            DexUtils.findCallingUidParamIndex(mNoTuple, 0));

        // 7. V7 Hyperos3A16CnServicesPatcher.canHookClearGate (#153)
        java.lang.reflect.Method canHookGate = Hyperos3A16CnServicesPatcher.class.getDeclaredMethod(
            "canHookClearGate", MutableMethodImplementation.class, List.class, int.class, int.class);
        canHookGate.setAccessible(true);
        ImmutableMethodReference clearRef = new ImmutableMethodReference(
            "Lcom/android/server/notification/NotificationAttentionHelper;", "clearSoundLocked",
            Collections.emptyList(), "V");

        // 7a. Positive: if-eqz v2 -> skip; if-nez v1 -> skip; invoke-virtual clearSoundLocked; skip: return-void (v2 dead)
        MutableMethodImplementation gateOk = new MutableMethodImplementation(4);
        gateOk.addInstruction(new BuilderInstruction10x(Opcode.NOP));
        gateOk.addInstruction(new BuilderInstruction10x(Opcode.NOP));
        gateOk.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, clearRef));
        gateOk.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        Label skipOk = gateOk.newLabelForIndex(3);
        gateOk.replaceInstruction(0, new BuilderInstruction21t(Opcode.IF_EQZ, 2, skipOk));
        gateOk.replaceInstruction(1, new BuilderInstruction21t(Opcode.IF_NEZ, 1, skipOk));
        expectTrue("canHookClearGate accepts valid 2-branch gate with dead condReg",
            (Boolean) canHookGate.invoke(null, gateOk, gateOk.getInstructions(), 2, 2));

        // 7b. Negative: label targeting clearIdx directly -> rejected
        MutableMethodImplementation gateLabeled = new MutableMethodImplementation(4);
        gateLabeled.addInstruction(new BuilderInstruction10x(Opcode.NOP));
        gateLabeled.addInstruction(new BuilderInstruction10x(Opcode.NOP));
        gateLabeled.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, clearRef));
        gateLabeled.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        gateLabeled.newLabelForIndex(2);
        Label skipLbl = gateLabeled.newLabelForIndex(3);
        gateLabeled.replaceInstruction(0, new BuilderInstruction21t(Opcode.IF_EQZ, 2, skipLbl));
        gateLabeled.replaceInstruction(1, new BuilderInstruction21t(Opcode.IF_NEZ, 1, skipLbl));
        expectTrue("canHookClearGate rejects clearIdx that has an incoming branch label",
            !((Boolean) canHookGate.invoke(null, gateLabeled, gateLabeled.getInstructions(), 2, 2)));

        // 7c. Negative: condReg (v2) is LIVE after clearIdx (used as return value) -> rejected
        MutableMethodImplementation gateLive = new MutableMethodImplementation(4);
        gateLive.addInstruction(new BuilderInstruction10x(Opcode.NOP));
        gateLive.addInstruction(new BuilderInstruction10x(Opcode.NOP));
        gateLive.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, clearRef));
        gateLive.addInstruction(new com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x(Opcode.RETURN, 2));
        Label skipLive = gateLive.newLabelForIndex(3);
        gateLive.replaceInstruction(0, new BuilderInstruction21t(Opcode.IF_EQZ, 2, skipLive));
        gateLive.replaceInstruction(1, new BuilderInstruction21t(Opcode.IF_NEZ, 1, skipLive));
        expectTrue("canHookClearGate rejects when condReg is still LIVE after clearIdx",
            !((Boolean) canHookGate.invoke(null, gateLive, gateLive.getInstructions(), 2, 2)));
    }

    /**
     * Reads the compiled int mask passed to FileObserver(String, int) inside FcmWakeFilter.startConfigWatcher()
     * directly from FcmWakeFilter.class bytecode so the mask check never depends on /data/system existing on host.
     */
    private static int extractWatcherMaskFromBytecode() throws IOException {
        try (InputStream is = FcmWakeFilter.class.getResourceAsStream("FcmWakeFilter.class")) {
            if (is == null) return -1;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            byte[] cls = baos.toByteArray();
            // Expected bitmask: CLOSE_WRITE(0x8)|ATTRIB(0x4)|MOVED_FROM(0x40)|MOVED_TO(0x80)|CREATE(0x100)|DELETE(0x200)|DELETE_SELF(0x400)|MOVE_SELF(0x800) = 0x0FCC
            // In JVM bytecode `sipush 0x0FCC` is encoded as 0x11 0x0F 0xCC right before `istore` / `new FcmWakeFilter$1`.
            // Scan startConfigWatcher constant pool / bytecode for the exact `sipush` feeding FileObserver mask.
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(cls));
            if (dis.readInt() != 0xCAFEBABE) return -1;
            dis.readUnsignedShort(); // minor
            dis.readUnsignedShort(); // major
            int cpCount = dis.readUnsignedShort();
            Object[] cp = new Object[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = dis.readUnsignedByte();
                switch (tag) {
                    case 1: cp[i] = dis.readUTF(); break;
                    case 3: cp[i] = dis.readInt(); break;
                    case 4: dis.readFloat(); break;
                    case 5: dis.readLong(); i++; break;
                    case 6: dis.readDouble(); i++; break;
                    case 7: case 8: case 16: case 19: case 20: cp[i] = dis.readUnsignedShort(); break;
                    case 9: case 10: case 11: case 12: case 18:
                        cp[i] = new int[] { dis.readUnsignedShort(), dis.readUnsignedShort() }; break;
                    case 15: dis.readUnsignedByte(); dis.readUnsignedShort(); break;
                    default: return -1;
                }
            }
            dis.readUnsignedShort(); // access
            dis.readUnsignedShort(); // this
            dis.readUnsignedShort(); // super
            int ifaces = dis.readUnsignedShort();
            for (int i = 0; i < ifaces; i++) dis.readUnsignedShort();
            int fields = dis.readUnsignedShort();
            for (int i = 0; i < fields; i++) {
                dis.readUnsignedShort(); dis.readUnsignedShort(); dis.readUnsignedShort();
                int ac = dis.readUnsignedShort();
                for (int j = 0; j < ac; j++) { dis.readUnsignedShort(); dis.skipBytes(dis.readInt()); }
            }
            int methods = dis.readUnsignedShort();
            for (int i = 0; i < methods; i++) {
                dis.readUnsignedShort();
                int nameIdx = dis.readUnsignedShort();
                dis.readUnsignedShort();
                int ac = dis.readUnsignedShort();
                String mName = String.valueOf(cp[nameIdx]);
                for (int j = 0; j < ac; j++) {
                    int attrNameIdx = dis.readUnsignedShort();
                    int attrLen = dis.readInt();
                    byte[] attrBytes = new byte[attrLen];
                    dis.readFully(attrBytes);
                    if ("startConfigWatcher".equals(mName) && "Code".equals(cp[attrNameIdx])) {
                        DataInputStream cd = new DataInputStream(new ByteArrayInputStream(attrBytes));
                        cd.readUnsignedShort(); cd.readUnsignedShort();
                        int codeLen = cd.readInt();
                        byte[] code = new byte[codeLen];
                        cd.readFully(code);
                        for (int pc = 0; pc + 2 < code.length; pc++) {
                            int op = code[pc] & 0xFF;
                            if (op == 0x11) { // sipush
                                int val = ((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF);
                                if ((val & FileObserver.CLOSE_WRITE) != 0 && (val & FileObserver.DELETE_SELF) != 0) {
                                    return val;
                                }
                            } else if (op == 0x12 && pc + 1 < code.length) { // ldc
                                Object c = cp[code[pc + 1] & 0xFF];
                                if (c instanceof Integer) {
                                    int val = ((Integer) c).intValue();
                                    if ((val & FileObserver.CLOSE_WRITE) != 0 && (val & FileObserver.DELETE_SELF) != 0) {
                                        return val;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static void testLinkageVerifier() throws Exception {
        System.out.println("-- LinkageVerifier --");
        File tmpDir = Files.createTempDirectory("xnf_link_test").toFile();
        try {
            ClassDef filterClass = simpleClass("Lcom/android/server/am/FcmWakeFilter;",
                staticVoidMethod("Lcom/android/server/am/FcmWakeFilter;", "ping", 1,
                    Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID))));

            Method validCaller = staticVoidMethod("Lcom/example/Caller;", "callPing", 1, Arrays.asList(
                new ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
                    new ImmutableMethodReference("Lcom/android/server/am/FcmWakeFilter;", "ping", Collections.emptyList(), "V")),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)));
            ClassDef callerClass = simpleClass("Lcom/example/Caller;", validCaller);

            // 1. Valid multi-DEX JAR passes
            File validJar = buildDexJar(new File(tmpDir, "valid.jar"),
                entry("classes.dex", callerClass),
                entry("classes2.dex", filterClass));
            expectTrue("valid multi-DEX JAR passes linkage", LinkageVerifier.verifyJarLinkage(validJar, FILTER_PREFIX));

            // 2. Undefined method on targetPrefix fails
            Method badCaller = staticVoidMethod("Lcom/example/BadCaller;", "callMissing", 1, Arrays.asList(
                new ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
                    new ImmutableMethodReference("Lcom/android/server/am/FcmWakeFilter;", "doesNotExist", Collections.emptyList(), "V")),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)));
            File missingMethodJar = buildDexJar(new File(tmpDir, "missing_method.jar"),
                entry("classes.dex", simpleClass("Lcom/example/BadCaller;", badCaller)),
                entry("classes2.dex", filterClass));
            expectTrue("undefined target method fails linkage", !LinkageVerifier.verifyJarLinkage(missingMethodJar, FILTER_PREFIX));

            // 3. Register overflow fails (v5 >= registerCount 4)
            Method regOverflow = staticVoidMethod("Lcom/example/RegOverflow;", "bad", 4, Arrays.asList(
                new ImmutableInstruction11n(Opcode.CONST_4, 5, 1),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)));
            File regOverflowJar = buildDexJar(new File(tmpDir, "reg_overflow.jar"),
                entry("classes.dex", simpleClass("Lcom/example/RegOverflow;", regOverflow)),
                entry("classes2.dex", filterClass));
            expectTrue("register overflow fails linkage", !LinkageVerifier.verifyJarLinkage(regOverflowJar, FILTER_PREFIX));

            // 4. Register frame underflow fails (instance method with 2 narrow params needs 3 regs, given 2)
            List<MethodParameter> twoInts = Arrays.asList(
                new ImmutableMethodParameter("I", Collections.emptySet(), null),
                new ImmutableMethodParameter("I", Collections.emptySet(), null));
            Method frameUnderflow = new ImmutableMethod(
                "Lcom/example/Underflow;", "badFrame", twoInts, "V",
                AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(2, Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            File underflowJar = buildDexJar(new File(tmpDir, "underflow.jar"),
                entry("classes.dex", simpleClass("Lcom/example/Underflow;", frameUnderflow)),
                entry("classes2.dex", filterClass));
            expectTrue("register frame underflow (ins_size > registerCount) fails", !LinkageVerifier.verifyJarLinkage(underflowJar, FILTER_PREFIX));

            // 5. Wide register overflow fails (const-wide/16 v3 needs v3..v4, registerCount=4)
            Method wideOverflow = staticVoidMethod("Lcom/example/WideOverflow;", "badWide", 4, Arrays.asList(
                new ImmutableInstruction21s(Opcode.CONST_WIDE_16, 3, 1),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)));
            File wideOverflowJar = buildDexJar(new File(tmpDir, "wide_overflow.jar"),
                entry("classes.dex", simpleClass("Lcom/example/WideOverflow;", wideOverflow)),
                entry("classes2.dex", filterClass));
            expectTrue("wide register overflow (v3..v4 in 4-reg frame) fails", !LinkageVerifier.verifyJarLinkage(wideOverflowJar, FILTER_PREFIX));

            // 6. Ported ROM duplicate class tolerance: stock duplicate ignored, patch-introduced duplicate rejected
            ClassDef stockDup = simpleClass("Lcom/example/PortedDup;");
            ClassDef patchDup = simpleClass("Lcom/example/PatchDup;");
            File stockPortedJar = buildDexJar(new File(tmpDir, "stock_ported.jar"),
                entry("classes.dex", callerClass, stockDup),
                entry("classes2.dex", stockDup));
            File patchedPortedOk = buildDexJar(new File(tmpDir, "patched_ported_ok.jar"),
                entry("classes.dex", callerClass, stockDup),
                entry("classes2.dex", stockDup, filterClass));
            expectTrue("stock duplicate class tolerated when originalJar provided",
                LinkageVerifier.verifyJarLinkage(patchedPortedOk, FILTER_PREFIX, stockPortedJar));
            expectTrue("stock duplicate class rejected when originalJar omitted",
                !LinkageVerifier.verifyJarLinkage(patchedPortedOk, FILTER_PREFIX, null));

            File patchedNewDup = buildDexJar(new File(tmpDir, "patched_new_dup.jar"),
                entry("classes.dex", callerClass, stockDup, patchDup),
                entry("classes2.dex", stockDup, patchDup, filterClass));
            expectTrue("patch-introduced duplicate class rejected even with originalJar",
                !LinkageVerifier.verifyJarLinkage(patchedNewDup, FILTER_PREFIX, stockPortedJar));

            // 7. Duplicate FcmWakeFilter is NEVER exempted even if present in originalJar
            File stockDupFilterJar = buildDexJar(new File(tmpDir, "stock_dup_filter.jar"),
                entry("classes.dex", callerClass, filterClass),
                entry("classes2.dex", filterClass));
            File patchedDupFilterJar = buildDexJar(new File(tmpDir, "patched_dup_filter.jar"),
                entry("classes.dex", callerClass, filterClass),
                entry("classes2.dex", filterClass));
            expectTrue("duplicate FcmWakeFilter rejected even when present in originalJar",
                !LinkageVerifier.verifyJarLinkage(patchedDupFilterJar, FILTER_PREFIX, stockDupFilterJar));

            // 8. Target-prefix filtering: non-target external method reference passes while target-prefix missing method fails
            Method externalCaller = staticVoidMethod("Lcom/example/ExtCaller;", "callExt", 1, Arrays.asList(
                new ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
                    new ImmutableMethodReference("Lcom/other/UnrelatedFramework;", "notInJar", Collections.emptyList(), "V")),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)));
            File extRefJar = buildDexJar(new File(tmpDir, "ext_ref.jar"),
                entry("classes.dex", simpleClass("Lcom/example/ExtCaller;", externalCaller), callerClass),
                entry("classes2.dex", filterClass));
            expectTrue("target-prefix filter ignores non-target external method refs",
                LinkageVerifier.verifyJarLinkage(extRefJar, FILTER_PREFIX));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testAlignedJarRepacker() throws Exception {
        System.out.println("-- AlignedJarRepacker --");
        File tmpDir = Files.createTempDirectory("xnf_repack_test").toFile();
        try {
            byte[] dex1Orig = "orig-dex-1-payload-bytes".getBytes(StandardCharsets.UTF_8);
            byte[] dex2Orig = "orig-dex-2-unmodified-bytes-123".getBytes(StandardCharsets.UTF_8);
            byte[] dex1New  = "patched-dex-1-replacement-payload-abcdef".getBytes(StandardCharsets.UTF_8);
            byte[] dex3New  = "synthesized-classes3-dex-payload-xyz".getBytes(StandardCharsets.UTF_8);

            // Create a deliberately DEFLATED / unaligned source JAR with odd-length non-DEX entries
            File srcJar = new File(tmpDir, "src.jar");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(srcJar))) {
                ZipEntry manifest = new ZipEntry("META-INF/MANIFEST.MF");
                zos.putNextEntry(manifest);
                zos.write("Manifest-Version: 1.0\nCreated-By: XNotifyFixTest\n".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry odd = new ZipEntry("res/a.txt");
                zos.putNextEntry(odd);
                zos.write("12345".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry d1 = new ZipEntry("classes.dex");
                zos.putNextEntry(d1);
                zos.write(dex1Orig);
                zos.closeEntry();

                ZipEntry d2 = new ZipEntry("classes2.dex");
                zos.putNextEntry(d2);
                zos.write(dex2Orig);
                zos.closeEntry();
            }

            Map<String, byte[]> replacements = new LinkedHashMap<>();
            replacements.put("classes.dex", dex1New);
            replacements.put("classes3.dex", dex3New);

            File dstJar = new File(tmpDir, "repacked.jar");
            AlignedJarRepacker.repackJar(srcJar, replacements, dstJar);

            // Inspect ZIP via Central Directory -> Local File Header for STORED + 4-byte alignment
            // (DEFLATED entries written by ZipOutputStream use Data Descriptors where LFH compSize=0)
            Set<String> checkedDexes = new HashSet<>();
            try (RandomAccessFile raf = new RandomAccessFile(dstJar, "r")) {
                long len = raf.length();
                long scanStart = Math.max(0, len - 65558);
                int tailLen = (int) (len - scanStart);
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
                expectTrue("repacked JAR has valid EOCD", eocdPos >= 0);
                if (eocdPos >= 0) {
                    long cdSize = readU32(tail, eocdPos + 12);
                    long cdOffset = readU32(tail, eocdPos + 16);
                    byte[] cd = new byte[(int) cdSize];
                    raf.seek(cdOffset);
                    raf.readFully(cd);
                    int p = 0;
                    while (p + 46 <= cd.length) {
                        if (readU32(cd, p) != 0x02014b50L) break;
                        int method = readU16(cd, p + 10);
                        int nameLen = readU16(cd, p + 28);
                        int extraLen = readU16(cd, p + 30);
                        int commentLen = readU16(cd, p + 32);
                        long lfhOffset = readU32(cd, p + 42);
                        String name = new String(cd, p + 46, nameLen, StandardCharsets.UTF_8);
                        if (name.endsWith(".dex")) {
                            checkedDexes.add(name);
                            raf.seek(lfhOffset + 26);
                            int lfhNameLen = Short.reverseBytes(raf.readShort()) & 0xffff;
                            int lfhExtraLen = Short.reverseBytes(raf.readShort()) & 0xffff;
                            long dataOffset = lfhOffset + 30 + lfhNameLen + lfhExtraLen;
                            expectInt(name + " is STORED", 0, method);
                            expectInt(name + " is 4-byte aligned (offset " + dataOffset + ")", 0, (int) (dataOffset % 4));
                        }
                        p += 46 + nameLen + extraLen + commentLen;
                    }
                }
            }

            expectTrue("repacked JAR contains all 3 DEX entries",
                checkedDexes.equals(new HashSet<>(Arrays.asList("classes.dex", "classes2.dex", "classes3.dex"))));

            try (ZipFile zf = new ZipFile(dstJar)) {
                expectTrue("classes.dex content replaced", Arrays.equals(dex1New, readAll(zf, "classes.dex")));
                expectTrue("classes2.dex content preserved", Arrays.equals(dex2Orig, readAll(zf, "classes2.dex")));
                expectTrue("classes3.dex content synthesized", Arrays.equals(dex3New, readAll(zf, "classes3.dex")));
            }
        } finally {
            deleteRecursively(tmpDir);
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

    private static byte[] readAll(ZipFile zf, String name) throws IOException {
        try (InputStream is = zf.getInputStream(zf.getEntry(name));
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private static ClassDef simpleClass(String type, Method... methods) {
        return new ImmutableClassDef(
            type,
            AccessFlags.PUBLIC.getValue(),
            "Ljava/lang/Object;",
            Collections.emptyList(),
            null,
            Collections.emptySet(),
            Collections.emptyList(),
            Arrays.asList(methods));
    }

    private static Method staticVoidMethod(String defClass, String name, int regs, List<ImmutableInstruction> insns) {
        return new ImmutableMethod(
            defClass, name, Collections.emptyList(), "V",
            AccessFlags.PUBLIC.getValue() | AccessFlags.STATIC.getValue(),
            Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(regs, insns, null, null));
    }

    private static Map.Entry<String, List<ClassDef>> entry(String dexName, ClassDef... classes) {
        return new AbstractMap.SimpleEntry<>(dexName, Arrays.asList(classes));
    }

    @SafeVarargs
    private static File buildDexJar(File jarFile, Map.Entry<String, List<ClassDef>>... entries) throws IOException {
        File tmpDir = jarFile.getParentFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(jarFile))) {
            for (Map.Entry<String, List<ClassDef>> e : entries) {
                final Set<ClassDef> set = new LinkedHashSet<>(e.getValue());
                DexFile df = new DexFile() {
                    @Override public Set<? extends ClassDef> getClasses() { return set; }
                    @Override public Opcodes getOpcodes() { return Opcodes.getDefault(); }
                };
                File tmpDex = File.createTempFile("unit_", ".dex", tmpDir);
                DexPool.writeTo(tmpDex.getAbsolutePath(), df);
                byte[] bytes = Files.readAllBytes(tmpDex.toPath());
                tmpDex.delete();
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(bytes);
                zos.closeEntry();
            }
        }
        return jarFile;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursively(k);
            }
        }
        f.delete();
    }

    private static void expectTrue(String what, boolean cond) {
        if (cond) {
            System.out.println("  [ok]   " + what);
        } else {
            System.err.println("  [FAIL] " + what);
            failures++;
        }
    }

    private static void expectInt(String what, int expected, int actual) {
        if (expected == actual) {
            System.out.println("  [ok]   " + what + " = " + actual);
        } else {
            System.err.println("  [FAIL] " + what + ": expected " + expected + ", got " + actual);
            failures++;
        }
    }

    private static void expectEq(String what, String expected, String actual) {
        if (Objects.equals(expected, actual)) {
            System.out.println("  [ok]   " + what + " = " + actual);
        } else {
            System.err.println("  [FAIL] " + what + ": expected " + expected + ", got " + actual);
            failures++;
        }
    }
}
