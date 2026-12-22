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

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.media.audiofx.AudioEffect;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.server.SystemService;

import java.util.UUID;

/**
 * Xandroid DTS Sound control for the stock vendor DTS effect.
 *
 * <p>Proven from the stock Hot 30i vendor image: /vendor/etc/
 * audio_effects.xml registers library libdtsaudio.so with effect
 * implementation UUID 146edfc0-7ed2-11e4-80eb-0002a5d5c51b, and the
 * stock DtsAudio app (com.transsion.dtsaudio) drives it through an
 * AudioEffect of type EFFECT_TYPE_VIRTUALIZER with that UUID and
 * integer parameters GET_ENABLED=0, SET_ENABLED=1,
 * SET_CONTENT_MODE_V2=221, GET_CONTENT_MODE_V2=222. Content modes
 * are the stock Attached tunings: Music=2, Video=3, Game=4 (the
 * stock "Smart" mode is foreground-app category tracking in the
 * stock app, not an effect mode, so it is not offered here).
 *
 * <p>One deliberate difference from stock: the stock SDK attaches
 * the effect to audio session -22, which only the MediaTek
 * audioserver accepts. AOSP AudioFlinger rejects -22 as an invalid
 * session id (its unique-id use bits are MODULE, not SESSION), so
 * this service attaches to session 0 (AUDIO_SESSION_OUTPUT_MIX, the
 * global mix) instead. Creating a global-mix effect needs
 * MODIFY_AUDIO_SETTINGS, which system_server holds. Whether the
 * vendor library audibly processes the global mix the same way is
 * a device-test item; the readback published in
 * {@code xandroid_dts_status} shows what the effect itself reports.
 *
 * <p>The effect object must stay alive for DTS processing to stay
 * in the mix, so it is held here in system_server rather than in
 * Settings. Lazy like the other Xandroid services: with DTS off
 * (the default) there is no handler thread and no effect, only the
 * two ContentObservers that learn the toggle/mode changed. Turning
 * DTS off releases the effect. If DTS was left on, it is re-applied
 * once at PHASE_BOOT_COMPLETED, after audio is fully up.
 *
 * <p>Configuration (Settings.Secure, primary user):
 * {@code xandroid_dts_enabled} 0/1, {@code xandroid_dts_mode}
 * 2/3/4. Published readback {@code xandroid_dts_status}:
 * "off", "on:<enabled>:<mode>" from getParameter readback,
 * "absent" when the effect cannot be created, or
 * "error:<setEnabled>:<setMode>" with the AudioEffect result codes.
 */
public final class XandroidDtsAudioService extends SystemService {
    private static final String TAG = "XaDtsAudio";

    private static final String KEY_ENABLED = "xandroid_dts_enabled";
    private static final String KEY_MODE = "xandroid_dts_mode";
    private static final String KEY_STATUS = "xandroid_dts_status";

    private static final UUID DTS_EFFECT_UUID =
            UUID.fromString("146edfc0-7ed2-11e4-80eb-0002a5d5c51b");

    // Stock DTS SDK parameter codes (see class doc).
    private static final int PARAM_GET_ENABLED = 0;
    private static final int PARAM_SET_ENABLED = 1;
    private static final int PARAM_SET_CONTENT_MODE = 221;
    private static final int PARAM_GET_CONTENT_MODE = 222;

    private static final int MODE_MUSIC = 2;
    private static final int MODE_VIDEO = 3;
    private static final int MODE_GAME = 4;

    private final Context mContext;
    // Lazy: no handler thread at all while DTS has never been used.
    private HandlerThread mHandlerThread;
    private volatile Handler mHandler;
    private final Object mHandlerLock = new Object();

    // Touched only on the handler.
    private AudioEffect mEffect;
    private String mPublishedStatus;

