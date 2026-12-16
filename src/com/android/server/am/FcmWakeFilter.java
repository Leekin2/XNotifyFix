package com.android.server.am;

import android.content.ComponentName;
import android.content.Intent;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dynamic FCM Wake-on-Push Filter for HyperOS / Android 16.
 * Injected into services.jar to provide zero-reboot runtime control over
 * which apps are permitted to wake from stopped=true state on incoming C2DM pushes.
 *
 * Supported Modes (/data/system/fcm_wake.conf):
 * - MODE=ALL (Default): Injects 0x20 into all C2DM broadcasts.
 * - MODE=WHITELIST: Injects 0x20 ONLY for packages explicitly listed in conf.
 * - MODE=BLACKLIST: Injects 0x20 for all packages EXCEPT those listed in conf.
 */
public class FcmWakeFilter {

    public static final String CONF_PATH = "/data/system/fcm_wake.conf";
    private static final String CONF_DIR = "/data/system";
    private static final String CONF_NAME = "fcm_wake.conf";
    public static final String STATS_PATH = "/data/system/fcm_stats.json";
    public static final int FLAG_INCLUDE_STOPPED_PACKAGES = 0x00000020; // Intent.FLAG_INCLUDE_STOPPED_PACKAGES

    public static final int MODE_ALL = 0;
    public static final int MODE_WHITELIST = 1;
    public static final int MODE_BLACKLIST = 2;

    // Recents "clear all" / system clean keep-notifications policy (KEEP_NOTIF= in config)
    public static final int KEEP_OFF = 0;
    public static final int KEEP_SELECTED = 1;
    public static final int KEEP_ALL = 2;

    // Unimportant notifications fold-protection policy (UNFOLD_NOTIF= in config)
    public static final int UNFOLD_OFF = 0;
    public static final int UNFOLD_SELECTED = 1;
    public static final int UNFOLD_ALL = 2;

    public static final long WAKE_GRACE_DURATION_MS = 15_000L;
    public static final String ACTION_DUMP_STATS = "com.google.android.c2dm.intent.XNF_DUMP_STATS";

    private static final String C2DM_PREFIX = "com.google.android.c2dm.intent.";
    private static final String ACTION_C2DM_RECEIVE = "com.google.android.c2dm.intent.RECEIVE";
    private static final String ACTION_C2DM_REGISTRATION = "com.google.android.c2dm.intent.REGISTRATION";
    private static final String GMS_PKG = "com.google.android.gms";
    private static final String SYSTEM_ANDROID_PKG = "android";
    private static final String SYSTEMUI_PKG = "com.android.systemui";
    private static final long PENDING_CALLEE_TTL_MS = 2000L;

    private static final class PendingCallee {
        final String name;
        final long timestampMs;

        PendingCallee(String name, long timestampMs) {
            this.name = name;
            this.timestampMs = timestampMs;
        }
    }

    private static final ThreadLocal<PendingCallee> sPendingCallee = new ThreadLocal<PendingCallee>();

    // Bounded zero-timer post-C2DM re-freeze grace window (package -> elapsedRealtime deadline ms)
    private static final int MAX_WAKE_GRACE_ENTRIES = 64;
    private static final ConcurrentHashMap<String, Long> sWakeGraceUntil = new ConcurrentHashMap<String, Long>();
    private static volatile long sMaxWakeGraceUntil = 0L;

    // Zero-overhead live event counters (incremented only on actual hook events)
    private static final AtomicLong sC2dmAllowed = new AtomicLong(0);
    private static final AtomicLong sC2dmBlocked = new AtomicLong(0);
    private static final AtomicLong sRegAllowed = new AtomicLong(0);
    private static final AtomicLong sGreezeThawed = new AtomicLong(0);
    private static final AtomicLong sWakeGraceSaved = new AtomicLong(0);
    private static final AtomicLong sAntiMuteSaved = new AtomicLong(0);
    private static final AtomicLong sKeepNotifSaved = new AtomicLong(0);
    private static final AtomicLong sUnfoldSaved = new AtomicLong(0);
    private static final AtomicLong sLastStatsDumpMs = new AtomicLong(0);
    private static final long STATS_DUMP_MIN_INTERVAL_MS = 2000L;

    // Immutable snapshot for lock-free atomic config visibility and zero-allocation decision caching.
    private static final class ConfigSnapshot {
        static final ConfigSnapshot DEFAULT = new ConfigSnapshot(
            MODE_ALL,
            Collections.<String>emptySet(),
            Collections.<String>emptySet(),
            KEEP_SELECTED,
            Collections.<String>emptySet(),
            UNFOLD_OFF,
            Collections.<String>emptySet(),
            true,
            false,
            true,
            false
        );

        final int currentMode;
        final Set<String> packageFilterSet;
        final Set<String> fsiPackageSet;
        final int keepMode;
        final Set<String> keepPackageSet;
        final int unfoldMode;
        final Set<String> unfoldPackageSet;
        final boolean wakeGraceEnabled;
        final boolean groupAlertFixEnabled;
        final boolean antiMuteUpdateEnabled;
        final boolean unthrottleAlertEnabled;
        final ConcurrentHashMap<String, Boolean> decisionCache;

