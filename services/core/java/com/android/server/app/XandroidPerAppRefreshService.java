/*
 * Copyright (C) 2026 Xandroid Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.app;

import android.app.ActivityTaskManager;
import android.app.IActivityTaskManager;
import android.app.TaskStackListener;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.RemoteException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.wm.ActivityAssistInfo;
import com.android.server.wm.ActivityTaskManagerInternal;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Xandroid per-app refresh rate enforcement.
 *
 * <p>Configuration comes from the Extra features UI through
 * Settings.Secure {@code xandroid_per_app_refresh} ("pkg=60,pkg2=90",
 * absent/empty = nothing configured). While a configured app is
 * top-visible this service writes Settings.System
 * peak_refresh_rate/min_refresh_rate -- the same keys Advance mode
 * and GameSpace write and DisplayModeDirector votes on (peak vote is
 * [0, max(min, peak)], so a 60 Hz cap must also drop a forced-90 min
 * or it would be defeated). 60 caps the panel at 60 Hz; 90 raises
 * the peak to 90 Hz (allows up to 90, it does not force the panel to
 * stay at 90 when idle -- same semantics as the Advance peak
 * setting; a user forced-90 min is preserved for 90 Hz apps). When the
 * app leaves the foreground the exact previous min/peak values are
 * restored (rows deleted again if they were never set).
 *
 * <p>Advance Battery mode ({@code xandroid_power_mode=battery}) is a
 * global 60 Hz cap and wins over a per-app 90 Hz choice, matching
 * GameSpace's refresh cap. GameSpace's own session cap
 * ({@code xandroid_gs_refresh_cap_active}) is also respected: the
 * effective rate is the lower of the per-app rate and the cap
 * GameSpace currently has applied (published in
 * {@code xandroid_gs_refresh_cap_value} after its peak/min write,
 * on every apply including live pill switches), so a game
 * session is never raised above its mode cap by this service.
 * The cap is read from that key, not from peak_refresh_rate,
 * which this service may itself have overwritten.
 *
 * <p>The pre-apply min/peak snapshot is persisted in Settings.Secure
 * (xandroid_per_app_refresh_active/_saved_min/_saved_peak, -1 = row
 * was absent) so a system_server restart or reboot while a rate is
 * applied restores the user's values instead of leaving the panel
 * capped. If Advance mode changes while a rate is applied, the
 * snapshot is moved to that mode's values so leaving the app
 * restores the new mode, not the old one.
 *
 * <p>Zero cost when nothing is configured: no handler thread, no
 * TaskStackListener and no power-mode/GameSpace observers until the
 * map is non-empty, and they are unregistered again when the last
 * entry is removed. The only standing cost is the ContentObserver
 * on the configuration key itself -- the essential trigger that
 * learns the feature was turned on -- which fires only when that
 * key changes.
 *
 * <p>Primary user only, like the rest of the refresh infra:
 * DisplayModeDirector reads peak/min for the system user, Advance
 * mode and GameSpace write them for the primary user, so this
 * service reads/writes USER_SYSTEM throughout. A cloned app (clone
 * profile) shares its package name, so it gets the same rate.
 * Split-screen: if two configured apps are top-visible the lower
 * rate wins, since the cap is panel-global.
 */
public final class XandroidPerAppRefreshService extends SystemService {
    private static final String TAG = "XaPerAppRefresh";

    private static final String KEY_PER_APP_REFRESH = "xandroid_per_app_refresh";
    private static final String KEY_POWER_MODE = "xandroid_power_mode";
    private static final String KEY_GS_CAP_ACTIVE = "xandroid_gs_refresh_cap_active";
    private static final String KEY_GS_CAP_VALUE = "xandroid_gs_refresh_cap_value";
    // GameSpace's saved base rates (the user's own min/peak before
    // the session cap). Mirrored in GameModeUtils, which snapshots
    // this service's saved base the same way when it applies first.
    private static final String KEY_GS_SAVED_MIN = "xandroid_gs_refresh_saved_min";
    private static final String KEY_GS_SAVED_PEAK = "xandroid_gs_refresh_saved_peak";
    private static final String KEY_ACTIVE = "xandroid_per_app_refresh_active";
    private static final String KEY_SAVED_MIN = "xandroid_per_app_refresh_saved_min";
    private static final String KEY_SAVED_PEAK = "xandroid_per_app_refresh_saved_peak";

