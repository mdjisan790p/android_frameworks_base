package com.android.systemui;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceControlFpsListener;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * Xandroid AFA (Afterburner for Android) overlay.
 *
 * Fix vs v3/v4 (operator: tile on, nothing on screen): the window was
 * TYPE_APPLICATION_OVERLAY, which needs the SYSTEM_ALERT_WINDOW app-op.
 * SystemUI declares the permission but the app-op is not granted, so
 * addView() threw and the empty catch swallowed it. CPUInfoService in
 * this same tree uses TYPE_SECURE_SYSTEM_OVERLAY (INTERNAL_SYSTEM_WINDOW,
 * which SystemUI holds) -- use that, and log failures instead of hiding.
 *
 * Settings.Secure keys (Extra features page writes these):
 *   xandroid_afa_overlay 0/1, xandroid_afa_size (50..200, default 100),
 *   xandroid_afa_cpu/gpu/ram/fps 0/1 (default 1),
 *   xandroid_afa_background 0/1 (default 1: soft blue panel behind the
 *   text; 0 = text only, no box). All read live via ContentObserver.
 */
public class AFAOverlayService extends Service {
    private static final String TAG = "AFAOverlay";
    private static final String[] KEYS = {
            "xandroid_afa_overlay", "xandroid_afa_size", "xandroid_afa_cpu",
            "xandroid_afa_gpu", "xandroid_afa_ram", "xandroid_afa_fps",
            "xandroid_afa_background"};

