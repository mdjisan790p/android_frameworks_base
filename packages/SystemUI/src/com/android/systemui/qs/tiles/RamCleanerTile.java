package com.android.systemui.qs.tiles;

import android.app.ActivityManager;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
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

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.inject.Inject;

/**
 * Xandroid RAM cleaner. v3/v4 tile toggled a setting and started a
 * RamCleanerService that does not exist, so it did nothing. Now a tap
 * actually kills background processes and reports freed memory.
 * Needs android.permission.KILL_BACKGROUND_PROCESSES (manifest).
 */
public class RamCleanerTile extends QSTileImpl<BooleanState> {
    private static final String TAG = "RamCleanerTile";
    private final Icon mIcon = ResourceIcon.get(R.drawable.ic_memory);
    private String mSecondary = "Tap to clean";

    @Inject public RamCleanerTile(QSHost host, @Background Looper bg, @Main Handler main,
            FalsingManager f, MetricsLogger m, StatusBarStateController s,
            ActivityStarter a, QSLogger q) {
        super(host, bg, main, f, m, s, a, q);
    }

    @Override public BooleanState newTileState() {
        BooleanState st = new BooleanState();
        st.handlesLongClick = true;
        return st;
    }

    private long availMb(ActivityManager am) {
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.availMem / 1048576;
    }

    @Override protected void handleClick(@Nullable View v) {
        ActivityManager am = mContext.getSystemService(ActivityManager.class);
        if (am == null) return;
        final long before = availMb(am);
        Set<String> seen = new HashSet<>();
        Set<String> attempted = new HashSet<>();
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs != null) {
            for (ActivityManager.RunningAppProcessInfo p : procs) {
                // Only cached/background processes; never foreground,
                // visible, perceptible or system-persistent ones.
                // IMPORTANCE_CACHED (400) only: SERVICE (300) is a running
                // music/navigation/sync service, killing it breaks playback
                // and it just restarts. Comment above always said cached.
                if (p.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED) {
                    continue;
                }
                if (p.pkgList == null) continue;
                for (String pkg : p.pkgList) {
                    // One kill per package (a package can own several
                    // processes; counting each inflated the toast), and
                    // never the platform/SystemUI/Settings themselves.
                    if (!seen.add(pkg)) continue;
                    if (pkg.equals(mContext.getPackageName())
                            || "android".equals(pkg)
                            || "com.android.settings".equals(pkg)
                            || "com.android.launcher3".equals(pkg)) continue;
                    attempted.add(pkg);
                    try {
                        am.killBackgroundProcesses(pkg);
                    } catch (Exception e) {
                        Log.w(TAG, "kill " + pkg + " failed", e);
                    }
                }
            }
        }
        // Give the kernel a moment, then measure honestly. The app
        // count is verified, not attempted: packages still running
        // cached after the kill (persistent/system-restarted) do not
        // count as cleaned.
        mUiHandler.postDelayed(() -> {
            Set<String> stillRunning = new HashSet<>();
            List<ActivityManager.RunningAppProcessInfo> after =
                    am.getRunningAppProcesses();
            if (after != null) {
                for (ActivityManager.RunningAppProcessInfo p : after) {
                    if (p.pkgList == null) continue;
                    for (String pkg : p.pkgList) {
                        if (attempted.contains(pkg)) stillRunning.add(pkg);
                    }
                }
            }
            int killedCount = attempted.size() - stillRunning.size();
            long freed = Math.max(0, availMb(am) - before);
            mSecondary = "Freed " + freed + " MB";
            Toast.makeText(mContext,
                    "RAM cleaned: freed " + freed + " MB (" + killedCount + " apps)",
                    Toast.LENGTH_SHORT).show();
            refreshState();
        }, 600);
    }

    @Override public Intent getLongClickIntent() {
        Intent i = new Intent();
        i.setClassName("com.android.settings",
                "com.android.settings.Settings$ExtraFeaturesSettingsActivity");
        return i;
    }

    @Override protected void handleUpdateState(BooleanState st, Object arg) {
        st.value = false;
        st.label = "RAM Cleaner";
        st.secondaryLabel = mSecondary;
        st.icon = mIcon;
        st.contentDescription = "RAM Cleaner";
        st.state = Tile.STATE_INACTIVE;
    }

    @Override public CharSequence getTileLabel() { return "RAM Cleaner"; }
    @Override protected String composeChangeAnnouncement() { return "RAM Cleaner"; }
    @Override public int getMetricsCategory() { return MetricsEvent.CRDROID_SETTINGS; }
    @Override protected void handleSetListening(boolean l) { }
}
