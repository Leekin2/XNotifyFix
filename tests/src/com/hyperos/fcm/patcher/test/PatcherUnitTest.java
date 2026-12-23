package com.hyperos.fcm.patcher.test;

import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;
import android.os.FileObserver;
import android.os.SystemClock;
import com.android.server.am.FcmWakeFilter;
import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodParameter;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler;
import com.android.tools.smali.dexlib2.immutable.ImmutableField;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter;
import com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10t;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21s;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction22c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction23x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
import com.hyperos.fcm.patcher.common.AlignedJarRepacker;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.LinkageVerifier;
import com.hyperos.fcm.patcher.common.PatchResult;
import com.hyperos.fcm.patcher.hyperos.os3.android16.cn.Hyperos3A16CnMiuiServicesPatcher;
import com.hyperos.fcm.patcher.hyperos.os3.android16.cn.Hyperos3A16CnServicesPatcher;
import com.hyperos.fcm.patcher.miui14.v14.android13.global.Miui14A13GlobalMiuiServicesPatcher;

import java.io.*;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.CRC32;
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
        testContentBatch();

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
            exactSet(pkgs),
            exactSet(fsi),
            keepMode,
            exactSet(keepPkgs),
            unfoldMode,
            exactSet(unfoldPkgs),
            wakeGrace,
            groupFix,
            antiMute,
            unthrottle
        );
        Field cfgField = FcmWakeFilter.class.getDeclaredField("sConfig");
        cfgField.setAccessible(true);
        cfgField.set(null, snap);
    }

    /**
     * Installs the given entries verbatim. The test deliberately does NOT add lower-case
     * variants itself: Locale.ROOT folding is the production code's job (query-side in the
     * FcmWakeFilter lookups, parse-side in syncConfigFromFile), and pre-folding here would
     * let a lookup short-circuit on {@code set.contains(pkg)} so the folding path never runs.
     */
    private static Set<String> exactSet(Set<String> in) {
        return Collections.unmodifiableSet(new HashSet<>(in));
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

        // Host stub contract checks: SystemClock monotonic >= 0, ComponentName null NPE, Binder default fail-closed
        long t0 = SystemClock.elapsedRealtime();
        long t1 = SystemClock.elapsedRealtime();
        expectTrue("SystemClock.elapsedRealtime() is non-negative and monotonic", t0 > 0L && t1 >= t0);
        boolean compNpe = false;
        try {
            new ComponentName((String) null, ".Receiver");
        } catch (NullPointerException expected) {
            compNpe = true;
        }
        expectTrue("ComponentName(null, cls) throws NullPointerException", compNpe);
        expectTrue("Binder.getCallingUid() defaults to unprivileged UID (fail-closed)",
            Binder.getCallingUid() != 0 && Binder.getCallingUid() != 1000 && Binder.getCallingUid() != 2000);

        // MODE_WHITELIST + Turkish Locale.ROOT test
        // Store strictly lower-case entries in the snapshot (no exact uppercase key) and query with
        // ASCII uppercase 'I' under tr_TR. The initial set.contains(pkg) MUST miss so that production
        // pkg.toLowerCase(Locale.ROOT) runs (default Locale tr_TR would map 'I' -> U+0131 and fail).
        Locale savedLocale = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            Set<String> wl = new HashSet<>(Arrays.asList("com.example.chat", "com.example.insta"));
            Set<String> fsi = new HashSet<>(Collections.singletonList("com.example.voip"));
            Set<String> keep = new HashSet<>(Collections.singletonList("com.example.signal"));
            installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, wl, fsi,
                FcmWakeFilter.KEEP_SELECTED, keep, true, false, true);

            Intent allowed = new Intent(C2DM).setPackage("com.example.chat");
            FcmWakeFilter.applyFlags(allowed);
            expectTrue("WHITELIST allows listed pkg", (allowed.getFlags() & FcmWakeFilter.FLAG_INCLUDE_STOPPED_PACKAGES) != 0);

            Intent turkishCase = new Intent(C2DM).setPackage("com.example.INSTA");
            FcmWakeFilter.applyFlags(turkishCase);
            expectTrue("WHITELIST Locale.ROOT match under tr_TR (uppercase I query)",
                (turkishCase.getFlags() & FcmWakeFilter.FLAG_INCLUDE_STOPPED_PACKAGES) != 0);

            Intent blocked = new Intent(C2DM).setPackage("com.example.blocked");
            FcmWakeFilter.applyFlags(blocked);
            expectTrue("WHITELIST blocks unlisted pkg", blocked.getFlags() == 0);

            expectInt("WHITELIST Greeze allows subprocess", 1, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.example.chat:push"));
            expectInt("WHITELIST Greeze denies unlisted", 0, FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.example.blocked"));

            // FSI opt-in under tr_TR (uppercase I query forces toLowerCase(Locale.ROOT))
            expectTrue("FSI allows listed pkg under tr_TR (uppercase I query)",
                FcmWakeFilter.shouldBypassFullScreenIntent("com.example.VOIP"));
            expectTrue("FSI denies unlisted pkg", !FcmWakeFilter.shouldBypassFullScreenIntent("com.example.chat"));

            // KEEP_NOTIF=SELECTED under tr_TR (uppercase I query forces toLowerCase(Locale.ROOT))
            expectTrue("KEEP_SELECTED keeps listed pkg under tr_TR (uppercase I query)",
                FcmWakeFilter.shouldKeepNotificationsOnClean("com.example.SIGNAL"));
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

        // V9 policy-aware overload: PolicyMaker.checkFilterWhitelist() asks with NO_RESTRICT (64) and neither AUDIO (2)
        // nor DOWNLOAD (4); shielding a woken app there cancels the delayed freeze for good. Every other query retries.
        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.example.chat"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        FcmWakeFilter.applyFlags(new Intent(C2DM).setPackage("com.example.chat"));
        for (int whitelistQuery : new int[] { 0x20026a40, 0x24a60 }) {
            String q = "0x" + Integer.toHexString(whitelistQuery);
            expectTrue("V9 whitelist query " + q + " lets the scheduler keep a woken app",
                !FcmWakeFilter.shouldShieldFromFreeze("com.example.chat", whitelistQuery));
            expectTrue("V9 whitelist query " + q + " still shields GMS",
                FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms", whitelistQuery)
                && FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms:persistent", whitelistQuery));
            expectTrue("V9 whitelist query " + q + " is null-safe", !FcmWakeFilter.shouldShieldFromFreeze(null, whitelistQuery));
        }
        for (int freezeQuery : new int[] { 0x20, 0x02000004, 0x50a00000, 0x00a00000, 0x50000000, 0x20000000,
                0x023feefe, 0x0237eafa, 0x00378ab2 }) {
            String q = "0x" + Integer.toHexString(freezeQuery);
            expectTrue("V9 freeze query " + q + " shields a woken app and GMS, nothing else",
                FcmWakeFilter.shouldShieldFromFreeze("com.example.chat", freezeQuery)
                && FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms", freezeQuery)
                && !FcmWakeFilter.shouldShieldFromFreeze("com.example.other", freezeQuery));
        }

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
        AtomicLong maxGraceAtomic = (AtomicLong) maxGraceField.get(null);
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
            maxGraceAtomic.set(1L);
            expectTrue("sMaxWakeGraceUntil expired fast-path returns false", !FcmWakeFilter.shouldShieldFromFreeze("com.evict.pkg65"));
        } finally {
            System.clearProperty("xnf.test.elapsedRealtime");
            graceMap.clear();
            maxGraceAtomic.set(0L);
        }

        // Phase 3: Vector 21 UNFOLD_NOTIF / UNFOLD_PKG + Locale.ROOT (uppercase I query against lower-case set)
        Locale savedLocale2 = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                true, FcmWakeFilter.UNFOLD_OFF, Collections.singleton("com.example.mail"));
            expectTrue("UNFOLD_OFF never unfolds", !FcmWakeFilter.shouldPreventFold("com.example.MAIL"));

            installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                true, FcmWakeFilter.UNFOLD_SELECTED, Collections.singleton("com.example.mail"));
            expectTrue("UNFOLD_SELECTED matches listed pkg under tr_TR (uppercase I query)",
                FcmWakeFilter.shouldPreventFold("com.example.MAIL"));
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

        // DELETE_SELF and IN_IGNORED retire the old watcher so startConfigWatcher can self-heal.
        // Assert against host /data/system readability so the test stays valid on both Linux/Windows
        // hosts without /data/system and Android/device environments where /data/system exists.
        File hostConfDir = new File("/data/system");
        boolean hostConfDirReadable = hostConfDir.isDirectory() && hostConfDir.canRead();
        obsField.set(null, realWatcher);
        lastModField.setLong(null, 12345L);
        realWatcher.onEvent(FileObserver.DELETE_SELF, null);
        Object afterDelObs = obsField.get(null);
        expectTrue("FileObserver retires old watcher and reloads on DELETE_SELF",
            afterDelObs != realWatcher
                && (hostConfDirReadable ? afterDelObs != null : afterDelObs == null)
                && lastModField.getLong(null) != 12345L);
        if (afterDelObs instanceof FileObserver) {
            ((FileObserver) afterDelObs).stopWatching();
        }
        obsField.set(null, realWatcher);
        lastModField.setLong(null, 12345L);
        realWatcher.onEvent(0x8000 /* IN_IGNORED */, null);
        Object afterIgnObs = obsField.get(null);
        expectTrue("FileObserver retires old watcher and reloads on IN_IGNORED",
            afterIgnObs != realWatcher
                && (hostConfDirReadable ? afterIgnObs != null : afterIgnObs == null)
                && lastModField.getLong(null) != 12345L);
        if (afterIgnObs instanceof FileObserver) {
            ((FileObserver) afterIgnObs).stopWatching();
        }

        // Non-forced syncConfigFromFile on a guaranteed-absent temp file preserves custom snapshot
        // when sLastModified == 0, while forced=true resets to DEFAULT; and
        // shouldCancelEffectsOnUpdate(false) fast-path skips checkConfig() completely.
        java.lang.reflect.Method syncFileForAbsent = FcmWakeFilter.class.getDeclaredMethod(
            "syncConfigFromFile", File.class, boolean.class);
        syncFileForAbsent.setAccessible(true);
        File absentTmpDir = Files.createTempDirectory("xnf_absent_conf_").toFile();
        try {
            File missingConf = new File(absentTmpDir, "definitely_missing.conf");
            installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.persist.app"), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
            Object customSnap = cfgField.get(null);
            lastModField.setLong(null, 0L);
            syncFileForAbsent.invoke(null, missingConf, false);
            expectTrue("non-forced syncConfigFromFile when already absent (sLastModified==0) preserves custom snapshot",
                cfgField.get(null) == customSnap);
            syncFileForAbsent.invoke(null, missingConf, true);
            expectTrue("forced syncConfigFromFile when file absent resets snapshot to DEFAULT",
                cfgField.get(null) != customSnap);

            installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.persist.app"), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
            Object customSnap2 = cfgField.get(null);
            obsField.set(null, null);
            lastModField.setLong(null, -1L);
            expectTrue("shouldCancelEffectsOnUpdate(false) fast-path skips checkConfig()",
                !FcmWakeFilter.shouldCancelEffectsOnUpdate(false) && cfgField.get(null) == customSnap2);
        } finally {
            deleteRecursively(absentTmpDir);
        }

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

        // XNF_DUMP_STATS calling UID guard + 2s STATS_DUMP_MIN_INTERVAL_MS rate-limit (#152)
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

            // 2s stats dump rate-limit
            lastDump.set(0L);
            System.setProperty("xnf.test.elapsedRealtime", "500000");
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS), 0);
            expectTrue("first privileged stats dump records timestamp 500000", lastDump.get() == 500_000L);
            System.setProperty("xnf.test.elapsedRealtime", "501000");
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS), 0);
            expectTrue("stats dump within 2s interval is rate-limited", lastDump.get() == 500_000L);
            System.setProperty("xnf.test.elapsedRealtime", "502500");
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS), 0);
            expectTrue("stats dump after >=2s interval succeeds", lastDump.get() == 502_500L);

            // Legacy 1-arg applyFlags(Intent) has no verified callingUid (!hasCallingUid):
            // XNF_DUMP_STATS MUST fail-closed regardless of Binder.getCallingUid() (only 2-arg applyFlags(Intent, uid) may trigger dump).
            lastDump.set(0L);
            System.clearProperty("xnf.test.callingUid");
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS));
            expectTrue("legacy applyFlags(Intent) rejects XNF_DUMP_STATS with default fail-closed Binder UID", lastDump.get() == 0L);

            lastDump.set(0L);
            System.setProperty("xnf.test.callingUid", "10123");
            expectInt("Binder.getCallingUid() honors xnf.test.callingUid=10123", 10123, Binder.getCallingUid());
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS));
            expectTrue("legacy applyFlags(Intent) ignores unprivileged Binder UID 10123", lastDump.get() == 0L);

            lastDump.set(0L);
            System.setProperty("xnf.test.callingUid", "0");
            expectInt("Binder.getCallingUid() honors xnf.test.callingUid=0", 0, Binder.getCallingUid());
            FcmWakeFilter.applyFlags(new Intent(FcmWakeFilter.ACTION_DUMP_STATS));
            expectTrue("legacy applyFlags(Intent) stays fail-closed even when Binder UID is 0", lastDump.get() == 0L);
        } finally {
            System.clearProperty("xnf.test.callingUid");
            System.clearProperty("xnf.test.elapsedRealtime");
        }

        // GMS MCS/GCM/C2DM keepalive + GMS CONNECTIVITY_CHANGE under restrictive empty MODE_WHITELIST:
        // must always return 1 (Screen-OFF allowed) WITHOUT polluting sWakeGraceUntil with GMS_PKG
        // (GMS/GSF is unconditionally shielded in shouldShieldFromFreeze).
        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        expectInt("empty WHITELIST denies regular C2DM for unlisted app", 0,
            FcmWakeFilter.checkGreezeBroadcastAllow(C2DM, "com.example.unlisted"));
        expectInt("non-keepalive GMS action defers to stock Greeze (-1)", -1,
            FcmWakeFilter.checkGreezeBroadcastAllow("com.google.android.gms.OTHER_ALARM", "com.google.android.gms"));

        String[] gmsKeepaliveActions = {
            "com.google.android.intent.action.GCM_RECONNECT",
            "com.google.android.gcm.DISCONNECTED",
            "com.google.android.gcm.CONNECTED",
            "com.google.android.gms.gcm.HEARTBEAT_ALARM",
            "com.google.android.intent.action.MCS_HEARTBEAT",
            "com.google.android.intent.action.GTALK_HEARTBEAT",
            "com.google.android.intent.action.SEND_IDLE",
            "com.google.android.gms.gcm.ACTION_SCHEDULE",
            "com.google.android.gms.gcm.ACTION_CHECK_QUEUE",
            "com.google.android.gms.gcm.ACTION_TASK_READY",
            "com.google.android.c2dm.intent.RETRY",
            "com.google.android.c2dm.intent.SEND"
        };
        expectEq("ACTION_GCM_RECONNECT constant value", gmsKeepaliveActions[0], FcmWakeFilter.ACTION_GCM_RECONNECT);
        expectEq("ACTION_GCM_DISCONNECTED constant value", gmsKeepaliveActions[1], FcmWakeFilter.ACTION_GCM_DISCONNECTED);
        expectEq("ACTION_GCM_CONNECTED constant value", gmsKeepaliveActions[2], FcmWakeFilter.ACTION_GCM_CONNECTED);
        expectEq("ACTION_GCM_HEARTBEAT constant value", gmsKeepaliveActions[3], FcmWakeFilter.ACTION_GCM_HEARTBEAT);
        expectEq("ACTION_MCS_HEARTBEAT constant value", gmsKeepaliveActions[4], FcmWakeFilter.ACTION_MCS_HEARTBEAT);
        expectEq("ACTION_GTALK_HEARTBEAT constant value", gmsKeepaliveActions[5], FcmWakeFilter.ACTION_GTALK_HEARTBEAT);

        String[] gmsKeepaliveCallees = {
            "com.google.android.gms", "com.google.android.gms.persistent",
            "com.google.android.gms:persistent", "com.google.android.gsf",
            "com.google.process.gapps", null
        };
        try {
            long kaNow = 250_000L;
            for (String kaAction : gmsKeepaliveActions) {
                for (String kaCallee : gmsKeepaliveCallees) {
                    kaNow += 100L;
                    graceMap.clear();
                    maxGraceAtomic.set(0L);
                    System.setProperty("xnf.test.elapsedRealtime", Long.toString(kaNow));
                    int res = FcmWakeFilter.checkGreezeBroadcastAllow(kaAction, kaCallee);
                    expectInt("GMS keepalive " + kaAction + " callee=" + kaCallee + " returns 1 under empty WHITELIST", 1, res);
                    expectTrue("GMS keepalive " + kaAction + " does NOT pollute sWakeGraceUntil fast-path",
                        graceMap.isEmpty() && maxGraceAtomic.get() == 0L);
                }
            }

            // CONNECTIVITY_CHANGE allowed ONLY for GMS/GSF (battery-friendly for 3rd-party apps)
            expectInt("CONNECTIVITY_CHANGE for GMS dotted persistent returns 1", 1,
                FcmWakeFilter.checkGreezeBroadcastAllow("android.net.conn.CONNECTIVITY_CHANGE", "com.google.android.gms.persistent"));
            expectInt("CONNECTIVITY_CHANGE for GMS colon persistent returns 1", 1,
                FcmWakeFilter.checkGreezeBroadcastAllow("android.net.conn.CONNECTIVITY_CHANGE", "com.google.android.gms:persistent"));
            expectInt("CONNECTIVITY_CHANGE for GSF returns 1", 1,
                FcmWakeFilter.checkGreezeBroadcastAllow("android.net.conn.CONNECTIVITY_CHANGE", "com.google.android.gsf"));
            expectInt("CONNECTIVITY_CHANGE for 3rd-party app defers to stock Greeze (-1)", -1,
                FcmWakeFilter.checkGreezeBroadcastAllow("android.net.conn.CONNECTIVITY_CHANGE", "com.other.app"));
            expectInt("CONNECTIVITY_CHANGE for null callee defers to stock Greeze (-1)", -1,
                FcmWakeFilter.checkGreezeBroadcastAllow("android.net.conn.CONNECTIVITY_CHANGE", null));

            // Dotted GMS/GSF process names & pkgList shielding (critical for com.google.android.gms.persistent!)
            expectTrue("shouldShieldFromFreeze protects dotted com.google.android.gms.persistent",
                FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms.persistent"));
            expectTrue("shouldShieldFromFreeze protects com.google.android.gms.unstable",
                FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gms.unstable"));
            expectTrue("shouldShieldFromFreeze protects com.google.process.gapps",
                FcmWakeFilter.shouldShieldFromFreeze("com.google.process.gapps"));
            expectTrue("shouldShieldFromFreeze protects com.google.process.gservices",
                FcmWakeFilter.shouldShieldFromFreeze("com.google.process.gservices"));
            expectTrue("shouldShieldFromFreeze protects com.google.android.gsf",
                FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gsf"));
            expectTrue("shouldShieldFromFreeze does NOT match spoofed com.google.android.gmsfake",
                !FcmWakeFilter.shouldShieldFromFreeze("com.google.android.gmsfake"));
            expectTrue("shouldShieldProcessFromFreeze shields dotted GMS process",
                FcmWakeFilter.shouldShieldProcessFromFreeze("com.google.android.gms.persistent", null));
            expectTrue("shouldShieldProcessFromFreeze shields via pkgList when custom processName differs",
                FcmWakeFilter.shouldShieldProcessFromFreeze("custom.proc.name", new String[] { "com.unrelated", "com.google.android.gms" }));
            expectTrue("shouldShieldProcessFromFreeze returns false for unrelated process & pkgList",
                !FcmWakeFilter.shouldShieldProcessFromFreeze("com.other.proc", new String[] { "com.other.app" }));

            // MEDIUM #3 (#208): 3rd-party callee receiving GMS/GCM keepalive or GcmNetworkManager ACTION_TASK_READY must NOT bypass Greeze!
            graceMap.clear();
            maxGraceAtomic.set(0L);
            expectInt("3rd-party ACTION_TASK_READY defers to stock Greeze (-1)", -1,
                FcmWakeFilter.checkGreezeBroadcastAllow("com.google.android.gms.gcm.ACTION_TASK_READY", "com.other.app"));
            expectInt("3rd-party GCM_RECONNECT defers to stock Greeze (-1)", -1,
                FcmWakeFilter.checkGreezeBroadcastAllow(FcmWakeFilter.ACTION_GCM_RECONNECT, "com.other.app"));
            expectInt("3rd-party gcm.CONNECTED defers to stock Greeze (-1)", -1,
                FcmWakeFilter.checkGreezeBroadcastAllow(FcmWakeFilter.ACTION_GCM_CONNECTED, "com.other.app"));
            expectInt("3rd-party c2dm.RETRY defers to stock Greeze (-1)", -1,
                FcmWakeFilter.checkGreezeBroadcastAllow("com.google.android.c2dm.intent.RETRY", "com.other.app"));
            expectInt("spoofed com.google.android.gmsfake GCM_RECONNECT defers to stock Greeze (-1)", -1,
                FcmWakeFilter.checkGreezeBroadcastAllow(FcmWakeFilter.ACTION_GCM_RECONNECT, "com.google.android.gmsfake"));
            expectTrue("3rd-party keepalive checks do not stamp wake grace", graceMap.isEmpty());

            // WAKE_GRACE=0 still allows GMS keepalive (1) without stamping wake grace
            installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.emptySet(), Collections.emptySet(),
                FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
                false, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
            graceMap.clear();
            maxGraceAtomic.set(0L);
            expectInt("GMS keepalive with WAKE_GRACE=0 still returns 1", 1,
                FcmWakeFilter.checkGreezeBroadcastAllow(FcmWakeFilter.ACTION_GCM_HEARTBEAT, "com.google.android.gms.persistent"));
            expectTrue("GMS keepalive with WAKE_GRACE=0 does not stamp wake grace", graceMap.isEmpty());
        } finally {
            System.clearProperty("xnf.test.elapsedRealtime");
            graceMap.clear();
            maxGraceAtomic.set(0L);
        }

        // V4 AutoStart filter: RECEIVE + REGISTRATION honor MODE (ALL / WHITELIST / BLACKLIST)
        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false);
        expectTrue("V4 MODE_ALL allows C2DM RECEIVE", FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM, "com.any.app"));
        expectTrue("V4 MODE_ALL allows C2DM REGISTRATION", FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM_REG, "com.any.app"));
        expectTrue("V4 rejects non-C2DM action", !FcmWakeFilter.shouldAllowC2dmAutoStart("android.intent.action.BOOT_COMPLETED", "com.any.app"));
        expectTrue("V4 null-safe", !FcmWakeFilter.shouldAllowC2dmAutoStart(null, null));

        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.example.chat"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false);
        expectTrue("V4 WHITELIST allows listed RECEIVE", FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM, "com.example.chat"));
        expectTrue("V4 WHITELIST allows listed REGISTRATION", FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM_REG, "com.example.chat"));
        expectTrue("V4 WHITELIST blocks unlisted RECEIVE", !FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM, "com.example.blocked"));
        expectTrue("V4 WHITELIST blocks unlisted REGISTRATION", !FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM_REG, "com.example.blocked"));

        installTestSnapshot(FcmWakeFilter.MODE_BLACKLIST, Collections.singleton("com.spam.app"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false);
        expectTrue("V4 BLACKLIST blocks listed REGISTRATION", !FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM_REG, "com.spam.app"));
        expectTrue("V4 BLACKLIST allows unlisted REGISTRATION", FcmWakeFilter.shouldAllowC2dmAutoStart(C2DM_REG, "com.good.app"));

        // V7 FLAG_INSISTENT (4) protection: silent updates MUST still cancel insistent looping alerts
        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true /* antiMute */, false);
        expectTrue("V7 ANTI_MUTE_UPDATE=1 cancels FLAG_INSISTENT (4) via 2-arg overload",
            FcmWakeFilter.shouldCancelEffectsOnUpdate(true, FcmWakeFilter.FLAG_INSISTENT));
        expectTrue("V7 ANTI_MUTE_UPDATE=1 cancels FLAG_INSISTENT (4) via 1-arg int overload",
            FcmWakeFilter.shouldCancelEffectsOnUpdate(FcmWakeFilter.FLAG_INSISTENT | 0x10));
        expectTrue("V7 ANTI_MUTE_UPDATE=1 blocks non-insistent cancel via 1-arg int overload",
            !FcmWakeFilter.shouldCancelEffectsOnUpdate(0));
        expectTrue("V7 stockCancel=false stays false even with FLAG_INSISTENT",
            !FcmWakeFilter.shouldCancelEffectsOnUpdate(false, FcmWakeFilter.FLAG_INSISTENT));

        // V7 owner notes: an app that silences its own ring usually drops FLAG_INSISTENT in that very update
        try {
            FcmWakeFilter.noteSoundOwner(0x10);
            FcmWakeFilter.noteVibrationOwner(0x10);
            expectTrue("V7 one-shot alert survives a silent update",
                !FcmWakeFilter.shouldClearSoundOnUpdate(0) && !FcmWakeFilter.shouldClearVibrationOnUpdate(0));
            expectTrue("V7 an updated record that loops itself is cleared",
                FcmWakeFilter.shouldClearSoundOnUpdate(FcmWakeFilter.FLAG_INSISTENT)
                && FcmWakeFilter.shouldClearVibrationOnUpdate(FcmWakeFilter.FLAG_INSISTENT));
            FcmWakeFilter.noteSoundOwner(FcmWakeFilter.FLAG_INSISTENT | 0x10);
            expectTrue("V7 looping ring stops on an update without FLAG_INSISTENT", FcmWakeFilter.shouldClearSoundOnUpdate(0));
            expectTrue("V7 sound and vibration owners are independent", !FcmWakeFilter.shouldClearVibrationOnUpdate(0));
            FcmWakeFilter.noteVibrationOwner(FcmWakeFilter.FLAG_INSISTENT);
            expectTrue("V7 looping vibration stops on an update without FLAG_INSISTENT", FcmWakeFilter.shouldClearVibrationOnUpdate(0));
            FcmWakeFilter.noteSoundOwner(0);
            expectTrue("V7 the next one-shot sound replaces the looping owner", !FcmWakeFilter.shouldClearSoundOnUpdate(0));
        } finally {
            FcmWakeFilter.noteSoundOwner(0);
            FcmWakeFilter.noteVibrationOwner(0);
        }

        // V19 shouldExemptAlarm & 2c shouldThawBackgroundAction (battery-friendly: GMS/GSF + active wake grace only)
        installTestSnapshot(FcmWakeFilter.MODE_WHITELIST, Collections.singleton("com.example.chat"), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        try {
            graceMap.clear();
            maxGraceAtomic.set(0L);
            System.setProperty("xnf.test.elapsedRealtime", "300000");
            expectTrue("shouldExemptAlarm always exempts GMS", FcmWakeFilter.shouldExemptAlarm("com.google.android.gms:persistent"));
            expectTrue("shouldExemptAlarm always exempts GSF", FcmWakeFilter.shouldExemptAlarm("com.google.android.gsf"));
            expectTrue("shouldExemptAlarm false for unrelated 3rd-party app", !FcmWakeFilter.shouldExemptAlarm("com.example.chat"));
            expectTrue("shouldExemptAlarm null-safe", !FcmWakeFilter.shouldExemptAlarm(null));

            expectTrue("shouldThawBackgroundAction allows GMS callee", FcmWakeFilter.shouldThawBackgroundAction("com.any", "com.google.android.gms"));
            expectTrue("shouldThawBackgroundAction denies non-GMS caller to non-grace callee",
                !FcmWakeFilter.shouldThawBackgroundAction("com.random.caller", "com.example.chat"));
            expectTrue("shouldThawBackgroundAction denies GMS caller to WHITELIST-blocked callee",
                !FcmWakeFilter.shouldThawBackgroundAction("com.google.android.gms", "com.example.blocked"));
            expectTrue("shouldThawBackgroundAction allows GMS caller to WHITELIST-allowed callee and stamps wake grace",
                FcmWakeFilter.shouldThawBackgroundAction("com.google.android.gms", "com.example.chat:push"));
            expectTrue("shouldExemptAlarm true during 15s post-wake grace window",
                FcmWakeFilter.shouldExemptAlarm("com.example.chat"));
            expectTrue("shouldShieldProcessFromFreeze shields 3rd-party app via pkgList during 15s wake grace",
                FcmWakeFilter.shouldShieldProcessFromFreeze("custom.dotted.worker", new String[] { "com.example.chat" }));
            expectTrue("shouldThawBackgroundAction allows non-GMS caller while callee is inside 15s wake grace",
                FcmWakeFilter.shouldThawBackgroundAction("com.android.providers.media", "com.example.chat"));

            // After 15s grace expires, app returns to stock battery-saving policy
            System.setProperty("xnf.test.elapsedRealtime", "320000");
            expectTrue("shouldExemptAlarm false once 15s grace expires", !FcmWakeFilter.shouldExemptAlarm("com.example.chat"));
        } finally {
            System.clearProperty("xnf.test.elapsedRealtime");
            graceMap.clear();
            maxGraceAtomic.set(0L);
        }

        // clearGreezeCallee() zero-arg helper clears ThreadLocal + PENDING_CALLEE_TTL_MS (2000ms) expiration
        FcmWakeFilter.noteGreezeCallee("com.example.chat");
        FcmWakeFilter.clearGreezeCallee();
        expectInt("clearGreezeCallee() clears ThreadLocal so checkGreezeAllowRequest -> -1", -1,
            FcmWakeFilter.checkGreezeAllowRequest("com.google.android.gms"));
        try {
            System.setProperty("xnf.test.elapsedRealtime", "400000");
            FcmWakeFilter.noteGreezeCallee("com.example.chat");
            System.setProperty("xnf.test.elapsedRealtime", "402500");
            expectInt("PENDING_CALLEE_TTL_MS expires stale callee after >2000ms", -1,
                FcmWakeFilter.checkGreezeAllowRequest("com.google.android.gms"));
        } finally {
            System.clearProperty("xnf.test.elapsedRealtime");
            FcmWakeFilter.clearGreezeCallee();
        }

        // HIGH #5a/#5d: Multi-thread stress test on stampWakeGrace + AtomicLong sMaxWakeGraceUntil + 64-entry bound
        installTestSnapshot(FcmWakeFilter.MODE_ALL, Collections.emptySet(), Collections.emptySet(),
            FcmWakeFilter.KEEP_OFF, Collections.emptySet(), false, true, false,
            true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
        try {
            graceMap.clear();
            maxGraceAtomic.set(0L);
            int threads = 8;
            int perThread = 120;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(threads);
            final boolean[] sizeExceeded = { false };
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        startLatch.await();
                        for (int i = 0; i < perThread; i++) {
                            FcmWakeFilter.applyFlags(new Intent(C2DM).setPackage("com.stress.t" + tid + ".p" + i));
                            if (graceMap.size() > 64) {
                                sizeExceeded[0] = true;
                            }
                            FcmWakeFilter.shouldShieldFromFreeze("com.stress.t" + tid + ".p" + i);
                        }
                    } catch (Throwable ignored) {
                        sizeExceeded[0] = true;
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }
            startLatch.countDown();
            expectTrue("multi-thread wake-grace stress completes in 10s", doneLatch.await(10, TimeUnit.SECONDS));
            pool.shutdownNow();
            expectTrue("multi-thread wake-grace map NEVER exceeds 64 entries", !sizeExceeded[0] && graceMap.size() <= 64);
            long maxInMap = 0L;
            for (Long v : graceMap.values()) {
                if (v != null && v.longValue() > maxInMap) maxInMap = v.longValue();
            }
            expectTrue("AtomicLong sMaxWakeGraceUntil >= every deadline in map after concurrent writes",
                maxGraceAtomic.get() >= maxInMap && maxInMap > 0L);
        } finally {
            graceMap.clear();
            maxGraceAtomic.set(0L);
        }

        // HIGH #5c / MEDIUM #11: Real file I/O config parsing under tr_TR (uppercase I Locale.ROOT),
        // legacy GROUP_ALERT_FIX=1 ignored, WAKE_GRACE=0 reload cleanup, transient read error & recovery
        File confDir = Files.createTempDirectory("xnf_conf_io_").toFile();
        Locale savedLocaleIo = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            java.lang.reflect.Method syncFileMethod = FcmWakeFilter.class.getDeclaredMethod(
                "syncConfigFromFile", File.class, boolean.class);
            syncFileMethod.setAccessible(true);
            File realConf = new File(confDir, "fcm_wake.conf");
            String confContent = "# test config\n"
                + "MODE=WHITELIST\n"
                + "WAKE_GRACE=1\n"
                + "GROUP_ALERT_BYPASS=1\n"
                + "ANTI_MUTE_UPDATE=0\n"
                + "UNTHROTTLE_ALERT=1\n"
                + "KEEP_NOTIF=SELECTED\n"
                + "KEEP_PKG=com.io.KEEP_I\n"
                + "UNFOLD_NOTIF=SELECTED\n"
                + "UNFOLD_PKG=com.io.UNFOLD_I\n"
                + "FSI_PKG=com.io.FSI_I\n"
                + "com.io.ALLOWED_I\n";
            Files.write(realConf.toPath(), confContent.getBytes(StandardCharsets.UTF_8));
            obsField.set(null, realWatcher); // keep checkConfig() from touching /data/system
            syncFileMethod.invoke(null, realConf, true);
            expectTrue("syncConfigFromFile loaded WHITELIST package with Locale.ROOT under tr_TR",
                FcmWakeFilter.isPackageAllowed("com.io.allowed_i"));
            expectTrue("syncConfigFromFile blocked unlisted package", !FcmWakeFilter.isPackageAllowed("com.io.other"));
            expectTrue("syncConfigFromFile loaded UNTHROTTLE_ALERT=1", FcmWakeFilter.shouldBypassAlertRateLimit("com.io.allowed_i"));
            expectTrue("syncConfigFromFile loaded GROUP_ALERT_BYPASS=1", !FcmWakeFilter.shouldSuppressGrouping(true));
            expectTrue("syncConfigFromFile loaded ANTI_MUTE_UPDATE=0", FcmWakeFilter.shouldCancelEffectsOnUpdate(true));
            expectTrue("syncConfigFromFile loaded KEEP_PKG with Locale.ROOT under tr_TR",
                FcmWakeFilter.shouldKeepNotificationsOnClean("com.io.keep_i"));
            expectTrue("syncConfigFromFile loaded UNFOLD_PKG with Locale.ROOT under tr_TR",
                FcmWakeFilter.shouldPreventFold("com.io.unfold_i"));
            expectTrue("syncConfigFromFile loaded FSI_PKG with Locale.ROOT under tr_TR",
                FcmWakeFilter.shouldBypassFullScreenIntent("com.io.fsi_i"));

            // Stamp wake grace, then reload with WAKE_GRACE=0 + legacy GROUP_ALERT_FIX=1:
            // WAKE_GRACE=0 must clear sWakeGraceUntil & sMaxWakeGraceUntil, and GROUP_ALERT_FIX=1 must be ignored.
            FcmWakeFilter.applyFlags(new Intent(C2DM).setPackage("com.io.allowed_i"));
            expectTrue("wake grace active before WAKE_GRACE=0 reload", !graceMap.isEmpty() && maxGraceAtomic.get() > 0L);
            File legacyConf = new File(confDir, "fcm_wake_legacy.conf");
            String legacyContent = "MODE=ALL\nWAKE_GRACE=0\nGROUP_ALERT_FIX=1\n";
            Files.write(legacyConf.toPath(), legacyContent.getBytes(StandardCharsets.UTF_8));
            syncFileMethod.invoke(null, legacyConf, true);
            expectTrue("WAKE_GRACE=0 config reload clears sWakeGraceUntil and sMaxWakeGraceUntil",
                graceMap.isEmpty() && maxGraceAtomic.get() == 0L);
            expectTrue("legacy GROUP_ALERT_FIX=1 key is ignored (stock grouping preserved)",
                FcmWakeFilter.shouldSuppressGrouping(true));

            // Restore realConf and simulate transient read error (reading a directory throws IOException):
            // Must preserve last valid snapshot and mark sLastModified=-1 / sConsecutiveErrors>0.
            syncFileMethod.invoke(null, realConf, true);
            Object validSnap = cfgField.get(null);
            syncFileMethod.invoke(null, confDir, true);
            expectTrue("syncConfigFromFile preserves last valid snapshot on read error", cfgField.get(null) == validSnap);
            expectTrue("syncConfigFromFile sets sLastModified=-1 on error for bounded retry", lastModField.getLong(null) == -1L);
            Field errField = FcmWakeFilter.class.getDeclaredField("sConsecutiveErrors");
            errField.setAccessible(true);
            expectTrue("syncConfigFromFile increments sConsecutiveErrors on error", errField.getInt(null) > 0);

            // Recovery: reading valid file again resets sConsecutiveErrors to 0
            syncFileMethod.invoke(null, realConf, false);
            expectInt("syncConfigFromFile resets sConsecutiveErrors on recovery", 0, errField.getInt(null));
        } finally {
            Locale.setDefault(savedLocaleIo);
            deleteRecursively(confDir);
        }

        // isPackageInFilterSet must call checkConfig(), apply Locale.ROOT on uppercase I, and honor exponential backoff
        Field lastRetryField = FcmWakeFilter.class.getDeclaredField("sLastRetryTimestamp");
        lastRetryField.setAccessible(true);
        AtomicLong lastRetry = (AtomicLong) lastRetryField.get(null);
        Field consecErrsField = FcmWakeFilter.class.getDeclaredField("sConsecutiveErrors");
        consecErrsField.setAccessible(true);
        Locale savedLocale3 = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            installTestSnapshot(FcmWakeFilter.MODE_WHITELIST,
                new HashSet<>(Arrays.asList("com.stale.filter.app", "com.example.upperi")),
                Collections.emptySet(), FcmWakeFilter.KEEP_OFF, Collections.emptySet(),
                false, true, false, true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
            expectTrue("isPackageInFilterSet returns true for listed pkg",
                FcmWakeFilter.isPackageInFilterSet("com.stale.filter.app"));
            expectTrue("isPackageInFilterSet matches Locale.ROOT under tr_TR (uppercase I query)",
                FcmWakeFilter.isPackageInFilterSet("com.example.UPPERI"));
            expectTrue("isPackageInFilterSet returns false for empty string",
                !FcmWakeFilter.isPackageInFilterSet(""));

            // Updating snapshot immediately reflects added/removed packages
            String sentinelPkg = "com.xnf.unit.sentinel.fresh.app";
            installTestSnapshot(FcmWakeFilter.MODE_WHITELIST,
                Collections.singleton(sentinelPkg),
                Collections.emptySet(), FcmWakeFilter.KEEP_OFF, Collections.emptySet(),
                false, true, false, true, FcmWakeFilter.UNFOLD_OFF, Collections.emptySet());
            expectTrue("isPackageInFilterSet sees newly added pkg in updated config",
                FcmWakeFilter.isPackageInFilterSet(sentinelPkg));
            expectTrue("isPackageInFilterSet drops removed pkg in updated config",
                !FcmWakeFilter.isPackageInFilterSet("com.stale.filter.app"));

            // checkConfig() exponential backoff: with sConsecutiveErrors=2, retryInterval = 5000 << 2 = 20000ms
            Object backoffSnap = cfgField.get(null);
            obsField.set(null, null);
            lastModField.setLong(null, -1L);
            lastRetry.set(600_000L);
            consecErrsField.setInt(null, 2);
            System.setProperty("xnf.test.elapsedRealtime", "610000"); // +10s < 20s backoff
            expectTrue("checkConfig() respects exponential backoff (10s < 20s skips reload)",
                FcmWakeFilter.isPackageInFilterSet(sentinelPkg)
                    && cfgField.get(null) == backoffSnap
                    && lastRetry.get() == 600_000L);

            // Advance past 20s backoff -> checkConfig() MUST execute and replace stale snapshot
            System.setProperty("xnf.test.elapsedRealtime", "625000"); // +25s >= 20s backoff
            boolean afterReload = FcmWakeFilter.isPackageInFilterSet(sentinelPkg);
            File hostConfFile = new File(FcmWakeFilter.CONF_PATH);
            long expectedMod = hostConfFile.exists() ? hostConfFile.lastModified() : 0L;
            expectTrue("isPackageInFilterSet calls checkConfig() after backoff and clears stale package", !afterReload);
            expectTrue("isPackageInFilterSet checkConfig() replaced stale ConfigSnapshot", cfgField.get(null) != backoffSnap);
            expectTrue("isPackageInFilterSet checkConfig() updated sLastModified consistently with host",
                lastModField.getLong(null) == expectedMod);
            expectTrue("isPackageInFilterSet checkConfig() advanced sLastRetryTimestamp", lastRetry.get() == 625_000L);
        } finally {
            Object maybeWatcher = obsField.get(null);
            if (maybeWatcher instanceof FileObserver) {
                ((FileObserver) maybeWatcher).stopWatching();
            }
            obsField.set(null, null);
            Locale.setDefault(savedLocale3);
            System.clearProperty("xnf.test.elapsedRealtime");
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

        // 8. HIGH #6: isRegisterDeadAt try.end == startIdx boundary bug fix
        // Try covers [0, 1); startIdx=1 == try.end; catch handler at index 2 reads v0.
        // Because dexlib2 addInstruction(1, ...) puts new instructions inside try [0, 1), v0 must be LIVE (false)!
        ImmutableExceptionHandler boundaryHandler = new ImmutableExceptionHandler("Ljava/lang/Throwable;", 2);
        ImmutableTryBlock boundaryTry = new ImmutableTryBlock(0, 1, Collections.singletonList(boundaryHandler));
        MutableMethodImplementation mutTryEnd = new MutableMethodImplementation(new ImmutableMethodImplementation(
            2,
            Arrays.asList(
                new ImmutableInstruction10x(Opcode.NOP),          // idx 0 (inside try)
                new ImmutableInstruction10x(Opcode.RETURN_VOID),  // idx 1 (== try.end)
                new ImmutableInstruction11x(Opcode.RETURN, 0)),   // idx 2 (catch handler reads v0)
            Collections.singletonList(boundaryTry), null));
        expectTrue("isRegisterDeadAt treats startIdx == try.end catch-read as LIVE",
            !((Boolean) isDeadMethod.invoke(null, mutTryEnd, 1, 0)));

        // LOW #13: isWideOpReg rB for INT_TO_LONG / FLOAT_TO_DOUBLE must be false (narrow source!)
        expectTrue("isWideOpReg(INT_TO_LONG, rB) is false", !DexUtils.isWideOpReg(Opcode.INT_TO_LONG, 1));
        expectTrue("isWideOpReg(FLOAT_TO_DOUBLE, rB) is false", !DexUtils.isWideOpReg(Opcode.FLOAT_TO_DOUBLE, 1));
        expectTrue("isWideOpReg(LONG_TO_INT, rB) is true", DexUtils.isWideOpReg(Opcode.LONG_TO_INT, 1));

        // 9. CRITICAL #1 & HIGH #4: hookPoliteNotificationFeature + hookShouldSkipFrequentlyVib + wrapMuteReasons + hookIsForceStopEnable
        java.lang.reflect.Method hookPolite = Hyperos3A16CnServicesPatcher.class.getDeclaredMethod(
            "hookPoliteNotificationFeature", Method.class);
        hookPolite.setAccessible(true);
        Method mockPolite = new ImmutableMethod(
            "Lcom/android/server/notification/NotificationAttentionHelper;", "isPoliteNotificationFeatureEnabled",
            Collections.singletonList(new ImmutableMethodParameter("Lcom/android/server/notification/NotificationRecord;", Collections.emptySet(), "r")),
            "Z", AccessFlags.PRIVATE.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(4, Arrays.asList(
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        Method patchedPolite = (Method) hookPolite.invoke(null, mockPolite);
        expectTrue("hookPoliteNotificationFeature patches isPoliteNotificationFeatureEnabled",
            patchedPolite != null && methodCalls(patchedPolite, "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassAlertRateLimit"));

        java.lang.reflect.Method hookVib = Hyperos3A16CnMiuiServicesPatcher.class.getDeclaredMethod(
            "hookShouldSkipFrequentlyVib", Method.class);
        hookVib.setAccessible(true);
        Method mockVib = new ImmutableMethod(
            "Lcom/android/server/notification/NotificationManagerServiceImpl;", "shouldSkipFrequentlyVib",
            Arrays.asList(
                new ImmutableMethodParameter("Lcom/android/server/notification/NotificationRecord;", Collections.emptySet(), "r"),
                new ImmutableMethodParameter("Lcom/android/server/notification/NotificationUsageStats$AggregatedStats;", Collections.emptySet(), "s")),
            "Z", AccessFlags.PRIVATE.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(6, Arrays.asList(
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        Method patchedVib = (Method) hookVib.invoke(null, mockVib);
        expectTrue("hookShouldSkipFrequentlyVib patches 15s VibRateLimiter gate",
            patchedVib != null && methodCalls(patchedVib, "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassAlertRateLimit"));

        // wrapMuteReasons:
        //   (a) wraps both suppressAlertingDueToGrouping & isAlertRateLimited when resReg != pkgReg
        //   (b) skips isAlertRateLimited when resReg == pkgReg (avoids ART VerifyError)
        //   (c) supports 3rc (INVOKE_VIRTUAL_RANGE) & high registers >= 16 via INVOKE_STATIC_RANGE
        java.lang.reflect.Method wrapMute = Hyperos3A16CnServicesPatcher.class.getDeclaredMethod(
            "wrapMuteReasons", Method.class, String[].class);
        wrapMute.setAccessible(true);
        Method mockMute = new ImmutableMethod(
            "Lcom/android/server/notification/NotificationAttentionHelper;", "shouldMuteNotificationLocked",
            Collections.emptyList(), "I", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(5, Arrays.asList(
                new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0,
                    new ImmutableMethodReference("Landroid/app/Notification;", "suppressAlertingDueToGrouping", Collections.emptyList(), "Z")),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 1),
                new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 3, 0, 0, 0,
                    new ImmutableMethodReference("Lcom/android/server/notification/NotificationUsageStats;", "isAlertRateLimited", Collections.singletonList("Ljava/lang/String;"), "Z")),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 1),
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        String[] muteNote = new String[1];
        Method patchedMute = (Method) wrapMute.invoke(null, mockMute, muteNote);
        expectTrue("wrapMuteReasons wraps both grouping and rate-limit sites",
            patchedMute != null
            && methodCalls(patchedMute, "Lcom/android/server/am/FcmWakeFilter;", "shouldSuppressGrouping")
            && methodCalls(patchedMute, "Lcom/android/server/am/FcmWakeFilter;", "filterAlertRateLimited"));

        // (b) resReg == pkgReg (v3 overwritten by move-result v3): must skip filterAlertRateLimited while still wrapping grouping
        Method mockMuteCollision = new ImmutableMethod(
            "Lcom/android/server/notification/NotificationAttentionHelper;", "shouldMuteNotificationLocked",
            Collections.emptyList(), "I", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(5, Arrays.asList(
                new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0,
                    new ImmutableMethodReference("Landroid/app/Notification;", "suppressAlertingDueToGrouping", Collections.emptyList(), "Z")),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 1),
                new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 3, 0, 0, 0,
                    new ImmutableMethodReference("Lcom/android/server/notification/NotificationUsageStats;", "isAlertRateLimited", Collections.singletonList("Ljava/lang/String;"), "Z")),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 3), // collides with pkgReg v3!
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        String[] collisionNote = new String[1];
        Method patchedMuteCollision = (Method) wrapMute.invoke(null, mockMuteCollision, collisionNote);
        expectTrue("wrapMuteReasons skips isAlertRateLimited when resReg == pkgReg",
            patchedMuteCollision != null
            && methodCalls(patchedMuteCollision, "Lcom/android/server/am/FcmWakeFilter;", "shouldSuppressGrouping")
            && !methodCalls(patchedMuteCollision, "Lcom/android/server/am/FcmWakeFilter;", "filterAlertRateLimited"));

        // (c) 3rc INVOKE_VIRTUAL_RANGE with high registers >= 16 (resReg=v17, pkgReg=v18 -> pkgReg == resReg + 1)
        Method mockMuteRange = new ImmutableMethod(
            "Lcom/android/server/notification/NotificationAttentionHelper;", "shouldMuteNotificationLocked",
            Collections.emptyList(), "I", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(20, Arrays.asList(
                new ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 16, 1,
                    new ImmutableMethodReference("Landroid/app/Notification;", "suppressAlertingDueToGrouping", Collections.emptyList(), "Z")),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 16),
                new ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 17, 2,
                    new ImmutableMethodReference("Lcom/android/server/notification/NotificationUsageStats;", "isAlertRateLimited", Collections.singletonList("Ljava/lang/String;"), "Z")),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 17),
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        String[] rangeNote = new String[1];
        Method patchedMuteRange = (Method) wrapMute.invoke(null, mockMuteRange, rangeNote);
        boolean rangeUsedStaticRange = false;
        if (patchedMuteRange != null && patchedMuteRange.getImplementation() != null) {
            int staticRangeHits = 0;
            for (Instruction ins : patchedMuteRange.getImplementation().getInstructions()) {
                if (ins.getOpcode() == Opcode.INVOKE_STATIC_RANGE && ins instanceof ReferenceInstruction) {
                    String refStr = ((ReferenceInstruction) ins).getReference().toString();
                    if (refStr.contains("shouldSuppressGrouping") || refStr.contains("filterAlertRateLimited")) {
                        staticRangeHits++;
                    }
                }
            }
            rangeUsedStaticRange = (staticRangeHits == 2);
        }
        expectTrue("wrapMuteReasons wraps 3rc high-register (>=16) sites using INVOKE_STATIC_RANGE",
            patchedMuteRange != null && rangeUsedStaticRange);

        // V20 hookIsForceStopEnable
        java.lang.reflect.Method hookForceStop = Hyperos3A16CnMiuiServicesPatcher.class.getDeclaredMethod(
            "hookIsForceStopEnable", Method.class);
        hookForceStop.setAccessible(true);
        Method mockForceStop = new ImmutableMethod(
            "Lcom/android/server/am/ProcessManagerService;", "isForceStopEnable",
            Arrays.asList(
                new ImmutableMethodParameter("Lcom/android/server/am/ProcessRecord;", Collections.emptySet(), "app"),
                new ImmutableMethodParameter("I", Collections.emptySet(), "policy")),
            "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(5, Arrays.asList(
                new ImmutableInstruction22c(Opcode.IGET_OBJECT, 0, 3,
                    new ImmutableFieldReference("Lcom/android/server/am/ProcessRecord;", "info", "Landroid/content/pm/ApplicationInfo;")),
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        Method patchedForceStop = (Method) hookForceStop.invoke(null, mockForceStop);
        expectTrue("hookIsForceStopEnable injects shouldKeepNotificationsOnClean",
            patchedForceStop != null && methodCalls(patchedForceStop, "Lcom/android/server/am/FcmWakeFilter;", "shouldKeepNotificationsOnClean"));

        // 10. HIGH #3: DexUtils.patchCheckApplicationAutoStart:
        //   (a) primary path injects shouldAllowC2dmAutoStart & replaces IS_INTERNATIONAL_BUILD with const 0
        //   (b) fallback path (insufficient locals) replaces IS_INTERNATIONAL_BUILD with const 1
        //   (c) hasC2dmAutoStartBypass path returns original method when ROM already bypasses C2DM
        Method mockAutoStart = new ImmutableMethod(
            "Lcom/android/server/am/BroadcastQueueModernStubImpl;", "checkApplicationAutoStart",
            Arrays.asList(
                new ImmutableMethodParameter("Lcom/android/server/am/BroadcastQueue;", Collections.emptySet(), "q"),
                new ImmutableMethodParameter("Lcom/android/server/am/BroadcastRecord;", Collections.emptySet(), "r"),
                new ImmutableMethodParameter("Landroid/content/pm/ResolveInfo;", Collections.emptySet(), "info")),
            "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(8, Arrays.asList(
                new ImmutableInstruction22c(Opcode.IGET_OBJECT, 0, 6,
                    new ImmutableFieldReference("Lcom/android/server/am/BroadcastRecord;", "intent", "Landroid/content/Intent;")),
                new ImmutableInstruction22c(Opcode.IGET_OBJECT, 1, 7,
                    new ImmutableFieldReference("Landroid/content/pm/ResolveInfo;", "activityInfo", "Landroid/content/pm/ActivityInfo;")),
                new ImmutableInstruction22c(Opcode.IGET_OBJECT, 1, 1,
                    new ImmutableFieldReference("Landroid/content/pm/ActivityInfo;", "applicationInfo", "Landroid/content/pm/ApplicationInfo;")),
                new ImmutableInstruction22c(Opcode.IGET_OBJECT, 1, 1,
                    new ImmutableFieldReference("Landroid/content/pm/ApplicationInfo;", "packageName", "Ljava/lang/String;")),
                new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 2,
                    new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                new ImmutableInstruction11x(Opcode.RETURN, 2)), null, null));
        String[] v4Note = new String[1];
        Method patchedV4 = DexUtils.patchCheckApplicationAutoStart(mockAutoStart, "BroadcastQueueModernStubImpl", v4Note);
        expectTrue("patchCheckApplicationAutoStart injects shouldAllowC2dmAutoStart",
            patchedV4 != null && methodCalls(patchedV4, "Lcom/android/server/am/FcmWakeFilter;", "shouldAllowC2dmAutoStart"));
        boolean v4StillReadsIntl = false;
        Integer v4IntlReplacementLit = null;
        if (patchedV4 != null && patchedV4.getImplementation() != null) {
            List<Instruction> v4Insns = new ArrayList<>();
            for (Instruction ins : patchedV4.getImplementation().getInstructions()) {
                v4Insns.add(ins);
                if (ins instanceof ReferenceInstruction && ((ReferenceInstruction) ins).getReference().toString().contains("IS_INTERNATIONAL_BUILD")) {
                    v4StillReadsIntl = true;
                }
            }
            // The original SGET_BOOLEAN v2, IS_INTERNATIONAL_BUILD was directly before final RETURN v2
            if (v4Insns.size() >= 2) {
                Instruction replaced = v4Insns.get(v4Insns.size() - 2);
                if ((replaced.getOpcode() == Opcode.CONST_4 || replaced.getOpcode() == Opcode.CONST_16)
                        && replaced instanceof OneRegisterInstruction
                        && ((OneRegisterInstruction) replaced).getRegisterA() == 2
                        && replaced instanceof NarrowLiteralInstruction) {
                    v4IntlReplacementLit = ((NarrowLiteralInstruction) replaced).getNarrowLiteral();
                }
            }
        }
        expectTrue("patchCheckApplicationAutoStart eliminates IS_INTERNATIONAL_BUILD read", !v4StillReadsIntl);
        expectTrue("patchCheckApplicationAutoStart zeroes IS_INTERNATIONAL_BUILD (const v2, 0) on primary path",
            Integer.valueOf(0).equals(v4IntlReplacementLit));

        // (b) Fallback path: ownLocals == 1 (< 3 required for preamble) -> IS_INTERNATIONAL_BUILD replaced with const 1
        Method mockAutoStartFallback = new ImmutableMethod(
            "Lcom/android/server/am/BroadcastQueueModernStubImpl;", "checkApplicationAutoStart",
            Arrays.asList(
                new ImmutableMethodParameter("Lcom/android/server/am/BroadcastQueue;", Collections.emptySet(), "q"),
                new ImmutableMethodParameter("Lcom/android/server/am/BroadcastRecord;", Collections.emptySet(), "r"),
                new ImmutableMethodParameter("Landroid/content/pm/ResolveInfo;", Collections.emptySet(), "info")),
            "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(5 /* 4 params + 1 ownLocal */, Arrays.asList(
                new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                    new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        String[] v4FallbackNote = new String[1];
        Method patchedV4Fallback = DexUtils.patchCheckApplicationAutoStart(mockAutoStartFallback, "BroadcastQueueModernStubImpl", v4FallbackNote);
        Integer v4FallbackLit = null;
        if (patchedV4Fallback != null && patchedV4Fallback.getImplementation() != null) {
            Iterator<? extends Instruction> it = patchedV4Fallback.getImplementation().getInstructions().iterator();
            if (it.hasNext()) {
                Instruction first = it.next();
                if ((first.getOpcode() == Opcode.CONST_4 || first.getOpcode() == Opcode.CONST_16)
                        && first instanceof OneRegisterInstruction
                        && ((OneRegisterInstruction) first).getRegisterA() == 0
                        && first instanceof NarrowLiteralInstruction) {
                    v4FallbackLit = ((NarrowLiteralInstruction) first).getNarrowLiteral();
                }
            }
        }
        expectTrue("patchCheckApplicationAutoStart fallback replaces IS_INTERNATIONAL_BUILD with const 1 (no filter preamble)",
            patchedV4Fallback != null
                && !methodCalls(patchedV4Fallback, "Lcom/android/server/am/FcmWakeFilter;", "shouldAllowC2dmAutoStart")
                && Integer.valueOf(1).equals(v4FallbackLit));

        // (c) hasC2dmAutoStartBypass: ROM already special-cases C2DM without IS_INTERNATIONAL_BUILD
        Method mockAlreadyBypassed = new ImmutableMethod(
            "Lcom/android/server/am/BroadcastQueueModernStubImpl;", "checkApplicationAutoStart",
            Arrays.asList(
                new ImmutableMethodParameter("Lcom/android/server/am/BroadcastQueue;", Collections.emptySet(), "q"),
                new ImmutableMethodParameter("Lcom/android/server/am/BroadcastRecord;", Collections.emptySet(), "r"),
                new ImmutableMethodParameter("Landroid/content/pm/ResolveInfo;", Collections.emptySet(), "info")),
            "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(5, Arrays.asList(
                new ImmutableInstruction21c(Opcode.CONST_STRING, 0,
                    new com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference(C2DM)),
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
        String[] v4BypassNote = new String[1];
        Method patchedV4Bypass = DexUtils.patchCheckApplicationAutoStart(mockAlreadyBypassed, "BroadcastQueueModernStubImpl", v4BypassNote);
        expectTrue("patchCheckApplicationAutoStart reports NOT hooked when hook fields and IS_INTERNATIONAL_BUILD are absent",
            patchedV4Bypass == mockAlreadyBypassed && v4BypassNote[0] != null && v4BypassNote[0].contains("NOT hooked"));

        // 11. MEDIUM #7 & #8: Synthetic JAR tests for MIUI 14 hooks, V18 guards + positive paths,
        // writeDexWithSpill protection + 64K conservation, and writeOverflowDexes multi-DEX splitting
        File synDir = Files.createTempDirectory("xnf_syn_patch_").toFile();
        try {
            // Minimal synthetic FcmWakeFilter DEX JAR containing the methods referenced by hooks
            ClassDef stubFilter = simpleClass("Lcom/android/server/am/FcmWakeFilter;",
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "noteGreezeCallee", Collections.singletonList("Ljava/lang/String;"), "V", 1),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "clearGreezeCallee", Collections.emptyList(), "V", 1),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "checkGreezeAllowRequest", Collections.singletonList("Ljava/lang/String;"), "I", 2),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "shouldAllowC2dmAutoStart", Arrays.asList("Ljava/lang/String;", "Ljava/lang/String;"), "Z", 2),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "shouldBypassFullScreenIntent", Collections.singletonList("Ljava/lang/String;"), "Z", 2),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "checkGreezeBroadcastAllow", Arrays.asList("Ljava/lang/String;", "Ljava/lang/String;"), "I", 2),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "shouldThawBackgroundAction", Arrays.asList("Ljava/lang/String;", "Ljava/lang/String;"), "Z", 2),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "shouldShieldProcessFromFreeze", Arrays.asList("Ljava/lang/String;", "[Ljava/lang/String;"), "Z", 2),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "shouldShieldFromFreeze", Collections.singletonList("Ljava/lang/String;"), "Z", 2),
                staticMethod("Lcom/android/server/am/FcmWakeFilter;", "shouldExemptAlarm", Collections.singletonList("Ljava/lang/String;"), "Z", 2));
            File fakePatcherJar = buildDexJar(new File(synDir, "fake_patcher.jar"), entry("classes.dex", stubFilter));

            // 11a. MIUI 14 isRestrictBackgroundAction with ownLocals==1 + try-block RETURN + THROW ->
            // noteGreezeCallee at entry, clearGreezeCallee before every exit, and isNeedAllowRequest -> checkGreezeAllowRequest
            ImmutableExceptionHandler eh = new ImmutableExceptionHandler("Ljava/lang/Throwable;", 2);
            ImmutableTryBlock tb = new ImmutableTryBlock(0, 2, Collections.singletonList(eh));
            Method miui14Bg = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "isRestrictBackgroundAction",
                Arrays.asList(
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(7 /* 6 param regs + 1 ownLocal */, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                    new ImmutableInstruction11x(Opcode.RETURN, 0),    // RETURN inside try with ownLocals==1!
                    new ImmutableInstruction11x(Opcode.THROW, 0)),    // THROW exit!
                    Collections.singletonList(tb), null));
            Method miui14NeedAllow = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "isNeedAllowRequest",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(6, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            ClassDef miui14Greeze = simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", miui14Bg, miui14NeedAllow);
            ClassDef miui14Bq = simpleClass("Lcom/android/server/am/BroadcastQueueImpl;", mockAutoStart);

            File miui14Src = buildDexJar(new File(synDir, "miui14_src.jar"), entry("classes.dex", miui14Greeze, miui14Bq));
            File miui14Dst = new File(synDir, "miui14_dst.jar");
            PatchResult miui14Res = Miui14A13GlobalMiuiServicesPatcher.patchMiuiServicesJar(miui14Src, miui14Dst, synDir, fakePatcherJar);
            expectTrue("MIUI 14 synthetic patch succeeds", miui14Res.success && miui14Res.v2_screenoff_thaw && miui14Res.v4_autostart_bypass);
            expectTrue("MIUI 14 synthetic output passes LinkageVerifier",
                LinkageVerifier.verifyJarLinkage(miui14Dst, FILTER_PREFIX, miui14Src));
            int clearCalls = countMethodCallsInJar(miui14Dst, "Lcom/miui/server/greeze/GreezeManagerService;",
                "isRestrictBackgroundAction", "Lcom/android/server/am/FcmWakeFilter;", "clearGreezeCallee");
            expectInt("MIUI 14 clearGreezeCallee injected before BOTH try-RETURN (ownLocals==1) and THROW", 2, clearCalls);
            int noteCalls = countMethodCallsInJar(miui14Dst, "Lcom/miui/server/greeze/GreezeManagerService;",
                "isRestrictBackgroundAction", "Lcom/android/server/am/FcmWakeFilter;", "noteGreezeCallee");
            expectInt("MIUI 14 noteGreezeCallee injected at entry of isRestrictBackgroundAction", 1, noteCalls);
            int needAllowCalls = countMethodCallsInJar(miui14Dst, "Lcom/miui/server/greeze/GreezeManagerService;",
                "isNeedAllowRequest", "Lcom/android/server/am/FcmWakeFilter;", "checkGreezeAllowRequest");
            expectInt("MIUI 14 checkGreezeAllowRequest injected into isNeedAllowRequest", 1, needAllowCalls);
            int firstNotePos = firstMethodCallIndexInJar(miui14Dst, "Lcom/miui/server/greeze/GreezeManagerService;",
                "isRestrictBackgroundAction", "Lcom/android/server/am/FcmWakeFilter;", "noteGreezeCallee");
            int firstClearPos = firstMethodCallIndexInJar(miui14Dst, "Lcom/miui/server/greeze/GreezeManagerService;",
                "isRestrictBackgroundAction", "Lcom/android/server/am/FcmWakeFilter;", "clearGreezeCallee");
            expectTrue("MIUI 14 noteGreezeCallee precedes clearGreezeCallee in isRestrictBackgroundAction",
                firstNotePos >= 0 && firstClearPos > firstNotePos);

            // 11b. MIUI 14 duplicate GreezeManagerService shadowing: classes.dex unpatchable, classes2.dex patchable -> MUST FAIL!
            ClassDef unpatchableGreeze = simpleClass("Lcom/miui/server/greeze/GreezeManagerService;");
            File shadowedSrc = buildDexJar(new File(synDir, "miui14_shadowed.jar"),
                entry("classes.dex", unpatchableGreeze, miui14Bq),
                entry("classes2.dex", miui14Greeze));
            File shadowedDst = new File(synDir, "miui14_shadowed_dst.jar");
            PatchResult shadowRes = Miui14A13GlobalMiuiServicesPatcher.patchMiuiServicesJar(shadowedSrc, shadowedDst, synDir, fakePatcherJar);
            expectTrue("MIUI 14 rejects shadowed unpatched GreezeManagerService in classes.dex", !shadowRes.success);

            // 11c. MEDIUM #7: V18 guard (negative) test + positive patching test
            // Code-unit offsets: SGET_BOOLEAN (21c) occupies [0, 2); RETURN_VOID (10x) sits at code address 2.
            Method v18InTry = new ImmutableMethod(
                "Lcom/android/server/notification/NotificationManagerServiceImpl;", "checkFullScreenIntent",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(5, Arrays.asList(
                    new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                        new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    Collections.singletonList(new ImmutableTryBlock(0, 2, Collections.singletonList(
                        new ImmutableExceptionHandler("Ljava/lang/Throwable;", 2)))), null));
            Method h3IsAllow = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "isAllowBroadcast",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(8, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            Method h3Trigger = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "triggerGMSLimitAction",
                Collections.emptyList(), "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(2, Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            File v18GuardSrc = buildDexJar(new File(synDir, "v18_guard.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/notification/NotificationManagerServiceImpl;", v18InTry)));
            File v18GuardDst = new File(synDir, "v18_guard_dst.jar");
            PatchResult v18GuardRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v18GuardSrc, v18GuardDst, synDir, fakePatcherJar);
            expectTrue("V18 safely skips when SGET_BOOLEAN is inside try block", v18GuardRes.success && !v18GuardRes.v18_fullscreen_intent);
            expectTrue("V18 guard output passes LinkageVerifier",
                LinkageVerifier.verifyJarLinkage(v18GuardDst, FILTER_PREFIX, v18GuardSrc));

            // 11c-pos. Positive V18 test: safe targetReg != paramReg outside try -> hook MUST succeed!
            Method v18Safe = new ImmutableMethod(
                "Lcom/android/server/notification/NotificationManagerServiceImpl;", "checkFullScreenIntent",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(5, Arrays.asList(
                    // p0=v2(this), p1=v3(I), p2=v4(String); targetReg=v0 != pkgReg=v4
                    new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                        new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            File v18PosSrc = buildDexJar(new File(synDir, "v18_pos.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/notification/NotificationManagerServiceImpl;", v18Safe)));
            File v18PosDst = new File(synDir, "v18_pos_dst.jar");
            PatchResult v18PosRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v18PosSrc, v18PosDst, synDir, fakePatcherJar);
            expectTrue("V18 positive patch succeeds", v18PosRes.success && v18PosRes.v18_fullscreen_intent);
            expectTrue("V18 positive output passes LinkageVerifier",
                LinkageVerifier.verifyJarLinkage(v18PosDst, FILTER_PREFIX, v18PosSrc));
            expectInt("V18 positive injects shouldBypassFullScreenIntent", 1,
                countMethodCallsInJar(v18PosDst, "Lcom/android/server/notification/NotificationManagerServiceImpl;",
                    "checkFullScreenIntent", "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassFullScreenIntent"));

            // 11c-2. Regression for real HyperOS 4.0/4.1 checkFullScreenIntent where D8 reuses pkgReg
            // strictly AFTER the IS_INTERNATIONAL_BUILD site (must PASS), vs a loop back-edge or prefix
            // write reaching the site (must SKIP).
            Method v18PostReuse = new ImmutableMethod(
                "Lcom/android/server/notification/NotificationManagerServiceImpl;", "checkFullScreenIntent",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(5, Arrays.asList(
                    // p0=v2(this), p1=v3(I), p2=v4(String); sget at idx 0, then D8 reuses v4 at idx 1
                    new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                        new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                    new ImmutableInstruction21c(Opcode.CONST_STRING, 4,
                        new ImmutableStringReference("MIUILOG- Permission Denied")),
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            File v18ReuseSrc = buildDexJar(new File(synDir, "v18_reuse.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/notification/NotificationManagerServiceImpl;", v18PostReuse)));
            File v18ReuseDst = new File(synDir, "v18_reuse_dst.jar");
            PatchResult v18ReuseRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v18ReuseSrc, v18ReuseDst, synDir, fakePatcherJar);
            expectTrue("V18 patches cleanly when D8 reuses pkgReg strictly after IS_INTERNATIONAL_BUILD site",
                v18ReuseRes.success && v18ReuseRes.v18_fullscreen_intent);
            expectTrue("V18 post-site reuse output passes LinkageVerifier",
                LinkageVerifier.verifyJarLinkage(v18ReuseDst, FILTER_PREFIX, v18ReuseSrc));

            // Back-edge loop clobbering pkgReg and jumping back to idx 0 MUST be rejected
            Method v18LoopClobber = new ImmutableMethod(
                "Lcom/android/server/notification/NotificationManagerServiceImpl;", "checkFullScreenIntent",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(5, Arrays.asList(
                    // code unit 0 (len 2): sget-boolean v0, Build.IS_INTERNATIONAL_BUILD
                    new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                        new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                    // code unit 2 (len 2): if-nez v0, +4 (offset to code unit 6 = return-void)
                    new ImmutableInstruction21t(Opcode.IF_NEZ, 0, 4),
                    // code unit 4 (len 1): const/4 v4, 0 (clobbers pkgReg!)
                    new ImmutableInstruction11n(Opcode.CONST_4, 4, 0),
                    // code unit 5 (len 1): goto -5 (back-edge to code unit 0!)
                    new ImmutableInstruction10t(Opcode.GOTO, -5),
                    // code unit 6 (len 1): return-void
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            File v18LoopSrc = buildDexJar(new File(synDir, "v18_loop.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/notification/NotificationManagerServiceImpl;", v18LoopClobber)));
            File v18LoopDst = new File(synDir, "v18_loop_dst.jar");
            PatchResult v18LoopRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v18LoopSrc, v18LoopDst, synDir, fakePatcherJar);
            expectTrue("V18 skips site when backward loop clobbers pkgReg and jumps back to site",
                v18LoopRes.success && !v18LoopRes.v18_fullscreen_intent);

            // 11c-3. V18 exact single String parameter selection:
            // (a) second String appended -> MUST skip
            Method v18TwoStrings = new ImmutableMethod(
                "Lcom/android/server/notification/NotificationManagerServiceImpl;", "checkFullScreenIntent",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(6, Arrays.asList(
                    new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                        new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            File v18TwoStrSrc = buildDexJar(new File(synDir, "v18_twostr.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/notification/NotificationManagerServiceImpl;", v18TwoStrings)));
            File v18TwoStrDst = new File(synDir, "v18_twostr_dst.jar");
            PatchResult v18TwoStrRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v18TwoStrSrc, v18TwoStrDst, synDir, fakePatcherJar);
            expectTrue("V18 skips when signature has two String parameters",
                v18TwoStrRes.success && !v18TwoStrRes.v18_fullscreen_intent);

            // (b) single String in the middle (I, String, I)V -> MUST hook using the middle String register (v4)
            // totalRegs=6, params=(this=v2, I=v3, String=v4, I=v5)
            Method v18MidString = new ImmutableMethod(
                "Lcom/android/server/notification/NotificationManagerServiceImpl;", "checkFullScreenIntent",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null)),
                "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(6, Arrays.asList(
                    new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                        new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            File v18MidStrSrc = buildDexJar(new File(synDir, "v18_midstr.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/notification/NotificationManagerServiceImpl;", v18MidString)));
            File v18MidStrDst = new File(synDir, "v18_midstr_dst.jar");
            PatchResult v18MidStrRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v18MidStrSrc, v18MidStrDst, synDir, fakePatcherJar);
            expectTrue("V18 succeeds when single String parameter is in the middle",
                v18MidStrRes.success && v18MidStrRes.v18_fullscreen_intent);
            expectTrue("V18 middle-String output passes LinkageVerifier",
                LinkageVerifier.verifyJarLinkage(v18MidStrDst, FILTER_PREFIX, v18MidStrSrc));
            int v18MidMovedSrcReg = -1;
            {
                com.android.tools.smali.dexlib2.iface.MultiDexContainer<? extends DexBackedDexFile> mc =
                    DexFileFactory.loadDexContainer(v18MidStrDst, null);
                for (String en : mc.getDexEntryNames()) {
                    for (ClassDef cd : mc.getEntry(en).getDexFile().getClasses()) {
                        if (!"Lcom/android/server/notification/NotificationManagerServiceImpl;".equals(cd.getType())) continue;
                        for (Method dm : cd.getMethods()) {
                            if (!"checkFullScreenIntent".equals(dm.getName()) || dm.getImplementation() == null) continue;
                            for (Instruction ins : dm.getImplementation().getInstructions()) {
                                if (ins.getOpcode() == Opcode.MOVE_OBJECT_FROM16 && ins instanceof TwoRegisterInstruction) {
                                    v18MidMovedSrcReg = ((TwoRegisterInstruction) ins).getRegisterB();
                                    break;
                                }
                            }
                        }
                    }
                }
            }
            expectInt("V18 middle-String hooks register v4 (middle String param)", 4, v18MidMovedSrcReg);

            // 11c-4. Greeze side-hook visibility: all 4 present vs freezeProcess missing/renamed
            ClassDef synRunningProc = new ImmutableClassDef(
                "Lcom/miui/server/greeze/RunningProcess;", AccessFlags.PUBLIC.getValue(), "Ljava/lang/Object;",
                Collections.emptyList(), null, Collections.emptySet(),
                Arrays.asList(
                    new ImmutableField("Lcom/miui/server/greeze/RunningProcess;", "processName", "Ljava/lang/String;",
                        AccessFlags.PUBLIC.getValue(), null, Collections.emptySet(), Collections.emptySet()),
                    new ImmutableField("Lcom/miui/server/greeze/RunningProcess;", "pkgList", "[Ljava/lang/String;",
                        AccessFlags.PUBLIC.getValue(), null, Collections.emptySet(), Collections.emptySet())),
                Collections.emptyList());
            Method greezeGetPkg = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "getPackageNameFromUid",
                Collections.singletonList(new ImmutableMethodParameter("I", Collections.emptySet(), null)),
                "Ljava/lang/String;", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(3, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    new ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)), null, null));
            Method greezeIsUidFrozen = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "isUidFrozen",
                Collections.singletonList(new ImmutableMethodParameter("I", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(3, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            Method greezeThawAsync = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "thawUidAsync",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(5, Collections.singletonList(
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            Method greezeRestrictBg = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "isRestrictBackgroundAction",
                Arrays.asList(
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(10, Arrays.asList(
                    new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 4, 8, 0, 0, 0,
                        new ImmutableMethodReference("Lcom/miui/server/greeze/GreezeManagerService;", "isUidFrozen",
                            Collections.singletonList("I"), "Z")),
                    new ImmutableInstruction11x(Opcode.MOVE_RESULT, 0),
                    new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 4, 4, 8, 8, 5, 0,
                        new ImmutableMethodReference("Lcom/miui/server/greeze/GreezeManagerService;", "thawUidAsync",
                            Arrays.asList("I", "I", "Ljava/lang/String;"), "V")),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            Method greezeFreezeProc = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "freezeProcess",
                Arrays.asList(
                    new ImmutableMethodParameter("Lcom/miui/server/greeze/RunningProcess;", Collections.emptySet(), null),
                    new ImmutableMethodParameter("J", Collections.emptySet(), null),
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(8, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            Method greezeFreezeProcWrongSig = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "freezeProcess",
                Collections.singletonList(new ImmutableMethodParameter("I", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(4, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 1),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            Method greezeGoogleFreeze = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService;", "isAllowByGoogleFreeze",
                Arrays.asList(
                    new ImmutableMethodParameter("I", Collections.emptySet(), null),
                    new ImmutableMethodParameter("Ljava/lang/String;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(5, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            // GreezeManagerService$21.run()V with locals v0..v4 (v0,v1 dead everywhere), this=v5
            Method greezeNotifyRun = new ImmutableMethod(
                "Lcom/miui/server/greeze/GreezeManagerService$21;", "run",
                Collections.emptyList(), "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(6, Arrays.asList(
                    // code 0 (len 2): iget-object v2, v5, this$0
                    new ImmutableInstruction22c(Opcode.IGET_OBJECT, 2, 5,
                        new ImmutableFieldReference("Lcom/miui/server/greeze/GreezeManagerService$21;", "this$0",
                            "Lcom/miui/server/greeze/GreezeManagerService;")),
                    // code 2 (len 2): iget v3, v5, val$uid
                    new ImmutableInstruction22c(Opcode.IGET, 3, 5,
                        new ImmutableFieldReference("Lcom/miui/server/greeze/GreezeManagerService$21;", "val$uid", "I")),
                    // code 4 (len 3): invoke-virtual {v2, v3}, AurogonImmobulusMode.isSystemOrMiuiImportantApp(I)Z
                    new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 3, 0, 0, 0,
                        new ImmutableMethodReference("Lcom/miui/server/greeze/AurogonImmobulusMode;",
                            "isSystemOrMiuiImportantApp", Collections.singletonList("I"), "Z")),
                    // code 7 (len 1): move-result v4
                    new ImmutableInstruction11x(Opcode.MOVE_RESULT, 4),
                    // code 8 (len 2): if-nez v4, +6 (target = code 14 = thawUid)
                    new ImmutableInstruction21t(Opcode.IF_NEZ, 4, 6),
                    // code 10 (len 3): invoke-virtual {v2, v3}, updateScreenOffLimitUid(I)V
                    new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 3, 0, 0, 0,
                        new ImmutableMethodReference("Lcom/miui/server/greeze/AurogonImmobulusMode;",
                            "updateScreenOffLimitUid", Collections.singletonList("I"), "V")),
                    // code 13 (len 1): return-void
                    new ImmutableInstruction10x(Opcode.RETURN_VOID),
                    // code 14 (len 3): invoke-virtual {v2, v3}, GreezeManagerService.thawUid(I)V
                    new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 2, 3, 0, 0, 0,
                        new ImmutableMethodReference("Lcom/miui/server/greeze/GreezeManagerService;",
                            "thawUid", Collections.singletonList("I"), "V")),
                    // code 17 (len 1): return-void
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            ClassDef synGreezeRunnable = simpleClass("Lcom/miui/server/greeze/GreezeManagerService$21;", greezeNotifyRun);

            File greezeAllSrc = buildDexJar(new File(synDir, "greeze_all.jar"),
                entry("classes.dex",
                    synRunningProc,
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;",
                        h3IsAllow, h3Trigger, greezeGetPkg, greezeIsUidFrozen, greezeThawAsync,
                        greezeRestrictBg, greezeFreezeProc, greezeGoogleFreeze),
                    synGreezeRunnable,
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart)));
            File greezeAllDst = new File(synDir, "greeze_all_dst.jar");
            PatchResult greezeAllRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(greezeAllSrc, greezeAllDst, synDir, fakePatcherJar);
            expectTrue("Greeze all 4 side hooks succeed without 'not hooked' in v2_note",
                greezeAllRes.success && greezeAllRes.v2_screenoff_thaw
                    && !greezeAllRes.v2_note.contains("not hooked")
                    && !greezeAllRes.v2_note.contains("not in this ROM")
                    && greezeAllRes.v2_note.contains("isRestrictBackgroundAction")
                    && greezeAllRes.v2_note.contains("freezeProcess")
                    && greezeAllRes.v2_note.contains("isAllowByGoogleFreeze")
                    && greezeAllRes.v2_note.contains("notifyExcuteServices"));

            File greezeMissFpSrc = buildDexJar(new File(synDir, "greeze_miss_fp.jar"),
                entry("classes.dex",
                    synRunningProc,
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;",
                        h3IsAllow, h3Trigger, greezeGetPkg, greezeIsUidFrozen, greezeThawAsync,
                        greezeRestrictBg, greezeFreezeProcWrongSig, greezeGoogleFreeze),
                    synGreezeRunnable,
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart)));
            File greezeMissFpDst = new File(synDir, "greeze_miss_fp_dst.jar");
            PatchResult greezeMissFpRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(greezeMissFpSrc, greezeMissFpDst, synDir, fakePatcherJar);
            expectTrue("Greeze missing freezeProcess keeps V2 pass and reports 'not hooked: freezeProcess'",
                greezeMissFpRes.success && greezeMissFpRes.v2_screenoff_thaw
                    && greezeMissFpRes.v2_note.endsWith("; not hooked: freezeProcess"));

            // 11c-5. V19 missing-hook visibility: init-only -> v19 false + note; one missing -> v19 true + not hooked
            Method v19Init = new ImmutableMethod(
                "Lcom/android/server/alarm/AlarmManagerServiceStubImpl;", "init",
                Collections.emptyList(), "V", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(3, Arrays.asList(
                    new ImmutableInstruction21c(Opcode.SGET_BOOLEAN, 0,
                        new ImmutableFieldReference("Lmiui/os/Build;", "IS_INTERNATIONAL_BUILD", "Z")),
                    new ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null));
            ImmutableFieldReference alarmSrcPkgField = new ImmutableFieldReference(
                "Lcom/android/server/alarm/Alarm;", "sourcePackage", "Ljava/lang/String;");
            Method v19Ssru = new ImmutableMethod(
                "Lcom/android/server/alarm/AlarmManagerServiceStubImpl;", "isExemptFromSsru",
                Collections.singletonList(new ImmutableMethodParameter("Lcom/android/server/alarm/Alarm;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(4, Arrays.asList(
                    new ImmutableInstruction22c(Opcode.IGET_OBJECT, 0, 3, alarmSrcPkgField),
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            Method v19AllowedSend = new ImmutableMethod(
                "Lcom/android/server/alarm/AlarmManagerServiceStubImpl;", "checkAlarmIsAllowedSend",
                Collections.singletonList(new ImmutableMethodParameter("Lcom/android/server/alarm/Alarm;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(4, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));
            Method v19Align = new ImmutableMethod(
                "Lcom/android/server/alarm/AlarmManagerServiceStubImpl;", "alignAlarmLocked",
                Collections.singletonList(new ImmutableMethodParameter("Lcom/android/server/alarm/Alarm;", Collections.emptySet(), null)),
                "Z", AccessFlags.PUBLIC.getValue(), Collections.emptySet(), Collections.emptySet(),
                new ImmutableMethodImplementation(4, Arrays.asList(
                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                    new ImmutableInstruction11x(Opcode.RETURN, 0)), null, null));

            File v19InitOnlySrc = buildDexJar(new File(synDir, "v19_init_only.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;", v19Init)));
            File v19InitOnlyDst = new File(synDir, "v19_init_only_dst.jar");
            PatchResult v19InitOnlyRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v19InitOnlySrc, v19InitOnlyDst, synDir, fakePatcherJar);
            expectTrue("V19 init-only sets v19_alarm_whitelist=false and reports init only + not hooked",
                v19InitOnlyRes.success && !v19InitOnlyRes.v19_alarm_whitelist
                    && v19InitOnlyRes.v19_note.startsWith("AlarmManagerServiceStubImpl (init only); not hooked:")
                    && v19InitOnlyRes.v19_note.contains("isExemptFromSsru")
                    && v19InitOnlyRes.v19_note.contains("adjustAlarmLocked"));
            expectTrue("Greeze side hook targets the ROM does not have are listed without 'not hooked'",
                v19InitOnlyRes.v2_note.endsWith("; not in this ROM: isRestrictBackgroundAction, freezeProcess, "
                    + "isAllowByGoogleFreeze, notifyExcuteServices.run"));

            File v19OneMissSrc = buildDexJar(new File(synDir, "v19_one_miss.jar"),
                entry("classes.dex",
                    simpleClass("Lcom/miui/server/greeze/GreezeManagerService;", h3IsAllow, h3Trigger),
                    simpleClass("Lcom/android/server/am/BroadcastQueueModernStubImpl;", mockAutoStart),
                    simpleClass("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;", v19Init, v19Ssru, v19AllowedSend, v19Align)));
            File v19OneMissDst = new File(synDir, "v19_one_miss_dst.jar");
            PatchResult v19OneMissRes = Hyperos3A16CnMiuiServicesPatcher.patchMiuiServicesJar(v19OneMissSrc, v19OneMissDst, synDir, fakePatcherJar);
            expectTrue("V19 with one missing alarm hook keeps v19_alarm_whitelist=true and reports not hooked",
                v19OneMissRes.success && v19OneMissRes.v19_alarm_whitelist
                    && v19OneMissRes.v19_note.endsWith("; not hooked: adjustAlarmLocked"));

            // 11d. MEDIUM #11: DexUtils.writeDexWithSpill + DexUtils.writeOverflowDexes
            // Place KeepMe AT THE TAIL (index 70) right in the spill path so writeDexWithSpill MUST invoke
            // isProtected on it (a `t -> false` mutation spills KeepMe immediately and FAILS this test).
            List<ClassDef> overflowClasses = new ArrayList<>();
            Set<String> allExpectedTypes = new HashSet<>();
            // Create 70 classes x 1000 methods = 70,000 methods (> 65,535 Dalvik 16-bit limit)
            for (int ci = 0; ci < 70; ci++) {
                String cType = "Lcom/spill/Bulk" + ci + ";";
                allExpectedTypes.add(cType);
                List<Method> ms = new ArrayList<>(1000);
                for (int mi = 0; mi < 1000; mi++) {
                    ms.add(staticVoidMethod(cType, "m" + mi, 1,
                        Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID))));
                }
                overflowClasses.add(new ImmutableClassDef(cType, AccessFlags.PUBLIC.getValue(), "Ljava/lang/Object;",
                    Collections.emptyList(), null, Collections.emptySet(), Collections.emptyList(), ms));
            }
            allExpectedTypes.add("Lcom/protected/KeepMe;");
            overflowClasses.add(simpleClass("Lcom/protected/KeepMe;", staticVoidMethod("Lcom/protected/KeepMe;", "keep", 1,
                Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID)))));

            List<ClassDef> spilled = new ArrayList<>();
            AtomicBoolean keepMeChecked = new AtomicBoolean(false);
            byte[] primaryBytes = DexUtils.writeDexWithSpill(
                synDir, "spill_test_", "classes.dex", "classes2.dex",
                overflowClasses, spilled, Opcodes.getDefault(),
                t -> {
                    if ("Lcom/protected/KeepMe;".equals(t)) {
                        keepMeChecked.set(true);
                        return true;
                    }
                    return false;
                });
            expectTrue("writeDexWithSpill succeeds on 70K-method overflow DEX", primaryBytes != null && primaryBytes.length >= 96);
            expectTrue("writeDexWithSpill invoked isProtected on tail KeepMe class", keepMeChecked.get());
            expectTrue("writeDexWithSpill spilled unprotected tail classes", !spilled.isEmpty());
            expectTrue("writeDexWithSpill primary DEX tables stay within 64K limit",
                dexTablesWithin64K(primaryBytes));

            File tmpPrimaryDex = new File(synDir, "verify_primary.dex");
            Files.write(tmpPrimaryDex.toPath(), primaryBytes);
            DexBackedDexFile parsedPrimary = DexFileFactory.loadDexFile(tmpPrimaryDex, Opcodes.getDefault());
            Set<String> primaryTypes = new HashSet<>();
            for (ClassDef cd : parsedPrimary.getClasses()) {
                primaryTypes.add(cd.getType());
            }
            Set<String> spilledTypes = new HashSet<>();
            for (ClassDef cd : spilled) {
                spilledTypes.add(cd.getType());
            }
            expectTrue("writeDexWithSpill preserved protected tail class in primary DEX",
                primaryTypes.contains("Lcom/protected/KeepMe;") && !spilledTypes.contains("Lcom/protected/KeepMe;"));
            Set<String> unionTypes = new HashSet<>(primaryTypes);
            unionTypes.addAll(spilledTypes);
            expectInt("writeDexWithSpill conserves exact total class count (71)", 71,
                primaryTypes.size() + spilledTypes.size());
            expectTrue("writeDexWithSpill primary and spilled sets are disjoint and cover all 71 classes",
                unionTypes.equals(allExpectedTypes));

            // Verify DexUtils.writeOverflowDexes handles >64K pending classes by synthesizing multiple valid overflow DEXs
            List<ClassDef> largeOverflowPending = new ArrayList<>();
            Set<String> expectedOvfTypes = new HashSet<>();
            for (int ci = 0; ci < 70; ci++) {
                String cType = "Lcom/ovf/Chunk" + ci + ";";
                expectedOvfTypes.add(cType);
                List<Method> ms = new ArrayList<>(1000);
                for (int mi = 0; mi < 1000; mi++) {
                    ms.add(staticVoidMethod(cType, "o" + mi, 1,
                        Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID))));
                }
                largeOverflowPending.add(new ImmutableClassDef(cType, AccessFlags.PUBLIC.getValue(), "Ljava/lang/Object;",
                    Collections.emptyList(), null, Collections.emptySet(), Collections.emptyList(), ms));
            }
            expectedOvfTypes.add("Lcom/ovf/ProtectedTail;");
            largeOverflowPending.add(simpleClass("Lcom/ovf/ProtectedTail;", staticVoidMethod("Lcom/ovf/ProtectedTail;", "pin", 1,
                Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID)))));

            Map<String, byte[]> ovfMap = new LinkedHashMap<>();
            DexUtils.writeOverflowDexes(
                synDir, "ovf_test_", Collections.singletonList("classes.dex"),
                ovfMap, largeOverflowPending, "classes2.dex", Opcodes.getDefault(),
                t -> "Lcom/ovf/ProtectedTail;".equals(t));
            expectTrue("writeOverflowDexes drained pendingClasses", largeOverflowPending.isEmpty());
            expectTrue("writeOverflowDexes split 70K+ pending classes across >=2 overflow DEXs",
                ovfMap.size() >= 2 && ovfMap.containsKey("classes2.dex") && ovfMap.containsKey("classes3.dex"));
            Set<String> ovfCollected = new HashSet<>();
            boolean allOvfUnder64K = true;
            boolean ovfHadDuplicate = false;
            boolean tailKeptInFirstOvf = false;
            for (Map.Entry<String, byte[]> oe : ovfMap.entrySet()) {
                byte[] ob = oe.getValue();
                if (!dexTablesWithin64K(ob)) {
                    allOvfUnder64K = false;
                }
                File f = new File(synDir, "verify_" + oe.getKey());
                Files.write(f.toPath(), ob);
                DexBackedDexFile odf = DexFileFactory.loadDexFile(f, Opcodes.getDefault());
                for (ClassDef cd : odf.getClasses()) {
                    if (!ovfCollected.add(cd.getType())) {
                        ovfHadDuplicate = true;
                    }
                    if ("classes2.dex".equals(oe.getKey()) && "Lcom/ovf/ProtectedTail;".equals(cd.getType())) {
                        tailKeptInFirstOvf = true;
                    }
                }
            }
            expectTrue("writeOverflowDexes keeps every synthesized DEX within 64K limits", allOvfUnder64K);
            expectTrue("writeOverflowDexes preserves all 71 classes without loss or duplication",
                !ovfHadDuplicate && ovfCollected.equals(expectedOvfTypes));
            expectTrue("writeOverflowDexes kept protected tail class in first overflow DEX (classes2.dex)",
                tailKeptInFirstOvf);
        } finally {
            deleteRecursively(synDir);
        }
    }

    private static boolean methodCalls(Method m, String targetClass, String targetMethod) {
        if (m == null || m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction) {
                Object ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof com.android.tools.smali.dexlib2.iface.reference.MethodReference) {
                    com.android.tools.smali.dexlib2.iface.reference.MethodReference mr =
                        (com.android.tools.smali.dexlib2.iface.reference.MethodReference) ref;
                    if (targetClass.equals(mr.getDefiningClass()) && targetMethod.equals(mr.getName())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static int countMethodCallsInJar(File jar, String clsType, String methodName, String callCls, String callName) throws Exception {
        com.android.tools.smali.dexlib2.iface.MultiDexContainer<? extends com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile> c =
            com.android.tools.smali.dexlib2.DexFileFactory.loadDexContainer(jar, null);
        int count = 0;
        for (String en : c.getDexEntryNames()) {
            for (ClassDef cd : c.getEntry(en).getDexFile().getClasses()) {
                if (!clsType.equals(cd.getType())) continue;
                for (Method m : cd.getMethods()) {
                    if (!methodName.equals(m.getName()) || m.getImplementation() == null) continue;
                    for (Instruction ins : m.getImplementation().getInstructions()) {
                        if (ins instanceof ReferenceInstruction) {
                            Object ref = ((ReferenceInstruction) ins).getReference();
                            if (ref instanceof com.android.tools.smali.dexlib2.iface.reference.MethodReference) {
                                com.android.tools.smali.dexlib2.iface.reference.MethodReference mr =
                                    (com.android.tools.smali.dexlib2.iface.reference.MethodReference) ref;
                                if (callCls.equals(mr.getDefiningClass()) && callName.equals(mr.getName())) {
                                    count++;
                                }
                            }
                        }
                    }
                }
            }
        }
        return count;
    }

    private static int firstMethodCallIndexInJar(File jar, String clsType, String methodName, String callCls, String callName) throws Exception {
        com.android.tools.smali.dexlib2.iface.MultiDexContainer<? extends com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile> c =
            com.android.tools.smali.dexlib2.DexFileFactory.loadDexContainer(jar, null);
        for (String en : c.getDexEntryNames()) {
            for (ClassDef cd : c.getEntry(en).getDexFile().getClasses()) {
                if (!clsType.equals(cd.getType())) continue;
                for (Method m : cd.getMethods()) {
                    if (!methodName.equals(m.getName()) || m.getImplementation() == null) continue;
                    int idx = 0;
                    for (Instruction ins : m.getImplementation().getInstructions()) {
                        if (ins instanceof ReferenceInstruction) {
                            Object ref = ((ReferenceInstruction) ins).getReference();
                            if (ref instanceof com.android.tools.smali.dexlib2.iface.reference.MethodReference) {
                                com.android.tools.smali.dexlib2.iface.reference.MethodReference mr =
                                    (com.android.tools.smali.dexlib2.iface.reference.MethodReference) ref;
                                if (callCls.equals(mr.getDefiningClass()) && callName.equals(mr.getName())) {
                                    return idx;
                                }
                            }
                        }
                        idx++;
                    }
                }
            }
        }
        return -1;
    }

    private static boolean dexTablesWithin64K(byte[] dex) {
        if (dex == null || dex.length < 96) return false;
        long typeIds = readU32(dex, 64);
        long protoIds = readU32(dex, 72);
        long fieldIds = readU32(dex, 80);
        long methodIds = readU32(dex, 88);
        return typeIds <= 65535L && protoIds <= 65535L && fieldIds <= 65535L && methodIds <= 65535L;
    }

    private static Method staticMethod(String defClass, String name, List<String> paramTypes, String retType, int regs) {
        List<MethodParameter> params = new ArrayList<>();
        for (String pt : paramTypes) {
            params.add(new ImmutableMethodParameter(pt, Collections.emptySet(), null));
        }
        List<ImmutableInstruction> insns = "V".equals(retType)
            ? Collections.singletonList(new ImmutableInstruction10x(Opcode.RETURN_VOID))
            : Arrays.asList(new ImmutableInstruction11n(Opcode.CONST_4, 0, 0), new ImmutableInstruction11x(Opcode.RETURN, 0));
        return new ImmutableMethod(defClass, name, params, retType,
            AccessFlags.PUBLIC.getValue() | AccessFlags.STATIC.getValue(),
            Collections.emptySet(), Collections.emptySet(),
            new ImmutableMethodImplementation(Math.max(regs, params.size() + 1), insns, null, null));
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
                    case 9: case 10: case 11: case 12: case 17: case 18:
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
                        int pc = 0;
                        while (pc < code.length) {
                            int op = code[pc] & 0xFF;
                            int step = jvmInsnLength(code, pc);
                            if (step <= 0 || pc + step > code.length) {
                                break;
                            }
                            Integer pushed = null;
                            if (op == 0x10) { // bipush
                                pushed = Integer.valueOf((byte) code[pc + 1]);
                            } else if (op == 0x11) { // sipush
                                pushed = Integer.valueOf((short) (((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF)));
                            } else if (op == 0x12) { // ldc
                                Object c = cp[code[pc + 1] & 0xFF];
                                if (c instanceof Integer) pushed = (Integer) c;
                            } else if (op == 0x13) { // ldc_w
                                int idx = ((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF);
                                Object c = idx < cp.length ? cp[idx] : null;
                                if (c instanceof Integer) pushed = (Integer) c;
                            }
                            if (pushed != null) {
                                int val = pushed.intValue();
                                if ((val & FileObserver.CLOSE_WRITE) != 0 && (val & FileObserver.DELETE_SELF) != 0) {
                                    return val;
                                }
                            }
                            pc += step;
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static int readBe32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
            | ((b[off + 1] & 0xFF) << 16)
            | ((b[off + 2] & 0xFF) << 8)
            | (b[off + 3] & 0xFF);
    }

    /** Returns JVM bytecode instruction length in bytes at {@code pc}, respecting variable-length opcodes. */
    private static int jvmInsnLength(byte[] code, int pc) {
        int op = code[pc] & 0xFF;
        if (op == 0xC4) { // wide
            if (pc + 1 >= code.length) return -1;
            return (code[pc + 1] & 0xFF) == 0x84 ? 6 : 4;
        }
        if (op == 0xAA) { // tableswitch
            int p = pc + 1 + ((4 - ((pc + 1) % 4)) % 4);
            if (p + 12 > code.length) return -1;
            int low = readBe32(code, p + 4);
            int high = readBe32(code, p + 8);
            if (high < low) return -1;
            return (p + 12 + (high - low + 1) * 4) - pc;
        }
        if (op == 0xAB) { // lookupswitch
            int p = pc + 1 + ((4 - ((pc + 1) % 4)) % 4);
            if (p + 8 > code.length) return -1;
            int npairs = readBe32(code, p + 4);
            if (npairs < 0) return -1;
            return (p + 8 + npairs * 8) - pc;
        }
        switch (op) {
            case 0x10: case 0x12:
            case 0x15: case 0x16: case 0x17: case 0x18: case 0x19:
            case 0x36: case 0x37: case 0x38: case 0x39: case 0x3A:
            case 0xA9: case 0xBC:
                return 2;
            case 0x11: case 0x13: case 0x14: case 0x84:
            case 0x99: case 0x9A: case 0x9B: case 0x9C: case 0x9D: case 0x9E:
            case 0x9F: case 0xA0: case 0xA1: case 0xA2: case 0xA3: case 0xA4:
            case 0xA5: case 0xA6: case 0xA7: case 0xA8:
            case 0xB2: case 0xB3: case 0xB4: case 0xB5: case 0xB6: case 0xB7: case 0xB8:
            case 0xBB: case 0xBD: case 0xC0: case 0xC1: case 0xC6: case 0xC7:
                return 3;
            case 0xC5:
                return 4;
            case 0xB9: case 0xBA: case 0xC8: case 0xC9:
                return 5;
            default:
                return 1;
        }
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

    /** Runs the helper in its own JVM (it ends with halt) against the fake content tool from tests/stubs. */
    private static void testContentBatch() throws Exception {
        System.out.println("-- ContentBatch --");
        String good = "call\ttwo  words | #\tgood\n";
        expectTrue("ContentBatch answers every command with 1 or 0, leaks no tool output",
            "1\n0\n0\n0\n0\n1\n0\n".equals(runContentBatch(
                good + "call\tdead\ncall\tremote\ncall\tusage\ncall\tthrow\n" + good + "call two  words | # good\n")));
        StringBuilder dead = new StringBuilder("call\tdead\ncall\tdead\n").append(good);
        for (int i = 0; i < 20; i++) dead.append("call\tdead\n");
        expectTrue("ContentBatch gives up after 6 failures in a row, a success restarts the count",
            "0\n0\n1\n0\n0\n0\n0\n0\n0\n".equals(runContentBatch(dead.toString())));
        expectTrue("ContentBatch without commands prints nothing", runContentBatch("").isEmpty());
        expectTrue("ContentBatch accepts a last line without newline", "1\n".equals(runContentBatch(good.trim())));
    }

    private static String runContentBatch(String commands) throws Exception {
        File in = File.createTempFile("xnf_batch", ".txt");
        try {
            Files.write(in.toPath(), commands.getBytes(StandardCharsets.UTF_8));
            Process p = new ProcessBuilder(
                    new File(System.getProperty("java.home"), "bin/java").getPath(),
                    "-cp", System.getProperty("java.class.path"), "com.hyperos.fcm.patcher.ContentBatch")
                .redirectInput(in).redirectErrorStream(true).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = p.getInputStream().read(buf)) > 0; ) out.write(buf, 0, n);
            int rc = p.waitFor();
            return (rc == 0 ? "" : "rc=" + rc + " ") + out.toString("UTF-8").replace("\r\n", "\n");
        } finally {
            in.delete();
        }
    }

    private static void testAlignedJarRepacker() throws Exception {
        System.out.println("-- AlignedJarRepacker --");
        File tmpDir = Files.createTempDirectory("xnf_repack_test").toFile();
        try {
            byte[] manifestOrig = "Manifest-Version: 1.0\nCreated-By: XNotifyFixTest\n".getBytes(StandardCharsets.UTF_8);
            byte[] oddResOrig   = "12345".getBytes(StandardCharsets.UTF_8);
            byte[] storedResOrig = "stored-non-dex-resource-payload-789".getBytes(StandardCharsets.UTF_8);
            byte[] dex1Orig = "orig-dex-1-payload-bytes".getBytes(StandardCharsets.UTF_8);
            byte[] dex2Orig = "orig-dex-2-unmodified-deflated-123".getBytes(StandardCharsets.UTF_8);
            byte[] dex4Orig = "orig-dex-4-unmodified-stored-stream-payload-456".getBytes(StandardCharsets.UTF_8);
            byte[] dex1New  = "patched-dex-1-replacement-payload-abcdef".getBytes(StandardCharsets.UTF_8);
            byte[] dex3New  = "synthesized-classes3-dex-payload-xyz".getBytes(StandardCharsets.UTF_8);

            // Mix DEFLATED and STORED entries (both DEX and non-DEX) so every repackJar branch runs:
            //   1. replaced DEX (classes.dex)
            //   2. DEFLATED -> STORED unmodified secondary DEX (classes2.dex)
            //   3. STORED -> STORED unmodified secondary DEX stream path (classes4.dex)
            //   4. DEFLATED non-DEX (META-INF/MANIFEST.MF, res/a.txt)
            //   5. STORED non-DEX (res/stored.bin)
            //   6. newly synthesized DEX (classes3.dex)
            File srcJar = new File(tmpDir, "src.jar");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(srcJar))) {
                ZipEntry manifest = new ZipEntry("META-INF/MANIFEST.MF");
                zos.putNextEntry(manifest);
                zos.write(manifestOrig);
                zos.closeEntry();

                ZipEntry odd = new ZipEntry("res/a.txt");
                zos.putNextEntry(odd);
                zos.write(oddResOrig);
                zos.closeEntry();

                writeStoredZipEntry(zos, "res/stored.bin", storedResOrig);

                ZipEntry d1 = new ZipEntry("classes.dex");
                zos.putNextEntry(d1);
                zos.write(dex1Orig);
                zos.closeEntry();

                ZipEntry d2 = new ZipEntry("classes2.dex");
                zos.putNextEntry(d2);
                zos.write(dex2Orig);
                zos.closeEntry();

                writeStoredZipEntry(zos, "classes4.dex", dex4Orig);
            }

            Map<String, byte[]> replacements = new LinkedHashMap<>();
            replacements.put("classes.dex", dex1New);
            replacements.put("classes3.dex", dex3New);

            File dstJar = new File(tmpDir, "repacked.jar");
            AlignedJarRepacker.repackJar(srcJar, replacements, dstJar);

            // Inspect ZIP via Central Directory -> Local File Header for STORED + 4-byte alignment
            // (DEFLATED entries written by ZipOutputStream use Data Descriptors where LFH compSize=0)
            Set<String> checkedDexes = new HashSet<>();
            int storedResMethod = -1;
            int manifestMethod = -1;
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
                        } else if ("res/stored.bin".equals(name)) {
                            storedResMethod = method;
                        } else if ("META-INF/MANIFEST.MF".equals(name)) {
                            manifestMethod = method;
                        }
                        p += 46 + nameLen + extraLen + commentLen;
                    }
                }
            }

            expectTrue("repacked JAR contains all 4 DEX entries",
                checkedDexes.equals(new HashSet<>(Arrays.asList("classes.dex", "classes2.dex", "classes3.dex", "classes4.dex"))));
            expectInt("STORED non-DEX entry res/stored.bin remains STORED", ZipEntry.STORED, storedResMethod);
            expectInt("DEFLATED non-DEX entry META-INF/MANIFEST.MF remains DEFLATED", ZipEntry.DEFLATED, manifestMethod);

            try (ZipFile zf = new ZipFile(dstJar)) {
                expectTrue("classes.dex content replaced", Arrays.equals(dex1New, readAll(zf, "classes.dex")));
                expectTrue("classes2.dex (DEFLATED->STORED) content preserved", Arrays.equals(dex2Orig, readAll(zf, "classes2.dex")));
                expectTrue("classes3.dex content synthesized", Arrays.equals(dex3New, readAll(zf, "classes3.dex")));
                expectTrue("classes4.dex (STORED->STORED stream) content preserved", Arrays.equals(dex4Orig, readAll(zf, "classes4.dex")));
                expectTrue("META-INF/MANIFEST.MF content preserved", Arrays.equals(manifestOrig, readAll(zf, "META-INF/MANIFEST.MF")));
                expectTrue("res/a.txt content preserved", Arrays.equals(oddResOrig, readAll(zf, "res/a.txt")));
                expectTrue("res/stored.bin (STORED non-DEX) content preserved", Arrays.equals(storedResOrig, readAll(zf, "res/stored.bin")));
            }
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void writeStoredZipEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(data);
        ZipEntry e = new ZipEntry(name);
        e.setMethod(ZipEntry.STORED);
        e.setSize(data.length);
        e.setCompressedSize(data.length);
        e.setCrc(crc.getValue());
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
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
