package com.android.systemui.qs.tiles;

import android.content.Intent;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemProperties;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.util.Log;
import android.view.View;
import android.widget.Toast;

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

import java.io.File;

import javax.inject.Inject;

/**
 * Xandroid front flash. Stock evidence (TranSystemUI.apk
 * TrAllDegreeFlashlightTile, dexdump-verified): front torch is the
 * "sub_torch" LED, node /sys/devices/virtual/sub_torch/sub_torch/
 * sub_torch_level, on = "2", off = "0". v8 device evidence: direct
 * FileWriter from platform_app threw on every click despite the
 * node being 0666 with a vendor file allow, so the tile now sets
 * sys.xandroid.front_flash and the root daemon
 * (xandroid-otg-gpu.sh) writes the node and publishes the readback
 * as sys.xandroid.front_flash_state. Settings.Secure mirror keeps
 * tile/Advance switch in sync instantly.
 */
public class FrontFlashTile extends QSTileImpl<BooleanState> {
    private static final String TAG = "FrontFlashTile";
    static final String NODE =
            "/sys/devices/virtual/sub_torch/sub_torch/sub_torch_level";
    private final Icon mIcon = ResourceIcon.get(com.android.internal.R.drawable.ic_qs_flashlight);

    @Inject public FrontFlashTile(QSHost host, @Background Looper bg, @Main Handler main,
            FalsingManager f, MetricsLogger m, StatusBarStateController s,
            ActivityStarter a, QSLogger q) {
        super(host, bg, main, f, m, s, a, q);
    }

    @Override public BooleanState newTileState() {
        BooleanState st = new BooleanState();
        st.handlesLongClick = true;
        return st;
    }

    // Xandroid audit: without the sub_torch node this tile can
    // never work; hide it from the QS edit list instead of
    // offering a permanently unavailable tile.
    @Override public boolean isAvailable() {
        return nodeExists();
    }

    private boolean nodeExists() {
        // Daemon publishes readback once it has applied a request;
        // before that, fall back to the node path existing.
        return !SystemProperties.get("sys.xandroid.front_flash_state", "")
                .isEmpty() || new File(NODE).exists();
    }

    private boolean isOn() {
        // Secure mirror for instant UI; daemon clears it at boot
        // (LED off, mirror stale) and when a node write gives up,
        // so it cannot sit on while the LED is dark.
        return Settings.Secure.getInt(mContext.getContentResolver(),
                "xandroid_front_flash", 0) != 0;
    }

    private boolean writeNode(String value) {
        try {
            SystemProperties.set("sys.xandroid.front_flash", value);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "set sys.xandroid.front_flash=" + value + " failed", e);
            return false;
        }
    }

    @Override protected void handleClick(@Nullable View v) {
        boolean turnOn = !isOn();
        if (!writeNode(turnOn ? "2" : "0")) {
            Toast.makeText(mContext, "Front flash unavailable", Toast.LENGTH_SHORT).show();
            refreshState();
            return;
        }
        Settings.Secure.putInt(mContext.getContentResolver(),
                "xandroid_front_flash", turnOn ? 1 : 0);
        refreshState();
    }

    @Override public Intent getLongClickIntent() {
        Intent i = new Intent();
        i.setClassName("com.android.settings",
                "com.android.settings.Settings$ExtraFeaturesSettingsActivity");
        return i;
    }

    @Override protected void handleUpdateState(BooleanState st, Object arg) {
        boolean exists = nodeExists();
        boolean on = exists && isOn();
        st.value = on;
        st.label = "Front Flash";
        st.icon = mIcon;
        st.contentDescription = "Front Flash";
        st.state = !exists ? Tile.STATE_UNAVAILABLE
                : (on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
    }

    private final ContentObserver mObserver = new ContentObserver(null) {
        @Override public void onChange(boolean selfChange) { refreshState(); }
    };

    @Override protected void handleSetListening(boolean listening) {
        if (listening) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor("xandroid_front_flash"),
                    false, mObserver);
            refreshState();
        } else {
            mContext.getContentResolver().unregisterContentObserver(mObserver);
        }
    }

    @Override public CharSequence getTileLabel() { return "Front Flash"; }
    @Override protected String composeChangeAnnouncement() { return "Front Flash"; }
    @Override public int getMetricsCategory() { return MetricsEvent.CRDROID_SETTINGS; }
}