    private static final String MODE_BATTERY = "battery";
    private static final String MODE_PERFORMANCE = "performance";
    private static final String MODE_GAMING = "gaming";

    private final Context mContext;
    // Lazy: no handler thread at all while nothing is configured.
    private HandlerThread mHandlerThread;
    private volatile Handler mHandler;
    /** Rates configured or a rate applied; read by onBootPhase. */
    private volatile boolean mConfigured;
    /** Guarded by mRegistrationLock. */
    private boolean mAuxObserversRegistered;
    private final Object mRegistrationLock = new Object();
    // The crashed-process restore check runs once per process: only
    // this service writes KEY_ACTIVE, and while it holds a rate
    // mApplied tracks it, so an empty/unapplied reload after the
    // first never needs to re-read it. Touched only on the handler.
    private volatile boolean mRestoreChecked;

    // All mutable state below is touched only on the handler.
    private final Map<String, Integer> mRates = new HashMap<>();
    private boolean mListenerRegistered;
    private volatile boolean mApplied;
    private String mAppliedPackage;
    private int mAppliedRate;
    private float mSavedMin = -1f;
    private float mSavedPeak = -1f;
    private String mLastPowerMode;
    private boolean mLastGsCapActive;

    private ActivityTaskManagerInternal mAtmInternal;

    // Smoothness re-audit: onTaskStackChanged fires in bursts during
    // every app transition; evaluating each one (top-visible query +
    // settings reads, and a possible peak/min write = display mode
    // switch mid-animation) is exactly the jank this service must
    // not cause. Coalesce to one evaluate 100ms after the burst
    // settles; a refresh cap landing 100ms into the app is invisible
    // next to a mode switch during its opening animation.
    private final Runnable mEvaluateRunnable = this::evaluate;
    private final Runnable mReloadRunnable = this::reload;

    private Handler handler() {
        Handler handler = mHandler;
        if (handler == null) {
            synchronized (mRegistrationLock) {
                handler = mHandler;
                if (handler == null) {
                    mHandlerThread = new HandlerThread(TAG);
                    mHandlerThread.start();
                    handler = new Handler(mHandlerThread.getLooper());
                    mHandler = handler;
                }
            }
        }
        return handler;
    }

    private void postEvaluate() {
        Handler handler = handler();
        handler.removeCallbacks(mEvaluateRunnable);
        handler.postDelayed(mEvaluateRunnable, 100);
    }

    private void postReload() {
        Handler handler = handler();
        handler.removeCallbacks(mReloadRunnable);
        handler.postDelayed(mReloadRunnable, 50);
    }

    private final TaskStackListener mTaskStackListener = new TaskStackListener() {
        @Override
        public void onTaskStackChanged() {
            postEvaluate();
        }

        @Override
        public void onActivityPinned(String packageName, int userId, int taskId,
                int rootTaskId) {
            postEvaluate();
        }

        @Override
        public void onActivityUnpinned() {
            postEvaluate();
        }
    };

