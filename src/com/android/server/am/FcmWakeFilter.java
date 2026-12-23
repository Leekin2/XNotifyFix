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
    public static final int FLAG_INSISTENT = 0x00000004; // Notification.FLAG_INSISTENT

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

    private static final String GOOGLE_ACTION_PREFIX = "com.google.android.";
    private static final String C2DM_PREFIX = "com.google.android.c2dm.intent.";
    private static final String ACTION_C2DM_RECEIVE = "com.google.android.c2dm.intent.RECEIVE";
    private static final String ACTION_C2DM_REGISTRATION = "com.google.android.c2dm.intent.REGISTRATION";
    private static final String ACTION_C2DM_RETRY = "com.google.android.c2dm.intent.RETRY";
    private static final String ACTION_C2DM_SEND = "com.google.android.c2dm.intent.SEND";
    private static final String ACTION_C2DM_REGISTER = "com.google.android.c2dm.intent.REGISTER";
    private static final String ACTION_C2DM_UNREGISTER = "com.google.android.c2dm.intent.UNREGISTER";
    public static final String ACTION_GCM_RECONNECT = "com.google.android.intent.action.GCM_RECONNECT";
    public static final String ACTION_GCM_DISCONNECTED = "com.google.android.gcm.DISCONNECTED";
    public static final String ACTION_GCM_CONNECTED = "com.google.android.gcm.CONNECTED";
    public static final String ACTION_GCM_HEARTBEAT = "com.google.android.gms.gcm.HEARTBEAT_ALARM";
    public static final String ACTION_MCS_HEARTBEAT = "com.google.android.intent.action.MCS_HEARTBEAT";
    public static final String ACTION_GTALK_HEARTBEAT = "com.google.android.intent.action.GTALK_HEARTBEAT";
    public static final String ACTION_SEND_IDLE = "com.google.android.intent.action.SEND_IDLE";
    private static final String ACTION_CONNECTIVITY_CHANGE = "android.net.conn.CONNECTIVITY_CHANGE";
    private static final String GMS_GCM_PREFIX = "com.google.android.gms.gcm.";
    private static final String GCM_PREFIX = "com.google.android.gcm.";
    private static final String GMS_PKG = "com.google.android.gms";
    private static final String GSF_PKG = "com.google.android.gsf";
    private static final String GMS_PKG_DOT_PREFIX = "com.google.android.gms.";
    private static final String GSF_PKG_DOT_PREFIX = "com.google.android.gsf.";
    private static final String GAPPS_PROC = "com.google.process.gapps";
    private static final String GSERVICES_PROC = "com.google.process.gservices";
    private static final String GOOGLE_PROC_PREFIX = "com.google.process.";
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
    private static final Object sWakeGraceLock = new Object();
    private static final ConcurrentHashMap<String, Long> sWakeGraceUntil = new ConcurrentHashMap<String, Long>();
    private static final AtomicLong sMaxWakeGraceUntil = new AtomicLong(0L);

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
    // Sentinel convention:
    //   sLastModified == -1L                     : unloaded or transient read error
    //   sLastModified == 0L && sLastLength < 0L  : config file absent (DEFAULT active)
    //   sLastModified >= 0L && sLastLength >= 0L : config file loaded (even if mtime == 0 on RTC reset)
    private static volatile long sLastModified = -1L;
    private static volatile long sLastLength = -1L;
    private static volatile int sConsecutiveErrors = 0;

    private static volatile android.os.FileObserver sFileObserver;
    private static final AtomicLong sLastRetryTimestamp = new AtomicLong(0);
    private static final long RETRY_INTERVAL_MS = 5000;
    private static final long MAX_RETRY_INTERVAL_MS = 60000;

    static {
        // Start FileObserver BEFORE initial config read so writes occurring during boot
        // cannot fall into a TOCTOU gap between syncConfigInternal and startWatching.
        startConfigWatcher();
        syncConfigInternal(false);
    }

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

    /**
     * Detects silent inotify_add_watch() failure in AOSP android.os.FileObserver.startWatching(),
     * which does not throw when SELinux/ENOSPC rejects the watch and instead leaves mDescriptors = [-1].
     * Returns true when reflection fields are unavailable (e.g. host test stubs) so stubs remain unaffected.
     */
    private static boolean isObserverWatchActive(android.os.FileObserver observer) {
        if (observer == null) return false;
        try {
            Class<?> foClass = android.os.FileObserver.class;
            try {
                java.lang.reflect.Field f = foClass.getDeclaredField("mDescriptors");
                f.setAccessible(true);
                Object val = f.get(observer);
                if (val instanceof int[]) {
                    int[] descs = (int[]) val;
                    if (descs.length == 0) return false;
                    for (int i = 0; i < descs.length; i++) {
                        if (descs[i] >= 0) return true;
                    }
                    return false;
                }
                if (val == null) {
                    return false;
                }
            } catch (NoSuchFieldException ignored) {
                // Fall through to legacy single-descriptor field check
            }
            try {
                java.lang.reflect.Field f = foClass.getDeclaredField("mDescriptor");
                f.setAccessible(true);
                Object val = f.get(observer);
                if (val instanceof Number) {
                    return ((Number) val).intValue() >= 0;
                }
                if (val == null) {
                    return false;
                }
            } catch (NoSuchFieldException ignored) {
                // Host stub or OEM implementation without known descriptor fields
            }
            return true;
        } catch (Throwable ignored) {
            return true;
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
                    sConsecutiveErrors = Math.min(sConsecutiveErrors + 1, 10);
                    sLastRetryTimestamp.set(SystemClock.elapsedRealtime());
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
                            synchronized (sReloadLock) {
                                if (sFileObserver != this) {
                                    return;
                                }
                                // Explicitly stopWatching before replacing so MOVE_SELF never leaks a kernel watch.
                                try {
                                    this.stopWatching();
                                } catch (Throwable ignored) {}
                                sFileObserver = null;
                                startConfigWatcher();
                                syncConfigInternal(true);
                            }
                            return;
                        }
                        if (!CONF_NAME.equals(path)) {
                            return;
                        }
                        // Pure metadata events (chmod/chown/chcon after mv) do not need forced re-parse
                        // when mtime+length already match the cached snapshot (0 disk read / 0 GC).
                        boolean isAttribOnly = (event & android.os.FileObserver.ATTRIB) != 0
                            && (event & (android.os.FileObserver.CLOSE_WRITE
                                | FO_MOVED_FROM | FO_MOVED_TO | FO_CREATE | FO_DELETE)) == 0;
                        syncConfigInternal(!isAttribOnly);
                    }
                };
                observer.startWatching();
                if (!isObserverWatchActive(observer)) {
                    try {
                        observer.stopWatching();
                    } catch (Throwable ignored) {}
                    sFileObserver = null;
                    sConsecutiveErrors = Math.min(sConsecutiveErrors + 1, 10);
                    sLastRetryTimestamp.set(SystemClock.elapsedRealtime());
                    logWarn("Config FileObserver startWatching failed (invalid watch descriptor)", null);
                    return;
                }
                sFileObserver = observer;
                if (sLastModified >= 0L) {
                    sConsecutiveErrors = 0;
                }
            } catch (Throwable t) {
                sFileObserver = null;
                sConsecutiveErrors = Math.min(sConsecutiveErrors + 1, 10);
                sLastRetryTimestamp.set(SystemClock.elapsedRealtime());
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
     * Overload preserving FLAG_INSISTENT (4) alerts (alarms, incoming calls, repeating sirens):
     * silent updates must always be allowed to clear an insistent looping alert.
     */
    public static boolean shouldCancelEffectsOnUpdate(boolean stockCancel, int notifFlags) {
        if (!stockCancel) {
            return false;
        }
        if ((notifFlags & FLAG_INSISTENT) != 0) {
            return true;
        }
        return shouldCancelEffectsOnUpdate(true);
    }

    /**
     * Gate overload for clearSoundLocked / clearVibrateLocked when stockCancel is already true.
     */
    public static boolean shouldCancelEffectsOnUpdate(int notifFlags) {
        return shouldCancelEffectsOnUpdate(true, notifFlags);
    }

    // Whether the alert currently owning the sound / vibration channel loops (FLAG_INSISTENT). At the clear
    // gates only the UPDATED record is visible, and an app that silences its own ring usually drops the flag
    // in that very update, so the looping state has to be remembered from the moment the alert started.
    private static volatile boolean sSoundOwnerInsistent = false;
    private static volatile boolean sVibrationOwnerInsistent = false;

    /** Hooked in buzzBeepBlinkLocked right before mSoundNotificationKey is assigned (sound started). */
    public static void noteSoundOwner(int notifFlags) {
        sSoundOwnerInsistent = (notifFlags & FLAG_INSISTENT) != 0;
    }

    /** Hooked in buzzBeepBlinkLocked right before mVibrateNotificationKey is assigned (vibration started). */
    public static void noteVibrationOwner(int notifFlags) {
        sVibrationOwnerInsistent = (notifFlags & FLAG_INSISTENT) != 0;
    }

    /** clearSoundLocked gate: a looping ring must stop on a silent update even if that update lost FLAG_INSISTENT. */
    public static boolean shouldClearSoundOnUpdate(int notifFlags) {
        return sSoundOwnerInsistent || shouldCancelEffectsOnUpdate(true, notifFlags);
    }

    /** clearVibrateLocked gate, see {@link #shouldClearSoundOnUpdate(int)}. */
    public static boolean shouldClearVibrationOnUpdate(int notifFlags) {
        return sVibrationOwnerInsistent || shouldCancelEffectsOnUpdate(true, notifFlags);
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
            ConfigSnapshot cfg = sConfig;
            if (!cfg.unthrottleAlertEnabled) return false;
            return isPackageAllowedInSnapshot(cfg, pkg);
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

    private static boolean mayBeGmsProcess(String name) {
        return name.startsWith(GMS_PKG)
            || name.startsWith(GSF_PKG)
            || name.startsWith(GOOGLE_PROC_PREFIX);
    }

    private static boolean isGmsPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        return GMS_PKG.equals(pkg)
            || GSF_PKG.equals(pkg)
            || pkg.startsWith(GMS_PKG_DOT_PREFIX)
            || pkg.startsWith(GSF_PKG_DOT_PREFIX)
            || GAPPS_PROC.equals(pkg)
            || GSERVICES_PROC.equals(pkg);
    }

    private static boolean isInActiveWakeGrace(String base, boolean countHit) {
        if (base == null || base.isEmpty()) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (now >= sMaxWakeGraceUntil.get() || sWakeGraceUntil.isEmpty()) {
            return false; // Fast path: atomic read, 0 allocations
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
            if (countHit) {
                sWakeGraceSaved.incrementAndGet();
            }
            return true;
        }
        sWakeGraceUntil.remove(base, until);
        return false;
    }

    /**
     * Hooked in GreezeManagerService.freezeProcess / isAllowByGoogleFreeze; Vector 9 (AurogonFilterManager.filter)
     * goes through the policy-aware overload below.
     * Always shields GMS/GSF and optionally shields recently C2DM-woken apps for 15 seconds
     * (WAKE_GRACE=1, default on) so they can finish fetching message payloads before Greeze/Aurogon
     * freezes them again. Zero timers, zero wakelocks.
     */
    public static boolean shouldShieldFromFreeze(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            // Fast path: avoid basePackage() substring allocation for non-GMS subprocesses when no grace is active.
            if (!mayBeGmsProcess(pkg)) {
                long now = SystemClock.elapsedRealtime();
                if (now >= sMaxWakeGraceUntil.get() || sWakeGraceUntil.isEmpty()) {
                    return false;
                }
            }
            String base = basePackage(pkg);
            if (base == null || base.isEmpty()) {
                return false;
            }
            if (isGmsPackage(base)) {
                return true;
            }
            return isInActiveWakeGrace(base, true);
        } catch (Throwable ignored) {
            return isGmsPackage(pkg);
        }
    }

    /**
     * Policy-aware variant hooked in AurogonFilterManager.filter(int uid, String pkgName, int policy).
     *
     * PolicyMaker.checkFilterWhitelist() opens every delayed re-freeze attempt with a NO_RESTRICT query
     * (policy has bit 64 but neither AUDIO 2 nor DOWNLOAD 4) and turns "false" into CANNOT_FREEZE, after
     * which ActionExecute.handleDelayedFreeze() schedules nothing: the attempt that lands ~5 s after a push
     * was dropped for good and the woken app stayed unfrozen until the next screen-off.
     * Only GMS/GSF is reported there. An app in its wake grace falls through to the next filter query of
     * the same attempt (32 / 33554436) or to freezeUids(), where "false" means "retry in 5 s", so the stock
     * scheduler itself re-freezes the app right after the grace window. No timers of our own.
     */
    public static boolean shouldShieldFromFreeze(String pkg, int policy) {
        if ((policy & 64) != 0 && (policy & (2 | 4)) == 0) {
            try {
                return pkg != null && mayBeGmsProcess(pkg) && isGmsPackage(basePackage(pkg));
            } catch (Throwable ignored) {
                return isGmsPackage(pkg);
            }
        }
        return shouldShieldFromFreeze(pkg);
    }

    /**
     * Hooked in GreezeManagerService.freezeProcess(RunningProcess, ...).
     * Checks both RunningProcess.processName (e.g. "com.google.android.gms.persistent")
     * and every package in RunningProcess.pkgList so apps using custom/dotted android:process
     * names are also properly shielded during their 15s post-C2DM wake grace window.
     */
    public static boolean shouldShieldProcessFromFreeze(String processName, String[] pkgList) {
        try {
            if (shouldShieldFromFreeze(processName)) {
                return true;
            }
            if (pkgList != null) {
                for (int i = 0; i < pkgList.length; i++) {
                    if (shouldShieldFromFreeze(pkgList[i])) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            return isGmsPackage(basePackage(processName));
        }
    }

    /**
     * Hooked in AlarmManagerServiceStubImpl (isExemptFromSsru, checkAlarmIsAllowedSend,
     * alignAlarmLocked, adjustAlarmLocked) to prevent screen-off alarm deferral (1-year SSRU,
     * 3-day pending, 5-min tag alignment, Whetstone block) from breaking GMS/GSF MCS keepalive
     * or immediate post-push wake alarms while preserving stock battery savings for other apps.
     */
    public static boolean shouldExemptAlarm(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            // Fast path: avoid basePackage() substring allocation for non-GMS subprocesses when no grace is active.
            if (!mayBeGmsProcess(pkg)) {
                long now = SystemClock.elapsedRealtime();
                if (now >= sMaxWakeGraceUntil.get() || sWakeGraceUntil.isEmpty()) {
                    return false;
                }
            }
            String base = basePackage(pkg);
            if (base == null || base.isEmpty()) {
                return false;
            }
            if (isGmsPackage(base)) {
                return true;
            }
            return isInActiveWakeGrace(base, false);
        } catch (Throwable ignored) {
            return isGmsPackage(pkg);
        }
    }

    /**
     * Hooked in GreezeManagerService.isRestrictBackgroundAction(...) on HyperOS 3/4.
     * Ensures frozen GMS/GSF, apps inside their 15s post-C2DM wake grace window, and
     * FCM-allowed apps invoked by GMS (service/provider start/bind) are thawed even when
     * the screen is off, while leaving all unrelated apps under stock Greeze power saving.
     */
    public static boolean shouldThawBackgroundAction(String callerPkgName, String calleePkgName) {
        try {
            String calleeBase = trimToNull(basePackage(calleePkgName));
            if (isGmsPackage(calleeBase)) {
                return true;
            }
            if (calleeBase != null && isInActiveWakeGrace(calleeBase, true)) {
                return true;
            }
            String callerBase = trimToNull(basePackage(callerPkgName));
            if (!isGmsPackage(callerBase)) {
                return false;
            }
            checkConfig();
            ConfigSnapshot cfg = sConfig;
            boolean allowed;
            if (cfg.currentMode == MODE_ALL) {
                allowed = true;
            } else if (calleeBase == null) {
                allowed = (cfg.currentMode == MODE_BLACKLIST);
            } else {
                allowed = isPackageAllowedInSnapshot(cfg, calleeBase);
            }
            if (allowed) {
                sGreezeThawed.incrementAndGet();
                if (cfg.wakeGraceEnabled && calleeBase != null) {
                    stampWakeGrace(calleeBase);
                }
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Hooked in BroadcastQueueModernStubImpl / BroadcastQueueImpl.checkApplicationAutoStart (Vector 4).
     * Allows both C2DM RECEIVE and REGISTRATION broadcasts to bypass HyperOS/MIUI AutoStart
     * restrictions while honoring the configured MODE (ALL / WHITELIST / BLACKLIST).
     */
    public static boolean shouldAllowC2dmAutoStart(String action, String targetPkg) {
        if (action == null || !action.startsWith(C2DM_PREFIX)) {
            return false;
        }
        if (!ACTION_C2DM_RECEIVE.equals(action) && !ACTION_C2DM_REGISTRATION.equals(action)) {
            return false;
        }
        try {
            checkConfig();
            ConfigSnapshot cfg = sConfig;
            if (cfg.currentMode == MODE_ALL) {
                return true;
            }
            String pkg = trimToNull(basePackage(targetPkg));
            if (pkg == null) {
                return cfg.currentMode == MODE_BLACKLIST;
            }
            return isPackageAllowedInSnapshot(cfg, pkg);
        } catch (Throwable ignored) {
            return false;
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

    private static void advanceMaxWakeGrace(long deadline) {
        while (true) {
            long prev = sMaxWakeGraceUntil.get();
            if (deadline <= prev) {
                return;
            }
            if (sMaxWakeGraceUntil.compareAndSet(prev, deadline)) {
                return;
            }
        }
    }

    private static void stampWakeGrace(String pkg) {
        String base = basePackage(pkg);
        if (base == null || base.isEmpty() || isGmsPackage(base)) return;
        synchronized (sWakeGraceLock) {
            // Re-check config under sWakeGraceLock so concurrent WAKE_GRACE=0 reload cannot be undone by a stale stamp.
            if (!sConfig.wakeGraceEnabled) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long deadline = now + WAKE_GRACE_DURATION_MS;
            Long existing = sWakeGraceUntil.get(base);
            if (existing != null && existing.longValue() >= deadline) {
                advanceMaxWakeGrace(existing.longValue());
                return;
            }
            if (existing == null && sWakeGraceUntil.size() >= MAX_WAKE_GRACE_ENTRIES) {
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
            advanceMaxWakeGrace(deadline);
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
     * Zero-argument ThreadLocal cleanup injected before every RETURN/THROW in MIUI 14
     * GreezeManagerService.isRestrictBackgroundAction so stale callees can never leak
     * even when ownLocals == 1 or inside try/catch blocks.
     */
    public static void clearGreezeCallee() {
        try {
            sPendingCallee.remove();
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

            String callerBase = trimToNull(basePackage(callerPkgName));
            if (!isGmsPackage(callerBase) || pending == null) {
                return -1;
            }
            long age = SystemClock.elapsedRealtime() - pending.timestampMs;
            if (age < 0L || age > PENDING_CALLEE_TTL_MS) {
                return -1;
            }
            String targetPkg = trimToNull(basePackage(pending.name));
            // Always allow GMS/GSF callees under every mode (including WHITELIST) so internal
            // GMS/GSF IPC is never blocked by returning 0 and overriding stock thaw protection.
            if (isGmsPackage(targetPkg)) {
                return 1;
            }
            checkConfig();
            ConfigSnapshot cfg = sConfig;
            if (cfg.currentMode == MODE_ALL) {
                sGreezeThawed.incrementAndGet();
                if (cfg.wakeGraceEnabled && targetPkg != null) {
                    stampWakeGrace(targetPkg);
                }
                return 1;
            }
            if (targetPkg == null) {
                if (cfg.currentMode == MODE_BLACKLIST) {
                    sGreezeThawed.incrementAndGet();
                    return 1;
                }
                return 0;
            }
            if (isPackageAllowedInSnapshot(cfg, targetPkg)) {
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

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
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
                // Fail closed on the 1-arg fallback: broadcastIntentLocked* runs after
                // Binder.clearCallingIdentity(), so Binder.getCallingUid() returns SYSTEM_UID (1000)
                // even for unprivileged 3rd-party callers.
                if (!hasCallingUid) {
                    return;
                }
                maybeDumpStats(callingUid);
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
                allowed = isPackageAllowedInSnapshot(cfg, targetPkg);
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

    private static boolean isGmsKeepaliveAction(String action) {
        return ACTION_GCM_RECONNECT.equals(action)
            || ACTION_GCM_DISCONNECTED.equals(action)
            || ACTION_GCM_CONNECTED.equals(action)
            || ACTION_GCM_HEARTBEAT.equals(action)
            || ACTION_MCS_HEARTBEAT.equals(action)
            || ACTION_GTALK_HEARTBEAT.equals(action)
            || ACTION_SEND_IDLE.equals(action)
            || action.startsWith(GMS_GCM_PREFIX)
            || action.startsWith(GCM_PREFIX)
            || ACTION_C2DM_RETRY.equals(action)
            || ACTION_C2DM_SEND.equals(action)
            || ACTION_C2DM_REGISTER.equals(action)
            || ACTION_C2DM_UNREGISTER.equals(action);
    }

    /**
     * Called from DomesticPolicyManager / GreezeManagerService
     * during Screen-OFF broadcast evaluation.
     *
     * Returns:
     *   1  -> GMS/GSF MCS keepalive, GMS CONNECTIVITY_CHANGE, or allowed C2DM RECEIVE/REGISTRATION
     *         broadcast ALLOWED in Screen-OFF
     *   0  -> C2DM RECEIVE/REGISTRATION broadcast DENIED thaw in Screen-OFF (stays frozen)
     *  -1  -> Unrelated broadcast (defer to original Greeze domestic policy)
     */
    public static int checkGreezeBroadcastAllow(String action, String calleePkgName) {
        if (action == null) {
            return -1;
        }
        // Hot-path zero-allocation pre-filter: all handled actions start with "com.google.android."
        // or equal ACTION_CONNECTIVITY_CHANGE. Unrelated Screen-OFF broadcasts exit immediately.
        boolean isGoogleAction = action.startsWith(GOOGLE_ACTION_PREFIX);
        if (!isGoogleAction && !ACTION_CONNECTIVITY_CHANGE.equals(action)) {
            return -1;
        }
        String targetPkg = trimToNull(basePackage(calleePkgName));
        if (!isGoogleAction) {
            // ACTION_CONNECTIVITY_CHANGE: let GMS/GSF rebuild its MCS push socket while screen is off
            return isGmsPackage(targetPkg) ? 1 : -1;
        }
        // GMS/GSF is unconditionally shielded by shouldShieldFromFreeze() without stamping sWakeGraceUntil,
        // so keepalive broadcasts never degrade the 0-allocation fast-path for unrelated apps.
        // Restrict keepalive / gcm.* / c2dm retry exemptions strictly to GMS/GSF receivers (or unspecified
        // target) so 3rd-party GcmNetworkManager jobs (e.g. ACTION_TASK_READY) cannot bypass Greeze.
        if (isGmsKeepaliveAction(action)) {
            if (targetPkg == null || isGmsPackage(targetPkg)) {
                return 1;
            }
            return -1;
        }
        if (!action.startsWith(C2DM_PREFIX)) {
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

            boolean allowed;
            if (cfg.currentMode == MODE_ALL) {
                allowed = true; // Allow all C2DM thaws
            } else if (targetPkg == null) {
                allowed = (cfg.currentMode == MODE_BLACKLIST);
            } else {
                allowed = isPackageAllowedInSnapshot(cfg, targetPkg);
            }

            if (allowed) {
                sGreezeThawed.incrementAndGet();
                if (cfg.wakeGraceEnabled && targetPkg != null) {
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
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {}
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
            String pkg = trimToNull(calleePkgName);
            if (pkg == null) {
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
            String targetPkg = trimToNull(intent.getPackage());
            if (targetPkg == null) {
                ComponentName cmp = intent.getComponent();
                if (cmp != null) {
                    targetPkg = trimToNull(cmp.getPackageName());
                }
            }
            if (targetPkg == null) {
                Intent selector = intent.getSelector();
                if (selector != null) {
                    targetPkg = trimToNull(selector.getPackage());
                    if (targetPkg == null) {
                        ComponentName selCmp = selector.getComponent();
                        if (selCmp != null) {
                            targetPkg = trimToNull(selCmp.getPackageName());
                        }
                    }
                }
            }
            return targetPkg;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isPackageInFilterSet(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            checkConfig();
            Set<String> set = sConfig.packageFilterSet;
            if (set.contains(pkg)) {
                return true;
            }
            return set.contains(pkg.toLowerCase(Locale.ROOT));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isPackageAllowedInSnapshot(ConfigSnapshot cfg, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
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
    }

    public static boolean isPackageAllowed(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            checkConfig();
            return isPackageAllowedInSnapshot(sConfig, pkg);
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
        if (sFileObserver == null) {
            startConfigWatcher();
        }
        syncConfigInternal(false);
    }

    private static void syncConfigInternal(boolean force) {
        syncConfigFromFile(new File(CONF_PATH), force);
    }

    static void syncConfigFromFile(File confFile, boolean force) {
        synchronized (sReloadLock) {
            try {
                if (confFile == null || !confFile.exists()) {
                    // Only reset backoff counter when the FileObserver is healthy; otherwise keep
                    // exponential backoff active so fallback retries do not hammer /data/system every 5s.
                    if (sFileObserver != null) {
                        sConsecutiveErrors = 0;
                    }
                    // Reset to DEFAULT if previously unloaded (-1), previously loaded (sLastLength >= 0,
                    // including mtime == 0 on early-boot RTC reset), or forced.
                    if (sLastModified != 0L || sLastLength >= 0L || force) {
                        sConfig = ConfigSnapshot.DEFAULT;
                        sLastLength = -1L;
                        sLastModified = 0L;
                    }
                    return;
                }

                long modified = confFile.lastModified();
                long length = confFile.length();
                if (!force && sLastModified >= 0L && sLastLength >= 0L
                        && modified == sLastModified && length == sLastLength) {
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
                        int eq = line.indexOf('=');
                        if (eq > 0) {
                            String key = line.substring(0, eq).trim().toUpperCase(Locale.ROOT);
                            String val = line.substring(eq + 1).trim();
                            if ("MODE".equals(key)) {
                                if ("WHITELIST".equalsIgnoreCase(val) || "SELECTED".equalsIgnoreCase(val)) {
                                    mode = MODE_WHITELIST;
                                } else if ("BLACKLIST".equalsIgnoreCase(val) || "BLOCK".equalsIgnoreCase(val)) {
                                    mode = MODE_BLACKLIST;
                                } else if ("ALL".equalsIgnoreCase(val)) {
                                    mode = MODE_ALL;
                                }
                            } else if ("WAKE_GRACE".equals(key)) {
                                if ("0".equals(val) || "FALSE".equalsIgnoreCase(val)) {
                                    wakeGrace = false;
                                } else if ("1".equals(val) || "TRUE".equalsIgnoreCase(val)) {
                                    wakeGrace = true;
                                }
                            } else if ("GROUP_ALERT_BYPASS".equals(key)) {
                                if ("0".equals(val) || "FALSE".equalsIgnoreCase(val)) {
                                    groupAlertFix = false;
                                } else if ("1".equals(val) || "TRUE".equalsIgnoreCase(val)) {
                                    groupAlertFix = true;
                                }
                            } else if ("ANTI_MUTE_UPDATE".equals(key)) {
                                if ("0".equals(val) || "FALSE".equalsIgnoreCase(val)) {
                                    antiMuteUpdate = false;
                                } else if ("1".equals(val) || "TRUE".equalsIgnoreCase(val)) {
                                    antiMuteUpdate = true;
                                }
                            } else if ("UNTHROTTLE_ALERT".equals(key)) {
                                if ("0".equals(val) || "FALSE".equalsIgnoreCase(val)) {
                                    unthrottleAlert = false;
                                } else if ("1".equals(val) || "TRUE".equalsIgnoreCase(val)) {
                                    unthrottleAlert = true;
                                }
                            } else if ("KEEP_NOTIF".equals(key)) {
                                if ("OFF".equalsIgnoreCase(val) || "0".equals(val)) {
                                    keepMode = KEEP_OFF;
                                } else if ("SELECTED".equalsIgnoreCase(val)) {
                                    keepMode = KEEP_SELECTED;
                                } else if ("ALL".equalsIgnoreCase(val)) {
                                    keepMode = KEEP_ALL;
                                }
                            } else if ("UNFOLD_NOTIF".equals(key)) {
                                if ("OFF".equalsIgnoreCase(val) || "0".equals(val)) {
                                    unfoldMode = UNFOLD_OFF;
                                } else if ("SELECTED".equalsIgnoreCase(val) || "1".equals(val)) {
                                    unfoldMode = UNFOLD_SELECTED;
                                } else if ("ALL".equalsIgnoreCase(val) || "2".equals(val)) {
                                    unfoldMode = UNFOLD_ALL;
                                }
                            } else if ("KEEP_PKG".equals(key)) {
                                if (!val.isEmpty()) {
                                    newKeepSet.add(val);
                                    newKeepSet.add(val.toLowerCase(Locale.ROOT));
                                }
                            } else if ("UNFOLD_PKG".equals(key)) {
                                if (!val.isEmpty()) {
                                    newUnfoldSet.add(val);
                                    newUnfoldSet.add(val.toLowerCase(Locale.ROOT));
                                }
                            } else if ("FSI_PKG".equals(key)) {
                                if (!val.isEmpty()) {
                                    newFsiSet.add(val);
                                    newFsiSet.add(val.toLowerCase(Locale.ROOT));
                                }
                            }
                        } else if (eq < 0) {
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
                    synchronized (sWakeGraceLock) {
                        sWakeGraceUntil.clear();
                        sMaxWakeGraceUntil.set(0L);
                    }
                }
                sLastLength = length;
                sLastModified = modified;
                if (sFileObserver != null) {
                    sConsecutiveErrors = 0;
                }
            } catch (Throwable t) {
                // Failsafe fallback: preserve last valid snapshot on transient read/EACCES errors.
                // Publish backoff state BEFORE sLastModified = -1 so checkConfig() immediately honors it.
                sConsecutiveErrors = Math.min(sConsecutiveErrors + 1, 10);
                sLastRetryTimestamp.set(SystemClock.elapsedRealtime());
                sLastLength = -1L;
                sLastModified = -1L;
                logWarn("syncConfigInternal failed", t);
            }
        }
    }
}