        ConfigSnapshot(int currentMode,
                       Set<String> packageFilterSet,
                       Set<String> fsiPackageSet,
                       int keepMode,
                       Set<String> keepPackageSet,
                       boolean groupAlertFixEnabled,
                       boolean antiMuteUpdateEnabled,
                       boolean unthrottleAlertEnabled) {
            this(currentMode, packageFilterSet, fsiPackageSet, keepMode, keepPackageSet,
                UNFOLD_OFF, Collections.<String>emptySet(), true,
                groupAlertFixEnabled, antiMuteUpdateEnabled, unthrottleAlertEnabled);
        }

        ConfigSnapshot(int currentMode,
                       Set<String> packageFilterSet,
                       Set<String> fsiPackageSet,
                       int keepMode,
                       Set<String> keepPackageSet,
                       int unfoldMode,
                       Set<String> unfoldPackageSet,
                       boolean wakeGraceEnabled,
                       boolean groupAlertFixEnabled,
                       boolean antiMuteUpdateEnabled,
                       boolean unthrottleAlertEnabled) {
            this.currentMode = currentMode;
            this.packageFilterSet = packageFilterSet;
            this.fsiPackageSet = fsiPackageSet;
            this.keepMode = keepMode;
            this.keepPackageSet = keepPackageSet;
            this.unfoldMode = unfoldMode;
            this.unfoldPackageSet = unfoldPackageSet;
            this.wakeGraceEnabled = wakeGraceEnabled;
            this.groupAlertFixEnabled = groupAlertFixEnabled;
            this.antiMuteUpdateEnabled = antiMuteUpdateEnabled;
            this.unthrottleAlertEnabled = unthrottleAlertEnabled;
            this.decisionCache = new ConcurrentHashMap<String, Boolean>();
        }
    }

    private static final int MAX_DECISION_CACHE_SIZE = 256;
    private static final int FO_MOVED_FROM = 0x00000040; // FileObserver.MOVED_FROM
    private static final int FO_MOVED_TO = 0x00000080;   // FileObserver.MOVED_TO
    private static final int FO_CREATE = 0x00000100;     // FileObserver.CREATE
    private static final int FO_DELETE = 0x00000200;     // FileObserver.DELETE
    private static final int IN_Q_OVERFLOW = 0x00004000; // inotify IN_Q_OVERFLOW
    private static final int IN_IGNORED = 0x00008000;
    private static final Object sReloadLock = new Object();
    private static final Object sStatsDumpLock = new Object();

    private static final String LOG_TAG = "FcmWakeFilter";
    private static final long WARN_LOG_INTERVAL_MS = 30_000L;
    private static final AtomicLong sLastWarnLogMs = new AtomicLong(0);
    private static volatile java.lang.reflect.Method sSlogW;
    private static volatile boolean sSlogResolved;

    // GROUP_ALERT_BYPASS (default off). The old GROUP_ALERT_FIX key had no hook behind it
    // since upstream v1.4, so it is ignored instead of silently changing behaviour on upgrade.
    private static volatile ConfigSnapshot sConfig = ConfigSnapshot.DEFAULT;
    private static volatile long sLastModified = -1;
    private static volatile long sLastLength = -1;
    private static volatile int sConsecutiveErrors = 0;

    static {
        syncConfigInternal(false);
        startConfigWatcher();
    }

    private static volatile android.os.FileObserver sFileObserver;
    private static final AtomicLong sLastRetryTimestamp = new AtomicLong(0);
    private static final long RETRY_INTERVAL_MS = 5000;
    private static final long MAX_RETRY_INTERVAL_MS = 60000;

