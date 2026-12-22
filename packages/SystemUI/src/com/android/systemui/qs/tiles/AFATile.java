package com.android.systemui.qs.tiles;

import android.content.Intent;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.util.Log;
import android.view.View;

import androidx.annotation.Nullable;

import com.android.internal.logging.MetricsLogger;
import com.android.internal.logging.nano.MetricsProto.MetricsEvent;
import com.android.systemui.R;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.BooleanState;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;

import javax.inject.Inject;

/**
 * Xandroid AFA (Afterburner for Android) tile. Tap toggles the overlay
 * service; long-press opens Extra features (size slider + per-item
 * CPU/GPU/RAM/FPS toggles). State lives in Settings.Secure
 * xandroid_afa_overlay, shared with the Extra features switch.
 */
public class AFATile extends QSTileImpl<BooleanState> {
    private static final String TAG = "AFATile";
    private static final String KEY = "xandroid_afa_overlay";
    private final Icon mIcon = ResourceIcon.get(R.drawable.ic_qs_cpu_info);

    @Inject public AFATile(QSHost host, @Background Looper bg, @Main Handler main,
            FalsingManager f, MetricsLogger m, StatusBarStateController s,
            ActivityStarter a, QSLogger q) {
        super(host, bg, main, f, m, s, a, q);
    }

    @Override public BooleanState newTileState() {
        BooleanState st = new BooleanState();
        st.handlesLongClick = true;
        return st;
    }

    private boolean isOn() {
        return Settings.Secure.getInt(mContext.getContentResolver(), KEY, 0) != 0;
    }

    @Override protected void handleClick(@Nullable View v) {
        boolean turnOn = !isOn();
        Intent i = new Intent().setClassName("com.android.systemui",
                "com.android.systemui.AFAOverlayService");
        // Key first, then start/stop (same order as the Settings and
        // GameSpace switches): the service reads the key in onCreate
        // and creates nothing when it is off.
        Settings.Secure.putInt(mContext.getContentResolver(), KEY, turnOn ? 1 : 0);
        try {
            if (turnOn) mContext.startService(i);
            else mContext.stopService(i);
        } catch (Exception e) {
            // Revert the setting: tile would claim the overlay is on
            // while the service never started.
            Log.e(TAG, "service toggle failed", e);
            Settings.Secure.putInt(mContext.getContentResolver(), KEY, turnOn ? 0 : 1);
            refreshState();
            return;
        }
        refreshState();
    }

    @Override public Intent getLongClickIntent() {
        Intent i = new Intent();
        i.setClassName("com.android.settings",
                "com.android.settings.Settings$ExtraFeaturesSettingsActivity");
        return i;
    }

    @Override protected void handleUpdateState(BooleanState st, Object arg) {
        boolean on = isOn();
        st.value = on;
        st.label = "AFA";
        st.icon = mIcon;
        st.contentDescription = "AFA";
        st.state = on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE;
    }

    // Extra features switch may toggle AFA while QS is listening;
    // observe the shared key so the tile never shows stale state.
    private final ContentObserver mObserver = new ContentObserver(null) {
        @Override public void onChange(boolean selfChange) { refreshState(); }
    };

    @Override protected void handleSetListening(boolean listening) {
        if (listening) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(KEY), false, mObserver);
            refreshState();
        } else {
            mContext.getContentResolver().unregisterContentObserver(mObserver);
        }
    }

    @Override public CharSequence getTileLabel() { return "AFA"; }
    @Override protected String composeChangeAnnouncement() { return "AFA"; }
    @Override public int getMetricsCategory() { return MetricsEvent.CRDROID_SETTINGS; }
}
