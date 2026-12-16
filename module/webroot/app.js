    /* =========================================================================
     * Localization
     * Strings live in webroot/lang/<code>.json and lang/index.json lists what
     * ships, so adding a language is one file plus one line - no edit to this
     * page. The markup itself carries English, so the UI stays readable even
     * when the dictionaries cannot be fetched at all.
     * ====================================================================== */
    const LANG_KEY = 'fcm_ui_lang';
    const LANGS_KEY = 'fcm_ui_langs';
    const DEFAULT_LANG = 'en';
    let LANG = DEFAULT_LANG;
    let LANGS = (function() {
        try {
            const cached = restore(LANGS_KEY);
            if (cached) {
                const parsed = JSON.parse(cached);
                if (Array.isArray(parsed) && parsed.length) return parsed;
            }
        } catch (e) {}
        return [
            { code: 'en', name: 'English' },
            { code: 'ru', name: 'Русский' },
            { code: 'tr', name: 'Türkçe' },
            { code: 'zh', name: '简体中文' },
            { code: 'hi', name: 'हिन्दी' },
            { code: 'bn', name: 'বাংলা' },
            { code: 'pt', name: 'Português' },
            { code: 'ja', name: '日本語' }
        ];
    })();
    const DICT = {};

    function store(key, value) {
        try { localStorage.setItem(key, value); } catch (e) { /* storage may be unavailable */ }
    }

    function restore(key) {
        try { return localStorage.getItem(key); } catch (e) { return null; }
    }

    function escapeHtml(str) {
        return String(str == null ? '' : str)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    async function loadJson(path) {
        const res = await fetch(path, { cache: 'no-cache' });
        if (!res.ok) throw new Error(path + ': HTTP ' + res.status);
        return res.json();
    }

    // Dictionaries are cached in memory and localStorage so UI is translated instantly (0ms)
    async function loadDict(code) {
        if (!code) return null;
        if (!DICT[code]) {
            const cached = restore('fcm_lang_v2_' + code);
            if (cached) {
                try {
                    DICT[code] = JSON.parse(cached);
                } catch (e) {}
            }
        }
        try {
            const data = await loadJson('lang/' + code + '.json');
            DICT[code] = data;
            store('fcm_lang_v2_' + code, JSON.stringify(data));
            return data;
        } catch (e) {
            if (DICT[code]) return DICT[code];
            console.warn('i18n: cannot load ' + code, e);
            return null;
        }
    }

    function initCachedI18n() {
        LANG = detectLang();
        ['en', LANG].forEach(code => {
            if (!code || DICT[code]) return;
            const cached = restore('fcm_lang_v2_' + code);
            if (cached) {
                try { DICT[code] = JSON.parse(cached); } catch (e) {}
            }
        });
        renderLangOptions();
        applyI18n();
    }

    function t(key, vars) {
        const table = DICT[LANG] || {};
        const base = DICT[DEFAULT_LANG] || {};
        let str = (key in table) ? table[key] : ((key in base) ? base[key] : key);
        if (vars) {
            Object.keys(vars).forEach(k => {
                str = str.split('{' + k + '}').join(vars[k]);
            });
        }
        return str;
    }

    function detectLang() {
        const saved = restore(LANG_KEY);
        if (saved && (LANGS.some(l => l.code === saved) || restore('fcm_lang_v2_' + saved))) return saved;
        const nav = (navigator.language || navigator.userLanguage || 'en').toLowerCase();
        const exact = LANGS.find(l => nav === l.code.toLowerCase());
        const base = LANGS.find(l => nav.split('-')[0] === l.code.toLowerCase());
        return (exact || base || { code: DEFAULT_LANG }).code;
    }

    function renderLangOptions() {
        const sel = document.getElementById('langSelect');
        if (!sel) return;
        sel.textContent = '';
        LANGS.forEach(l => {
            const opt = document.createElement('option');
            opt.value = l.code;
            opt.textContent = l.name;
            sel.appendChild(opt);
        });
        sel.value = LANG;
    }

    function stripLeadingEmoji(str) {
        if (!str) return '';
        return str.replace(/^(?:[\u2600-\u27BF\u2B00-\u2BFF\u21BA\u21BB\u{1F000}-\u{1FAFF}\uFE0E\uFE0F\u200D])+\s*/u, '');
    }

    function applyI18n() {
        document.querySelectorAll('[data-i18n]').forEach(el => {
            const val = t(el.getAttribute('data-i18n'));
            el.textContent = el.hasAttribute('data-strip-emoji') ? stripLeadingEmoji(val) : val;
        });
        document.querySelectorAll('[data-i18n-html]').forEach(el => {
            el.innerHTML = t(el.getAttribute('data-i18n-html'));
        });
        document.querySelectorAll('[data-i18n-ph]').forEach(el => {
            el.placeholder = t(el.getAttribute('data-i18n-ph'));
        });
        document.documentElement.lang = LANG;
        const sel = document.getElementById('langSelect');
        if (sel) sel.value = LANG;
        document.documentElement.classList.remove('i18n-pending');
    }

    async function setLang(code) {
        LANG = code;
        store(LANG_KEY, code);
        // Instant 0ms apply from memory or localStorage cache if available
        if (!DICT[code]) {
            const cached = restore('fcm_lang_v2_' + code);
            if (cached) {
                try { DICT[code] = JSON.parse(cached); } catch (e) {}
            }
        }
        if (DICT[code]) {
            applyI18n();
            updateModeUI();
            updateKeepUI();
            updateUnfoldUI();
            updateSoundFixUI();
            updateChannelSyncUI();
            if (currentGmsParity) updateGmsParityUI(currentGmsParity);
            if (romState) renderRomStatus();
            if (installedApps.length) filterApps();
            renderNotif();
            if (lastDiagData) renderDiagnostics(lastDiagData);
        }
        await loadDict(code);
        applyI18n();
        updateModeUI();
        updateKeepUI();
        updateUnfoldUI();
        updateSoundFixUI();
        updateChannelSyncUI();
        if (currentGmsParity) updateGmsParityUI(currentGmsParity);
        if (installedApps.length) filterApps(); else if (!isLoadingApps) loadStatus();
        renderRomStatus();
        renderNotif();
        if (lastDiagData) renderDiagnostics(lastDiagData);
    }

    async function initI18n() {
        const fetchIndex = loadJson('lang/index.json').then(list => {
            if (Array.isArray(list) && list.length) {
                LANGS = list;
                store(LANGS_KEY, JSON.stringify(list));
                renderLangOptions();
            }
        }).catch(e => {
            console.warn('i18n: language index unavailable', e);
        });

        LANG = detectLang();
        renderLangOptions();

        const dictPromises = [loadDict(DEFAULT_LANG)];
        if (LANG !== DEFAULT_LANG) dictPromises.push(loadDict(LANG));

        await Promise.all([fetchIndex, ...dictPromises]);
        applyI18n();
    }

    /* =========================================================================
     * Framework patch state (OTA guard)
     * ====================================================================== */
    let romState = null;

    function joinErr(prefix, detail) {
        const p = String(prefix || '').trim();
        const d = String(detail || '').trim();
        if (!d) return p;
        return p ? (p + ' ' + d) : d;
    }

    function showRomSkeleton(force) {
        if (romState && !force) {
            const badge = document.getElementById('romBadge');
            if (badge && romState.state === 'running') {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('rom.state.checking');
            }
            return;
        }
        const badge = document.getElementById('romBadge');
        if (romState && force) {
            if (badge) {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('rom.state.checking');
            }
            return;
        }
        const cur = document.getElementById('romCurrent');
        const stored = document.getElementById('romStored');
        const live = document.getElementById('romLive');
        const hint = document.getElementById('romHint');
        if (badge) {
            badge.className = 'status-pill status-stopped';
            badge.innerHTML = '<span class="skeleton skeleton-text" style="width: 55px; height: 11px;"></span>';
        }
        if (cur) cur.innerHTML = '<span class="skeleton skeleton-text" style="width: 110px;"></span>';
        if (stored) stored.innerHTML = '<span class="skeleton skeleton-text" style="width: 130px;"></span>';
        if (live) live.innerHTML = '<span class="skeleton skeleton-text" style="width: 85px;"></span>';
        if (hint) hint.innerHTML = '<span class="skeleton skeleton-text" style="width: 65%; height: 11px;"></span>';
    }

    let romStatusReqId = 0;

    async function refreshRomStatus(isManual) {
        const reqId = ++romStatusReqId;
        showRomSkeleton(!!isManual);
        const res = await execAction('repatch_status');
        if (reqId !== romStatusReqId) return;
        if (res && res.success && res.data && res.data.state) {
            romState = res.data;
            saveStateCache({ rom_state: romState });
        } else {
            romState = null;
        }
        renderRomStatus();
    }

    function renderRomStatus() {
        const badge = document.getElementById('romBadge');
        const hint = document.getElementById('romHint');
        const btn = document.getElementById('btnRepatch');
        const romActions = document.getElementById('romActions');
        const setRepatchLabel = (label) => {
            const span = btn.querySelector('span');
            if (span) span.textContent = label;
            else btn.textContent = label;
        };
        const setRepatchVisible = (visible) => {
            btn.style.display = visible ? '' : 'none';
            if (romActions) romActions.classList.toggle('single-col', !visible);
        };
        if (!badge || !hint || !btn) return;

        if (!romState) {
            badge.textContent = t('rom.state.unknown');
            badge.className = 'status-pill status-stopped';
            document.getElementById('romCurrent').textContent = '—';
            document.getElementById('romStored').textContent = '—';
            document.getElementById('romLive').textContent = '—';
            hint.innerHTML = escapeHtml(t('rom.hint.unavailable'));
            setRepatchVisible(false);
            return;
        }

        document.getElementById('romCurrent').textContent = romState.current || '—';
        document.getElementById('romStored').textContent = romState.stored || '—';
        document.getElementById('romLive').textContent =
            romState.active === 'yes' ? t('rom.live.patched') :
            romState.active === 'partial' ? t('rom.live.partial') : t('rom.live.stock');

        const knownStates = new Set(['checking', 'ok', 'pending', 'running', 'failed', 'reboot', 'inactive', 'unknown']);
        const state = knownStates.has(romState.state) ? romState.state : 'unknown';
        badge.textContent = t('rom.state.' + state);
        badge.className = 'status-pill ' + (
            state === 'ok' ? 'status-running' :
            state === 'failed' ? 'status-fail' :
            (state === 'unknown' || state === 'checking') ? 'status-stopped' : 'status-warn'
        );
        const safeLast = romState.last ? escapeHtml(romState.last) : '';
        const safeConflicts = romState.conflicts ? escapeHtml(romState.conflicts) : '';
        hint.innerHTML = t('rom.hint.' + state) + (
            state === 'failed' && safeLast ? '<br><code>' + safeLast + '</code>' : ''
        ) + (
            safeConflicts ? '<br>' + t('rom.hint.conflicts', { mods: safeConflicts }) : ''
        );

        if (state === 'reboot') {
            setRepatchVisible(true);
            btn.disabled = false;
            setRepatchLabel(t('rom.reboot'));
            btn.onclick = async () => {
                if (btn.disabled) return;
                btn.disabled = true;
                showToast(t('rom.reboot') + '…');
                const res = await execAction('reboot');
                if (!res || !res.success) {
                    btn.disabled = false;
                    showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.rebootFail')));
                }
            };
        } else {
            btn.disabled = false;
            setRepatchLabel(t('rom.repatch'));
            btn.onclick = runRepatch;
            setRepatchVisible(state === 'pending' || state === 'failed');
        }
    }

    async function runRepatch() {
        const btn = document.getElementById('btnRepatch');
        btn.disabled = true;
        showToast(t('rom.toast.started'));
        if (romState) { romState.state = 'running'; renderRomStatus(); }

        const res = await execAction('repatch_run');
        const out = (res.data && res.data.output) || res.stdout || '';
        if (out.indexOf('RESULT=OK') !== -1) {
            showToast(t('rom.toast.ok'));
        } else if (out.indexOf('RESULT=BUSY') !== -1) {
            showToast(t('rom.toast.busy'));
        } else {
            showToast(t('rom.toast.fail'));
        }
        btn.disabled = false;
        refreshRomStatus();
    }

    /* =========================================================================
     * Notification Sound Anti-Mute & Backup Controller
     * ====================================================================== */
    let soundFeatures = {
        miui_cooldown: false,
        android15_cooldown: false,
        offbody_mute: false
    };
    let soundFixHasBackup = false;
    let soundFixActive = false;

    let hasStatusData = false;

    function updateSoundFixUI(active, hasBackup, features) {
        if (active !== undefined) soundFixActive = !!active;
        if (hasBackup !== undefined) soundFixHasBackup = !!hasBackup;
        if (features) {
            soundFeatures = Object.assign(soundFeatures, features);
        }

        const swMiui = document.getElementById('switchMiuiCooldown');
        const swA15 = document.getElementById('switchA15Cooldown');
        const swOffbody = document.getElementById('switchOffbody');
        const badge = document.getElementById('soundBadge');
        const btnApply = document.getElementById('btnApplySound');
        const btnRestore = document.getElementById('btnRestoreSound');

        if (swMiui) swMiui.checked = !!soundFeatures.miui_cooldown;
        if (swA15) swA15.checked = !!soundFeatures.android15_cooldown;
        if (swOffbody) swOffbody.checked = !!soundFeatures.offbody_mute;

        const countActive = (soundFeatures.miui_cooldown ? 1 : 0) +
                            (soundFeatures.android15_cooldown ? 1 : 0) +
                            (soundFeatures.offbody_mute ? 1 : 0) +
                            (alertFixConfig.group_alert_fix ? 1 : 0) +
                            (alertFixConfig.anti_mute_update ? 1 : 0) +
                            (alertFixConfig.unthrottle_alert ? 1 : 0);

        if (badge) {
            if (!hasStatusData && active === undefined && !features) {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('sound.badge.stock');
            } else if (countActive === 6) {
                badge.className = 'status-pill status-running';
                badge.textContent = t('sound.badge.active');
            } else if (countActive > 0) {
                badge.className = 'status-pill status-running';
                badge.textContent = t('sound.badge.custom') + ` (${countActive}/6)`;
            } else {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('sound.badge.stock');
            }
        }

        if (btnApply) {
            btnApply.style.opacity = (countActive === 6) ? '0.75' : '1';
        }
        if (btnRestore) {
            btnRestore.style.display = (countActive > 0 || soundFixHasBackup) ? 'inline-flex' : 'none';
        }
    }

    async function loadSoundFixStatus() {
        try {
            const res = await execAction('get_sound_fix_status');
            if (res && res.success && res.data) {
                updateSoundFixUI(res.data.active, res.data.has_backup, res.data.features);
                if (res.data.alert_fix) {
                    updateAlertFixUI(res.data.alert_fix);
                }
                saveStateCache();
            }
        } catch (e) {
            console.warn('Failed to load sound fix status:', e);
        }
    }

    function showSwitchToast(title, isEnabled) {
        const statusText = isEnabled ? t('toast.status.enabled') : t('toast.status.disabled');
        showToast(`${title}: ${statusText}`);
    }

    let soundFeatureQueue = new Map();
    let soundFeatureSaveInProgress = false;
    let soundCardBusy = false;

    async function toggleSoundFeature(featureName, isEnabled) {
        if (soundCardBusy) {
            updateSoundFixUI();
            return;
        }
        soundFeatures[featureName] = !!isEnabled;
        soundFeatureQueue.set(featureName, !!isEnabled);
        if (soundFeatureSaveInProgress) return;

        soundFeatureSaveInProgress = true;
        try {
            while (soundFeatureQueue.size > 0) {
                const nextEntry = soundFeatureQueue.entries().next().value;
                const feat = nextEntry[0];
                const enabled = nextEntry[1];
                soundFeatureQueue.delete(feat);

                const res = await execAction('set_sound_feature', { feature: feat, enabled: enabled });
                if (res && res.success && res.data) {
                    if (soundFeatureQueue.size === 0) {
                        updateSoundFixUI(res.data.active, res.data.has_backup ?? true, res.data.features);
                        saveStateCache();
                        const soundTitles = {
                            'miui_cooldown': t('sound.feat.miui_cooldown'),
                            'android15_cooldown': t('sound.feat.android15_cooldown'),
                            'offbody_mute': t('sound.feat.offbody')
                        };
                        showSwitchToast(soundTitles[feat] || feat, enabled);
                    }
                } else {
                    soundFeatureQueue.clear();
                    showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
                    await loadSoundFixStatus();
                }
            }
        } catch (e) {
            soundFeatureQueue.clear();
            showToast(joinErr(t('alert.saveError'), e.message));
            await loadSoundFixStatus();
        } finally {
            soundFeatureSaveInProgress = false;
        }
    }

    async function applySoundFix() {
        if (soundCardBusy || soundFeatureSaveInProgress || alertFixSaveInProgress) return;
        soundCardBusy = true;
        const btn = document.getElementById('btnApplySound');
        if (btn) {
            btn.disabled = true;
            btn.style.opacity = '0.7';
            btn.innerHTML = '<span class="spinner-small" style="width: 13px; height: 13px; margin-right: 6px; border-top-color: currentColor;"></span>' + escapeHtml(stripLeadingEmoji(t('sound.btn.apply')));
        }
        await new Promise(r => setTimeout(r, 40));
        try {
            const res = await execAction('apply_sound_fix');
            if (res && res.success) {
                showToast(t('sound.toast.applied'));
                if (res.data) {
                    updateSoundFixUI(res.data.active, true, res.data.features || {
                        miui_cooldown: true,
                        android15_cooldown: true,
                        offbody_mute: true
                    });
                    updateAlertFixUI(res.data.alert_fix || {
                        group_alert_fix: true,
                        anti_mute_update: true,
                        unthrottle_alert: true
                    });
                    saveStateCache();
                } else {
                    await loadSoundFixStatus();
                }
            } else {
                showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
                await loadSoundFixStatus();
            }
        } catch (e) {
            showToast(joinErr(t('alert.saveError'), e.message));
            await loadSoundFixStatus();
        } finally {
            soundCardBusy = false;
            if (btn) {
                btn.disabled = false;
                btn.textContent = stripLeadingEmoji(t('sound.btn.apply'));
            }
            updateSoundFixUI();
        }
    }

    async function restoreSoundFix() {
        if (soundCardBusy || soundFeatureSaveInProgress || alertFixSaveInProgress) return;
        soundCardBusy = true;
        const btn = document.getElementById('btnRestoreSound');
        if (btn) {
            btn.disabled = true;
            btn.style.opacity = '0.7';
            btn.innerHTML = '<span class="spinner-small" style="width: 13px; height: 13px; margin-right: 6px; border-top-color: currentColor;"></span>' + escapeHtml(stripLeadingEmoji(t('sound.btn.restore')));
        }
        await new Promise(r => setTimeout(r, 40));
        try {
            const res = await execAction('restore_sound_fix');
            if (res && res.success) {
                showToast(t('sound.toast.restored'));
                if (res.data) {
                    updateSoundFixUI(res.data.active, res.data.has_backup ?? false, res.data.features || {
                        miui_cooldown: false,
                        android15_cooldown: false,
                        offbody_mute: false
                    });
                    updateAlertFixUI(res.data.alert_fix || {
                        group_alert_fix: false,
                        anti_mute_update: false,
                        unthrottle_alert: false
                    });
                    saveStateCache();
                } else {
                    await loadSoundFixStatus();
                }
            } else {
                showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
                await loadSoundFixStatus();
            }
        } catch (e) {
            showToast(joinErr(t('alert.saveError'), e.message));
            await loadSoundFixStatus();
        } finally {
            soundCardBusy = false;
            if (btn) {
                btn.disabled = false;
                btn.style.opacity = '1';
                btn.textContent = stripLeadingEmoji(t('sound.btn.restore'));
            }
            updateSoundFixUI();
        }
    }

    /* =========================================================================
     * Group Alert & Vibration Throttle Runtime Controls
     * ====================================================================== */
    let alertFixConfig = {
        group_alert_fix: false,
        anti_mute_update: true,
        unthrottle_alert: false
    };
    let alertFixSaveInProgress = false;
    let alertFixSavePending = false;

    function updateAlertFixUI(config) {
        if (config) {
            alertFixConfig = Object.assign(alertFixConfig, config);
        }
        const swGroup = document.getElementById('switchGroupAlertFix');
        const swAntiMute = document.getElementById('switchAntiMuteUpdate');
        const swUnthrottleAlert = document.getElementById('switchUnthrottleAlert');
        if (swGroup) swGroup.checked = !!alertFixConfig.group_alert_fix;
        if (swAntiMute) swAntiMute.checked = !!alertFixConfig.anti_mute_update;
        if (swUnthrottleAlert) swUnthrottleAlert.checked = !!alertFixConfig.unthrottle_alert;
        updateSoundFixUI();
    }

    let currentPkCtrl = 'unknown';
    let currentPkBoot = true;
    let currentV18Active = false;
    let currentGmsParity = null;

    function updateGmsParityUI(parity) {
        if (!parity) return;
        currentGmsParity = parity;
        const pkBadge = document.getElementById('badgePkGms');
        const fsiBadge = document.getElementById('badgeVoipFsi');
        const parityBadge = document.getElementById('parityBadge');

        const pkCtrl = parity.powerkeeper_gms_control;
        currentPkCtrl = pkCtrl;
        const isPkDisarmed = pkCtrl === 'false';
        const isPkNA = pkCtrl === 'global_na';
        const isPkUnknown = pkCtrl === 'unknown';

        const switchPk = document.getElementById('switchPkGms');
        const lblSwitchPk = document.getElementById('lblSwitchPkGms');

        if (switchPk) {
            if (isPkNA || isPkUnknown) {
                switchPk.checked = false;
                switchPk.disabled = true;
                if (lblSwitchPk) {
                    lblSwitchPk.style.opacity = '0.35';
                    lblSwitchPk.style.pointerEvents = 'none';
                }
            } else {
                switchPk.checked = isPkDisarmed;
                switchPk.disabled = false;
                if (lblSwitchPk) {
                    lblSwitchPk.style.opacity = '1';
                    lblSwitchPk.style.pointerEvents = 'auto';
                }
            }
        }

        const switchPkBoot = document.getElementById('switchPkGmsBoot');
        const lblSwitchPkBoot = document.getElementById('lblSwitchPkGmsBoot');
        const isBootApply = parity.boot_apply !== undefined ? !!parity.boot_apply : true;
        currentPkBoot = isBootApply;

        if (switchPkBoot) {
            if (isPkNA || isPkUnknown) {
                switchPkBoot.checked = false;
                switchPkBoot.disabled = true;
                if (lblSwitchPkBoot) {
                    lblSwitchPkBoot.style.opacity = '0.35';
                    lblSwitchPkBoot.style.pointerEvents = 'none';
                }
            } else {
                switchPkBoot.checked = isBootApply;
                switchPkBoot.disabled = false;
                if (lblSwitchPkBoot) {
                    lblSwitchPkBoot.style.opacity = '1';
                    lblSwitchPkBoot.style.pointerEvents = 'auto';
                }
            }
        }

        if (pkBadge) {
            if (isPkDisarmed) {
                pkBadge.className = 'status-pill status-running';
                pkBadge.textContent = t('parity.disarmed');
            } else if (isPkNA) {
                pkBadge.className = 'status-pill status-running';
                pkBadge.textContent = t('parity.not_applicable');
            } else if (isPkUnknown) {
                pkBadge.className = 'status-pill status-stopped';
                pkBadge.textContent = t('parity.unknown');
            } else {
                pkBadge.className = 'status-pill status-stopped';
                pkBadge.textContent = t('parity.active');
            }
        }

        const isFsiActive = parity.v18_active !== undefined ? !!parity.v18_active : !!(parity.fsi_telegram || parity.fsi_whatsapp);
        currentV18Active = isFsiActive;
        if (fsiBadge) {
            fsiBadge.className = `status-pill ${isFsiActive ? 'status-running' : 'status-stopped'}`;
            fsiBadge.textContent = isFsiActive ? t('parity.granted') : t('parity.restricted');
        }

        if (parityBadge) {
            const allParity = (isPkDisarmed || isPkNA) && isFsiActive;
            parityBadge.className = `status-pill ${allParity ? 'status-running' : 'status-stopped'}`;
            parityBadge.textContent = allParity ? t('parity.badge.active') : t('parity.badge.partial');
        }
    }

    let pkGmsSaveInProgress = false;
    let pkGmsSavePending = false;
    let pkGmsDesiredChecked = false;

    async function onTogglePkGmsSwitch(isChecked) {
        const switchPk = document.getElementById('switchPkGms');
        const lblSwitchPk = document.getElementById('lblSwitchPkGms');
        const spinPk = document.getElementById('spinPkGms');
        const badgePk = document.getElementById('badgePkGms');

        if (currentPkCtrl === 'global_na' || currentPkCtrl === 'unknown') {
            showToast(currentPkCtrl === 'global_na'
                ? (t('parity.not_applicable') || 'Not applicable on Global ROM')
                : (t('parity.toast.error') || 'PowerKeeper state is unavailable'));
            if (switchPk) switchPk.checked = false;
            return;
        }

        pkGmsDesiredChecked = !!isChecked;
        pkGmsSavePending = true;
        if (pkGmsSaveInProgress) return;
        pkGmsSaveInProgress = true;

        // Show spinner and dim badge immediately
        if (spinPk) spinPk.style.display = 'inline-block';
        if (badgePk) badgePk.style.opacity = '0.5';
        if (lblSwitchPk) lblSwitchPk.style.opacity = '0.6';

        // Force browser to paint spinner BEFORE invoking root execution
        await new Promise(r => setTimeout(r, 50));

        try {
            while (pkGmsSavePending) {
                pkGmsSavePending = false;
                const targetState = pkGmsDesiredChecked ? 'false' : 'true';
                const res = await execAction('set_pk_gms', targetState);

                if (res && res.success && res.data && res.data.powerkeeper_gms_control) {
                    currentPkCtrl = res.data.powerkeeper_gms_control;
                    if (!pkGmsSavePending) {
                        updateGmsParityUI({
                            powerkeeper_gms_control: currentPkCtrl,
                            boot_apply: currentPkBoot,
                            v18_active: currentV18Active
                        });
                        saveStateCache();
                        if (currentPkCtrl === 'false') {
                            showToast(t('parity.toast.disarmed') || 'GMS Firewall disarmed');
                        } else {
                            showToast(t('parity.toast.enabled') || 'GMS Firewall enabled');
                        }
                    }
                } else {
                    if (!pkGmsSavePending) {
                        if (switchPk) switchPk.checked = (currentPkCtrl === 'false');
                        showToast(t('parity.toast.error') || 'Failed to update firewall state');
                    }
                }
            }
        } catch (e) {
            pkGmsSavePending = false;
            if (switchPk) switchPk.checked = (currentPkCtrl === 'false');
            showToast(t('parity.toast.error') || 'Failed to update firewall state');
        } finally {
            pkGmsSaveInProgress = false;
            if (spinPk) spinPk.style.display = 'none';
            if (badgePk) badgePk.style.opacity = '1';
            if (currentGmsParity) {
                updateGmsParityUI(currentGmsParity);
            } else if (lblSwitchPk) {
                lblSwitchPk.style.opacity = (currentPkCtrl === 'global_na' || currentPkCtrl === 'unknown') ? '0.35' : '1';
            }
        }
    }

    let pkGmsBootSaveInProgress = false;
    let pkGmsBootSavePending = false;
    let pkGmsBootDesiredChecked = true;

    async function onTogglePkGmsBoot(isChecked) {
        const switchPkBoot = document.getElementById('switchPkGmsBoot');
        const lblSwitchPkBoot = document.getElementById('lblSwitchPkGmsBoot');
        const spinPkBoot = document.getElementById('spinPkGmsBoot');

        if (currentPkCtrl === 'global_na' || currentPkCtrl === 'unknown') {
            showToast(currentPkCtrl === 'global_na'
                ? (t('parity.not_applicable') || 'Not applicable on Global ROM')
                : (t('parity.toast.error') || 'PowerKeeper state is unavailable'));
            if (switchPkBoot) switchPkBoot.checked = false;
            return;
        }

        pkGmsBootDesiredChecked = !!isChecked;
        pkGmsBootSavePending = true;
        if (pkGmsBootSaveInProgress) return;
        pkGmsBootSaveInProgress = true;

        if (spinPkBoot) spinPkBoot.style.display = 'inline-block';
        if (lblSwitchPkBoot) lblSwitchPkBoot.style.opacity = '0.6';

        // Yield to render loop so spinner/opacity changes are painted before the blocking fetch
        await new Promise(r => setTimeout(r, 50));

        try {
            while (pkGmsBootSavePending) {
                pkGmsBootSavePending = false;
                const targetState = pkGmsBootDesiredChecked ? 'true' : 'false';
                const res = await execAction('set_pk_gms_boot', targetState);

                if (res && res.success && res.data && res.data.boot_apply !== undefined) {
                    currentPkBoot = !!res.data.boot_apply;
                    if (res.data.powerkeeper_gms_control && res.data.powerkeeper_gms_control !== 'unknown') {
                        currentPkCtrl = res.data.powerkeeper_gms_control;
                    }
                    if (!pkGmsBootSavePending) {
                        updateGmsParityUI({
                            powerkeeper_gms_control: currentPkCtrl,
                            boot_apply: currentPkBoot,
                            v18_active: currentV18Active
                        });
                        saveStateCache();
                        if (currentPkBoot) {
                            showToast(t('parity.toast.boot_enabled') || 'Apply on boot enabled');
                        } else {
                            showToast(t('parity.toast.boot_disabled') || 'Apply on boot disabled');
                        }
                    }
                } else {
                    if (!pkGmsBootSavePending) {
                        if (switchPkBoot) switchPkBoot.checked = currentPkBoot;
                        showToast(t('parity.toast.error') || 'Failed to update boot apply state');
                    }
                }
            }
        } catch (e) {
            pkGmsBootSavePending = false;
            if (switchPkBoot) switchPkBoot.checked = currentPkBoot;
            showToast(t('parity.toast.error') || 'Failed to update boot apply state');
        } finally {
            pkGmsBootSaveInProgress = false;
            if (spinPkBoot) spinPkBoot.style.display = 'none';
            if (currentGmsParity) {
                updateGmsParityUI(currentGmsParity);
            } else if (lblSwitchPkBoot) {
                lblSwitchPkBoot.style.opacity = (currentPkCtrl === 'global_na' || currentPkCtrl === 'unknown') ? '0.35' : '1';
            }
        }
    }

    let lastAlertFixFeature = null;
    let lastAlertFixEnabled = false;

    async function toggleAlertFix(feature, isEnabled) {
        if (soundCardBusy) {
            updateAlertFixUI();
            return;
        }
        alertFixConfig[feature] = isEnabled;
        lastAlertFixFeature = feature;
        lastAlertFixEnabled = isEnabled;
        alertFixSavePending = true;
        if (alertFixSaveInProgress) return;

        alertFixSaveInProgress = true;
        try {
            while (alertFixSavePending) {
                alertFixSavePending = false;
                const requestedConfig = Object.assign({}, alertFixConfig);
                const res = await execAction('set_alert_fix', requestedConfig);

                if (!res || !res.success) {
                    if (!alertFixSavePending) {
                        showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
                        await loadSoundFixStatus();
                    }
                    continue;
                }

                if (!alertFixSavePending) {
                    updateAlertFixUI(res.data || requestedConfig);
                    saveStateCache();
                    const alertTitles = {
                        'anti_mute_update': t('sound.feat.anti_mute_update'),
                        'group_alert_fix': t('sound.feat.group_alert'),
                        'unthrottle_alert': t('sound.feat.unthrottle_alert')
                    };
                    showSwitchToast(alertTitles[lastAlertFixFeature] || lastAlertFixFeature, lastAlertFixEnabled);
                }
            }
        } catch (e) {
            alertFixSavePending = false;
            showToast(joinErr(t('alert.saveError'), e.message));
            await loadSoundFixStatus();
        } finally {
            alertFixSaveInProgress = false;
        }
    }

    /* =========================================================================
     * Channel Permission Sync
     * ====================================================================== */
    let channelSyncConfig = {
        auto_sync_boot: true,
        sync_sound: true,
        sync_vibration: true,
        sync_lockscreen: true,
        sync_float: true
    };
    let channelSyncSaveInProgress = false;
    let channelSyncSavePending = false;

    function updateChannelSyncUI(config) {
        if (config) {
            channelSyncConfig = Object.assign(channelSyncConfig, config);
        }

        const swBoot = document.getElementById('switchSyncBoot');
        const swSound = document.getElementById('switchSyncSound');
        const swVib = document.getElementById('switchSyncVib');
        const swLock = document.getElementById('switchSyncLock');
        const swFloat = document.getElementById('switchSyncFloat');
        const badge = document.getElementById('syncBadge');

        if (swBoot) swBoot.checked = !!channelSyncConfig.auto_sync_boot;
        if (swSound) swSound.checked = !!channelSyncConfig.sync_sound;
        if (swVib) swVib.checked = !!channelSyncConfig.sync_vibration;
        if (swLock) swLock.checked = !!channelSyncConfig.sync_lockscreen;
        if (swFloat) swFloat.checked = !!channelSyncConfig.sync_float;

        if (badge) {
            if (!hasStatusData && !config) {
                badge.className = 'status-pill status-stopped';
                badge.innerHTML = '<span class="skeleton skeleton-text" style="width: 55px; height: 11px;"></span>';
            } else if (channelSyncConfig.auto_sync_boot) {
                badge.className = 'status-pill status-running';
                badge.textContent = t('sync.badge.auto');
            } else {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('sync.badge.manual');
            }
        }
    }

    let lastChannelSyncFeature = null;
    let lastChannelSyncEnabled = false;

    async function updateChannelSyncConfig(changedFeature, isEnabled) {
        if (changedFeature) {
            lastChannelSyncFeature = changedFeature;
            lastChannelSyncEnabled = !!isEnabled;
        }
        channelSyncSavePending = true;
        if (channelSyncSaveInProgress) return;

        channelSyncSaveInProgress = true;
        try {
            while (channelSyncSavePending) {
                channelSyncSavePending = false;

                const swBoot = document.getElementById('switchSyncBoot');
                const swSound = document.getElementById('switchSyncSound');
                const swVib = document.getElementById('switchSyncVib');
                const swLock = document.getElementById('switchSyncLock');
                const swFloat = document.getElementById('switchSyncFloat');
                const newConfig = {
                    auto_sync_boot: swBoot ? swBoot.checked : channelSyncConfig.auto_sync_boot,
                    sync_sound: swSound ? swSound.checked : channelSyncConfig.sync_sound,
                    sync_vibration: swVib ? swVib.checked : channelSyncConfig.sync_vibration,
                    sync_lockscreen: swLock ? swLock.checked : channelSyncConfig.sync_lockscreen,
                    sync_float: swFloat ? swFloat.checked : channelSyncConfig.sync_float
                };

                const res = await execAction('save_channel_sync_config', newConfig);
                if (!res || !res.success) {
                    channelSyncSavePending = false;
                    updateChannelSyncUI(channelSyncConfig);
                    showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
                    return;
                }

                channelSyncConfig = Object.assign(channelSyncConfig, res.data || newConfig);
                if (!channelSyncSavePending) {
                    updateChannelSyncUI(channelSyncConfig);
                    saveStateCache();
                    if (lastChannelSyncFeature) {
                        const syncTitles = {
                            'auto_sync_boot': t('sync.feat.boot'),
                            'sync_sound': t('sync.feat.sound'),
                            'sync_vibration': t('sync.feat.vibration'),
                            'sync_lockscreen': t('sync.feat.lockscreen'),
                            'sync_float': t('sync.feat.float')
                        };
                        showSwitchToast(syncTitles[lastChannelSyncFeature] || lastChannelSyncFeature, lastChannelSyncEnabled);
                    } else {
                        showToast(t('sync.toast.saved'));
                    }
                }
            }
        } catch (e) {
            channelSyncSavePending = false;
            updateChannelSyncUI(channelSyncConfig);
            showToast(joinErr(t('alert.saveError'), e.message));
        } finally {
            channelSyncSaveInProgress = false;
        }
    }

    let channelSyncRunInProgress = false;

    async function triggerChannelSync(force) {
        if (channelSyncRunInProgress) return;
        channelSyncRunInProgress = true;
        const isForce = !!force;
        const btnRun = document.getElementById('btnRunSync');
        const btnForce = document.getElementById('btnForceSync');
        const activeBtn = isForce ? btnForce : btnRun;
        if (btnRun) btnRun.disabled = true;
        if (btnForce) btnForce.disabled = true;
        if (activeBtn) {
            activeBtn.style.opacity = '0.7';
            activeBtn.innerHTML = '<span class="spinner-small" style="width: 13px; height: 13px; margin-right: 6px; border-top-color: currentColor;"></span>' + escapeHtml(t('sync.toast.started') || 'Syncing Channels…');
        }
        await new Promise(r => setTimeout(r, 40));
        try {
            const res = await execAction('run_channel_sync', { force: isForce });
            if (res && res.success) {
                const total = (res.data && res.data.total !== undefined) ? res.data.total : 0;
                const synced = (res.data && res.data.synced !== undefined) ? res.data.synced : 0;
                if (synced > 0) {
                    showToast(t('sync.toast.synced_new', { n: synced, total: total }));
                } else {
                    showToast(t('sync.toast.all_up_to_date', { total: total }));
                }
            } else {
                showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
            }
        } catch (e) {
            showToast(joinErr(t('alert.saveError'), e.message));
        } finally {
            channelSyncRunInProgress = false;
            if (btnRun) {
                btnRun.disabled = false;
                btnRun.style.opacity = '1';
                btnRun.textContent = stripLeadingEmoji(t('sync.btn.run'));
            }
            if (btnForce) {
                btnForce.disabled = false;
                btnForce.style.opacity = '1';
                btnForce.textContent = stripLeadingEmoji(t('sync.btn.force'));
            }
        }
    }

    // KernelSU / APatch / Magisk Execution Bridge
    let cbCounter = 0;
    const EXEC_ACTION_TIMEOUTS = {
        'repatch_run': 180000,
        'save_config': 60000,
        'sync_channels': 90000,
        'run_channel_sync': 90000,
        'notif_status': 90000,
        'notif_set': 90000,
        'apply_sound_fix': 90000,
        'restore_sound_fix': 90000,
        'import_profile': 90000
    };

    async function execAction(action, payload, opts) {
        const ksuObj = (window.ksu || (typeof ksu !== 'undefined' ? ksu : null));
        if (!ksuObj || typeof ksuObj.exec !== 'function') {
            return { success: false, stderr: 'KernelSU bridge not available', data: null };
        }

        const actStr = String(action || '');
        const timeoutMs = (opts && opts.timeoutMs) || EXEC_ACTION_TIMEOUTS[actStr] || 25000;

        return new Promise((resolve) => {
            const seq = cbCounter++;
            const cbName = 'fcm_cb_' + Date.now() + '_' + seq;
            const escapedAction = actStr.replace(/'/g, "'\\''");
            const jsonPayload = payload ? (typeof payload === 'string' ? payload : JSON.stringify(payload)) : '';
            const execLocator = 'E=/data/adb/modules/fcm_notification_fix/webroot/cgi-bin/exec; [ -f "$E" ] || E=/data/adb/modules_update/fcm_notification_fix/webroot/cgi-bin/exec;';
            let cmd;
            const useStdin = !!(opts && opts.useStdin) || jsonPayload.length > 4096;
            if (jsonPayload && useStdin) {
                let delim = '__XNF_EOF_' + seq + '__';
                while (jsonPayload.indexOf(delim) !== -1) {
                    delim += '_X';
                }
                cmd = `${execLocator} sh "$E" '${escapedAction}' <<'${delim}'\n${jsonPayload}\n${delim}`;
            } else if (jsonPayload) {
                const escapedPayload = jsonPayload.replace(/'/g, "'\\''");
                cmd = `${execLocator} sh "$E" '${escapedAction}' '${escapedPayload}'`;
            } else {
                cmd = `${execLocator} sh "$E" '${escapedAction}'`;
            }

            let settled = false;
            const timer = setTimeout(() => {
                if (settled) return;
                settled = true;
                delete window[cbName];
                resolve({
                    errno: 124,
                    stdout: '',
                    stderr: 'Timeout',
                    success: false,
                    data: null,
                    timedOut: true
                });
            }, timeoutMs);

            window[cbName] = function(errno, stdout, stderr) {
                if (settled) return;
                settled = true;
                clearTimeout(timer);
                delete window[cbName];
                const outStr = (stdout || '').trim();
                let data = null;
                try {
                    const start = outStr.indexOf('{');
                    const end = outStr.lastIndexOf('}');
                    if (start !== -1 && end > start) {
                        data = JSON.parse(outStr.substring(start, end + 1));
                    }
                } catch (e) {}

                resolve({
                    errno: errno ?? 0,
                    stdout: outStr,
                    stderr: (stderr || '').trim(),
                    success: (errno === 0 && data && data.status === 'ok'),
                    data: data
                });
            };

            try {
                ksuObj.exec(cmd, '{}', cbName);
            } catch (e) {
                if (settled) return;
                settled = true;
                clearTimeout(timer);
                delete window[cbName];
                resolve({ success: false, stderr: e.message, data: null });
            }
        });
    }

    // Critical App Recommendation Engine
    function isCriticalApp(pkg) {
        const p = pkg.toLowerCase();

        // 1. Banking / Finance / Crypto
        if (p.includes('bank') || p.includes('bkash') || p.includes('astha') || p.includes('citytouch') ||
            p.includes('binance') || p.includes('bitget') || p.includes('pyypl') || p.includes('wallet') ||
            p.includes('pay') || p.includes('finance') || p.includes('money') || p.includes('crypto') ||
            p.includes('revolut') || p.includes('wise') || p.includes('nagad') || p.includes('upay') ||
            p.includes('chase') || p.includes('citi') || p.includes('bofa') || p.includes('skrill')) {
            return true;
        }

        // 2. Messaging / Chat / Calling
        if (p.includes('whatsapp') || p.includes('telegram') || p.includes('orca') || p.includes('messenger') ||
            p.includes('tencent.mm') || p.includes('wechat') || p.includes('discord') || p.includes('slack') ||
            p.includes('signal') || p.includes('viber') || p.includes('naver.line') || p.includes('kakao') ||
            p.includes('linphone') || p.includes('softphone') || p.includes('chat') || p.includes('imo.android') ||
            p.includes('messaging') || p.includes('instagram')) {
            return true;
        }

        // 3. Mail
        if (p === 'com.google.android.gm' || p.includes('gmail') || p.includes('email') || p.includes('mail') ||
            p.includes('outlook') || p.includes('proton') || p.includes('spark') || p.includes('zoho')) {
            return true;
        }

        // 4. Authenticator / 2FA / Security
        if (p.includes('authenticator') || p.includes('authy') || p.includes('password') || p.includes('bitwarden') ||
            p.includes('1password') || p.includes('keepass') || p.includes('yubico')) {
            return true;
        }

        return false;
    }

    // Format package name for high readability
    const pkgFormatCache = new Map();
    function renderFormattedPkg(pkg) {
        if (pkgFormatCache.has(pkg)) return pkgFormatCache.get(pkg);
        const idx = pkg.lastIndexOf('.');
        let res;
        if (idx !== -1) {
            const prefix = escapeHtml(pkg.substring(0, idx + 1));
            const name = escapeHtml(pkg.substring(idx + 1));
            res = `<span class="app-pkg-prefix">${prefix}</span><span class="app-pkg-highlight">${name}</span>`;
        } else {
            res = `<span class="app-pkg-highlight">${escapeHtml(pkg)}</span>`;
        }
        pkgFormatCache.set(pkg, res);
        return res;
    }

    let currentMode = null;
    let savedMode = null;
    let hasLoadedStoppedStatus = false;
    let hasLoadedFsiCapable = false;
    let viewFilter = 'ALL'; // 'ALL' | 'ENABLED' | 'DISABLED' | 'ACTIVE' | 'STOPPED'
    let installedApps = [];
    let stoppedApps = new Set();
    let selectedApps = new Set();
    let savedApps = new Set();
    let fsiApps = new Set();
    let savedFsiApps = new Set();
    let fsiCapableApps = new Set();
    // Recents "clear all" keep-notifications policy (Vector 20)
    let keepMode = 'SELECTED';
    let savedKeepMode = 'SELECTED';
    let keepApps = new Set();
    let savedKeepApps = new Set();
    let keepHookActive = null;
    // Unimportant Notifications fold protection (Vector 21)
    let unfoldMode = 'OFF';
    let savedUnfoldMode = 'OFF';
    let unfoldApps = new Set();
    let savedUnfoldApps = new Set();
    let unfoldHookActive = null;
    // 15s post-C2DM wake grace window (Vector 9)
    let wakeGraceEnabled = true;
    let wakeGraceSaveInProgress = false;
    let wakeGraceSavePending = false;
    let wakeGraceDesired = true;
    let dualUsers = [];
    let lastPatchReport = null;

    function updateWakeGraceUI() {
        const sw = document.getElementById('switchWakeGrace');
        if (sw) sw.checked = !!wakeGraceEnabled;
    }

    async function onToggleWakeGrace(isChecked) {
        wakeGraceDesired = !!isChecked;
        wakeGraceSavePending = true;
        if (wakeGraceSaveInProgress) return;
        wakeGraceSaveInProgress = true;
        try {
            while (wakeGraceSavePending) {
                wakeGraceSavePending = false;
                const target = wakeGraceDesired;
                const res = await execAction('set_wake_grace', { wake_grace: target });
                if (res && res.success && res.data && res.data.wake_grace !== undefined) {
                    wakeGraceEnabled = !!res.data.wake_grace;
                    if (!wakeGraceSavePending) {
                        updateWakeGraceUI();
                        saveStateCache();
                        showSwitchToast(t('parity.feat.grace'), wakeGraceEnabled);
                    }
                } else {
                    if (!wakeGraceSavePending) {
                        updateWakeGraceUI();
                        showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
                    }
                }
            }
        } catch (e) {
            wakeGraceSavePending = false;
            updateWakeGraceUI();
            showToast(joinErr(t('alert.saveError'), e.message));
        } finally {
            wakeGraceSaveInProgress = false;
        }
    }

    function setsDiffer(a, b) {
        if (a.size !== b.size) return true;
        for (const v of a) {
            if (!b.has(v)) return true;
        }
        return false;
    }

    function checkDraftChanges() {
        let isDirty = false;
        if (currentMode !== savedMode) {
            isDirty = true;
        } else if (selectedApps.size !== savedApps.size) {
            isDirty = true;
        } else {
            for (const app of selectedApps) {
                if (!savedApps.has(app)) {
                    isDirty = true;
                    break;
                }
            }
        }

        // Check FSI changes
        if (!isDirty) {
            if (fsiApps.size !== savedFsiApps.size) {
                isDirty = true;
            } else {
                for (const app of fsiApps) {
                    if (!savedFsiApps.has(app)) {
                        isDirty = true;
                        break;
                    }
                }
            }
        }

        if (!isDirty && (keepMode !== savedKeepMode || setsDiffer(keepApps, savedKeepApps))) {
            isDirty = true;
        }

        if (!isDirty && (unfoldMode !== savedUnfoldMode || setsDiffer(unfoldApps, savedUnfoldApps))) {
            isDirty = true;
        }

        const saveBar = document.getElementById('saveBar');
        if (saveBar) {
            if (isDirty) {
                saveBar.classList.add('visible');
            } else {
                saveBar.classList.remove('visible');
            }
        }
        return isDirty;
    }

    function discardDraftChanges() {
        currentMode = savedMode || 'ALL';
        selectedApps = new Set(savedApps);
        fsiApps = new Set(savedFsiApps);
        keepMode = savedKeepMode;
        keepApps = new Set(savedKeepApps);
        unfoldMode = savedUnfoldMode;
        unfoldApps = new Set(savedUnfoldApps);
        updateModeUI();
        updateKeepUI();
        updateUnfoldUI();
        filterApps();
        document.querySelectorAll('#appList .slider').forEach(slider => {
            slider.className = 'slider ' + (currentMode === 'BLACKLIST' ? 'rose' : (currentMode === 'WHITELIST' ? 'cyan' : ''));
        });
        checkDraftChanges();
        showToast(t('save.discarded'));
    }

    // Persistent State Cache (Instant 0ms UI Hydration)
    const CACHE_KEY = 'fcm_ui_cache_v2';
    const CACHE_MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000;

    function saveStateCache(extra) {
        try {
            const state = {
                mode: savedMode,
                packages: Array.from(savedApps),
                fsi_packages: Array.from(savedFsiApps),
                fsi_capable: Array.from(fsiCapableApps),
                keep_mode: savedKeepMode,
                keep_packages: Array.from(savedKeepApps),
                keep_hook_active: keepHookActive,
                unfold_mode: savedUnfoldMode,
                unfold_packages: Array.from(savedUnfoldApps),
                unfold_hook_active: unfoldHookActive,
                wake_grace: wakeGraceEnabled,
                installed: installedApps,
                stopped: Array.from(stoppedApps),
                sound_active: soundFixActive,
                sound_backup: soundFixHasBackup,
                features: soundFeatures,
                channel_sync: channelSyncConfig,
                alert_fix: alertFixConfig,
                rom_state: romState,
                gms_parity: currentGmsParity,
                ts: Date.now()
            };
            if (extra) Object.assign(state, extra);
            store(CACHE_KEY, JSON.stringify(state));
        } catch (e) {}
    }

    function hydrateFromCache() {
        try {
            const raw = restore(CACHE_KEY);
            if (!raw) return;
            const cache = JSON.parse(raw);
            if (cache.ts && (Date.now() - Number(cache.ts)) > CACHE_MAX_AGE_MS) {
                return;
            }
            if (cache.mode) {
                savedMode = cache.mode;
                currentMode = cache.mode;
            }
            if (Array.isArray(cache.packages)) {
                savedApps = new Set(cache.packages);
                selectedApps = new Set(cache.packages);
            }
            if (Array.isArray(cache.fsi_packages)) {
                savedFsiApps = new Set(cache.fsi_packages);
                fsiApps = new Set(cache.fsi_packages);
            }
            if (cache.keep_mode) {
                savedKeepMode = cache.keep_mode;
                keepMode = cache.keep_mode;
            }
            if (Array.isArray(cache.keep_packages)) {
                savedKeepApps = new Set(cache.keep_packages);
                keepApps = new Set(cache.keep_packages);
            }
            if (cache.keep_hook_active !== undefined) {
                keepHookActive = cache.keep_hook_active;
            }
            if (cache.unfold_mode) {
                savedUnfoldMode = cache.unfold_mode;
                unfoldMode = cache.unfold_mode;
            }
            if (Array.isArray(cache.unfold_packages)) {
                savedUnfoldApps = new Set(cache.unfold_packages);
                unfoldApps = new Set(cache.unfold_packages);
            }
            if (cache.unfold_hook_active !== undefined) {
                unfoldHookActive = cache.unfold_hook_active;
            }
            if (cache.wake_grace !== undefined) {
                wakeGraceEnabled = !!cache.wake_grace;
            }
            if (Array.isArray(cache.fsi_capable) && cache.fsi_capable.length) {
                fsiCapableApps = new Set(cache.fsi_capable);
                hasLoadedFsiCapable = true;
            }
            if (Array.isArray(cache.installed) && cache.installed.length) {
                installedApps = cache.installed;
                isLoadingApps = false;
            }
            if (Array.isArray(cache.stopped) && cache.stopped.length) {
                stoppedApps = new Set(cache.stopped);
                hasLoadedStoppedStatus = true;
            }
            if (cache.features) {
                soundFeatures = Object.assign(soundFeatures, cache.features);
            }
            if (cache.sound_backup !== undefined) {
                soundFixHasBackup = !!cache.sound_backup;
            }
            if (cache.sound_active !== undefined) {
                soundFixActive = !!cache.sound_active;
            }
            if (cache.channel_sync) {
                channelSyncConfig = Object.assign(channelSyncConfig, cache.channel_sync);
            }
            if (cache.alert_fix) {
                alertFixConfig = Object.assign(alertFixConfig, cache.alert_fix);
            }
            if (cache.rom_state) {
                romState = cache.rom_state;
            }
            if (cache.gms_parity) {
                currentGmsParity = cache.gms_parity;
                updateGmsParityUI(cache.gms_parity);
            }

            hasStatusData = true;
            updateModeUI();
            updateKeepUI();
            updateUnfoldUI();
            updateWakeGraceUI();
            updateSoundFixUI(soundFixActive, soundFixHasBackup, soundFeatures);
            updateChannelSyncUI(channelSyncConfig);
            updateAlertFixUI(alertFixConfig);
            if (romState) renderRomStatus();
            if (installedApps.length) filterApps();
            checkDraftChanges();
        } catch (e) {
            console.warn('Failed to hydrate state from cache:', e);
        }
    }

    // Lazy Rendering & Virtualization State
    let isLoadingApps = true;
    let filteredApps = [];
    let renderedCount = 0;
    const CHUNK_SIZE = 35;
    let searchDebounceTimer = null;
    let sentinelObserver = null;

    let statusReqId = 0;

    async function loadStatus() {
        const reqId = ++statusReqId;
        try {
            const res = await execAction('load_status');
            if (reqId !== statusReqId) return;
            if (!res.success || !res.data) {
                throw new Error(res.stderr || (res.data && res.data.message) || 'Status fetch failed');
            }

            const data = res.data;
            hasStatusData = true;
            // Preserve unsaved user edits if user interacted with cached UI before live status arrived
            const hadDirtyDraft = (savedMode !== null) && checkDraftChanges();

            savedMode = (data.mode || 'ALL').toUpperCase();
            savedApps = new Set(data.packages || []);
            if (!hadDirtyDraft) {
                currentMode = savedMode;
                selectedApps = new Set(savedApps);
            }
            installedApps = (data.installed || []).sort();
            isLoadingApps = false;

            updateModeUI();
            if (data.sound_active !== undefined) {
                soundFixActive = !!data.sound_active;
                updateSoundFixUI(data.sound_active, data.sound_backup, data.features);
            }
            if (data.channel_sync) {
                updateChannelSyncUI(data.channel_sync);
            }
            if (data.alert_fix) {
                updateAlertFixUI(data.alert_fix);
            }
            if (data.gms_parity) {
                updateGmsParityUI(data.gms_parity);
            }
            if (Array.isArray(data.fsi_packages)) {
                savedFsiApps = new Set(data.fsi_packages);
                if (!hadDirtyDraft) {
                    fsiApps = new Set(data.fsi_packages);
                }
                for (const pkg of fsiApps) {
                    fsiCapableApps.add(pkg);
                }
            }
            if (data.keep_mode) {
                savedKeepMode = String(data.keep_mode).toUpperCase();
                if (!hadDirtyDraft) {
                    keepMode = savedKeepMode;
                }
            }
            if (Array.isArray(data.keep_packages)) {
                savedKeepApps = new Set(data.keep_packages);
                if (!hadDirtyDraft) {
                    keepApps = new Set(data.keep_packages);
                }
            }
            if (data.v20_active !== undefined) {
                keepHookActive = !!data.v20_active;
            }
            if (data.unfold_mode) {
                savedUnfoldMode = String(data.unfold_mode).toUpperCase();
                if (!hadDirtyDraft) {
                    unfoldMode = savedUnfoldMode;
                }
            }
            if (Array.isArray(data.unfold_packages)) {
                savedUnfoldApps = new Set(data.unfold_packages);
                if (!hadDirtyDraft) {
                    unfoldApps = new Set(data.unfold_packages);
                }
            }
            if (data.v21_active !== undefined) {
                unfoldHookActive = !!data.v21_active;
            }
            if (data.wake_grace !== undefined) {
                wakeGraceEnabled = !!data.wake_grace;
            }
            if (Array.isArray(data.dual_users)) {
                dualUsers = data.dual_users;
            }
            if (data.patch_report !== undefined) {
                lastPatchReport = data.patch_report;
            }
            updateKeepUI();
            updateUnfoldUI();
            updateWakeGraceUI();
            filterApps();
            checkDraftChanges();
            saveStateCache();

            // Background fetch for stopped state
            loadStoppedStatusAsync();
        } catch (e) {
            console.error('Failed to load status:', e);
            isLoadingApps = false;
            hasStatusData = false;
            ['modeBadge', 'keepBadge', 'unfoldBadge', 'soundBadge', 'syncBadge', 'parityBadge', 'badgePkGms', 'badgeVoipFsi'].forEach(id => {
                const el = document.getElementById(id);
                if (el && el.classList.contains('status-running')) {
                    el.className = 'status-pill status-stopped';
                    el.textContent = t('parity.unknown');
                }
            });
            showToast(joinErr(t('bridge.fail'), e.message));
            if (!installedApps.length) {
                document.getElementById('appList').innerHTML = 
                    `<div style="text-align: center; color: var(--accent-rose-text); padding: 16px; font-size: 0.75rem;">${escapeHtml(t('bridge.fail'))}<br><small>${escapeHtml(e.message)}</small></div>`;
            }
        }
    }

    async function loadStoppedStatusAsync() {
        try {
            const res = await execAction('stopped');
            if (res && res.success && res.data) {
                if (Array.isArray(res.data.stopped)) {
                    stoppedApps = new Set(res.data.stopped);
                    hasLoadedStoppedStatus = true;
                }
                if (Array.isArray(res.data.fsi_capable)) {
                    fsiCapableApps = new Set(res.data.fsi_capable);
                    for (const pkg of fsiApps) {
                        fsiCapableApps.add(pkg);
                    }
                    hasLoadedFsiCapable = true;
                }
                updateCounts();
                if (viewFilter === 'ACTIVE' || viewFilter === 'STOPPED' || viewFilter === 'FSI') {
                    filterApps();
                } else {
                    updateStoppedBadgesInDOM();
                    updateFsiButtonsInDOM();
                }
                saveStateCache();
            } else {
                // Keep hasLoadedStoppedStatus unchanged (never paint unverified apps green ACTIVE on failure/timeout)
                const elActive = document.getElementById('countActive');
                const elStopped = document.getElementById('countStopped');
                if (!hasLoadedStoppedStatus) {
                    if (elActive) elActive.textContent = '—';
                    if (elStopped) elStopped.textContent = '—';
                }
            }
        } catch (e) {
            console.warn('Background stopped state fetch skipped:', e);
            if (!hasLoadedStoppedStatus) {
                const elActive = document.getElementById('countActive');
                const elStopped = document.getElementById('countStopped');
                if (elActive) elActive.textContent = '—';
                if (elStopped) elStopped.textContent = '—';
            }
        }
    }


    function updateStoppedBadgesInDOM() {
        document.querySelectorAll('[data-badge-pkg]').forEach(badge => {
            const pkg = badge.getAttribute('data-badge-pkg');
            const isStopped = stoppedApps.has(pkg);
            badge.className = `status-pill ${isStopped ? 'status-stopped' : 'status-running'}`;
            badge.textContent = isStopped ? t('pill.stopped') : t('pill.active');
        });
    }

    function updateFsiButtonsInDOM() {
        document.querySelectorAll('.app-item').forEach(item => {
            const pkg = item.getAttribute('data-pkg');
            if (!pkg) return;
            const actions = item.querySelector('.app-actions');
            if (!actions) return;
            let btn = actions.querySelector(`.fsi-btn[data-fsi-pkg="${CSS.escape(pkg)}"]`);
            const canFsi = fsiCapableApps.has(pkg) || fsiApps.has(pkg);
            if (canFsi) {
                const isFsi = fsiApps.has(pkg);
                if (!btn) {
                    const switchEl = actions.querySelector('.switch');
                    const fsiTitle = escapeHtml(fsiTitleFor(isFsi));
                    const safePkg = escapeHtml(pkg);
                    const tmp = document.createElement('div');
                    tmp.innerHTML = `<button class="fsi-btn ${isFsi ? 'fsi-active' : ''}" type="button" data-fsi-pkg="${safePkg}" title="${fsiTitle}"><svg viewBox="0 0 24 24" fill="currentColor"><path d="M17 1.01L7 1c-1.1 0-2 .9-2 2v18c0 1.1.9 2 2 2h10c1.1 0 2-.9 2-2V3c0-1.1-.9-1.99-2-1.99zM17 19H7V5h10v14z"/></svg></button>`;
                    if (switchEl) {
                        actions.insertBefore(tmp.firstElementChild, switchEl);
                    } else {
                        actions.appendChild(tmp.firstElementChild);
                    }
                } else {
                    btn.classList.toggle('fsi-active', isFsi);
                    btn.title = fsiTitleFor(isFsi);
                }
            } else if (btn) {
                btn.remove();
            }
        });
    }

    function setMode(mode) {
        currentMode = mode;
        updateModeUI();
        // Update slider colors dynamically for package list switches only
        document.querySelectorAll('#appList .slider').forEach(slider => {
            slider.className = 'slider ' + (currentMode === 'BLACKLIST' ? 'rose' : (currentMode === 'WHITELIST' ? 'cyan' : ''));
        });
        checkDraftChanges();
    }

    function setViewFilter(filter) {
        viewFilter = filter;
        document.querySelectorAll('.filter-tab').forEach(el => el.classList.remove('active', 'enabled', 'disabled', 'active-app', 'stopped-app', 'kept-app', 'fsi-app'));
        
        const tabEl = document.getElementById(
            filter === 'ALL' ? 'tabFilterAll' :
            filter === 'ENABLED' ? 'tabFilterEnabled' :
            filter === 'DISABLED' ? 'tabFilterDisabled' :
            filter === 'ACTIVE' ? 'tabFilterActive' :
            filter === 'STOPPED' ? 'tabFilterStopped' :
            filter === 'KEPT' ? 'tabFilterKept' :
            filter === 'FSI' ? 'tabFilterFsi' : 'tabFilterAll'
        );
        if (tabEl) {
            tabEl.classList.add('active');
            if (filter === 'ENABLED') tabEl.classList.add('enabled');
            if (filter === 'DISABLED') tabEl.classList.add('disabled');
            if (filter === 'ACTIVE') tabEl.classList.add('active-app');
            if (filter === 'STOPPED') tabEl.classList.add('stopped-app');
            if (filter === 'KEPT') tabEl.classList.add('kept-app');
            if (filter === 'FSI') tabEl.classList.add('fsi-app');
        }
        filterApps();
    }

    function updateModeUI() {
        if (!currentMode) return;
        const btnAll = document.getElementById('btnModeAll');
        const btnWhite = document.getElementById('btnModeWhitelist');
        const btnBlack = document.getElementById('btnModeBlacklist');
        const badge = document.getElementById('modeBadge');
        const desc = document.getElementById('modeDescription');
        const listTitle = document.getElementById('listTitle');

        btnAll.className = 'mode-btn' + (currentMode === 'ALL' ? ' active' : '');
        btnWhite.className = 'mode-btn' + (currentMode === 'WHITELIST' ? ' active whitelist' : '');
        btnBlack.className = 'mode-btn' + (currentMode === 'BLACKLIST' ? ' active blacklist' : '');

        if (currentMode === 'ALL') {
            badge.textContent = t('badge.all');
            badge.className = 'status-pill status-running';
            badge.style.background = '';
            badge.style.color = '';
            desc.innerHTML = t('mode.desc.all');
            listTitle.textContent = t('list.title.all');
        } else if (currentMode === 'WHITELIST') {
            badge.textContent = t('badge.whitelist');
            badge.className = 'status-pill status-whitelist';
            badge.style.background = '';
            badge.style.color = '';
            desc.innerHTML = t('mode.desc.whitelist');
            listTitle.textContent = t('list.title.whitelist');
        } else if (currentMode === 'BLACKLIST') {
            badge.textContent = t('badge.blacklist');
            badge.className = 'status-pill status-blacklist';
            badge.style.background = '';
            badge.style.color = '';
            desc.innerHTML = t('mode.desc.blacklist');
            listTitle.textContent = t('list.title.blacklist');
        }

        updateCounts();
    }

    function updateCounts() {
        const total = installedApps.length;
        let enabled = 0;
        let stoppedCount = 0;
        let activeCount = 0;
        let keptCount = 0;
        let fsiCount = 0;

        installedApps.forEach(pkg => {
            if (selectedApps.has(pkg)) enabled++;
            if (stoppedApps.has(pkg)) stoppedCount++;
            else activeCount++;
            if (keepApps.has(pkg)) keptCount++;
            if (fsiApps.has(pkg)) fsiCount++;
        });
        const disabled = Math.max(0, total - enabled);

        document.getElementById('countAll').textContent = total;
        document.getElementById('countEnabled').textContent = enabled;
        document.getElementById('countDisabled').textContent = disabled;
        if (hasLoadedStoppedStatus) {
            document.getElementById('countActive').textContent = activeCount;
            document.getElementById('countStopped').textContent = stoppedCount;
        } else {
            document.getElementById('countActive').innerHTML = '<span class="skeleton skeleton-text" style="width: 14px; height: 10px;"></span>';
            document.getElementById('countStopped').innerHTML = '<span class="skeleton skeleton-text" style="width: 14px; height: 10px;"></span>';
        }
        const elKept = document.getElementById('countKept');
        if (elKept) elKept.textContent = keptCount;
        const elFsi = document.getElementById('countFsi');
        if (elFsi) elFsi.textContent = fsiCount;
        document.getElementById('selectedCount').textContent = t('pill.selected', { n: enabled });
    }

    function onSearchInput() {
        if (searchDebounceTimer) clearTimeout(searchDebounceTimer);
        searchDebounceTimer = setTimeout(() => {
            filterApps();
        }, 80);
    }

    function filterApps() {
        const search = (document.getElementById('searchInput').value || '').toLowerCase().trim();

        if (isLoadingApps && installedApps.length === 0) {
            return;
        }

        if (installedApps.length === 0) {
            document.getElementById('appList').innerHTML = `<div style="text-align: center; color: var(--text-muted); padding: 16px; font-size: 0.75rem;">${escapeHtml(t('list.empty'))}</div>`;
            return;
        }

        filteredApps = installedApps.filter(pkg => {
            const isChecked = selectedApps.has(pkg);
            const isStopped = stoppedApps.has(pkg);

            if (viewFilter === 'ENABLED' && !isChecked) return false;
            if (viewFilter === 'DISABLED' && isChecked) return false;
            if (viewFilter === 'ACTIVE' && isStopped) return false;
            if (viewFilter === 'STOPPED' && !isStopped) return false;
            if (viewFilter === 'KEPT' && !keepApps.has(pkg)) return false;
            if (viewFilter === 'FSI' && !fsiApps.has(pkg)) return false;

            if (search && !pkg.toLowerCase().includes(search)) {
                return false;
            }
            return true;
        });

        renderedCount = 0;
        removeSentinel();
        const listEl = document.getElementById('appList');
        listEl.innerHTML = '';

        if (filteredApps.length === 0) {
            listEl.innerHTML = `<div style="text-align: center; color: var(--text-muted); padding: 20px; font-size: 0.75rem;">${escapeHtml(t('list.noMatch'))}</div>`;
            updateCounts();
            return;
        }

        renderNextChunk();
        updateCounts();
    }

    function generateAppItemHtml(pkg, isChecked, isStopped) {
        const safePkg = escapeHtml(pkg);
        const sliderClass = currentMode === 'BLACKLIST' ? 'rose' : (currentMode === 'WHITELIST' ? 'cyan' : '');
        const badgeHtml = hasLoadedStoppedStatus
            ? `<span class="status-pill ${isStopped ? 'status-stopped' : 'status-running'}" data-badge-pkg="${safePkg}">${escapeHtml(isStopped ? t('pill.stopped') : t('pill.active'))}</span>`
            : `<span class="status-pill status-running" data-badge-pkg="${safePkg}"><span class="skeleton skeleton-text" style="width: 36px; height: 10px;"></span></span>`;

        const canFsi = fsiCapableApps.has(pkg) || fsiApps.has(pkg);
        let fsiBtnHtml = '';
        if (canFsi) {
            const isFsi = fsiApps.has(pkg);
            const fsiTitle = escapeHtml(fsiTitleFor(isFsi));
            fsiBtnHtml = `<button class="fsi-btn ${isFsi ? 'fsi-active' : ''}" type="button" data-fsi-pkg="${safePkg}" title="${fsiTitle}"><svg viewBox="0 0 24 24" fill="currentColor"><path d="M17 1.01L7 1c-1.1 0-2 .9-2 2v18c0 1.1.9 2 2 2h10c1.1 0 2-.9 2-2V3c0-1.1-.9-1.99-2-1.99zM17 19H7V5h10v14z"/></svg></button>`;
        }

        let keepBtnHtml = '';
        if (keepMode === 'SELECTED') {
            const isKeep = keepApps.has(pkg);
            const keepTitle = escapeHtml(isKeep ? t('keep.btn.active') : t('keep.btn.hint'));
            keepBtnHtml = `<button class="keep-btn ${isKeep ? 'keep-active' : ''}" type="button" data-keep-pkg="${safePkg}" title="${keepTitle}"><svg viewBox="0 0 24 24" fill="currentColor"><path d="M12 22c1.1 0 2-.9 2-2h-4a2 2 0 0 0 2 2zm6-6v-5c0-3.07-1.64-5.64-4.5-6.32V4c0-.83-.67-1.5-1.5-1.5s-1.5.67-1.5 1.5v.68C7.63 5.36 6 7.92 6 11v5l-2 2v1h16v-1l-2-2z"/></svg></button>`;
        }

        let unfoldBtnHtml = '';
        if (unfoldMode === 'SELECTED') {
            const isUnfold = unfoldApps.has(pkg);
            const unfoldTitle = escapeHtml(isUnfold ? t('unfold.btn.active') : t('unfold.btn.hint'));
            unfoldBtnHtml = `<button class="unfold-btn ${isUnfold ? 'unfold-active' : ''}" type="button" data-unfold-pkg="${safePkg}" title="${unfoldTitle}"><svg viewBox="0 0 24 24" fill="currentColor"><path d="M20 6h-8l-2-2H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2zm-8 3l4 4h-2.5v3h-3v-3H8l4-4z"/></svg></button>`;
        }

        return `
            <div class="app-item ${isChecked ? 'selected' : ''}" data-pkg="${safePkg}">
                <div class="app-main">
                    <div class="app-pkg-container" data-copy-pkg="${safePkg}">
                        <span class="app-pkg">${renderFormattedPkg(pkg)}</span>
                        <span class="copy-icon">
                            <svg viewBox="0 0 24 24" fill="currentColor"><path d="M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z"/></svg>
                        </span>
                    </div>
                    <div class="app-meta-row">${badgeHtml}</div>
                </div>
                <div class="app-actions">
                    ${keepBtnHtml}
                    ${unfoldBtnHtml}
                    ${fsiBtnHtml}
                    <label class="switch">
                        <input type="checkbox" data-toggle-pkg="${safePkg}" ${isChecked ? 'checked' : ''}>
                        <span class="slider ${sliderClass}"></span>
                    </label>
                </div>
            </div>
        `;
    }

    function renderNextChunk() {
        const listEl = document.getElementById('appList');
        if (renderedCount >= filteredApps.length) {
            removeSentinel();
            return;
        }

        const nextBatch = filteredApps.slice(renderedCount, renderedCount + CHUNK_SIZE);
        renderedCount += nextBatch.length;

        let html = '';
        nextBatch.forEach(pkg => {
            html += generateAppItemHtml(pkg, selectedApps.has(pkg), stoppedApps.has(pkg));
        });

        removeSentinel();

        const temp = document.createElement('div');
        temp.innerHTML = html;
        while (temp.firstChild) {
            listEl.appendChild(temp.firstChild);
        }

        if (renderedCount < filteredApps.length) {
            appendSentinel();
        }
    }

    function appendSentinel() {
        const listEl = document.getElementById('appList');
        const sentinel = document.createElement('div');
        sentinel.id = 'scrollSentinel';
        sentinel.style.padding = '8px';
        sentinel.style.textAlign = 'center';
        sentinel.style.color = 'var(--text-muted)';
        sentinel.style.fontSize = '0.68rem';
        sentinel.textContent = t('list.more', { a: renderedCount, b: filteredApps.length });
        listEl.appendChild(sentinel);

        if ('IntersectionObserver' in window) {
            if (!sentinelObserver) {
                sentinelObserver = new IntersectionObserver((entries) => {
                    if (entries[0] && entries[0].isIntersecting) {
                        renderNextChunk();
                    }
                }, { root: listEl, rootMargin: '100px' });
            }
            sentinelObserver.observe(sentinel);
        }
    }

    function removeSentinel() {
        const sentinel = document.getElementById('scrollSentinel');
        if (sentinel) {
            if (sentinelObserver) sentinelObserver.unobserve(sentinel);
            sentinel.remove();
        }
    }

    function handleListScroll() {
        const listEl = document.getElementById('appList');
        if (listEl.scrollTop + listEl.clientHeight >= listEl.scrollHeight - 80) {
            if (renderedCount < filteredApps.length) {
                renderNextChunk();
            }
        }
    }

    function removeFilteredItemFromDOM(pkg, el) {
        if (el) el.remove();
        const idx = filteredApps.indexOf(pkg);
        if (idx !== -1) {
            filteredApps.splice(idx, 1);
            if (idx < renderedCount) renderedCount = Math.max(0, renderedCount - 1);
        }
        const sentinel = document.getElementById('scrollSentinel');
        if (filteredApps.length === 0) {
            removeSentinel();
            const listEl = document.getElementById('appList');
            if (listEl) {
                listEl.innerHTML = `<div style="text-align: center; color: var(--text-muted); padding: 20px; font-size: 0.75rem;">${escapeHtml(t('list.noMatch'))}</div>`;
            }
        } else {
            if (sentinel) {
                sentinel.textContent = t('list.more', { a: renderedCount, b: filteredApps.length });
            }
            if (renderedCount < filteredApps.length) {
                handleListScroll();
            }
        }
    }

    function toggleApp(pkg, forceVal) {
        let val;
        if (typeof forceVal === 'boolean') {
            val = forceVal;
            if (val) selectedApps.add(pkg);
            else selectedApps.delete(pkg);
        } else {
            if (selectedApps.has(pkg)) {
                selectedApps.delete(pkg);
                val = false;
            } else {
                selectedApps.add(pkg);
                val = true;
            }
        }

        // Fast In-Place DOM Update
        const el = document.querySelector(`#appList .app-item[data-pkg="${CSS.escape(pkg)}"]`);
        if (el) {
            el.classList.toggle('selected', val);
            const chk = el.querySelector('input[type="checkbox"]');
            if (chk) chk.checked = val;

            if ((viewFilter === 'ENABLED' && !val) || (viewFilter === 'DISABLED' && val)) {
                removeFilteredItemFromDOM(pkg, el);
            }
        }

        updateCounts();
        checkDraftChanges();
    }

    // The tooltip names the permissions the toggle grants, so that switching an
    // app on is not a silent change to three per-app settings the user can also
    // see in Settings. fsi.btn.perms falls back to English when a translation
    // has not caught up.
    function fsiTitleFor(isActive) {
        return (isActive ? t('fsi.btn.active') : t('fsi.btn.hint')) + '\n' + t('fsi.btn.perms');
    }

    function toggleFsi(pkg, event) {
        if (event) event.stopPropagation();
        const wasActive = fsiApps.has(pkg);
        if (wasActive) {
            fsiApps.delete(pkg);
        } else {
            fsiApps.add(pkg);
            fsiCapableApps.add(pkg);
        }
        const isActive = !wasActive;

        // Update the button in DOM
        const el = document.querySelector(`#appList .app-item[data-pkg="${CSS.escape(pkg)}"]`);
        const btn = el ? el.querySelector(`.fsi-btn[data-fsi-pkg="${CSS.escape(pkg)}"]`) : null;
        if (btn) {
            btn.classList.toggle('fsi-active', isActive);
            btn.title = fsiTitleFor(isActive);
        }
        if (viewFilter === 'FSI' && !isActive && el) {
            removeFilteredItemFromDOM(pkg, el);
        }

        updateCounts();
        checkDraftChanges();

        // The permission list rides on the toast, not only on the tooltip: the
        // WebUI is used from the phone, where a title attribute never appears.
        showToast(t(isActive ? 'fsi.toast.enabled' : 'fsi.toast.disabled', { pkg })
                  + ' ' + t(isActive ? 'fsi.btn.perms' : 'fsi.toast.restored'));
    }

    /* === Keep notifications on recents clean (Vector 20) === */
    function setKeepMode(mode) {
        keepMode = mode;
        updateKeepUI();
        filterApps();
        checkDraftChanges();
    }

    function updateKeepUI() {
        const ids = { OFF: 'btnKeepOff', SELECTED: 'btnKeepSelected', ALL: 'btnKeepAll' };
        Object.keys(ids).forEach(m => {
            const el = document.getElementById(ids[m]);
            if (el) el.className = 'mode-btn' + (keepMode === m ? (m === 'OFF' ? ' active' : ' active keep') : '');
        });
        const desc = document.getElementById('keepDescription');
        if (desc) {
            let text = t(keepMode === 'OFF' ? 'keep.desc.off' : (keepMode === 'ALL' ? 'keep.desc.all' : 'keep.desc.selected'), { n: keepApps.size });
            if (keepHookActive === false) text += '<br><span style="color: var(--accent-rose-text);">' + escapeHtml(t('keep.inactive')) + '</span>';
            desc.innerHTML = text;
        }
        const actions = document.getElementById('keepActions');
        if (actions) actions.style.display = keepMode === 'SELECTED' ? '' : 'none';
        const badge = document.getElementById('keepBadge');
        if (badge) {
            if (!hasStatusData) {
                badge.className = 'status-pill status-stopped';
                badge.innerHTML = '<span class="skeleton skeleton-text" style="width: 55px; height: 11px;"></span>';
            } else if (keepHookActive === false) {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('keep.badge.inactive');
            } else if (keepMode === 'OFF') {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('keep.badge.off');
            } else {
                badge.className = 'status-pill status-running';
                badge.textContent = keepMode === 'ALL' ? t('keep.badge.all') : t('keep.badge.selected', { n: keepApps.size });
            }
        }
    }

    function toggleKeep(pkg, event) {
        if (event) event.stopPropagation();
        const isActive = !keepApps.has(pkg);
        if (isActive) keepApps.add(pkg); else keepApps.delete(pkg);
        const el = document.querySelector(`#appList .app-item[data-pkg="${CSS.escape(pkg)}"]`);
        const btn = el ? el.querySelector(`.keep-btn[data-keep-pkg="${CSS.escape(pkg)}"]`) : null;
        if (btn) {
            btn.classList.toggle('keep-active', isActive);
            btn.title = isActive ? t('keep.btn.active') : t('keep.btn.hint');
        }
        if (viewFilter === 'KEPT' && !isActive && el) {
            removeFilteredItemFromDOM(pkg, el);
        }
        updateKeepUI();
        updateCounts();
        checkDraftChanges();
        showToast(t(isActive ? 'keep.toast.enabled' : 'keep.toast.disabled', { pkg }));
    }

    function selectKeepRecommended() {
        let count = 0;
        installedApps.forEach(pkg => {
            if (isCriticalApp(pkg) && !keepApps.has(pkg)) {
                keepApps.add(pkg);
                count++;
            }
        });
        updateKeepUI();
        filterApps();
        checkDraftChanges();
        showToast(t('toast.recommended', { n: count }));
    }

    function clearKeep() {
        keepApps.clear();
        updateKeepUI();
        filterApps();
        checkDraftChanges();
    }

    /* === Unimportant Notifications fold protection (Vector 21) === */
    function setUnfoldMode(mode) {
        unfoldMode = mode;
        updateUnfoldUI();
        filterApps();
        checkDraftChanges();
    }

    function updateUnfoldUI() {
        const ids = { OFF: 'btnUnfoldOff', SELECTED: 'btnUnfoldSelected', ALL: 'btnUnfoldAll' };
        Object.keys(ids).forEach(m => {
            const el = document.getElementById(ids[m]);
            if (el) el.className = 'mode-btn' + (unfoldMode === m ? (m === 'OFF' ? ' active' : ' active unfold') : '');
        });
        const desc = document.getElementById('unfoldDescription');
        if (desc) {
            let text = t(unfoldMode === 'OFF' ? 'unfold.desc.off' : (unfoldMode === 'ALL' ? 'unfold.desc.all' : 'unfold.desc.selected'), { n: unfoldApps.size });
            if (unfoldHookActive === false) text += '<br><span style="color: var(--accent-rose-text);">' + escapeHtml(t('keep.inactive')) + '</span>';
            desc.innerHTML = text;
        }
        const actions = document.getElementById('unfoldActions');
        if (actions) actions.style.display = unfoldMode === 'SELECTED' ? '' : 'none';
        const badge = document.getElementById('unfoldBadge');
        if (badge) {
            if (unfoldHookActive === false) {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('keep.badge.inactive');
            } else if (unfoldMode === 'OFF') {
                badge.className = 'status-pill status-stopped';
                badge.textContent = t('keep.badge.off');
            } else {
                badge.className = 'status-pill status-running';
                badge.textContent = unfoldMode === 'ALL' ? t('keep.badge.all') : t('keep.badge.selected', { n: unfoldApps.size });
            }
        }
    }

    function toggleUnfold(pkg, event) {
        if (event) event.stopPropagation();
        const isActive = !unfoldApps.has(pkg);
        if (isActive) unfoldApps.add(pkg); else unfoldApps.delete(pkg);
        const btn = document.querySelector(`.unfold-btn[data-unfold-pkg="${CSS.escape(pkg)}"]`);
        if (btn) {
            btn.classList.toggle('unfold-active', isActive);
            btn.title = isActive ? t('unfold.btn.active') : t('unfold.btn.hint');
        }
        updateUnfoldUI();
        checkDraftChanges();
        showToast(t(isActive ? 'unfold.toast.enabled' : 'unfold.toast.disabled', { pkg }));
    }

    function selectUnfoldRecommended() {
        let count = 0;
        installedApps.forEach(pkg => {
            if (isCriticalApp(pkg) && !unfoldApps.has(pkg)) {
                unfoldApps.add(pkg);
                count++;
            }
        });
        updateUnfoldUI();
        filterApps();
        checkDraftChanges();
        showToast(t('toast.recommended', { n: count }));
    }

    function clearUnfold() {
        unfoldApps.clear();
        updateUnfoldUI();
        filterApps();
        checkDraftChanges();
    }

    /* === App notification permission (POST_NOTIFICATIONS) ===
     * Changes go to the system at once, like the switch in an app's settings;
     * they are not part of the Save Changes draft. */
    let notifOn = null;
    let notifOff = null;
    let notifBusy = false;
    // Apps listed while the picker is open: those that were off when it opened,
    // so a row stays in place after its switch is turned on.
    let notifShown = null;

    async function loadNotifStatus() {
        const res = await execAction('notif_status');
        if (res.success && res.data) {
            notifOn = new Set(res.data.on || []);
            notifOff = new Set(res.data.off || []);
        }
        renderNotif();
    }

    function renderNotif() {
        const badge = document.getElementById('notifBadge');
        const list = document.getElementById('notifList');
        const allOn = document.getElementById('btnNotifAllOn');
        const pick = document.getElementById('btnNotifPick');
        if (!badge || !list) return;
        if (!notifOn || (notifOn.size === 0 && notifOff.size === 0)) {
            badge.className = 'status-pill status-stopped';
            badge.textContent = t('notif.badge.unknown');
            if (allOn) allOn.disabled = true;
            if (pick) {
                pick.style.display = '';
                pick.textContent = t('rom.refresh');
            }
            list.style.display = 'none';
            return;
        }
        badge.className = 'status-pill ' + (notifOff.size ? 'status-stopped' : 'status-running');
        badge.textContent = notifOff.size ? t('notif.badge', { on: notifOn.size, off: notifOff.size }) : t('notif.badge.allOn');
        if (allOn) allOn.disabled = notifBusy || !notifOff.size;
        if (pick) {
            pick.style.display = (notifOff.size || notifOn.size || notifShown) ? '' : 'none';
            pick.textContent = t(notifShown ? 'notif.pick.hide' : 'notif.pick.show');
        }

        if (!notifShown) {
            list.style.display = 'none';
            return;
        }
        list.style.display = '';
        const pkgs = [...notifShown].sort();
        if (!pkgs.length) {
            list.innerHTML = `<div class="notif-empty">${escapeHtml(t('notif.empty'))}</div>`;
            return;
        }
        list.innerHTML = pkgs.map(entry => {
            const isOn = notifOn.has(entry);
            const dualMatch = /^(\d+):(.+)$/.exec(entry);
            const displayPkg = dualMatch ? dualMatch[2] : entry;
            const dualBadge = dualMatch
                ? `<span class="dual-badge">${escapeHtml(t('notif.dual'))} ${escapeHtml(dualMatch[1])}</span>`
                : '';
            const safeEntry = escapeHtml(entry);
            const safePkg = escapeHtml(displayPkg);
            return `
            <div class="app-item ${isOn ? 'selected' : ''}" data-notif-pkg="${safeEntry}">
                <div class="app-main">
                    <div class="app-pkg-container" data-copy-pkg="${safePkg}">
                        <span class="app-pkg">${dualBadge}${renderFormattedPkg(displayPkg)}</span>
                    </div>
                </div>
                <div class="app-actions">
                    <label class="switch">
                        <input type="checkbox" data-notif-toggle="${safeEntry}" ${isOn ? 'checked' : ''} ${notifBusy ? 'disabled' : ''}>
                        <span class="slider cyan"></span>
                    </label>
                </div>
            </div>`;
        }).join('');
    }

    function toggleNotifList() {
        if (!notifOn) {
            loadNotifStatus();
            return;
        }
        if (notifShown) {
            notifShown = null;
        } else {
            notifShown = notifOff.size ? new Set(notifOff) : new Set(notifOn);
        }
        renderNotif();
    }

    async function notifApply(payload) {
        if (notifBusy) return null;
        notifBusy = true;
        renderNotif();
        let res = null;
        let failedApply = false;
        try {
            res = await execAction('notif_set', payload);
            if (res && res.success && res.data) {
                if (!notifOn) notifOn = new Set();
                if (!notifOff) notifOff = new Set();
                // The reply only lists the apps it checked.
                (res.data.on || []).forEach(pkg => { notifOff.delete(pkg); notifOn.add(pkg); });
                (res.data.off || []).forEach(pkg => { notifOn.delete(pkg); notifOff.add(pkg); });
            } else {
                failedApply = true;
                showToast(t('notif.toast.failed'));
            }
        } catch (e) {
            failedApply = true;
            showToast(t('notif.toast.failed'));
        } finally {
            notifBusy = false;
            renderNotif();
        }
        if (failedApply) {
            loadNotifStatus();
        }
        return (res && res.success) ? res.data : null;
    }

    async function toggleNotif(pkg, enable) {
        const data = await notifApply({ state: enable ? 'on' : 'off', packages: [pkg] });
        if (data) {
            if (data.failed > 0) {
                showToast(t('notif.toast.failed'));
            } else {
                showToast(t(enable ? 'notif.toast.oneOn' : 'notif.toast.oneOff', { pkg }));
            }
        }
    }

    async function notifAllOn() {
        if (notifBusy) return;
        showToast(t('notif.toast.working'));
        const data = await notifApply({ state: 'on', scope: 'all' });
        if (data) {
            if (data.failed > 0 && !data.changed) {
                showToast(t('notif.toast.failed'));
            } else if (data.failed > 0) {
                showToast(t('notif.toast.allOn', { n: data.changed }) + ' (' + t('notif.toast.failed') + ': ' + data.failed + ')');
            } else {
                showToast(t('notif.toast.allOn', { n: data.changed }));
            }
        }
    }

    function copyPkg(event, pkg) {
        if (event) event.stopPropagation();
        copyText(pkg).then(() => {
            showToast(t('toast.copied', { pkg }));
        }).catch(() => {
            showToast(t('toast.pkg', { pkg }));
        });
    }

    function selectRecommended() {
        let count = 0;
        installedApps.forEach(pkg => {
            if (isCriticalApp(pkg)) {
                selectedApps.add(pkg);
                count++;
            }
        });
        filterApps();
        checkDraftChanges();
        showToast(t('toast.recommended', { n: count }));
    }

    function selectAll(val) {
        if (val) {
            installedApps.forEach(pkg => selectedApps.add(pkg));
        } else {
            selectedApps.clear();
        }
        filterApps();
        checkDraftChanges();
    }

    /* === Import & Export Preset / Full Profile System === */
    let modalMode = 'import_pkgs';

    function openImportModal() {
        modalMode = 'import_pkgs';
        const modal = document.getElementById('ioModal');
        const textarea = document.getElementById('modalTextarea');
        const title = document.getElementById('modalTitle');
        const help = document.getElementById('modalHelp');
        const clearBtn = document.getElementById('modalClearBtn');
        const applyBtn = document.getElementById('modalApplyBtn');

        title.textContent = t('modal.title.import');
        help.textContent = t('modal.help.import');
        textarea.readOnly = false;
        textarea.value = '';
        if (clearBtn) clearBtn.style.display = '';
        applyBtn.textContent = t('modal.apply');
        applyBtn.style.display = 'inline-flex';
        modal.classList.add('show');
        setTimeout(() => textarea.focus(), 100);
    }

    function exportToClipboard() {
        const pkgList = Array.from(selectedApps).join('\n');
        if (!pkgList) {
            showToast(t('toast.noExport'));
            return;
        }

        copyText(pkgList).then(() => {
            showToast(t('toast.exported', { n: selectedApps.size }));
        }).catch(() => {
            modalMode = 'export_pkgs';
            const modal = document.getElementById('ioModal');
            const textarea = document.getElementById('modalTextarea');
            const title = document.getElementById('modalTitle');
            const help = document.getElementById('modalHelp');
            const clearBtn = document.getElementById('modalClearBtn');
            const applyBtn = document.getElementById('modalApplyBtn');

            title.textContent = t('modal.title.export');
            help.textContent = t('modal.help.export');
            textarea.readOnly = true;
            textarea.value = pkgList;
            if (clearBtn) clearBtn.style.display = 'none';
            applyBtn.style.display = 'none';
            modal.classList.add('show');
            textarea.select();
        });
    }

    async function exportFullProfile() {
        const res = await execAction('export_profile');
        if (!res || !res.success || !res.data || !res.data.profile) {
            showToast(t('profile.toast.exportFail'));
            return;
        }
        const jsonStr = JSON.stringify(res.data.profile, null, 2);
        copyText(jsonStr).then(() => {
            showToast(t('profile.toast.exported'));
        }).catch(() => {
            modalMode = 'export_profile';
            const modal = document.getElementById('ioModal');
            const textarea = document.getElementById('modalTextarea');
            const title = document.getElementById('modalTitle');
            const help = document.getElementById('modalHelp');
            const clearBtn = document.getElementById('modalClearBtn');
            const applyBtn = document.getElementById('modalApplyBtn');

            title.textContent = t('profile.modal.export');
            help.textContent = t('profile.modal.exportHelp');
            textarea.readOnly = true;
            textarea.value = jsonStr;
            if (clearBtn) clearBtn.style.display = 'none';
            applyBtn.style.display = 'none';
            modal.classList.add('show');
            textarea.select();
        });
    }

    function openProfileImportModal() {
        modalMode = 'import_profile';
        const modal = document.getElementById('ioModal');
        const textarea = document.getElementById('modalTextarea');
        const title = document.getElementById('modalTitle');
        const help = document.getElementById('modalHelp');
        const clearBtn = document.getElementById('modalClearBtn');
        const applyBtn = document.getElementById('modalApplyBtn');

        title.textContent = t('profile.modal.import');
        help.textContent = t('profile.modal.importHelp');
        textarea.readOnly = false;
        textarea.value = '';
        if (clearBtn) clearBtn.style.display = '';
        applyBtn.textContent = t('profile.modal.apply');
        applyBtn.style.display = 'inline-flex';
        modal.classList.add('show');
        setTimeout(() => textarea.focus(), 100);
    }

    function applyModalAction() {
        if (modalMode === 'import_profile') {
            applyProfileImport();
        } else {
            applyImport();
        }
    }

    async function applyProfileImport() {
        const rawText = (document.getElementById('modalTextarea').value || '').trim();
        if (!rawText) {
            showToast(t('toast.noInput'));
            return;
        }
        let parsed;
        try {
            parsed = JSON.parse(rawText);
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('Invalid JSON');
        } catch (e) {
            showToast(t('profile.toast.invalid'));
            return;
        }
        const applyBtn = document.getElementById('modalApplyBtn');
        if (applyBtn) applyBtn.disabled = true;
        try {
            const res = await execAction('import_profile', parsed, { useStdin: true });
            if (res && res.success) {
                closeModal();
                showToast(t('profile.toast.imported'));
                // Reload all live settings without retaining old dirty draft
                savedMode = null;
                await loadStatus();
            } else {
                showToast(joinErr(t('alert.saveFail'), (res && res.data && res.data.message) || (res && res.stderr) || t('err.unknown')));
            }
        } catch (e) {
            showToast(joinErr(t('alert.saveError'), e.message));
        } finally {
            if (applyBtn) applyBtn.disabled = false;
        }
    }

    /* === Diagnostics, Live Telemetry, Push Tester & Log Viewer === */
    let lastDiagData = null;
    let pushTestInProgress = false;

    function openDiagnosticsModal() {
        const modal = document.getElementById('diagModal');
        if (!modal) return;
        modal.classList.add('show');
        populatePushTestSelect();
        loadDiagnostics();
    }

    function closeDiagModal(e) {
        if (!e || e.target.id === 'diagModal' || (e.target.closest && e.target.closest('.modal-close'))) {
            const modal = document.getElementById('diagModal');
            if (modal) modal.classList.remove('show');
        }
    }

    function populatePushTestSelect() {
        const sel = document.getElementById('pushTestSelect');
        if (!sel) return;
        const prev = sel.value;
        sel.textContent = '';
        const list = installedApps.length ? installedApps : [];
        if (!list.length) {
            const opt = document.createElement('option');
            opt.value = '';
            opt.textContent = t('list.empty');
            sel.appendChild(opt);
            return;
        }
        list.forEach(pkg => {
            const opt = document.createElement('option');
            opt.value = pkg;
            opt.textContent = pkg;
            sel.appendChild(opt);
        });
        if (prev && list.includes(prev)) {
            sel.value = prev;
        }
    }

    let diagReqId = 0;

    async function loadDiagnostics() {
        const reqId = ++diagReqId;
        const healthGrid = document.getElementById('diagHealthGrid');
        const logsEl = document.getElementById('diagLogs');
        if (healthGrid) {
            healthGrid.innerHTML = `<div class="diag-row"><span>${escapeHtml(t('rom.state.checking'))}</span><span class="spinner-small"></span></div>`;
        }
        if (logsEl && !lastDiagData) {
            logsEl.textContent = '…';
        }
        const res = await execAction('diagnose');
        if (reqId !== diagReqId) return;
        if (res && res.success && res.data) {
            lastDiagData = res.data;
            renderDiagnostics(res.data);
        } else {
            if (healthGrid) {
                healthGrid.innerHTML = `<div class="diag-row"><span style="color: var(--accent-rose-text);">${escapeHtml(t('rom.hint.unavailable'))}</span></div>`;
            }
        }
    }

    function diagPill(label, cls) {
        return `<span class="status-pill ${cls}">${escapeHtml(label)}</span>`;
    }

    function renderDiagnostics(data) {
        const diag = (data && data.diag) || {};
        const stats = (data && data.stats) || null;
        const report = (data && data.patch_report) || lastPatchReport || null;
        const logs = Array.isArray(data && data.logs) ? data.logs : [];

        const healthGrid = document.getElementById('diagHealthGrid');
        if (healthGrid) {
            const capFirst = (s) => {
                if (!s) return '';
                try { return s.charAt(0).toLocaleUpperCase(LANG || 'en') + s.slice(1); } catch (e) { return s.charAt(0).toUpperCase() + s.slice(1); }
            };
            const sentenceCase = (s) => {
                if (!s) return '';
                try {
                    const lower = s.toLocaleLowerCase(LANG || 'en');
                    return lower.charAt(0).toLocaleUpperCase(LANG || 'en') + lower.slice(1);
                } catch (e) {
                    return capFirst(s.toLowerCase());
                }
            };
            const formatMetamodule = (m) => {
                const map = {
                    'hybrid_mount': 'Hybrid Mount',
                    'meta-overlayfs': 'Meta OverlayFS',
                    'mountify': 'Mountify',
                    'nomount': 'NoMount'
                };
                return map[m] || m;
            };
            const formatMountMode = (mode) => {
                if (mode === 'metamodule') return t('diag.val.metamodule');
                if (mode === 'stealth') return t('diag.val.stealth');
                if (mode === 'stock') return t('diag.val.stock');
                return mode || sentenceCase(t('parity.unknown'));
            };
            const formatDoze = (val) => {
                if (val === 'whitelisted') return t('diag.val.whitelisted');
                if (val === 'not_whitelisted' || val === 'restricted') return t('diag.val.restricted');
                return sentenceCase(t('parity.unknown'));
            };
            const formatGreezer = (val) => {
                if (val === 'exempt') return t('diag.val.exempt');
                if (val === 'monitored') return t('diag.val.monitored');
                return sentenceCase(t('parity.unknown'));
            };

            const fwOk = diag.live_services === 'patched' && diag.live_miui === 'patched';
            const fwPartial = !fwOk && (diag.live_services === 'patched' || diag.live_miui === 'patched');
            const fwLabel = capFirst(fwOk ? t('rom.live.patched') : (fwPartial ? t('rom.live.partial') : t('rom.live.stock')));
            const fwCls = fwOk ? 'status-running' : (fwPartial ? 'status-warn' : 'status-fail');

            const aotLabel = diag.aot_status === 'aot'
                ? `${t('diag.val.aot')} (${diag.aot_odex_count || '0'})`
                : (diag.aot_status === 'partial'
                    ? `${t('diag.val.partial')} (${diag.aot_odex_count || '0'})`
                    : (diag.aot_status === 'jit' ? t('diag.val.jit') : sentenceCase(t('parity.unknown'))));
            const aotCls = diag.aot_status === 'aot'
                ? 'status-running'
                : (diag.aot_status === 'partial' ? 'status-warn' : (diag.aot_status === 'jit' ? 'status-fail' : 'status-stopped'));

            const mountLabel = (diag.metamodule && diag.metamodule !== 'none')
                ? `${formatMetamodule(diag.metamodule)} (${formatMountMode(diag.mount_mode || 'metamodule')})`
                : formatMountMode(diag.mount_mode || 'unknown');
            const mountCls = (diag.mount_mode === 'metamodule' || diag.mount_mode === 'stealth') ? 'status-running' : 'status-warn';

            const mcsLabel = diag.gms_mcs === 'connected' ? t('diag.val.connected')
                : (diag.gms_mcs === 'disconnected' ? t('diag.val.disconnected') : sentenceCase(t('parity.unknown')));
            const mcsCls = diag.gms_mcs === 'connected' ? 'status-running' : (diag.gms_mcs === 'disconnected' ? 'status-fail' : 'status-stopped');

            const pkLabel = sentenceCase(diag.pk_gms_control === 'false' ? t('parity.disarmed')
                : (diag.pk_gms_control === 'global_na' ? t('parity.not_applicable')
                : (diag.pk_gms_control === 'true' ? t('parity.active') : t('parity.unknown'))));
            const wallCount = (diag.gms_wall_rules !== undefined && diag.gms_wall_rules !== '' && diag.gms_wall_rules !== 'unknown')
                ? Number(diag.gms_wall_rules) : NaN;
            const pkCtrlOk = (diag.pk_gms_control === 'false' || diag.pk_gms_control === 'global_na');
            const pkCls = (pkCtrlOk && (Number.isNaN(wallCount) || wallCount === 0))
                ? 'status-running'
                : ((pkCtrlOk && wallCount > 0) ? 'status-warn' : 'status-stopped');

            const dozeOk = diag.gms_doze === 'whitelisted';
            const grzOk = diag.gms_greezer === 'exempt';
            const gmsLabel = `${formatDoze(diag.gms_doze)} / ${formatGreezer(diag.gms_greezer)}`;
            const gmsCls = (dozeOk && grzOk) ? 'status-running' : (dozeOk || grzOk ? 'status-warn' : 'status-stopped');

            const dualLabel = diag.dual_users ? diag.dual_users : t('diag.val.none');
            let rows = ''
                + `<div class="diag-row"><span>${escapeHtml(t('diag.row.framework'))}</span>${diagPill(fwLabel, fwCls)}</div>`
                + `<div class="diag-row"><span>${escapeHtml(t('diag.row.aot'))}</span>${diagPill(aotLabel, aotCls)}</div>`
                + `<div class="diag-row"><span>${escapeHtml(t('diag.row.mount'))}</span>${diagPill(mountLabel, mountCls)}</div>`
                + `<div class="diag-row"><span>${escapeHtml(t('diag.row.mcs'))}</span>${diagPill(mcsLabel, mcsCls)}</div>`
                + `<div class="diag-row"><span>${escapeHtml(t('diag.row.pk'))}</span>${diagPill(pkLabel + (diag.gms_wall_rules && diag.gms_wall_rules !== 'unknown' ? ` (wall:${diag.gms_wall_rules})` : ''), pkCls)}</div>`
                + `<div class="diag-row"><span>${escapeHtml(t('diag.row.gms'))}</span>${diagPill(gmsLabel, gmsCls)}</div>`
                + `<div class="diag-row"><span>${escapeHtml(t('diag.row.dual'))}</span>${diagPill(dualLabel, diag.dual_users ? 'status-running' : 'status-stopped')}</div>`;
            if (diag.conflicts) {
                rows += `<div class="diag-row"><span>${escapeHtml(t('diag.row.conflicts'))}</span>${diagPill(diag.conflicts, 'status-fail')}</div>`;
            }
            healthGrid.innerHTML = rows;
        }

        const vecSection = document.getElementById('diagVectorsSection');
        const vecGrid = document.getElementById('diagVectorsGrid');
        if (vecGrid && vecSection) {
            if (report && report.vectors && typeof report.vectors === 'object') {
                vecSection.style.display = '';
                vecGrid.innerHTML = Object.keys(report.vectors).map(k => {
                    const entry = report.vectors[k] || {};
                    const rawSt = String(entry.status || '').toLowerCase();
                    const isNaSkip = rawSt === 'skip' && typeof entry.note === 'string' && /^N\/A\b/i.test(entry.note.trim());
                    const st = rawSt === 'pass'
                        ? 'pass'
                        : ((rawSt === 'fail' || rawSt === 'error')
                            ? 'fail'
                            : ((rawSt === 'disabled' || isNaSkip) ? 'disabled' : 'skip'));
                    const note = entry.note ? `${k.toUpperCase()}: ${entry.note}` : `${k.toUpperCase()}: ${rawSt || 'unknown'}`;
                    const icon = st === 'pass' ? '' : (st === 'disabled' ? '–' : (st === 'fail' ? '×' : '!'));
                    return `<span class="diag-vec-pill ${st}" title="${escapeHtml(note)}" data-vec-note="${escapeHtml(note)}">${escapeHtml(k.toUpperCase())}${icon ? ' ' + icon : ''}</span>`;
                }).join('');
            } else {
                vecSection.style.display = '';
                vecGrid.innerHTML = `<span style="font-size: 0.68rem; color: var(--text-muted);">${escapeHtml(t('diag.vectors.empty'))}</span>`;
            }
        }

        const statsSection = document.getElementById('diagStatsSection');
        const statsGrid = document.getElementById('diagStatsGrid');
        if (statsGrid && statsSection) {
            if (stats && typeof stats === 'object') {
                statsSection.style.display = '';
                const items = [
                    { lbl: t('diag.stat.c2dm'), val: stats.c2dm_allowed ?? 0 },
                    { lbl: t('diag.stat.reg'), val: stats.reg_allowed ?? 0 },
                    { lbl: t('diag.stat.greeze'), val: stats.greeze_thawed ?? 0 },
                    { lbl: t('diag.stat.grace'), val: stats.wake_grace_saved ?? 0 },
                    { lbl: t('diag.stat.antimute'), val: stats.anti_mute_saved ?? 0 },
                    { lbl: t('diag.stat.keep'), val: stats.keep_notif_saved ?? 0 },
                    { lbl: t('diag.stat.unfold'), val: stats.unfold_saved ?? 0 },
                    { lbl: t('diag.stat.blocked'), val: stats.c2dm_blocked ?? 0 }
                ];
                statsGrid.innerHTML = items.map(it =>
                    `<div class="diag-stat-card"><span class="diag-stat-val">${escapeHtml(String(it.val))}</span><span class="diag-stat-lbl">${escapeHtml(it.lbl)}</span></div>`
                ).join('');
            } else {
                statsSection.style.display = '';
                statsGrid.innerHTML = `<div style="grid-column: 1 / -1; font-size: 0.68rem; color: var(--text-muted);">${escapeHtml(t('diag.stats.empty'))}</div>`;
            }
        }

        const logsEl = document.getElementById('diagLogs');
        if (logsEl) {
            logsEl.textContent = logs.length ? logs.join('\n') : t('diag.logs.empty');
            logsEl.scrollTop = logsEl.scrollHeight;
        }
    }

    async function runPushTest() {
        if (pushTestInProgress) return;
        const sel = document.getElementById('pushTestSelect');
        const btn = document.getElementById('btnRunPushTest');
        const resEl = document.getElementById('pushTestResult');
        const pkg = sel ? sel.value : '';
        if (!pkg) {
            showToast(t('toast.noInput'));
            return;
        }
        pushTestInProgress = true;
        if (btn) {
            btn.disabled = true;
            btn.style.opacity = '0.7';
        }
        if (resEl) {
            resEl.style.display = '';
            resEl.style.color = 'var(--text-sub)';
            resEl.textContent = t('diag.push.testing', { pkg });
        }
        try {
            const res = await execAction('test_push', { package: pkg });
            if (res && res.success && res.data) {
                const woke = !!res.data.woke_from_stopped;
                const ms = res.data.latency_ms ?? 0;
                if (resEl) {
                    resEl.style.color = woke ? 'var(--accent-green-text)' : 'var(--accent-amber-text)';
                    resEl.textContent = (woke
                        ? t('diag.push.woke', { ms })
                        : t('diag.push.stopped')) + (res.data.output ? '\n' + res.data.output : '');
                }
            } else {
                if (resEl) {
                    resEl.style.color = 'var(--accent-rose-text)';
                    resEl.textContent = t('diag.push.error') + ' ' + ((res && res.data && res.data.message) || (res && res.stderr) || '');
                }
            }
        } catch (e) {
            if (resEl) {
                resEl.style.color = 'var(--accent-rose-text)';
                resEl.textContent = t('diag.push.error') + ' ' + e.message;
            }
        } finally {
            pushTestInProgress = false;
            if (btn) {
                btn.disabled = false;
                btn.style.opacity = '1';
            }
        }
    }

    function copyDiagnosticReport() {
        const d = lastDiagData || {};
        const diag = d.diag || {};
        const lines = [
            '=== XNotifyFix Diagnostic Report ===',
            'Firmware: ' + ((romState && romState.current) || 'unknown') + ' (Patched: ' + ((romState && romState.stored) || 'unknown') + ')',
            'Mode: ' + (savedMode || 'ALL') + ' | Keep: ' + savedKeepMode + ' (' + savedKeepApps.size + ') | Unfold: ' + savedUnfoldMode + ' (' + savedUnfoldApps.size + ') | WakeGrace: ' + wakeGraceEnabled,
            'Framework: services=' + (diag.live_services || '?') + ', miui=' + (diag.live_miui || '?'),
            'Mount: ' + (diag.mount_mode || '?') + ' (metamodule=' + (diag.metamodule || 'none') + ', conflicts=' + (diag.conflicts || 'none') + ')',
            'AOT: ' + (diag.aot_status || '?') + ' (odex=' + (diag.aot_odex_count || '0') + ')',
            'GMS: mcs=' + (diag.gms_mcs || '?') + ', doze=' + (diag.gms_doze || '?') + ', greezer=' + (diag.gms_greezer || '?'),
            'PowerKeeper: gms_control=' + (diag.pk_gms_control || '?') + ', gms_wall_rules=' + (diag.gms_wall_rules || '?') + ', boot_apply=' + currentPkBoot,
            'Dual Users: ' + (diag.dual_users || 'none') + ' | Boot Attempts: ' + (diag.boot_attempts || '0')
        ];
        if (d.patch_report && d.patch_report.vectors) {
            const vs = Object.keys(d.patch_report.vectors).map(k => {
                const entry = d.patch_report.vectors[k] || {};
                return k + ':' + (entry.status || '?') + (entry.note ? ' (' + entry.note + ')' : '');
            }).join(', ');
            lines.push('Vectors (' + (d.patch_report.strategy || '?') + '): ' + vs);
        }
        if (d.stats) {
            lines.push('Stats: ' + JSON.stringify(d.stats));
        }
        if (Array.isArray(d.logs) && d.logs.length) {
            lines.push('--- Last Logs ---');
            lines.push(d.logs.slice(-15).join('\n'));
        }
        copyText(lines.join('\n')).then(() => {
            showToast(t('diag.toast.copied'));
        }).catch(() => {
            showToast(joinErr(t('alert.saveFail'), t('err.clipboardFail')));
        });
    }

    function closeModal(e) {
        if (!e || e.target.id === 'ioModal' || (e.target.closest && e.target.closest('.modal-close'))) {
            document.getElementById('ioModal').classList.remove('show');
        }
    }

    function clearModalText() {
        document.getElementById('modalTextarea').value = '';
        document.getElementById('modalTextarea').focus();
    }

    function applyImport() {
        const rawText = document.getElementById('modalTextarea').value;
        if (!rawText.trim()) {
            showToast(t('toast.noInput'));
            return;
        }

        const lines = Array.from(new Set(rawText.split(/[\n,; ]+/).map(s => s.trim()).filter(Boolean)));
        const installedSet = new Set(installedApps);
        let matchCount = 0;

        lines.forEach(pkg => {
            if (installedSet.has(pkg)) {
                selectedApps.add(pkg);
                matchCount++;
            }
        });

        filterApps();
        checkDraftChanges();
        closeModal();
        showToast(t('toast.imported', { n: matchCount }));
    }

    function copyText(str) {
        if (navigator.clipboard && navigator.clipboard.writeText) {
            return navigator.clipboard.writeText(str);
        }
        return new Promise((resolve, reject) => {
            const el = document.createElement('textarea');
            el.value = str;
            el.style.position = 'fixed';
            el.style.opacity = '0';
            document.body.appendChild(el);
            el.select();
            try {
                const ok = document.execCommand('copy');
                document.body.removeChild(el);
                if (ok) resolve();
                else reject(new Error('Clipboard copy failed'));
            } catch (err) {
                document.body.removeChild(el);
                reject(err);
            }
        });
    }

    let saveConfigInProgress = false;

    async function saveConfiguration() {
        if (saveConfigInProgress) return;
        saveConfigInProgress = true;
        const saveBtn = document.querySelector('#saveBar .save-btn');
        if (saveBtn) {
            saveBtn.disabled = true;
            saveBtn.style.opacity = '0.7';
        }
        try {
            const payload = {
                mode: currentMode || 'ALL',
                packages: Array.from(selectedApps),
                fsi_packages: Array.from(fsiApps),
                keep_mode: keepMode,
                keep_packages: Array.from(keepApps),
                wake_grace: wakeGraceEnabled,
                unfold_mode: unfoldMode,
                unfold_packages: Array.from(unfoldApps)
            };
            const res = await execAction('save_config', payload, { useStdin: true });
            if (res.success) {
                statusReqId++;
                savedMode = payload.mode;
                savedApps = new Set(payload.packages);
                savedFsiApps = new Set(payload.fsi_packages);
                savedKeepMode = payload.keep_mode;
                savedKeepApps = new Set(payload.keep_packages);
                savedUnfoldMode = payload.unfold_mode;
                savedUnfoldApps = new Set(payload.unfold_packages);
                checkDraftChanges();
                saveStateCache();
                showToast(t('toast.saved'));
            } else {
                showToast(joinErr(t('alert.saveFail'), (res.data && res.data.message) || res.stderr || t('err.unknown')));
            }
        } catch (e) {
            showToast(joinErr(t('alert.saveError'), e.message));
        } finally {
            saveConfigInProgress = false;
            if (saveBtn) {
                saveBtn.disabled = false;
                saveBtn.style.opacity = '1';
            }
        }
    }

    let toastTimer = null;

    function showToast(msg) {
        let shownKsu = false;
        try {
            if (window.ksu && typeof window.ksu.toast === 'function') {
                window.ksu.toast(msg);
                shownKsu = true;
            }
        } catch (e) {}

        // Only show webui floating toast if KernelSU native toast is not available
        if (!shownKsu) {
            const toast = document.getElementById('toast');
            if (toast) {
                toast.textContent = msg;
                toast.classList.add('show');
                if (toastTimer) clearTimeout(toastTimer);
                toastTimer = setTimeout(() => {
                    toast.classList.remove('show');
                    toastTimer = null;
                }, 2200);
            }
        }
    }

    // Event delegation for dynamic package lists (avoids inline JS handler injection)
    function initListDelegation() {
        const appListEl = document.getElementById('appList');
        if (appListEl) {
            appListEl.addEventListener('click', (e) => {
                if (e.target.closest('.switch')) return;
                const keepBtn = e.target.closest('.keep-btn[data-keep-pkg]');
                if (keepBtn) {
                    toggleKeep(keepBtn.getAttribute('data-keep-pkg'), e);
                    return;
                }
                const unfoldBtn = e.target.closest('.unfold-btn[data-unfold-pkg]');
                if (unfoldBtn) {
                    toggleUnfold(unfoldBtn.getAttribute('data-unfold-pkg'), e);
                    return;
                }
                const fsiBtn = e.target.closest('.fsi-btn[data-fsi-pkg]');
                if (fsiBtn) {
                    toggleFsi(fsiBtn.getAttribute('data-fsi-pkg'), e);
                    return;
                }
                const copyBox = e.target.closest('.app-pkg-container[data-copy-pkg]');
                if (copyBox) {
                    copyPkg(e, copyBox.getAttribute('data-copy-pkg'));
                }
            });
            appListEl.addEventListener('change', (e) => {
                const input = e.target.closest('input[data-toggle-pkg]');
                if (input) {
                    toggleApp(input.getAttribute('data-toggle-pkg'), input.checked);
                }
            });
        }

        const notifListEl = document.getElementById('notifList');
        if (notifListEl) {
            notifListEl.addEventListener('click', (e) => {
                if (e.target.closest('.switch')) return;
                const copyBox = e.target.closest('.app-pkg-container[data-copy-pkg]');
                if (copyBox) {
                    copyPkg(e, copyBox.getAttribute('data-copy-pkg'));
                }
            });
            notifListEl.addEventListener('change', (e) => {
                const input = e.target.closest('input[data-notif-toggle]');
                if (input) {
                    toggleNotif(input.getAttribute('data-notif-toggle'), input.checked);
                }
            });
        }

        const diagVecGrid = document.getElementById('diagVectorsGrid');
        if (diagVecGrid) {
            diagVecGrid.addEventListener('click', (e) => {
                const pill = e.target.closest('.diag-vec-pill[data-vec-note]');
                if (pill) {
                    showToast(pill.getAttribute('data-vec-note'));
                }
            });
        }
    }

    function toggleAppPanel(forceOpen) {
        const card = document.getElementById('appManagerCard');
        const body = document.getElementById('appPanelBody');
        const toggle = document.getElementById('appPanelToggle');
        if (!card || !body) return;
        const isOpen = card.classList.contains('panel-open');
        const next = (typeof forceOpen === 'boolean') ? forceOpen : !isOpen;
        card.classList.toggle('panel-open', next);
        body.style.display = next ? '' : 'none';
        if (toggle) toggle.setAttribute('aria-expanded', next ? 'true' : 'false');
        if (next) {
            requestAnimationFrame(() => {
                const sentinel = document.getElementById('scrollSentinel');
                if (sentinel && sentinelObserver) {
                    sentinelObserver.unobserve(sentinel);
                    sentinelObserver.observe(sentinel);
                }
                handleListScroll();
            });
        }
    }

    function toggleTheme() {
        try {
            const root = document.documentElement;
            const currentAttr = root.getAttribute('data-theme');
            const isDark = currentAttr === 'dark' ||
                (!currentAttr && window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
            const next = isDark ? 'light' : 'dark';
            root.setAttribute('data-theme', next);
            localStorage.setItem('xnf_ui_theme', next);
        } catch (e) {}
    }

    // 1. Bind delegated listeners & instant hydration from localStorage (0ms)
    initListDelegation();
    initCachedI18n();
    hydrateFromCache();

    // 2. Initialize dictionaries and refresh live status asynchronously
    initI18n().finally(() => {
        applyI18n();
        updateModeUI();
        updateKeepUI();
        updateUnfoldUI();
        updateWakeGraceUI();
        updateSoundFixUI();
        updateChannelSyncUI();
        if (currentGmsParity) updateGmsParityUI(currentGmsParity);
        if (romState) renderRomStatus();
        loadStatus();
        refreshRomStatus();
        loadNotifStatus();
    });