    private static void logWarn(String msg, Throwable t) {
        try {
            long now = SystemClock.elapsedRealtime();
            long last = sLastWarnLogMs.get();
            if (last != 0 && now - last < WARN_LOG_INTERVAL_MS) {
                return;
            }
            if (!sLastWarnLogMs.compareAndSet(last, now)) {
                return;
            }
            if (!sSlogResolved) {
                sSlogResolved = true;
                try {
                    Class<?> slogCls = Class.forName("android.util.Slog");
                    sSlogW = slogCls.getMethod("w", String.class, String.class);
                } catch (Throwable ignored) {
                    sSlogW = null;
                }
            }
            if (sSlogW != null) {
                String detail = (t != null && t.getMessage() != null) ? (msg + ": " + t.getMessage()) : msg;
                sSlogW.invoke(null, LOG_TAG, detail);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void startConfigWatcher() {
        synchronized (sReloadLock) {
            try {
                if (sFileObserver != null) {
                    try {
                        sFileObserver.stopWatching();
                    } catch (Throwable ignored) {}
                    sFileObserver = null;
                }
                File confDir = new File(CONF_DIR);
                if (!confDir.isDirectory() || !confDir.canRead()) {
                    return;
                }
                // Watch parent directory so atomic `mv -f` replacement never orphans the inode watch,
                // omit MODIFY to avoid high-frequency /data/system write wakeups, and handle IN_Q_OVERFLOW.
                int mask = android.os.FileObserver.CLOSE_WRITE
                        | android.os.FileObserver.ATTRIB
                        | FO_MOVED_FROM
                        | FO_MOVED_TO
                        | FO_CREATE
                        | FO_DELETE
                        | android.os.FileObserver.DELETE_SELF
                        | android.os.FileObserver.MOVE_SELF;
                android.os.FileObserver observer = new android.os.FileObserver(CONF_DIR, mask) {
                    @Override
                    public void onEvent(int event, String path) {
                        if (sFileObserver != this) {
                            return;
                        }
                        if ((event & IN_Q_OVERFLOW) != 0) {
                            syncConfigInternal(true);
                            return;
                        }
                        if ((event & (DELETE_SELF | MOVE_SELF | IN_IGNORED)) != 0) {
                            sFileObserver = null;
                            startConfigWatcher();
                            syncConfigInternal(true);
                            return;
                        }
                        if (!CONF_NAME.equals(path)) {
                            return;
                        }
                        syncConfigInternal(true);
                    }
                };
                sFileObserver = observer;
                observer.startWatching();
            } catch (Throwable t) {
                sFileObserver = null;
                logWarn("Failed to start config FileObserver", t);
            }
        }
    }

    /**
     * Hooked in NotificationAttentionHelper.shouldMuteNotificationLocked(...)
     * Resolves the result of Notification.suppressAlertingDueToGrouping().
     * If sGroupAlertFixEnabled is true, bypasses group muting (returns false).
     * If sGroupAlertFixEnabled is false, preserves stock Android suppression logic.
     */
    public static boolean shouldSuppressGrouping(boolean stockSuppress) {
        try {
            checkConfig();
            if (sConfig.groupAlertFixEnabled) {
                return false; // Do not mute grouped notifications
            }
            return stockSuppress;
        } catch (Throwable ignored) {
            return stockSuppress;
        }
    }

    /**
     * Hooked in NotificationAttentionHelper.buzzBeepBlinkLocked(...) for sound & vibrate cancellation.
     * Prevents rapid app updates (e.g. Telegram/WhatsApp syncing, avatar loading, silent channel switches)
     * from aborting in-flight ringtones and vibrations during the 500ms audio focus acquisition delay.
     *
     * If antiMuteUpdateEnabled is true, returns false (skips clearSoundLocked() and clearVibrateLocked()).
     * If antiMuteUpdateEnabled is false, returns stockCancel (preserves 100% stock Android behavior).
     */
    public static boolean shouldCancelEffectsOnUpdate(boolean stockCancel) {
        if (!stockCancel) {
            return false;
        }
        try {
            checkConfig();
            if (sConfig.antiMuteUpdateEnabled) {
                sAntiMuteSaved.incrementAndGet();
                return false; // Prevent update from killing in-flight alert
            }
            return true; // Preserve stock cancellation
        } catch (Throwable ignored) {
            return stockCancel;
        }
    }

    /**
     * Wraps the result of NotificationUsageStats.isAlertRateLimited(pkg) inside
     * NotificationAttentionHelper.shouldMuteNotificationLocked(...). Returns the stock
     * verdict unless UNTHROTTLE_ALERT=1 and the package is allowed.
     */
    public static boolean filterAlertRateLimited(boolean stockLimited, String pkg) {
        if (!stockLimited) return false;
        try {
            return !shouldBypassAlertRateLimit(pkg);
        } catch (Throwable ignored) {
            return stockLimited;
        }
    }

    public static boolean isAntiMuteUpdateEnabled() {
        try {
            checkConfig();
            return sConfig.antiMuteUpdateEnabled;
        } catch (Throwable ignored) {
            return sConfig.antiMuteUpdateEnabled;
        }
    }

    /**
     * Hooked at instruction 0 of NotificationUsageStats.isAlertRateLimited(String pkg).
     * When UNTHROTTLE_ALERT=1, returns true for whitelisted packages, causing the caller
     * to return false (not rate-limited) so consecutive chimes are never silenced.
     * When UNTHROTTLE_ALERT=0 (default), returns false — preserving 100% stock behavior.
     */
    public static boolean shouldBypassAlertRateLimit(String pkg) {
        try {
            checkConfig();
            if (!sConfig.unthrottleAlertEnabled) return false;
            return isPackageAllowed(pkg);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Hooked in NotificationManagerServiceImpl.checkFullScreenIntent(...)
     * Returns true if the package is permitted to retain fullScreenIntent without stripping.
     * Uses the dedicated FSI package set (FSI_PKG= entries in config) for granular per-app control.
     * When no FSI packages are configured, returns false (strict opt-in).
     */
    public static boolean shouldBypassFullScreenIntent(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            checkConfig();
            Set<String> fsiSet = sConfig.fsiPackageSet;
            if (fsiSet.isEmpty()) return false;
            if (fsiSet.contains(pkg)) return true;
            return fsiSet.contains(pkg.toLowerCase(Locale.ROOT));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Hooked at the head of ProcessManagerService.isForceStopEnable(ProcessRecord, int).
     * China ROMs force-stop every app without auto-start when it is cleaned from recents
     * (and always on AutoIdleKill), and force-stop cancels all of the app's notifications.
     * Returning true makes the caller kill only the process, as Global ROMs do, so the
     * app's notifications stay. KEEP_NOTIF=ALL covers every app, SELECTED only KEEP_PKG
     * entries, OFF keeps the stock behaviour.
     */
    public static boolean shouldKeepNotificationsOnClean(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            checkConfig();
            ConfigSnapshot cfg = sConfig;
            int mode = cfg.keepMode;
            if (mode == KEEP_ALL) {
                sKeepNotifSaved.incrementAndGet();
                return true;
            }
            if (mode != KEEP_SELECTED) return false;
            Set<String> keepSet = cfg.keepPackageSet;
            if (keepSet.isEmpty()) return false;
            if (keepSet.contains(pkg) || keepSet.contains(pkg.toLowerCase(Locale.ROOT))) {
                sKeepNotifSaved.incrementAndGet();
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Hooked in AurogonFilterManager.filter(int uid, String pkgName, int reason) (Vector 9).
     * Always shields GMS (exact Vector 9 behavior) and optionally shields recently C2DM-woken
     * apps for 15 seconds (WAKE_GRACE=1, default on) so they can finish fetching message payloads
     * before Greeze/Aurogon freezes them again. Zero timers, zero wakelocks.
     */
    public static boolean shouldShieldFromFreeze(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            String base = basePackage(pkg);
            if (base == null || base.isEmpty()) {
                return false;
            }
            if (GMS_PKG.equals(base)) {
                return true;
            }
            long now = SystemClock.elapsedRealtime();
            if (now >= sMaxWakeGraceUntil || sWakeGraceUntil.isEmpty()) {
                return false; // Fast path: volatile check, 0 allocations
            }
            checkConfig();
            if (!sConfig.wakeGraceEnabled) {
                return false;
            }
            Long until = sWakeGraceUntil.get(base);
            if (until == null) {
                return false;
            }
            if (now < until.longValue()) {
                sWakeGraceSaved.incrementAndGet();
                return true;
            }
            sWakeGraceUntil.remove(base, until);
            return false;
        } catch (Throwable ignored) {
            return GMS_PKG.equals(pkg);
        }
    }

    /**
     * Hooked in NotificationManagerServiceImpl / NotificationFilterHelper fold predicates (Vector 21).
     * Prevents HyperOS China ROM from silently folding allowed apps into "Unimportant Notifications".
     * Default UNFOLD_NOTIF=OFF so upgrades preserve stock behavior until opted in.
     */
    public static boolean shouldPreventFold(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            checkConfig();
            ConfigSnapshot cfg = sConfig;
            int mode = cfg.unfoldMode;
            if (mode == UNFOLD_OFF) return false;
            if (mode == UNFOLD_ALL) {
                if (SYSTEM_ANDROID_PKG.equals(pkg) || SYSTEMUI_PKG.equals(pkg)) {
                    return false;
                }
                sUnfoldSaved.incrementAndGet();
                return true;
            }
            if (mode != UNFOLD_SELECTED) return false;
            Set<String> unfoldSet = cfg.unfoldPackageSet;
            if (unfoldSet.isEmpty()) return false;
            if (unfoldSet.contains(pkg) || unfoldSet.contains(pkg.toLowerCase(Locale.ROOT))) {
                sUnfoldSaved.incrementAndGet();
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void stampWakeGrace(String pkg) {
        String base = basePackage(pkg);
        if (base == null || base.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        long deadline = now + WAKE_GRACE_DURATION_MS;
        if (sWakeGraceUntil.size() >= MAX_WAKE_GRACE_ENTRIES && !sWakeGraceUntil.containsKey(base)) {
            String oldestKey = null;
            long oldestVal = Long.MAX_VALUE;
            for (Iterator<Map.Entry<String, Long>> it = sWakeGraceUntil.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Long> e = it.next();
                long v = e.getValue().longValue();
                if (v <= now) {
                    it.remove();
                } else if (v < oldestVal) {
                    oldestVal = v;
                    oldestKey = e.getKey();
                }
            }
            if (sWakeGraceUntil.size() >= MAX_WAKE_GRACE_ENTRIES && oldestKey != null) {
                sWakeGraceUntil.remove(oldestKey, Long.valueOf(oldestVal));
            }
        }
        sWakeGraceUntil.put(base, Long.valueOf(deadline));
        if (deadline > sMaxWakeGraceUntil) {
            sMaxWakeGraceUntil = deadline;
        }
    }

    /**
     * Hooked in ActivityManagerServiceImpl.checkRunningCompatibility(ComponentName, ...)
     * Returns true if the component's package is permitted cross-app start/bind.
     */
    public static boolean shouldAllowRunningCompatibility(ComponentName comp) {
        if (comp == null) return false;
        try {
            return isPackageAllowed(comp.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }


    /**
     * Hooked at the head of GreezeManagerService.isRestrictBackgroundAction(...) on MIUI 14.
     * Records the target callee process name in a thread-local for subsequent isNeedAllowRequest check.
     */
    public static void noteGreezeCallee(String calleeName) {
        try {
            if (calleeName == null || calleeName.isEmpty()) {
                sPendingCallee.remove();
            } else {
                sPendingCallee.set(new PendingCallee(calleeName, SystemClock.elapsedRealtime()));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Hooked at the head of GreezeManagerService.isNeedAllowRequest(...) on MIUI 14.
     * Returns:
     *   1  -> Allow thaw (stock logic then invokes thawUid)
     *   0  -> Deny thaw (remains frozen)
     *  -1  -> Not an FCM wake attempt from GMS, fall through to stock policy
     */
    public static int checkGreezeAllowRequest(String callerPkgName) {
        try {
            PendingCallee pending = sPendingCallee.get();
            sPendingCallee.remove();

            if (!GMS_PKG.equals(callerPkgName) || pending == null) {
                return -1;
            }
            long age = SystemClock.elapsedRealtime() - pending.timestampMs;
            if (age < 0L || age > PENDING_CALLEE_TTL_MS) {
                return -1;
            }
            String callee = pending.name;
            checkConfig();
            ConfigSnapshot cfg = sConfig;
            String targetPkg = basePackage(callee);
            if (targetPkg != null) {
                targetPkg = targetPkg.trim();
            }
            if (cfg.currentMode == MODE_ALL) {
                sGreezeThawed.incrementAndGet();
                if (cfg.wakeGraceEnabled && targetPkg != null && !targetPkg.isEmpty()) {
                    stampWakeGrace(targetPkg);
                }
                return 1;
            }
            if (targetPkg == null || targetPkg.isEmpty()) {
                if (cfg.currentMode == MODE_BLACKLIST) {
                    sGreezeThawed.incrementAndGet();
                    return 1;
                }
                return 0;
            }
            if (isPackageAllowed(targetPkg)) {
                sGreezeThawed.incrementAndGet();
                if (cfg.wakeGraceEnabled) {
                    stampWakeGrace(targetPkg);
                }
                return 1;
            }
            return 0;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * Extracts base package name from a potential process name (e.g. "com.foo.bar:remote" -> "com.foo.bar").
     */
    public static String basePackage(String processName) {
        if (processName == null) return null;
        try {
            int i = processName.indexOf(':');
            return i > 0 ? processName.substring(0, i) : processName;
        } catch (Throwable ignored) {
            return processName;
        }
    }

    /**
     * Called from BroadcastController.broadcastIntentLockedTraced(...)
     * on every broadcast delivery attempt (legacy 1-arg fallback).
     */
    public static void applyFlags(Intent intent) {
        applyFlagsInternal(intent, -1, false);
    }

    /**
     * Called from BroadcastController.broadcastIntentLockedTraced(...) /
     * ActivityManagerService.broadcastIntentLocked(...) with the caller's real Binder UID
     * captured before Binder.clearCallingIdentity().
     */
    public static void applyFlags(Intent intent, int callingUid) {
        applyFlagsInternal(intent, callingUid, true);
    }

    private static void applyFlagsInternal(Intent intent, int callingUid, boolean hasCallingUid) {
        if (intent == null) {
            return;
        }
        try {
            String action = intent.getAction();
            if (action == null || !action.startsWith(C2DM_PREFIX)) {
                return;
            }

            if (ACTION_DUMP_STATS.equals(action)) {
                int uid = hasCallingUid ? callingUid : android.os.Binder.getCallingUid();
                maybeDumpStats(uid);
                return;
            }

            boolean isReceive = ACTION_C2DM_RECEIVE.equals(action);
            boolean isReg = !isReceive && ACTION_C2DM_REGISTRATION.equals(action);
            if (!isReceive && !isReg) {
                return;
            }

            // Fast sync configuration from /data/system/fcm_wake.conf
            checkConfig();
            ConfigSnapshot cfg = sConfig;

            String targetPkg = getTargetPackage(intent);
            boolean allowed;
            if (cfg.currentMode == MODE_ALL) {
                allowed = true;
            } else if (targetPkg == null || targetPkg.isEmpty()) {
                // No explicit package targeted, allow delivery if in blacklist mode
                allowed = (cfg.currentMode == MODE_BLACKLIST);
            } else {
                allowed = isPackageAllowed(targetPkg);
            }

            if (allowed) {
                intent.addFlags(FLAG_INCLUDE_STOPPED_PACKAGES);
                if (isReg) {
                    sRegAllowed.incrementAndGet();
                } else {
                    sC2dmAllowed.incrementAndGet();
                }
                if (cfg.wakeGraceEnabled && targetPkg != null && !targetPkg.isEmpty()) {
                    stampWakeGrace(targetPkg);
                }
            } else {
                sC2dmBlocked.incrementAndGet();
            }
        } catch (Throwable ignored) {
            // Never crash system_server on broadcast hook error
        }
    }

    /**
     * Called from DomesticPolicyManager / GreezeManagerService
     * during Screen-OFF broadcast evaluation.
     *
     * Returns:
     *   1  -> C2DM RECEIVE/REGISTRATION broadcast ALLOWED to thaw process in Screen-OFF
     *   0  -> C2DM RECEIVE/REGISTRATION broadcast DENIED thaw in Screen-OFF (stays frozen)
     *  -1  -> Non-C2DM broadcast (defer to original Greeze domestic policy)
     */
    public static int checkGreezeBroadcastAllow(String action, String calleePkgName) {
        if (action == null || !action.startsWith(C2DM_PREFIX)) {
            return -1; // Not C2DM, pass through to stock Greeze policy
        }
        try {
            boolean isReceive = ACTION_C2DM_RECEIVE.equals(action);
            boolean isReg = !isReceive && ACTION_C2DM_REGISTRATION.equals(action);
            if (!isReceive && !isReg) {
                return -1;
            }

            // Fast sync configuration from /data/system/fcm_wake.conf
            checkConfig();
            ConfigSnapshot cfg = sConfig;

            String targetPkg = basePackage(calleePkgName);
            if (targetPkg != null) {
                targetPkg = targetPkg.trim();
            }

            boolean allowed;
            if (cfg.currentMode == MODE_ALL) {
                allowed = true; // Allow all C2DM thaws
            } else if (targetPkg == null || targetPkg.isEmpty()) {
                allowed = (cfg.currentMode == MODE_BLACKLIST);
            } else {
                allowed = isPackageAllowed(targetPkg);
            }

            if (allowed) {
                sGreezeThawed.incrementAndGet();
                if (cfg.wakeGraceEnabled && targetPkg != null && !targetPkg.isEmpty()) {
                    stampWakeGrace(targetPkg);
                }
                return 1;
            }
            return 0;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public static long getC2dmAllowedCount() { return sC2dmAllowed.get(); }
    public static long getC2dmBlockedCount() { return sC2dmBlocked.get(); }
    public static long getRegAllowedCount() { return sRegAllowed.get(); }
    public static long getGreezeThawedCount() { return sGreezeThawed.get(); }
    public static long getWakeGraceSavedCount() { return sWakeGraceSaved.get(); }
    public static long getAntiMuteSavedCount() { return sAntiMuteSaved.get(); }
    public static long getKeepNotifSavedCount() { return sKeepNotifSaved.get(); }
    public static long getUnfoldSavedCount() { return sUnfoldSaved.get(); }

    private static void maybeDumpStats(int uid) {
        try {
            if (uid != 0 && uid != 1000 && uid != 2000) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long last = sLastStatsDumpMs.get();
            if (last != 0 && now - last < STATS_DUMP_MIN_INTERVAL_MS) {
                return;
            }
            if (!sLastStatsDumpMs.compareAndSet(last, now)) {
                return;
            }
            dumpStatsToFile(new File(STATS_PATH));
        } catch (Throwable t) {
            logWarn("maybeDumpStats failed", t);
        }
    }

    /**
     * Atomically writes purely numeric live hook telemetry counters to targetFile as JSON.
     * Safe to invoke on-demand from system_server or unit tests.
     */
    public static boolean dumpStatsToFile(File targetFile) {
        if (targetFile == null) return false;
        synchronized (sStatsDumpLock) {
            File parentDir = targetFile.getParentFile();
            String tmpName = targetFile.getName() + ".tmp." + System.nanoTime();
            File tmpFile = (parentDir != null) ? new File(parentDir, tmpName) : new File(tmpName);
            FileOutputStream fos = null;
            try {
                StringBuilder sb = new StringBuilder(224);
                sb.append("{\"uptime_ms\":").append(SystemClock.elapsedRealtime())
                  .append(",\"c2dm_allowed\":").append(sC2dmAllowed.get())
                  .append(",\"c2dm_blocked\":").append(sC2dmBlocked.get())
                  .append(",\"reg_allowed\":").append(sRegAllowed.get())
                  .append(",\"greeze_thawed\":").append(sGreezeThawed.get())
                  .append(",\"wake_grace_saved\":").append(sWakeGraceSaved.get())
                  .append(",\"anti_mute_saved\":").append(sAntiMuteSaved.get())
                  .append(",\"keep_notif_saved\":").append(sKeepNotifSaved.get())
                  .append(",\"unfold_saved\":").append(sUnfoldSaved.get())
                  .append("}\n");
                fos = new FileOutputStream(tmpFile);
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.close();
                fos = null;
                tmpFile.setReadable(true, false);
                if (!tmpFile.renameTo(targetFile)) {
                    if (targetFile.exists()) {
                        targetFile.delete();
                    }
                    if (!tmpFile.renameTo(targetFile)) {
                        tmpFile.delete();
                        logWarn("dumpStatsToFile rename failed for " + targetFile.getPath(), null);
                        return false;
                    }
                }
                targetFile.setReadable(true, false);
                return true;
            } catch (Throwable t) {
                logWarn("dumpStatsToFile failed", t);
                if (fos != null) {
                    try { fos.close(); } catch (Throwable ignored) {}
                }
                try { if (tmpFile.exists()) tmpFile.delete(); } catch (Throwable ignored) {}
                return false;
            }
        }
    }

    public static boolean isAllowBroadcast(String action, String calleePkgName) {
        try {
            int res = checkGreezeBroadcastAllow(action, calleePkgName);
            return res > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isAllowBroadcast(Intent intent, String calleePkgName) {
        if (intent == null) {
            return false;
        }
        try {
            String pkg = calleePkgName;
            if (pkg == null || pkg.isEmpty()) {
                pkg = getTargetPackage(intent);
            }
            return isAllowBroadcast(intent.getAction(), pkg);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isAllowBroadcast(Intent intent) {
        return isAllowBroadcast(intent, null);
    }

    public static boolean isAllowBroadcast() {
        try {
            checkConfig();
            return sConfig.currentMode == MODE_ALL;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getTargetPackage(Intent intent) {
        if (intent == null) return null;
        try {
            String targetPkg = intent.getPackage();
            if (targetPkg == null) {
                ComponentName cmp = intent.getComponent();
                if (cmp != null) {
                    targetPkg = cmp.getPackageName();
                }
            }
            if (targetPkg == null && intent.getSelector() != null) {
                targetPkg = intent.getSelector().getPackage();
                if (targetPkg == null && intent.getSelector().getComponent() != null) {
                    targetPkg = intent.getSelector().getComponent().getPackageName();
                }
            }
            if (targetPkg != null) {
                targetPkg = targetPkg.trim();
            }
            return targetPkg;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isPackageInFilterSet(String pkg) {
        if (pkg == null) return false;
        try {
            Set<String> set = sConfig.packageFilterSet;
            if (set.contains(pkg)) {
                return true;
            }
            return set.contains(pkg.toLowerCase(Locale.ROOT));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isPackageAllowed(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            checkConfig();
            ConfigSnapshot cfg = sConfig;
            if (cfg.currentMode == MODE_ALL) return true;

            Boolean cached = cfg.decisionCache.get(pkg);
            if (cached != null) {
                return cached.booleanValue();
            }

            Set<String> set = cfg.packageFilterSet;
            boolean inSet = set.contains(pkg) || set.contains(pkg.toLowerCase(Locale.ROOT));
            boolean allowed;
            if (cfg.currentMode == MODE_WHITELIST) {
                allowed = inSet;
            } else if (cfg.currentMode == MODE_BLACKLIST) {
                allowed = !inSet;
            } else {
                allowed = true;
            }

            if (cfg.decisionCache.size() > MAX_DECISION_CACHE_SIZE) {
                cfg.decisionCache.clear();
            }
            cfg.decisionCache.put(pkg, Boolean.valueOf(allowed));
            return allowed;
        } catch (Throwable t) {
            logWarn("isPackageAllowed failed", t);
            return sConfig.currentMode == MODE_ALL;
        }
    }

    private static void checkConfig() {
        if (sLastModified >= 0 && sFileObserver != null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long last = sLastRetryTimestamp.get();
        int errs = sConsecutiveErrors;
        long retryInterval = errs <= 0 ? RETRY_INTERVAL_MS
            : Math.min(MAX_RETRY_INTERVAL_MS, RETRY_INTERVAL_MS << Math.min(errs, 4));
        if (last != 0 && now - last < retryInterval) {
            return;
        }
        if (!sLastRetryTimestamp.compareAndSet(last, now)) {
            return;
        }
        syncConfigInternal(false);
        if (sFileObserver == null) {
            startConfigWatcher();
        }
    }

    private static void syncConfigInternal(boolean force) {
        synchronized (sReloadLock) {
            try {
                File confFile = new File(CONF_PATH);
                if (!confFile.exists()) {
                    sConsecutiveErrors = 0;
                    if (sLastModified != 0 || force) {
                        sConfig = ConfigSnapshot.DEFAULT;
                        sLastModified = 0;
                        sLastLength = -1;
                    }
                    return;
                }

                long modified = confFile.lastModified();
                long length = confFile.length();
                if (!force && modified == sLastModified && length == sLastLength && sLastModified > 0) {
                    return; // In-memory cache is valid, 0 disk I/O
                }

                Set<String> newFilterSet = new HashSet<String>();
                Set<String> newFsiSet = new HashSet<String>();
                Set<String> newKeepSet = new HashSet<String>();
                Set<String> newUnfoldSet = new HashSet<String>();
                int keepMode = KEEP_SELECTED;
                int unfoldMode = UNFOLD_OFF;
                int mode = MODE_ALL;
                boolean wakeGrace = true;
                boolean groupAlertFix = false;
                boolean antiMuteUpdate = true;
                boolean unthrottleAlert = false;

                BufferedReader reader = null;
                try {
                    reader = new BufferedReader(new FileReader(confFile));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) {
                            continue;
                        }
                        if (line.equalsIgnoreCase("MODE=WHITELIST") || line.equalsIgnoreCase("MODE=SELECTED")) {
                            mode = MODE_WHITELIST;
                        } else if (line.equalsIgnoreCase("MODE=BLACKLIST") || line.equalsIgnoreCase("MODE=BLOCK")) {
                            mode = MODE_BLACKLIST;
                        } else if (line.equalsIgnoreCase("MODE=ALL")) {
                            mode = MODE_ALL;
                        } else if (line.equalsIgnoreCase("WAKE_GRACE=0") || line.equalsIgnoreCase("WAKE_GRACE=FALSE")) {
                            wakeGrace = false;
                        } else if (line.equalsIgnoreCase("WAKE_GRACE=1") || line.equalsIgnoreCase("WAKE_GRACE=TRUE")) {
                            wakeGrace = true;
                        } else if (line.equalsIgnoreCase("GROUP_ALERT_BYPASS=0") || line.equalsIgnoreCase("GROUP_ALERT_BYPASS=FALSE")) {
                            groupAlertFix = false;
                        } else if (line.equalsIgnoreCase("GROUP_ALERT_BYPASS=1") || line.equalsIgnoreCase("GROUP_ALERT_BYPASS=TRUE")) {
                            groupAlertFix = true;
                        } else if (line.equalsIgnoreCase("ANTI_MUTE_UPDATE=0") || line.equalsIgnoreCase("ANTI_MUTE_UPDATE=FALSE")) {
                            antiMuteUpdate = false;
                        } else if (line.equalsIgnoreCase("ANTI_MUTE_UPDATE=1") || line.equalsIgnoreCase("ANTI_MUTE_UPDATE=TRUE")) {
                            antiMuteUpdate = true;
                        } else if (line.equalsIgnoreCase("UNTHROTTLE_ALERT=0") || line.equalsIgnoreCase("UNTHROTTLE_ALERT=FALSE")) {
                            unthrottleAlert = false;
                        } else if (line.equalsIgnoreCase("UNTHROTTLE_ALERT=1") || line.equalsIgnoreCase("UNTHROTTLE_ALERT=TRUE")) {
                            unthrottleAlert = true;
                        } else if (line.equalsIgnoreCase("KEEP_NOTIF=OFF") || line.equalsIgnoreCase("KEEP_NOTIF=0")) {
                            keepMode = KEEP_OFF;
                        } else if (line.equalsIgnoreCase("KEEP_NOTIF=SELECTED")) {
                            keepMode = KEEP_SELECTED;
                        } else if (line.equalsIgnoreCase("KEEP_NOTIF=ALL")) {
                            keepMode = KEEP_ALL;
                        } else if (line.equalsIgnoreCase("UNFOLD_NOTIF=OFF") || line.equalsIgnoreCase("UNFOLD_NOTIF=0")) {
                            unfoldMode = UNFOLD_OFF;
                        } else if (line.equalsIgnoreCase("UNFOLD_NOTIF=SELECTED") || line.equalsIgnoreCase("UNFOLD_NOTIF=1")) {
                            unfoldMode = UNFOLD_SELECTED;
                        } else if (line.equalsIgnoreCase("UNFOLD_NOTIF=ALL") || line.equalsIgnoreCase("UNFOLD_NOTIF=2")) {
                            unfoldMode = UNFOLD_ALL;
                        } else if (line.regionMatches(true, 0, "KEEP_PKG=", 0, 9)) {
                            String keepPkg = line.substring(9).trim();
                            if (!keepPkg.isEmpty()) {
                                newKeepSet.add(keepPkg);
                                newKeepSet.add(keepPkg.toLowerCase(Locale.ROOT));
                            }
                        } else if (line.regionMatches(true, 0, "UNFOLD_PKG=", 0, 11)) {
                            String unfoldPkg = line.substring(11).trim();
                            if (!unfoldPkg.isEmpty()) {
                                newUnfoldSet.add(unfoldPkg);
                                newUnfoldSet.add(unfoldPkg.toLowerCase(Locale.ROOT));
                            }
                        } else if (line.regionMatches(true, 0, "FSI_PKG=", 0, 8)) {
                            String fsiPkg = line.substring(8).trim();
                            if (!fsiPkg.isEmpty()) {
                                newFsiSet.add(fsiPkg);
                                newFsiSet.add(fsiPkg.toLowerCase(Locale.ROOT));
                            }
                        } else if (!line.contains("=")) {
                            newFilterSet.add(line);
                            newFilterSet.add(line.toLowerCase(Locale.ROOT));
                        }
                    }
                } finally {
                    if (reader != null) {
                        try {
                            reader.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }

                sConfig = new ConfigSnapshot(
                    mode,
                    Collections.unmodifiableSet(newFilterSet),
                    Collections.unmodifiableSet(newFsiSet),
                    keepMode,
                    Collections.unmodifiableSet(newKeepSet),
                    unfoldMode,
                    Collections.unmodifiableSet(newUnfoldSet),
                    wakeGrace,
                    groupAlertFix,
                    antiMuteUpdate,
                    unthrottleAlert
                );
                if (!wakeGrace) {
                    sWakeGraceUntil.clear();
                    sMaxWakeGraceUntil = 0L;
                }
                sLastModified = modified;
                sLastLength = length;
                sConsecutiveErrors = 0;
                if (sFileObserver == null) {
                    startConfigWatcher();
                }
            } catch (Throwable t) {
                // Failsafe fallback: preserve last valid snapshot on transient read/EACCES errors
                // and let checkConfig bounded retry self-heal once permissions/file recover.
                sLastModified = -1;
                sLastLength = -1;
                sConsecutiveErrors = Math.min(sConsecutiveErrors + 1, 10);
                logWarn("syncConfigInternal failed", t);
            }
        }
    }
}