    private WindowManager mWm;
    private TextView mTv;
    private WindowManager.LayoutParams mParams;
    private volatile boolean mAdded;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private HandlerThread mTickThread;
    private Handler mTickHandler;
    // Rendering-cost caches: last text pushed to the TextView (skip
    // setText/invalidate when a tick produces identical text), the GPU
    // sysfs node that last yielded a valid value (skip rescanning all
    // candidate nodes every second), and PowerManager for the
    // screen-off early-out in update().
    private String mLastText;
    private String mGpuNodePath;
    private PowerManager mPowerManager;
    // Smoothness re-audit: settings were re-read (4x getInt) and the
    // focused-task binder call made every 1s tick on the SystemUI
    // main thread, and the tick itself woke the main looper every
    // second all night just to early-out on isInteractive(). Cache
    // the toggles (refreshed by the ContentObserver that already
    // exists), gate the FPS bind on the fps toggle, and stop the
    // tick entirely while the screen is off.
    private volatile boolean mShowCpu = true;
    private volatile boolean mShowGpu = true;
    private volatile boolean mShowRam = true;
    private volatile boolean mShowFps = true;
    private volatile boolean mScreenOn = true;
    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                mScreenOn = false;
                if (mTickHandler != null) mTickHandler.removeCallbacks(mTick);
                // No frames are produced with the screen off; do not
                // keep the SurfaceFlinger FPS listener registered.
                // The first tick after wake rebinds it.
                unbindFpsTask();
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                mScreenOn = true;
                if (mTickHandler != null) {
                    mTickHandler.removeCallbacks(mTick);
                    if (anyMetricShown()) {
                        mTickHandler.post(mTick);
                    } else {
                        // Static "AFA" text: refresh once (settings may
                        // have changed while off), never tick.
                        mTickHandler.post(AFAOverlayService.this::update);
                    }
                }
            }
        }
    };

    // CPU% from /proc/stat deltas.
    private long mPrevIdle = -1, mPrevTotal = -1;
    // FPS: the foreground task's own frame rate from
    // SurfaceControlFpsListener (same source as the Game Suite panel),
    // rebound every tick when the focused task changes. No vsync
    // fallback: Choreographer cadence in this process is the display
    // refresh rate (~90 idle), not the app's FPS, so an unbindable
    // task shows "FPS --" instead of a fake fixed number.
    private int mFpsTaskId = -1;
    private volatile boolean mUsingGameFps;
    private final SurfaceControlFpsListener mFpsListener =
            new SurfaceControlFpsListener() {
        @Override public void onFpsReported(float reportedFps) {
            if (reportedFps <= 0f) return;
            mFps = Math.round(reportedFps);
            mLastFrameMs = SystemClock.elapsedRealtime();
        }
    };
    private volatile int mFps;
    private volatile long mLastFrameMs;

    // Tick runs on a background thread, not SystemUI main:
    // update() does /proc + sysfs file IO and a focused-task
    // binder call every second. Periodic main-thread work like
    // that can ANR/kill SystemUI (black screen, then keyguard
    // on restart). Only setText goes back to main, and a tick
    // failure must never take SystemUI down.
    private final Runnable mTick = new Runnable() {
        @Override public void run() {
            if (!mScreenOn) return; // SCREEN_ON restarts the tick
            try {
                update();
            } catch (Exception e) {
                Log.e(TAG, "tick failed", e);
            }
            // All four metrics off = static "AFA" label: nothing to
            // sample, so the 1s tick stops entirely. The settings
            // observer restarts it when a metric is turned back on.
            if (mScreenOn && anyMetricShown() && mTickHandler != null) {
                mTickHandler.postDelayed(this, 1000);
            }
        }
    };

    private void reloadToggles() {
        mShowCpu = setting("xandroid_afa_cpu", 1) != 0;
        mShowGpu = setting("xandroid_afa_gpu", 1) != 0;
        mShowRam = setting("xandroid_afa_ram", 1) != 0;
        mShowFps = setting("xandroid_afa_fps", 1) != 0;
    }

    private boolean anyMetricShown() {
        return mShowCpu || mShowGpu || mShowRam || mShowFps;
    }

    private void unbindFpsTask() {
        if (mUsingGameFps) {
            try { mFpsListener.unregister(); } catch (Exception ignored) { }
            mUsingGameFps = false;
            mFpsTaskId = -1;
            mFps = 0;
            mLastFrameMs = 0;
        }
    }

    private ContentObserver mObserver;

    @Override public IBinder onBind(Intent intent) { return null; }

    private int setting(String key, int def) {
        return Settings.Secure.getInt(getContentResolver(), key, def);
    }

    @Override public void onCreate() {
        super.onCreate();
        // Started while the shared key is off (stale start, race with
        // a toggle-off): create nothing -- no tick thread, window,
        // observers or screen receiver. Every turn-on path writes
        // the key first, then starts the service.
        if (setting("xandroid_afa_overlay", 0) == 0) {
            stopSelf();
            return;
        }
        mTickThread = new HandlerThread(TAG);
        mTickThread.start();
        mTickHandler = new Handler(mTickThread.getLooper());
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        mTv = new TextView(this);
        mTv.setTextColor(Color.WHITE);
        mTv.setTypeface(Typeface.MONOSPACE);
        // No text shadow anywhere: applyBackground() keeps it at 0.
        applyBackground();
        applySize();

        mParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        mParams.gravity = Gravity.TOP | Gravity.START;
        // Small always-on-top layer over a game: ask SF/HWC for
        // minimal post-processing (same as the GameSpace bar) so
        // the overlay does not add a post-processing pass to the
        // game's composition path.
        mParams.preferMinimalPostProcessing = true;
        float density = getResources().getDisplayMetrics().density;
        // Xandroid: small top-left anchor just below status bar so the
        // overlay does not cover the Settings title/text.
        mParams.x = (int) (8 * density);
        mParams.y = (int) (34 * density);

        mObserver = new ContentObserver(mHandler) {
            @Override public void onChange(boolean selfChange) {
                try {
                    if (setting("xandroid_afa_overlay", 0) == 0) {
                        stopSelf();
                        return;
                    }
                    reloadToggles();
                    if (!mShowFps) unbindFpsTask();
                    applyBackground();
                    applySize();
                    if (mTickHandler != null) {
                        // One refresh so the label matches the new
                        // toggles immediately; the periodic tick only
                        // runs while a metric is shown and screen on.
                        mTickHandler.removeCallbacks(mTick);
                        mTickHandler.post(AFAOverlayService.this::update);
                        if (mScreenOn && anyMetricShown()) {
                            mTickHandler.postDelayed(mTick, 1000);
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "settings change failed", e);
                }
            }
        };
        for (String k : KEYS) {
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(k), false, mObserver);
        }
        // Xandroid AFA sync: only show when the shared key is on.
        // onCreate used to addWindow() unconditionally, so a service
        // start with key=0 showed the overlay while Extra/QS/GameSpace
        // switches (reading the key) showed off.
        reloadToggles();
        mPowerManager = (PowerManager) getSystemService(POWER_SERVICE);
        mScreenOn = mPowerManager == null || mPowerManager.isInteractive();
        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(mScreenReceiver, screenFilter, null, mHandler);
        if (setting("xandroid_afa_overlay", 0) != 0) {
            addWindow();
        }
        if (mScreenOn && anyMetricShown()) mTickHandler.post(mTick);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (setting("xandroid_afa_overlay", 0) == 0) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!mAdded) addWindow();
        return START_STICKY;
    }

    private void addWindow() {
        if (mAdded || mWm == null || mTv == null) return;
        try {
            mWm.addView(mTv, mParams);
            mAdded = true;
            // First sample on the tick thread too (file IO/binder
            // must stay off SystemUI main; see mTick).
            if (mTickHandler != null) {
                mTickHandler.post(this::update);
            } else {
                bindFpsTask();
                update();
            }
            Log.i(TAG, "overlay added");
        } catch (Exception e) {
            mAdded = false;
            Log.e(TAG, "addView failed", e);
        }
    }

    // Bind the FPS listener to the focused task; called on add and
    // every 1s tick so switching apps/games rebinds. Binding
    // impossible = unbound and "FPS --", never vsync cadence.
    private void bindFpsTask() {
        try {
            android.app.ActivityTaskManager.RootTaskInfo info =
                    ActivityTaskManager.getService()
                            .getFocusedRootTaskInfo();
            int taskId = info != null ? info.taskId : -1;
            if (taskId > 0) {
                if (taskId != mFpsTaskId) {
                    if (mUsingGameFps) mFpsListener.unregister();
                    mFpsListener.register(taskId);
                    mFpsTaskId = taskId;
                    mUsingGameFps = true;
                    mFps = 0;
                    mLastFrameMs = 0;
                }
                return;
            }
        } catch (Exception e) {
            Log.e(TAG, "game FPS bind failed, showing --", e);
        }
        unbindFpsTask();
    }

    private void applyBackground() {
        if (setting("xandroid_afa_background", 1) != 0) {
            // Panel behind the text: no shadow layer needed.
            mTv.setShadowLayer(0f, 0f, 0f, 0);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1C1C1E);
            // 14dp: operator asked for less-round corners (was 28dp).
            bg.setCornerRadius(14f * getResources().getDisplayMetrics().density);
            mTv.setBackground(bg);
        } else {
            // Text only, no box. Padding (applySize) is unchanged so
            // the text does not jump when toggling. No shadow layer:
            // flat surface only, no extra blur pass per frame.
            mTv.setShadowLayer(0f, 0f, 0f, 0);
            mTv.setBackground(null);
        }
    }

    private void applySize() {
        int size = setting("xandroid_afa_size", 100);
        size = Math.max(50, Math.min(200, size));
        // Linear 50..200 -> 10..22sp so the whole slider range is usable
        // (size/8 clamped at 9sp made 50..72 all look identical), and
        // padding scales too so the whole overlay grows, not just text.
        mTv.setTextSize(9f + (size - 50) * 0.06f);
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (9 * density * size / 100f);
        mTv.setPadding(pad, pad * 2 / 3, pad, pad * 2 / 3);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Portrait/landscape: keep top-start anchor, nudge below the
        // status bar in landscape where the cutout moves to the side.
        float density = getResources().getDisplayMetrics().density;
        mParams.y = (int) ((newConfig.orientation
                == Configuration.ORIENTATION_LANDSCAPE ? 24 : 34) * density);
        if (mAdded) {
            try { mWm.updateViewLayout(mTv, mParams); } catch (Exception e) {
                Log.e(TAG, "updateViewLayout failed", e);
            }
        }
    }

    private String readLine(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String s = r.readLine();
            return s == null ? null : s.trim();
        } catch (Exception e) {
            return null;
        }
    }

    private String cpuText() {
        String pct = "--";
        String line = readLine("/proc/stat");
        if (line != null && line.startsWith("cpu ")) {
            String[] p = line.split("\\s+");
            try {
                if (p.length < 6) throw new IllegalStateException("short /proc/stat");
                long idle = Long.parseLong(p[4]) + Long.parseLong(p[5]);
                long total = 0;
                for (int i = 1; i < p.length; i++) total += Long.parseLong(p[i]);
                if (mPrevTotal > 0 && total > mPrevTotal) {
                    long dTotal = total - mPrevTotal;
                    long dIdle = Math.max(0, Math.min(dTotal, idle - mPrevIdle));
                    pct = Math.round(100f * (dTotal - dIdle) / dTotal) + "%";
                }
                mPrevIdle = idle;
                mPrevTotal = total;
            } catch (Exception ignored) { }
        }
        int maxKhz = 0;
        // Per-policy freq is the per-cpu freq (cpu0-3 share policy0,
        // cpu4-7 policy4 on MT6765): 2 sysfs opens/tick, not 8.
        for (int pol : new int[] {0, 4}) {
            String f = readLine("/sys/devices/system/cpu/cpufreq/policy"
                    + pol + "/scaling_cur_freq");
            if (f != null) {
                try { maxKhz = Math.max(maxKhz, Integer.parseInt(f)); }
                catch (Exception ignored) { }
            }
        }
        return "CPU " + pct + (maxKhz > 0 ? " " + (maxKhz / 1000) + "MHz" : "");
    }

    private Integer readGpuNode(String path) {
        String v = readLine(path);
        if (v == null || v.isEmpty()) return null;
        String num = v.split("\\s+")[0].replace("%", "");
        try {
            int u = Math.round(Float.parseFloat(num));
            return (u >= 0 && u <= 100) ? u : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String gpuText() {
        // Mali (MT6765/G37) utilization nodes vary by kernel; try the
        // known ones, stay honest ("--") when none is readable from
        // the SystemUI domain instead of inventing a number.
        // Stock vendor evidence (Hot 30i X669C): mtkpower init chowns
        // /sys/class/misc/mali0/device/{power_policy,pm_poweroff} and
        // vendor genfscon labels .../soc/13000000.mali/* (NOT
        // 13040000, the old wrong address) and /sys/kernel/ged as
        // sysfs_ged (mtk_hal_power only). Plat sepolicy now labels the
        // mali utilization node sysfs_xandroid_gpu (readable by
        // platform_app/system_app) and init chmods it 0444.
        // gpu_loading/gpu_utilization are last-resort tries; if no
        // node exists/readable on device, stay honest: "--".
        // Root daemon xandroid-otg-gpu.sh publishes the first
        // readable GPU node (incl. debugfs ged, app-unreadable)
        // as sys.xandroid.gpu_util; prefer it.
        try {
            int u = android.os.SystemProperties.getInt(
                    "sys.xandroid.gpu_util", -1);
            if (u >= 0 && u <= 100) return "GPU " + u + "%";
        } catch (Exception ignored) { }
        if (mGpuNodePath != null) {
            Integer cached = readGpuNode(mGpuNodePath);
            if (cached != null) return "GPU " + cached + "%";
            mGpuNodePath = null; // node stopped yielding; rescan below
        }
        String[] nodes = {
                "/sys/class/misc/mali0/device/utilization",
                "/sys/devices/platform/soc/13000000.mali/utilization",
                "/sys/devices/platform/13000000.mali/utilization",
                "/sys/kernel/ged/hal/gpu_loading",
                "/proc/ged/hal/gpu_loading",
                "/proc/ged/hal/gpu_utilization"};
        for (String n : nodes) {
            Integer u = readGpuNode(n);
            if (u != null) {
                mGpuNodePath = n;
                return "GPU " + u + "%";
            }
        }
        return "GPU --";
    }

    private void update() {
        if (!mAdded) return;
        // Screen off / not interactive: nobody can see the overlay, so
        // skip the /proc + sysfs reads, FPS rebind and redraw entirely.
        // The 1s tick keeps running and the first tick after wake
        // refreshes everything (FPS shows -- until a fresh frame).
        if (mPowerManager == null) {
            mPowerManager = (PowerManager) getSystemService(POWER_SERVICE);
        }
        if (!mScreenOn) return;
        if (mShowFps) bindFpsTask(); else unbindFpsTask();
        try {
            StringBuilder sb = new StringBuilder();
            if (mShowCpu) sb.append(cpuText()).append('\n');
            if (mShowGpu) {
                // Tell the root daemon a GPU reader is visible so
                // it polls/publishes sys.xandroid.gpu_util; without
                // this heartbeat it stays asleep (idle audit).
                try {
                    android.os.SystemProperties.set(
                            "sys.xandroid.gpu_util_wanted",
                            Long.toString(System.currentTimeMillis() / 1000));
                } catch (Exception ignored) { }
                sb.append(gpuText()).append('\n');
            }
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null && mShowRam) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                long used = (mi.totalMem - mi.availMem) / 1048576;
                long tot = mi.totalMem / 1048576;
                sb.append("RAM ").append(used).append('/').append(tot).append(" MB\n");
            }
            if (mShowFps) {
                // Stale (screen off / task gone): show --, not the
                // last measured value forever.
                boolean fresh = SystemClock.elapsedRealtime() - mLastFrameMs < 2000;
                sb.append("FPS ").append(fresh && mFps > 0 ? mFps : "--");
            }
            String text = sb.toString().trim();
            if (text.isEmpty()) text = "AFA";
            if (!text.equals(mLastText)) {
                mLastText = text;
                final String shown = text;
                mHandler.post(() -> {
                    if (mAdded && mTv != null) mTv.setText(shown);
                });
            }
        } catch (Exception e) {
            Log.e(TAG, "update failed", e);
        }
    }

    @Override public void onDestroy() {
        try { unregisterReceiver(mScreenReceiver); } catch (Exception ignored) { }
        if (mTickHandler != null) mTickHandler.removeCallbacks(mTick);
        mHandler.removeCallbacks(mTick);
        if (mTickThread != null) mTickThread.quitSafely();
        try { mFpsListener.unregister(); } catch (Exception ignored) { }
        mUsingGameFps = false;
        mFpsTaskId = -1;
        if (mObserver != null) getContentResolver().unregisterContentObserver(mObserver);
        mHandler.removeCallbacksAndMessages(null);
        if (mAdded) {
            try { mWm.removeView(mTv); } catch (Exception e) {
                Log.e(TAG, "removeView failed", e);
            }
            mAdded = false;
        }
        super.onDestroy();
    }
}
