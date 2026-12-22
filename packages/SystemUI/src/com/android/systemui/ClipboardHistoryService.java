package com.android.systemui;

import android.app.Service;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.util.Log;

/**
 * Xandroid clipboard history capture.
 *
 * Settings.Secure key (ClipboardHistorySettings writes it):
 *   xandroid_clipboard_history  0/1 (default 0)
 *
 * Zero cost when off: this service is only started when the key is 1
 * (Settings toggle / BootReceiver) and stopSelf()s when it flips to 0,
 * unregistering the clip listener. No listener exists while off.
 *
 * Background clipboard read: ClipboardService allows it when the caller
 * holds READ_CLIPBOARD_IN_BACKGROUND (signature; SystemUI is
 * platform-signed and declares it in its manifest) -- otherwise only
 * the focused app / default IME may read. That is why capture lives in
 * SystemUI and not in Settings.
 *
 * Privacy: clips whose ClipDescription extras flag them sensitive are
 * skipped. EXTRA_IS_SENSITIVE ("android.content.extra.IS_SENSITIVE")
 * does not exist in this tree's ClipDescription (Android 12.1; the
 * constant landed in 13), so the extras bundle is checked by key name
 * for apps that set it. Honest limit: whether the source field was a
 * password field is NOT detectable from ClipboardManager -- the clip
 * carries no source-field information. Text clips only; URI/HTML-only
 * clips are skipped. Storage is local (ClipboardHistoryStore).
 */
public class ClipboardHistoryService extends Service {
    private static final String TAG = "ClipboardHistory";
    private static final String KEY_ENABLED = "xandroid_clipboard_history";
    // ClipDescription.EXTRA_IS_SENSITIVE value (API 33+); not a constant
    // in this tree, checked by name.
    private static final String EXTRA_IS_SENSITIVE =
            "android.content.extra.IS_SENSITIVE";

    private ClipboardManager mClipboard;
    private ContentObserver mObserver;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    // Smoothness re-audit: the clip listener fires on the SystemUI
    // main thread (no Handler variant in this tree) and capture did
    // a binder clip read + full JSON file load/parse/rewrite of up
    // to 30x4000 chars synchronously there -- a visible hitch on
    // every copy. Hop to a background thread for all of it.
    private HandlerThread mCaptureThread;
    private Handler mCaptureHandler;

    private final ClipboardManager.OnPrimaryClipChangedListener mListener = () -> {
        Handler h = mCaptureHandler;
        if (h != null) h.post(this::captureCurrentClip);
    };

    @Override public IBinder onBind(Intent intent) { return null; }

    private boolean enabled() {
        return Settings.Secure.getInt(getContentResolver(),
                KEY_ENABLED, 0) != 0;
    }

    @Override public void onCreate() {
        super.onCreate();
        // Started while off: register nothing (no observer, capture
        // thread or clip listener). The Settings toggle writes the
        // key first, then starts the service.
        if (!enabled()) {
            stopSelf();
            return;
        }
        mClipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        mObserver = new ContentObserver(mHandler) {
            @Override public void onChange(boolean selfChange) {
                if (!enabled()) stopSelf();
            }
        };
        getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(KEY_ENABLED), false, mObserver);
        mCaptureThread = new HandlerThread(TAG);
        mCaptureThread.start();
        mCaptureHandler = new Handler(mCaptureThread.getLooper());
        if (mClipboard != null) {
            mClipboard.addPrimaryClipChangedListener(mListener);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!enabled()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private void captureCurrentClip() {
        if (!enabled() || mClipboard == null) return;
        try {
            ClipData clip = mClipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            ClipDescription description = clip.getDescription();
            if (description != null) {
                PersistableBundle extras = description.getExtras();
                if (extras != null
                        && extras.getBoolean(EXTRA_IS_SENSITIVE, false)) {
                    return;
                }
            }
            CharSequence text = clip.getItemAt(0).getText();
            if (text == null) return;
            // Truncate before toString(): a huge copied text must
            // not be fully materialised in the SystemUI process.
            if (text.length() > ClipboardHistoryStore.MAX_TEXT_LENGTH) {
                text = text.subSequence(0,
                        ClipboardHistoryStore.MAX_TEXT_LENGTH);
            }
            ClipboardHistoryStore.add(this, text.toString());
        } catch (Exception e) {
            Log.e(TAG, "clip capture failed", e);
        }
    }

    @Override public void onDestroy() {
        if (mClipboard != null) {
            mClipboard.removePrimaryClipChangedListener(mListener);
        }
        if (mObserver != null) {
            getContentResolver().unregisterContentObserver(mObserver);
        }
        if (mCaptureThread != null) mCaptureThread.quitSafely();
        super.onDestroy();
    }
}
