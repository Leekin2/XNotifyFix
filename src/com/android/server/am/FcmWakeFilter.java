package com.android.server.am;

import android.content.ComponentName;
import android.content.Intent;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Collections;
import java.util.HashSet;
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
    public static final int FLAG_INCLUDE_STOPPED_PACKAGES = 0x00000020; // Intent.FLAG_INCLUDE_STOPPED_PACKAGES

    public static final int MODE_ALL = 0;
    public static final int MODE_WHITELIST = 1;
    public static final int MODE_BLACKLIST = 2;

    // Recents "clear all" / system clean keep-notifications policy (KEEP_NOTIF= in config)
    public static final int KEEP_OFF = 0;
    public static final int KEEP_SELECTED = 1;
    public static final int KEEP_ALL = 2;

    private static final String GMS_PKG = "com.google.android.gms";
    private static final ThreadLocal<String> sPendingCallee = new ThreadLocal<String>();

    // High-performance bounded concurrent cache for package authorization decisions.
    // Cleared automatically whenever /data/system/fcm_wake.conf is reloaded.
    private static final ConcurrentHashMap<String, Boolean> sDecisionCache = new ConcurrentHashMap<String, Boolean>();
    private static final int MAX_DECISION_CACHE_SIZE = 256;
    private static volatile int sGeneration = 0;

    private static volatile long sLastModified = -1;
    private static volatile int sCurrentMode = MODE_ALL;
    private static volatile Set<String> sPackageFilterSet = Collections.emptySet();
    private static volatile Set<String> sFsiPackageSet = Collections.emptySet();
    private static volatile int sKeepMode = KEEP_SELECTED;
    private static volatile Set<String> sKeepPackageSet = Collections.emptySet();
    // GROUP_ALERT_BYPASS (default off). The old GROUP_ALERT_FIX key had no hook behind it
    // since upstream v1.4, so it is ignored instead of silently changing behaviour on upgrade.
    private static volatile boolean sGroupAlertFixEnabled = false;
    private static volatile boolean sAntiMuteUpdateEnabled = true;
    private static volatile boolean sUnthrottleAlertEnabled = false;

    static {
        syncConfigInternal();
        startConfigWatcher();
    }

    private static volatile android.os.FileObserver sFileObserver;
    private static final AtomicLong sLastRetryTimestamp = new AtomicLong(0);
    private static final long RETRY_INTERVAL_MS = 5000;

    private static synchronized void startConfigWatcher() {
        try {
            if (sFileObserver != null) {
                try {
                    sFileObserver.stopWatching();
                } catch (Throwable ignored) {}
                sFileObserver = null;
            }
            File confFile = new File(CONF_PATH);
            if (!confFile.exists() || !confFile.canRead()) {
                return;
            }
            android.os.FileObserver observer = new android.os.FileObserver(confFile,
                    android.os.FileObserver.CLOSE_WRITE | android.os.FileObserver.MODIFY
                    | android.os.FileObserver.DELETE_SELF | android.os.FileObserver.MOVE_SELF) {
                @Override
                public void onEvent(int event, String path) {
                    if ((event & (DELETE_SELF | MOVE_SELF)) != 0) {
                        // File was replaced (e.g. mv atomic save from WebUI) or deleted: re-arm on new inode
                        sLastModified = -1;
                        startConfigWatcher();
                    }
                    syncConfigInternal();
                }
            };
            observer.startWatching();
            sFileObserver = observer;
        } catch (Throwable t) {
            sFileObserver = null;
        }
    }

    /**
     * Hooked in NotificationAttentionHelper.shouldMuteNotificationLocked(...)
     * Resolves the result of Notification.suppressAlertingDueToGrouping().
     * If sGroupAlertFixEnabled is true, bypasses group muting (returns false).
     * If sGroupAlertFixEnabled is false, preserves stock Android suppression logic.
     */
    public static boolean shouldSuppressGrouping(boolean stockSuppress) {
        checkConfig();
        if (sGroupAlertFixEnabled) {
            return false; // Do not mute grouped notifications
        }
        return stockSuppress;
    }

    /**
     * Hooked in NotificationAttentionHelper.buzzBeepBlinkLocked(...) for sound & vibrate cancellation.
     * Prevents rapid app updates (e.g. Telegram/WhatsApp syncing, avatar loading, silent channel switches)
     * from aborting in-flight ringtones and vibrations during the 500ms audio focus acquisition delay.
     *
     * If sAntiMuteUpdateEnabled is true, returns false (skips clearSoundLocked() and clearVibrateLocked()).
     * If sAntiMuteUpdateEnabled is false, returns stockCancel (preserves 100% stock Android behavior).
     */
    public static boolean shouldCancelEffectsOnUpdate(boolean stockCancel) {
        checkConfig();
        if (!stockCancel) {
            return false;
        }
        if (sAntiMuteUpdateEnabled) {
            return false; // Prevent update from killing in-flight alert
        }
        return true; // Preserve stock cancellation
    }

    /**
     * Wraps the result of NotificationUsageStats.isAlertRateLimited(pkg) inside
     * NotificationAttentionHelper.shouldMuteNotificationLocked(...). Returns the stock
     * verdict unless UNTHROTTLE_ALERT=1 and the package is allowed.
     */
    public static boolean filterAlertRateLimited(boolean stockLimited, String pkg) {
        if (!stockLimited) return false;
        return !shouldBypassAlertRateLimit(pkg);
    }

    public static boolean isAntiMuteUpdateEnabled() {
        checkConfig();
        return sAntiMuteUpdateEnabled;
    }

    /**
     * Hooked at instruction 0 of NotificationUsageStats.isAlertRateLimited(String pkg).
     * When UNTHROTTLE_ALERT=1, returns true for whitelisted packages, causing the caller
     * to return false (not rate-limited) so consecutive chimes are never silenced.
     * When UNTHROTTLE_ALERT=0 (default), returns false — preserving 100% stock behavior.
     */
    public static boolean shouldBypassAlertRateLimit(String pkg) {
        checkConfig();
        if (!sUnthrottleAlertEnabled) return false;
        return isPackageAllowed(pkg);
    }

    /**
     * Hooked in NotificationManagerServiceImpl.checkFullScreenIntent(...)
     * Returns true if the package is permitted to retain fullScreenIntent without stripping.
     * Uses the dedicated FSI package set (FSI_PKG= entries in config) for granular per-app control.
     * When no FSI packages are configured, returns false (strict opt-in).
     */
    public static boolean shouldBypassFullScreenIntent(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        checkConfig();
        Set<String> fsiSet = sFsiPackageSet;
        if (fsiSet.isEmpty()) return false;
        if (fsiSet.contains(pkg)) return true;
        return fsiSet.contains(pkg.toLowerCase());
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
        checkConfig();
        int mode = sKeepMode;
        if (mode == KEEP_ALL) return true;
        if (mode != KEEP_SELECTED) return false;
        Set<String> keepSet = sKeepPackageSet;
        if (keepSet.isEmpty()) return false;
        return keepSet.contains(pkg) || keepSet.contains(pkg.toLowerCase());
    }

    /**
     * Hooked in ActivityManagerServiceImpl.checkRunningCompatibility(ComponentName, ...)
     * Returns true if the component's package is permitted cross-app start/bind.
     */
    public static boolean shouldAllowRunningCompatibility(ComponentName comp) {
        if (comp == null) return false;
        return isPackageAllowed(comp.getPackageName());
    }


    /**
     * Hooked at the head of GreezeManagerService.isRestrictBackgroundAction(...) on MIUI 14.
     * Records the target callee process name in a thread-local for subsequent isNeedAllowRequest check.
     */
    public static void noteGreezeCallee(String calleeName) {
        sPendingCallee.set(calleeName);
    }

    /**
     * Hooked at the head of GreezeManagerService.isNeedAllowRequest(...) on MIUI 14.
     * Returns:
     *   1  -> Allow thaw (stock logic then invokes thawUid)
     *   0  -> Deny thaw (remains frozen)
     *  -1  -> Not an FCM wake attempt from GMS, fall through to stock policy
     */
    public static int checkGreezeAllowRequest(String callerPkgName) {
        String callee = sPendingCallee.get();
        sPendingCallee.remove();

        if (!GMS_PKG.equals(callerPkgName)) {
            return -1;
        }
        checkConfig();
        if (sCurrentMode == MODE_ALL) {
            return 1;
        }
        if (callee == null || callee.isEmpty()) {
            return sCurrentMode == MODE_BLACKLIST ? 1 : 0;
        }
        String targetPkg = basePackage(callee);
        if (targetPkg != null) {
            targetPkg = targetPkg.trim();
        }
        if (targetPkg == null || targetPkg.isEmpty()) {
            return sCurrentMode == MODE_BLACKLIST ? 1 : 0;
        }
        return isPackageAllowed(targetPkg) ? 1 : 0;
    }

    /**
     * Extracts base package name from a potential process name (e.g. "com.foo.bar:remote" -> "com.foo.bar").
     */
    public static String basePackage(String processName) {
        if (processName == null) return null;
        int i = processName.indexOf(':');
        return i > 0 ? processName.substring(0, i) : processName;
    }

    /**
     * Called from BroadcastController.broadcastIntentLockedTraced(...)
     * on every broadcast delivery attempt.
     */
    public static void applyFlags(Intent intent) {
        if (intent == null) {
            return;
        }

        String action = intent.getAction();
        if (action == null || !action.equals("com.google.android.c2dm.intent.RECEIVE")) {
            return;
        }

        // Fast sync configuration from /data/system/fcm_wake.conf
        checkConfig();

        if (sCurrentMode == MODE_ALL) {
            intent.addFlags(FLAG_INCLUDE_STOPPED_PACKAGES);
            return;
        }

        String targetPkg = getTargetPackage(intent);

        if (targetPkg == null || targetPkg.isEmpty()) {
            // No explicit package targeted, allow delivery if in blacklist mode
            if (sCurrentMode == MODE_BLACKLIST) {
                intent.addFlags(FLAG_INCLUDE_STOPPED_PACKAGES);
            }
            return;
        }

        if (isPackageAllowed(targetPkg)) {
            intent.addFlags(FLAG_INCLUDE_STOPPED_PACKAGES);
        }
    }

    /**
     * Called from DomesticPolicyManager / GreezeManagerService
     * during Screen-OFF broadcast evaluation.
     *
     * Returns:
     *   1  -> C2DM broadcast ALLOWED to thaw process in Screen-OFF
     *   0  -> C2DM broadcast DENIED thaw in Screen-OFF (stays frozen)
     *  -1  -> Non-C2DM broadcast (defer to original Greeze domestic policy)
     */
    public static int checkGreezeBroadcastAllow(String action, String calleePkgName) {
        if (action == null || !action.equals("com.google.android.c2dm.intent.RECEIVE")) {
            return -1; // Not C2DM, pass through to stock Greeze policy
        }

        // Fast sync configuration from /data/system/fcm_wake.conf
        checkConfig();

        if (sCurrentMode == MODE_ALL) {
            return 1; // Allow all C2DM thaws
        }

        String targetPkg = basePackage(calleePkgName);
        if (targetPkg != null) {
            targetPkg = targetPkg.trim();
        }

        if (targetPkg == null || targetPkg.isEmpty()) {
            return sCurrentMode == MODE_BLACKLIST ? 1 : 0;
        }

        return isPackageAllowed(targetPkg) ? 1 : 0;
    }

    public static boolean isAllowBroadcast(String action, String calleePkgName) {
        int res = checkGreezeBroadcastAllow(action, calleePkgName);
        return res > 0;
    }

    public static boolean isAllowBroadcast(Intent intent, String calleePkgName) {
        if (intent == null) {
            return false;
        }
        String pkg = calleePkgName;
        if (pkg == null || pkg.isEmpty()) {
            pkg = getTargetPackage(intent);
        }
        return isAllowBroadcast(intent.getAction(), pkg);
    }

    public static boolean isAllowBroadcast(Intent intent) {
        return isAllowBroadcast(intent, null);
    }

    public static boolean isAllowBroadcast() {
        checkConfig();
        return sCurrentMode == MODE_ALL;
    }

    public static String getTargetPackage(Intent intent) {
        if (intent == null) return null;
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
    }

    public static boolean isPackageInFilterSet(String pkg) {
        if (pkg == null) return false;
        Set<String> set = sPackageFilterSet;
        if (set.contains(pkg)) {
            return true;
        }
        return set.contains(pkg.toLowerCase());
    }

    public static boolean isPackageAllowed(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        checkConfig();
        if (sCurrentMode == MODE_ALL) return true;

        int gen = sGeneration;
        String cacheKey = gen + ":" + pkg;
        Boolean cached = sDecisionCache.get(cacheKey);
        if (cached != null) {
            return cached.booleanValue();
        }

        boolean inSet = isPackageInFilterSet(pkg);
        boolean allowed;
        if (sCurrentMode == MODE_WHITELIST) {
            allowed = inSet;
        } else if (sCurrentMode == MODE_BLACKLIST) {
            allowed = !inSet;
        } else {
            allowed = true;
        }

        if (sGeneration == gen) {
            if (sDecisionCache.size() > MAX_DECISION_CACHE_SIZE) {
                sDecisionCache.clear();
            }
            sDecisionCache.put(cacheKey, Boolean.valueOf(allowed));
        }
        return allowed;
    }

    private static void checkConfig() {
        if (sLastModified >= 0 && sFileObserver != null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long last = sLastRetryTimestamp.get();
        if (last != 0 && now - last < RETRY_INTERVAL_MS) {
            return;
        }
        if (!sLastRetryTimestamp.compareAndSet(last, now)) {
            return;
        }
        syncConfigInternal();
        if (sFileObserver == null) {
            startConfigWatcher();
        }
    }

    private static synchronized void syncConfigInternal() {
        try {
            File confFile = new File(CONF_PATH);
            if (!confFile.exists()) {
                if (sLastModified != 0) {
                    sCurrentMode = MODE_ALL;
                    sPackageFilterSet = Collections.emptySet();
                    sFsiPackageSet = Collections.emptySet();
                    sKeepMode = KEEP_SELECTED;
                    sKeepPackageSet = Collections.emptySet();
                    sGeneration++;
                    sDecisionCache.clear();
                    sLastModified = 0;
                }
                return;
            }

            long modified = confFile.lastModified();
            if (modified == sLastModified && sLastModified > 0) {
                return; // In-memory cache is valid, 0 disk I/O
            }

            Set<String> newFilterSet = new HashSet<String>();
            Set<String> newFsiSet = new HashSet<String>();
            Set<String> newKeepSet = new HashSet<String>();
            int keepMode = KEEP_SELECTED;
            int mode = MODE_ALL;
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
                    } else if (line.startsWith("KEEP_PKG=")) {
                        String keepPkg = line.substring(9).trim();
                        if (!keepPkg.isEmpty()) {
                            newKeepSet.add(keepPkg);
                            newKeepSet.add(keepPkg.toLowerCase());
                        }
                    } else if (line.startsWith("FSI_PKG=")) {
                        String fsiPkg = line.substring(8).trim();
                        if (!fsiPkg.isEmpty()) {
                            newFsiSet.add(fsiPkg);
                            newFsiSet.add(fsiPkg.toLowerCase());
                        }
                    } else if (!line.contains("=")) {
                        newFilterSet.add(line);
                        newFilterSet.add(line.toLowerCase());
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

            sPackageFilterSet = Collections.unmodifiableSet(newFilterSet);
            sFsiPackageSet = Collections.unmodifiableSet(newFsiSet);
            sKeepMode = keepMode;
            sKeepPackageSet = Collections.unmodifiableSet(newKeepSet);
            sCurrentMode = mode;
            sGroupAlertFixEnabled = groupAlertFix;
            sAntiMuteUpdateEnabled = antiMuteUpdate;
            sUnthrottleAlertEnabled = unthrottleAlert;
            sLastModified = modified;
            sGeneration++;
            sDecisionCache.clear();
            if (sFileObserver == null) {
                startConfigWatcher();
            }
        } catch (Throwable t) {
            // Failsafe fallback: never break push delivery on file read errors
            sLastModified = -1; // Invalidate cache so checkConfig bounded retry can self-heal once permissions/file recover
            sCurrentMode = MODE_ALL;
            sPackageFilterSet = Collections.emptySet();
            sFsiPackageSet = Collections.emptySet();
            sKeepMode = KEEP_SELECTED;
            sKeepPackageSet = Collections.emptySet();
            sGroupAlertFixEnabled = false;
            sAntiMuteUpdateEnabled = true;
            sUnthrottleAlertEnabled = false;
            sGeneration++;
            sDecisionCache.clear();
        }
    }
}