    private final ContentObserver mConfigObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            postApply();
        }
    };

    public XandroidDtsAudioService(Context context) {
        super(context);
        mContext = context;
    }

    /** Post under the same lock that quits the thread when DTS
     *  turns off, so a toggle racing the quit is never dropped:
     *  it either lands before quitSafely (and runs) or creates
     *  a fresh handler. */
    private void postApply() {
        synchronized (mHandlerLock) {
            handlerLocked().post(this::apply);
        }
    }

    private Handler handlerLocked() {
        Handler handler = mHandler;
        if (handler == null) {
            synchronized (mHandlerLock) {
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

    @Override
    public void onStart() {
        ContentResolver resolver = mContext.getContentResolver();
        for (String key : new String[] {KEY_ENABLED, KEY_MODE}) {
            resolver.registerContentObserver(
                    Settings.Secure.getUriFor(key),
                    false /* notifyForDescendants */, mConfigObserver,
                    UserHandle.USER_ALL);
        }
        // Nothing else at start: if DTS was left on, onBootPhase
        // re-applies it once boot completes; if it is off, this
        // service stays dormant until the toggle changes.
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == PHASE_BOOT_COMPLETED && isEnabled()) {
            postApply();
        }
    }

    private boolean isEnabled() {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(),
                KEY_ENABLED, 0, UserHandle.USER_SYSTEM) == 1;
    }

    private int mode() {
        int mode = Settings.Secure.getIntForUser(mContext.getContentResolver(),
                KEY_MODE, MODE_MUSIC, UserHandle.USER_SYSTEM);
        return (mode == MODE_VIDEO || mode == MODE_GAME) ? mode : MODE_MUSIC;
    }

    private void publishStatus(String status) {
        if (status.equals(mPublishedStatus)) {
            return;
        }
        mPublishedStatus = status;
        Settings.Secure.putStringForUser(mContext.getContentResolver(),
                KEY_STATUS, status, UserHandle.USER_SYSTEM);
    }

    private void releaseEffect() {
        if (mEffect != null) {
            try {
                mEffect.release();
            } catch (RuntimeException e) {
                Slog.w(TAG, "DTS effect release failed", e);
            }
            mEffect = null;
        }
    }

    /** Creates the effect if needed. Returns false when absent. */
    private boolean ensureEffect() {
        if (mEffect != null) {
            return true;
        }
        try {
            // Session 0 = global output mix; see class doc for why
            // the stock session -22 cannot be used here.
            mEffect = new AudioEffect(AudioEffect.EFFECT_TYPE_VIRTUALIZER,
                    DTS_EFFECT_UUID, 0 /* priority */, 0 /* audioSession */);
            return true;
        } catch (RuntimeException e) {
            // IllegalArgumentException (UUID not supported),
            // UnsupportedOperationException (library not loaded) or
            // a native init failure: the vendor effect is absent or
            // unusable on this build. Say so, do not fake a toggle.
            Slog.w(TAG, "DTS effect unavailable", e);
            mEffect = null;
            return false;
        }
    }

    private void apply() {
        if (!isEnabled()) {
            if (mEffect != null) {
                try {
                    mEffect.setParameter(PARAM_SET_ENABLED, 0);
                    mEffect.setEnabled(false);
                } catch (RuntimeException e) {
                    Slog.w(TAG, "DTS disable failed", e);
                }
                releaseEffect();
            }
            publishStatus("off");
            // Fully dormant again: quit the handler thread so
            // turning DTS off leaves nothing resident in
            // system_server. handler() recreates it on the next
            // toggle. Posted last on this same handler.
            synchronized (mHandlerLock) {
                if (mHandlerThread != null) {
                    mHandlerThread.quitSafely();
                    mHandlerThread = null;
                    mHandler = null;
                }
            }
            return;
        }

        int mode = mode();
        // One recreate-and-retry on ERROR_DEAD_OBJECT, the same
        // recovery the stock DTS SDK does when audioserver dies.
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!ensureEffect()) {
                publishStatus("absent");
                return;
            }
            try {
                int enableResult = mEffect.setEnabled(true);
                int setEnabledResult =
                        mEffect.setParameter(PARAM_SET_ENABLED, 1);
                int setModeResult =
                        mEffect.setParameter(PARAM_SET_CONTENT_MODE, mode);
                if (setEnabledResult == AudioEffect.ERROR_DEAD_OBJECT
                        || setModeResult == AudioEffect.ERROR_DEAD_OBJECT) {
                    releaseEffect();
                    continue;
                }
                if (enableResult != AudioEffect.SUCCESS
                        || setEnabledResult != AudioEffect.SUCCESS
                        || setModeResult != AudioEffect.SUCCESS) {
                    Slog.w(TAG, "DTS apply failed enable=" + enableResult
                            + " setEnabled=" + setEnabledResult
                            + " setMode=" + setModeResult);
                    publishStatus("error:" + setEnabledResult + ":"
                            + setModeResult);
                    return;
                }
                int[] enabledReadback = new int[1];
                int[] modeReadback = new int[1];
                int enabledCount = mEffect.getParameter(
                        PARAM_GET_ENABLED, enabledReadback);
                int modeCount = mEffect.getParameter(
                        PARAM_GET_CONTENT_MODE, modeReadback);
                if (enabledCount == 1 && modeCount == 1) {
                    publishStatus("on:" + enabledReadback[0] + ":"
                            + modeReadback[0]);
                } else {
                    // Applied without error but the effect does not
                    // answer readback; report that honestly instead
                    // of claiming the requested state.
                    publishStatus("on:noreadback");
                }
                return;
            } catch (RuntimeException e) {
                Slog.w(TAG, "DTS apply threw", e);
                releaseEffect();
                if (attempt == 1) {
                    publishStatus("absent");
                }
            }
        }
        publishStatus("error:" + AudioEffect.ERROR_DEAD_OBJECT + ":"
                + AudioEffect.ERROR_DEAD_OBJECT);
    }
}