    // Standing observer on the configuration key only (the trigger
    // that learns the feature was turned on). Power-mode/GameSpace
    // changes only matter while a rate is configured, so their
    // observer is registered only then; while unconfigured they no
    // longer wake this service for a multi-read reload.
    private final ContentObserver mConfigObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            postReload();
        }
    };

    private final ContentObserver mAuxObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            // No delay: the writers now write peak/min BEFORE the
            // Secure trigger keys (AdvanceUserSettings.applyMode
            // writes peak/min before xandroid_power_mode;
            // GameModeUtils.applyRefreshCap writes peak/min before
            // cap_active/cap_value, cap value last), so an
            // immediate reload cannot be overwritten by a peak/min
            // write still in flight from those paths. This also
            // makes a live GameSpace pill switch (new cap value)
            // take effect here at once.
            postReload();
        }
    };

    public XandroidPerAppRefreshService(Context context) {
        super(context);
        mContext = context;
    }

    @Override
    public void onStart() {
        mAtmInternal = LocalServices.getService(ActivityTaskManagerInternal.class);
        if (mAtmInternal == null) {
            Slog.e(TAG, "ActivityTaskManagerInternal unavailable; "
                    + "per-app refresh disabled");
        }
        ContentResolver resolver = mContext.getContentResolver();
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(KEY_PER_APP_REFRESH),
                false /* notifyForDescendants */, mConfigObserver,
                UserHandle.USER_ALL);
        // SystemServer starts this service after SettingsProvider is
        // ready (same point as XandroidAppLockService). Decide
        // synchronously whether there is anything to do: with no
        // rates configured and no rate left applied by a previous
        // process, stay fully dormant -- no handler thread, no
        // reload, no aux observers -- until the config key changes.
        String rates = Settings.Secure.getStringForUser(resolver,
                KEY_PER_APP_REFRESH, UserHandle.USER_SYSTEM);
        Map<String, Integer> parsed = new HashMap<>();
        parseRates(rates, parsed);
        boolean leftoverApplied = Settings.Secure.getIntForUser(resolver,
                KEY_ACTIVE, 0, UserHandle.USER_SYSTEM) == 1;
        mConfigured = !parsed.isEmpty() || leftoverApplied;
        if (mConfigured) {
            handler().post(this::reload);
        } else {
            mRestoreChecked = true;
        }
    }

    @Override
    public void onBootPhase(int phase) {
        // Nothing configured: the onStart check already read the
        // config after SettingsProvider was ready, and only a config
        // key change can turn the feature on from here.
        // One phase only: AM_READY + THIRD_PARTY both fired this
        // reload (duplicate settings reads per boot).
        if (mConfigured && phase == PHASE_THIRD_PARTY_APPS_CAN_START) {
            handler().post(this::reload);
        }
    }

    private void setAuxObserversRegistered(boolean registered) {
        synchronized (mRegistrationLock) {
            if (registered == mAuxObserversRegistered) {
                return;
            }
            ContentResolver resolver = mContext.getContentResolver();
            if (registered) {
                for (String key : new String[] {KEY_POWER_MODE,
                        KEY_GS_CAP_ACTIVE, KEY_GS_CAP_VALUE}) {
                    resolver.registerContentObserver(
                            Settings.Secure.getUriFor(key),
                            false /* notifyForDescendants */, mAuxObserver,
                            UserHandle.USER_ALL);
                }
            } else {
                resolver.unregisterContentObserver(mAuxObserver);
            }
            mAuxObserversRegistered = registered;
        }
    }

    // ---- Configuration ----------------------------------------------

    private void reload() {
        if (mAtmInternal == null) {
            mAtmInternal = LocalServices.getService(
                    ActivityTaskManagerInternal.class);
        }
        ContentResolver resolver = mContext.getContentResolver();

        mRates.clear();
        parseRates(Settings.Secure.getStringForUser(resolver,
                KEY_PER_APP_REFRESH, UserHandle.USER_SYSTEM), mRates);
        mConfigured = !mRates.isEmpty() || mApplied;

        // A previous process applied a rate and died before
        // restoring it: put the user's values back before anything
        // else, then evaluate normally below. Once per process (see
        // mRestoreChecked).
        if (!mApplied && !mRestoreChecked) {
            mRestoreChecked = true;
            if (Settings.Secure.getIntForUser(resolver, KEY_ACTIVE, 0,
                    UserHandle.USER_SYSTEM) == 1) {
                if (gsCapValue(resolver) > 0f) {
                    // A game session cap is live and GameSpace's
                    // saved snapshot is the same base rates: writing
                    // our saved peak back here would raise the panel
                    // over the session cap (60Hz default) with no
                    // trigger left to re-apply it. Session end
                    // restores the base; just drop our stale claim.
                    Slog.i(TAG, "leftover per-app rate under live "
                            + "GameSpace cap; session restore owns base");
                } else {
                    restoreRate(resolver, Settings.System.MIN_REFRESH_RATE,
                            Settings.Secure.getFloatForUser(resolver, KEY_SAVED_MIN,
                                    -1f, UserHandle.USER_SYSTEM));
                    restoreRate(resolver, Settings.System.PEAK_REFRESH_RATE,
                            Settings.Secure.getFloatForUser(resolver, KEY_SAVED_PEAK,
                                    -1f, UserHandle.USER_SYSTEM));
                    Slog.i(TAG, "restored refresh rate left applied by previous process");
                }
                Settings.Secure.putIntForUser(resolver, KEY_ACTIVE, 0,
                        UserHandle.USER_SYSTEM);
            }
        }

        if (mRates.isEmpty() && !mApplied) {
            // Feature off: no power-mode read, no listener, no aux
            // observers. (mLastPowerMode is refreshed by the first
            // configured reload, before any rate can be applied.)
            setAuxObserversRegistered(false);
            unregisterListener();
            return;
        }
        setAuxObserversRegistered(true);

        String powerMode = Settings.Secure.getStringForUser(resolver,
                KEY_POWER_MODE, UserHandle.USER_SYSTEM);
        if (mApplied && powerMode != null && !powerMode.equals(mLastPowerMode)) {
            // Mode changed under an applied per-app rate: Advance
            // already wrote the new mode's peak/min. Move the
            // snapshot to the new mode's values so leaving the app
            // restores the new mode instead of undoing it.
            if (MODE_BATTERY.equals(powerMode)) {
                mSavedPeak = 60f;
                mSavedMin = 0f;
            } else if (MODE_PERFORMANCE.equals(powerMode)
                    || MODE_GAMING.equals(powerMode)) {
                // Advance Performance/Gaming write peak=90/min=0
                // (only Battery locks a rate); the old min=90
                // snapshot pinned the panel at 90Hz forever after
                // leaving the app.
                mSavedPeak = 90f;
                mSavedMin = 0f;
            } else {
                mSavedPeak = 90f;
                mSavedMin = 0f;
            }
            persistSnapshot(resolver);
        }
        mLastPowerMode = powerMode;

        // GameSpace cap just cleared while a per-app rate is
        // applied: GameSpace restored its saved base peak/min
        // (written before the cap-value trigger that woke us).
        // Adopt them as the snapshot exactly, including -1 for a
        // row that was never set: the old adopt-only-if-higher
        // rule left a snapshot taken under the session cap
        // (peak=60, the default session peak now) to be restored
        // on leaving the app, capping the panel at 60Hz with no
        // session running, and kept an explicit 90 where the user
        // had no peak row at all. GameSpace snapshots this
        // service's saved base when it applies over a live per-app
        // rate, so what it restored here is the base either way.
        boolean gsCapActive = Settings.Secure.getIntForUser(resolver,
                KEY_GS_CAP_ACTIVE, 0, UserHandle.USER_SYSTEM) == 1;
        if (mApplied && mLastGsCapActive && !gsCapActive) {
            mSavedPeak = Settings.System.getFloatForUser(resolver,
                    Settings.System.PEAK_REFRESH_RATE, -1f,
                    UserHandle.USER_SYSTEM);
            mSavedMin = Settings.System.getFloatForUser(resolver,
                    Settings.System.MIN_REFRESH_RATE, -1f,
                    UserHandle.USER_SYSTEM);
            persistSnapshot(resolver);
            Slog.i(TAG, "adopted GameSpace-restored peak "
                    + mSavedPeak + "Hz min " + mSavedMin
                    + "Hz as per-app snapshot");
        }
        mLastGsCapActive = gsCapActive;

        if (mRates.isEmpty()) {
            unregisterListener();
            restoreIfApplied();
            mConfigured = false;
            setAuxObserversRegistered(false);
            return;
        }
        registerListener();
        evaluate();
    }

    private static void parseRates(String value, Map<String, Integer> out) {
        if (value == null || value.isEmpty()) {
            return;
        }
        for (String part : value.split(",")) {
            int eq = part.lastIndexOf('=');
            if (eq <= 0 || eq == part.length() - 1) {
                continue;
            }
            String pkg = part.substring(0, eq).trim();
            int rate;
            try {
                rate = Integer.parseInt(part.substring(eq + 1).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            if (!pkg.isEmpty() && (rate == 60 || rate == 90)) {
                out.put(pkg, rate);
            }
        }
    }

    private void registerListener() {
        if (mListenerRegistered) {
            return;
        }
        try {
            IActivityTaskManager atm = ActivityTaskManager.getService();
            if (atm != null) {
                atm.registerTaskStackListener(mTaskStackListener);
                mListenerRegistered = true;
            }
        } catch (RemoteException e) {
            Slog.e(TAG, "Could not register task stack listener", e);
        }
    }

    private void unregisterListener() {
        if (!mListenerRegistered) {
            return;
        }
        try {
            IActivityTaskManager atm = ActivityTaskManager.getService();
            if (atm != null) {
                atm.unregisterTaskStackListener(mTaskStackListener);
            }
        } catch (RemoteException e) {
            Slog.e(TAG, "Could not unregister task stack listener", e);
        }
        mListenerRegistered = false;
    }

    // ---- Enforcement --------------------------------------------------

    private void evaluate() {
        if (mRates.isEmpty() || mAtmInternal == null) {
            return;
        }
        String desiredPackage = null;
        int desiredRate = Integer.MAX_VALUE;
        List<ActivityAssistInfo> topActivities =
                mAtmInternal.getTopVisibleActivities();
        if (topActivities != null) {
            for (ActivityAssistInfo assistInfo : topActivities) {
                ComponentName component = mAtmInternal.getActivityName(
                        assistInfo.getActivityToken());
                if (component == null) {
                    continue;
                }
                Integer rate = mRates.get(component.getPackageName());
                // Split-screen with two configured apps: the panel
                // cap is global, so the lower rate wins.
                if (rate != null && rate < desiredRate) {
                    desiredRate = rate;
                    desiredPackage = component.getPackageName();
                }
            }
        }

        if (desiredPackage == null) {
            restoreIfApplied();
            return;
        }

        ContentResolver resolver = mContext.getContentResolver();
        int effective = desiredRate;
        // Advance Battery mode is a global 60 Hz cap and wins over
        // a per-app 90 Hz choice.
        String powerMode = Settings.Secure.getStringForUser(resolver,
                KEY_POWER_MODE, UserHandle.USER_SYSTEM);
        if (MODE_BATTERY.equals(powerMode)) {
            effective = Math.min(effective, 60);
        }
        // A GameSpace session cap must not be raised by a per-app
        // choice. Use the cap value GameSpace published after its
        // peak/min write, not peak_refresh_rate itself: this
        // service may have overwritten peak, which would hide the
        // real cap (e.g. after a live pill switch to Battery).
        float gsCap = gsCapValue(resolver);
        if (gsCap > 0f) {
            effective = Math.min(effective, Math.round(gsCap));
        }
        apply(desiredPackage, effective);
    }

    private void apply(String packageName, int effectiveRate) {
        ContentResolver resolver = mContext.getContentResolver();
        if (!mApplied) {
            // Snapshot the user's base values exactly once, on
            // entry; switching between configured apps reuses it.
            // Under a live GameSpace session cap current peak/min
            // are the capped values (60Hz by default now), so take
            // GameSpace's saved base instead -- snapshotting the
            // cap would restore 60Hz on leaving the app and stick
            // it after the session. GameSpace mirrors this when
            // it applies over a live per-app rate.
            if (gsCapValue(resolver) > 0f) {
                mSavedMin = Settings.Secure.getFloatForUser(resolver,
                        KEY_GS_SAVED_MIN, -1f, UserHandle.USER_SYSTEM);
                mSavedPeak = Settings.Secure.getFloatForUser(resolver,
                        KEY_GS_SAVED_PEAK, -1f, UserHandle.USER_SYSTEM);
            } else {
                mSavedMin = Settings.System.getFloatForUser(resolver,
                        Settings.System.MIN_REFRESH_RATE, -1f,
                        UserHandle.USER_SYSTEM);
                mSavedPeak = Settings.System.getFloatForUser(resolver,
                        Settings.System.PEAK_REFRESH_RATE, -1f,
                        UserHandle.USER_SYSTEM);
            }
            mApplied = true;
            persistSnapshot(resolver);
        }
        // Peak vote is [0, max(min, peak)]: a min above the cap
        // would defeat it, so drop such a min to 0 (allow the panel
        // below the cap too). A min at/below the cap is preserved,
        // which keeps a user forced-90 min for 90 Hz apps.
        float minToApply = (mSavedMin < 0f || mSavedMin > effectiveRate)
                ? 0f : mSavedMin;
        float currentMin = Settings.System.getFloatForUser(resolver,
                Settings.System.MIN_REFRESH_RATE, -1f, UserHandle.USER_SYSTEM);
        float currentPeak = Settings.System.getFloatForUser(resolver,
                Settings.System.PEAK_REFRESH_RATE, -1f, UserHandle.USER_SYSTEM);
        if (currentMin != minToApply) {
            Settings.System.putFloatForUser(resolver,
                    Settings.System.MIN_REFRESH_RATE, minToApply,
                    UserHandle.USER_SYSTEM);
        }
        if (currentPeak != effectiveRate) {
            Settings.System.putFloatForUser(resolver,
                    Settings.System.PEAK_REFRESH_RATE, effectiveRate,
                    UserHandle.USER_SYSTEM);
        }
        if (!packageName.equals(mAppliedPackage)
                || mAppliedRate != effectiveRate) {
            Slog.i(TAG, "per-app refresh " + packageName + " -> "
                    + effectiveRate + "Hz (min " + minToApply + "Hz)");
        }
        mAppliedPackage = packageName;
        mAppliedRate = effectiveRate;
    }

    private void restoreIfApplied() {
        if (!mApplied) {
            return;
        }
        ContentResolver resolver = mContext.getContentResolver();
        float gsCap = gsCapValue(resolver);
        if (gsCap > 0f) {
            // Leaving the configured app while a game session cap
            // is still live (split-screen, or this restore winning
            // the race against session end): restoring the base
            // peak (90, or deleting the row) would raise the panel
            // over the session cap with no trigger to re-apply it.
            // Write at most the cap; GameSpace's own snapshot is
            // the same base and session end restores it exactly.
            float peak = mSavedPeak < 0f ? gsCap
                    : Math.min(mSavedPeak, gsCap);
            float min = Math.min(Math.max(mSavedMin, 0f), gsCap);
            Settings.System.putFloatForUser(resolver,
                    Settings.System.MIN_REFRESH_RATE, min,
                    UserHandle.USER_SYSTEM);
            Settings.System.putFloatForUser(resolver,
                    Settings.System.PEAK_REFRESH_RATE, peak,
                    UserHandle.USER_SYSTEM);
        } else {
            restoreRate(resolver, Settings.System.MIN_REFRESH_RATE, mSavedMin);
            restoreRate(resolver, Settings.System.PEAK_REFRESH_RATE, mSavedPeak);
        }
        Settings.Secure.putIntForUser(resolver, KEY_ACTIVE, 0,
                UserHandle.USER_SYSTEM);
        Slog.i(TAG, "per-app refresh restored (was " + mAppliedPackage
                + " " + mAppliedRate + "Hz)");
        mApplied = false;
        mAppliedPackage = null;
        mAppliedRate = 0;
        mSavedMin = -1f;
        mSavedPeak = -1f;
    }

    /**
     * Live GameSpace session cap in Hz, or -1 when none is applied.
     * Read from the value GameSpace publishes after its peak/min
     * write, never from peak_refresh_rate, which this service may
     * itself have overwritten.
     */
    private static float gsCapValue(ContentResolver resolver) {
        if (Settings.Secure.getIntForUser(resolver, KEY_GS_CAP_ACTIVE, 0,
                UserHandle.USER_SYSTEM) != 1) {
            return -1f;
        }
        float cap = Settings.Secure.getFloatForUser(resolver,
                KEY_GS_CAP_VALUE, -1f, UserHandle.USER_SYSTEM);
        if (cap <= 0f) {
            // Stale active from a build predating the cap-value
            // key: fall back to the current peak.
            cap = Settings.System.getFloatForUser(resolver,
                    Settings.System.PEAK_REFRESH_RATE, -1f,
                    UserHandle.USER_SYSTEM);
        }
        return cap;
    }

    private void persistSnapshot(ContentResolver resolver) {
        Settings.Secure.putFloatForUser(resolver, KEY_SAVED_MIN, mSavedMin,
                UserHandle.USER_SYSTEM);
        Settings.Secure.putFloatForUser(resolver, KEY_SAVED_PEAK, mSavedPeak,
                UserHandle.USER_SYSTEM);
        Settings.Secure.putIntForUser(resolver, KEY_ACTIVE, 1,
                UserHandle.USER_SYSTEM);
    }

    private static void restoreRate(ContentResolver resolver, String key,
            float saved) {
        // -1 = the row was never written before we applied; delete
        // our row instead of leaving a made-up value behind.
        if (saved < 0f) {
            Settings.System.putStringForUser(resolver, key, null,
                    UserHandle.USER_SYSTEM);
        } else {
            Settings.System.putFloatForUser(resolver, key, saved,
                    UserHandle.USER_SYSTEM);
        }
    }
}
