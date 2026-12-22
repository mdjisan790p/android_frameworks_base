package com.android.systemui;

import android.app.KeyguardManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Xandroid edge sidebar: a thin handle on the screen edge that opens a
 * translucent dark panel of user-chosen shortcut apps (max 8).
 *
 * Same overlay pattern as AFAOverlayService: TYPE_SECURE_SYSTEM_OVERLAY
 * (INTERNAL_SYSTEM_WINDOW, which SystemUI holds). TYPE_APPLICATION_OVERLAY
 * needs the SYSTEM_ALERT_WINDOW app-op, which is not granted to SystemUI,
 * so it is deliberately not used here (see AFAOverlayService header).
 *
 * Settings.Secure keys (EdgeSidebarSettings writes these):
 *   xandroid_edge_sidebar       0/1 (default 0)
 *   xandroid_edge_sidebar_apps  comma-separated package names (max 8)
 *   xandroid_edge_sidebar_side  0 = right edge (default), 1 = left edge
 *   xandroid_edge_sidebar_y     handle top offset in px (default -1 =
 *                               vertically centred); written back when
 *                               the user drags the handle vertically
 *
 * Zero cost when off: the service is only started when the key is 1
 * (Settings toggle / BootReceiver), and it stopSelf()s the moment the
 * key flips to 0. Nothing is resident while the feature is off.
 */
public class EdgeSidebarService extends Service {
    private static final String TAG = "EdgeSidebar";
    private static final String KEY_ENABLED = "xandroid_edge_sidebar";
    private static final String KEY_APPS = "xandroid_edge_sidebar_apps";
    private static final String KEY_SIDE = "xandroid_edge_sidebar_side";
    private static final String KEY_Y = "xandroid_edge_sidebar_y";
    private static final int MAX_APPS = 8;
    private static final long PANEL_AUTO_CLOSE_MS = 6000;

    private WindowManager mWm;
    private View mHandle;
    private WindowManager.LayoutParams mHandleParams;
    private boolean mHandleAdded;
    private View mPanel;
    private WindowManager.LayoutParams mPanelParams;
    private boolean mPanelAdded;
    private ContentObserver mObserver;
    private KeyguardManager mKeyguardManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    // TYPE_SECURE_SYSTEM_OVERLAY windows draw over the keyguard.
    // The handle/panel must not be touchable (or launch apps)
    // from the lock screen: hide on screen-off, only re-add
    // once the keyguard is actually dismissed.
    // Cached panel rows (pkg + label + icon bitmap), keyed by the
    // raw KEY_APPS string. openPanel used to re-run, on SystemUI
    // main at tap time, per app: getLaunchIntentForPackage +
    // getApplicationInfo + getApplicationIcon (APK resource load)
    // + getApplicationLabel -- up to 8 apps, every open. Invalidated
    // by the settings observer and by package add/remove below.
    private String mCachedAppsRaw;
    private List<CachedRow> mCachedRows;

    private static final class CachedRow {
        final String pkg;
        final CharSequence label;
        final Bitmap icon;
        CachedRow(String pkg, CharSequence label, Bitmap icon) {
            this.pkg = pkg;
            this.label = label;
            this.icon = icon;
        }
    }

    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_PACKAGE_ADDED.equals(action)
                    || Intent.ACTION_PACKAGE_REMOVED.equals(action)) {
                // Only a chosen app changing can stale the cached
                // rows; unrelated installs must not force an icon
                // reload on the next panel open.
                String pkg = intent.getData() != null
                        ? intent.getData().getSchemeSpecificPart() : null;
                if (pkg != null && mCachedAppsRaw != null) {
                    for (String chosen : mCachedAppsRaw.split(",")) {
                        if (pkg.equals(chosen.trim())) {
                            mCachedAppsRaw = null;
                            mCachedRows = null;
                            break;
                        }
                    }
                }
                return;
            }
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                closePanel();
                removeHandle();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action)) {
                if (settingInt(KEY_ENABLED, 0) != 0 && !isKeyguardLocked()) {
                    addHandle();
                }
            }
        }
    };

    private boolean isKeyguardLocked() {
        return mKeyguardManager != null && mKeyguardManager.isKeyguardLocked();
    }
    private final Runnable mAutoClose = this::closePanel;

    @Override public IBinder onBind(Intent intent) { return null; }

    private int settingInt(String key, int def) {
        return Settings.Secure.getInt(getContentResolver(), key, def);
    }

    // Cached: the touch listener asked this on every MOVE event
    // (a Settings read at touch rate). Refreshed by the observer /
    // addHandle, the only moments the side can change.
    private boolean mLeftSide;

    private boolean isLeftSide() {
        return mLeftSide;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override public void onCreate() {
        super.onCreate();
        // Started while off: register nothing at all. The Settings
        // toggle writes the key first, then starts the service.
        if (settingInt(KEY_ENABLED, 0) == 0) {
            stopSelf();
            return;
        }
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        mKeyguardManager = getSystemService(KeyguardManager.class);
        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(mScreenReceiver, screenFilter);
        IntentFilter packageFilter = new IntentFilter();
        packageFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packageFilter.addDataScheme("package");
        registerReceiver(mScreenReceiver, packageFilter);
        mObserver = new ContentObserver(mHandler) {
            @Override public void onChange(boolean selfChange) {
                try {
                    if (settingInt(KEY_ENABLED, 0) == 0) {
                        stopSelf();
                        return;
                    }
                    mLeftSide = settingInt(KEY_SIDE, 0) == 1;
                    mCachedAppsRaw = null;
                    mCachedRows = null;
                    // Apps/side changed while running: rebuild.
                    closePanel();
                    removeHandle();
                    addHandle();
                } catch (Exception e) {
                    Log.e(TAG, "settings change failed", e);
                }
            }
        };
        for (String k : new String[] {KEY_ENABLED, KEY_APPS, KEY_SIDE}) {
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(k), false, mObserver);
        }
        mLeftSide = settingInt(KEY_SIDE, 0) == 1;
        if (settingInt(KEY_ENABLED, 0) != 0) {
            addHandle();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (settingInt(KEY_ENABLED, 0) == 0) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!mHandleAdded) addHandle();
        return START_STICKY;
    }

    // ---- handle -------------------------------------------------------

    private void addHandle() {
        if (mHandleAdded || mWm == null || isKeyguardLocked()) return;
        // Never add the handle window while the screen is off (e.g.
        // a settings change rebuilt it): SCREEN_ON / USER_PRESENT
        // re-adds it when it can actually be touched.
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null && !pm.isInteractive()) return;
        boolean left = isLeftSide();
        View handle = new View(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF2C2C2E);
        float r = dp(8);
        // Rounded corners only on the inward side.
        bg.setCornerRadii(left
                ? new float[] {0, 0, r, r, r, r, 0, 0}
                : new float[] {r, r, 0, 0, 0, 0, r, r});
        handle.setBackground(bg);
        handle.setContentDescription(
                getString(R.string.xa_edge_sidebar_handle_description));

        int height = dp(120);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int y = settingInt(KEY_Y, -1);
        if (y < 0 || y > screenH - height) y = (screenH - height) / 2;

        mHandleParams = new WindowManager.LayoutParams(
                dp(14), height,
                WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        mHandleParams.gravity = Gravity.TOP
                | (left ? Gravity.LEFT : Gravity.RIGHT);
        mHandleParams.x = 0;
        mHandleParams.y = y;
        handle.setOnTouchListener(new HandleTouchListener());
        mHandle = handle;
        try {
            mWm.addView(mHandle, mHandleParams);
            mHandleAdded = true;
        } catch (Exception e) {
            mHandleAdded = false;
            Log.e(TAG, "handle addView failed", e);
        }
    }

    private void removeHandle() {
        if (mHandleAdded && mHandle != null) {
            try { mWm.removeView(mHandle); } catch (Exception e) {
                Log.e(TAG, "handle removeView failed", e);
            }
        }
        mHandleAdded = false;
        mHandle = null;
    }

    private class HandleTouchListener implements View.OnTouchListener {
        private final int mTouchSlop =
                ViewConfiguration.get(EdgeSidebarService.this)
                        .getScaledTouchSlop();
        private float mDownX;
        private float mDownY;
        private int mStartY;
        private int mLastAppliedY = -1;
        private boolean mMoved;
        private boolean mOpenedThisGesture;

        @Override public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = event.getRawX();
                    mDownY = event.getRawY();
                    mStartY = mHandleParams.y;
                    mMoved = false;
                    mOpenedThisGesture = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - mDownX;
                    float dy = event.getRawY() - mDownY;
                    // Swipe inward (away from the edge) opens the panel.
                    boolean inward = isLeftSide() ? dx > dp(24) : dx < -dp(24);
                    if (inward) {
                        // Once per gesture only: openPanel toggles,
                        // so calling it on every MOVE past the
                        // threshold flickered the panel open/closed
                        // (rebuilding it, PM + icon loads included,
                        // each time), and the following ACTION_UP
                        // then toggled it shut again.
                        if (!mOpenedThisGesture) {
                            mOpenedThisGesture = true;
                            openPanel(false);
                        }
                        return true;
                    }
                    if (Math.abs(dy) > mTouchSlop
                            && Math.abs(dy) > Math.abs(dx)) {
                        mMoved = true;
                        int screenH = getResources()
                                .getDisplayMetrics().heightPixels;
                        int y = mStartY + (int) dy;
                        y = Math.max(0, Math.min(screenH - dp(120), y));
                        // updateViewLayout is a WM binder call; only
                        // send it when the handle actually moved.
                        if (y != mLastAppliedY) {
                            mLastAppliedY = y;
                            mHandleParams.y = y;
                            try {
                                mWm.updateViewLayout(mHandle, mHandleParams);
                            } catch (Exception e) {
                                Log.e(TAG, "handle updateViewLayout failed", e);
                            }
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (mMoved) {
                        Settings.Secure.putInt(getContentResolver(), KEY_Y,
                                mHandleParams.y);
                    } else if (!mOpenedThisGesture) {
                        openPanel(true);
                    }
                    return true;
                default:
                    return false;
            }
        }
    }

    // ---- panel --------------------------------------------------------

    private List<CachedRow> loadRows() {
        String raw = Settings.Secure.getString(getContentResolver(), KEY_APPS);
        if (raw != null && raw.equals(mCachedAppsRaw) && mCachedRows != null) {
            return mCachedRows;
        }
        List<CachedRow> out = new ArrayList<>();
        if (raw != null) {
            PackageManager pm = getPackageManager();
            int iconPx = dp(48);
            for (String pkg : raw.split(",")) {
                String p = pkg.trim();
                if (p.isEmpty() || out.size() >= MAX_APPS) continue;
                // Skip uninstalled / non-launchable entries instead of
                // showing a dead icon.
                if (pm.getLaunchIntentForPackage(p) == null) continue;
                try {
                    ApplicationInfo info = pm.getApplicationInfo(p, 0);
                    Drawable d = pm.getApplicationIcon(info);
                    Bitmap bmp = Bitmap.createBitmap(iconPx, iconPx,
                            Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bmp);
                    d.setBounds(0, 0, iconPx, iconPx);
                    d.draw(canvas);
                    out.add(new CachedRow(p, pm.getApplicationLabel(info), bmp));
                } catch (PackageManager.NameNotFoundException e) {
                    Log.w(TAG, "package vanished: " + p);
                }
            }
        }
        mCachedAppsRaw = raw;
        mCachedRows = out;
        return out;
    }

    /** toggle=true for tap (tap again closes); false for swipe-open. */
    private void openPanel(boolean toggle) {
        if (isKeyguardLocked()) {
            closePanel();
            return;
        }
        if (mPanelAdded) {
            if (toggle) closePanel();
            return;
        }
        boolean left = isLeftSide();
        PackageManager pm = getPackageManager();

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(10);
        column.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C1C1E);
        float r = dp(20);
        bg.setCornerRadii(left
                ? new float[] {0, 0, r, r, r, r, 0, 0}
                : new float[] {r, r, 0, 0, 0, 0, r, r});
        column.setBackground(bg);

        List<CachedRow> rows = loadRows();
        if (rows.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.xa_edge_sidebar_empty);
            empty.setTextColor(Color.WHITE);
            empty.setTextSize(13f);
            empty.setPadding(dp(6), dp(6), dp(6), dp(6));
            column.addView(empty);
        } else {
            for (CachedRow row : rows) {
                column.addView(buildAppRow(pm, row));
            }
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(column);
        scroll.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK
                    && event.getAction() == KeyEvent.ACTION_UP) {
                closePanel();
                return true;
            }
            return false;
        });

        mPanelParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY,
                // NOT_FOCUSABLE: a focusable secure overlay steals
                // input focus from the foreground app/keyguard.
                // Outside-touch + auto-close dismiss it instead.
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        mPanelParams.gravity = Gravity.CENTER_VERTICAL
                | (left ? Gravity.LEFT : Gravity.RIGHT);
        mPanelParams.x = 0;
        mPanelParams.y = 0;
        // 8 rows fit this panel (720x1612 @320dpi = 806dp tall);
        // ScrollView covers any shorter/landscape case.
        scroll.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                closePanel();
                return true;
            }
            return false;
        });
        mPanel = scroll;
        try {
            mWm.addView(mPanel, mPanelParams);
            mPanelAdded = true;
            mHandler.removeCallbacks(mAutoClose);
            mHandler.postDelayed(mAutoClose, PANEL_AUTO_CLOSE_MS);
        } catch (Exception e) {
            mPanelAdded = false;
            Log.e(TAG, "panel addView failed", e);
        }
    }

    private View buildAppRow(PackageManager pm, CachedRow cached) {
        String pkg = cached.pkg;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(6);
        row.setPadding(pad, pad, pad, pad);

        ImageView icon = new ImageView(this);
        icon.setImageBitmap(cached.icon);
        TextView label = new TextView(this);
        label.setText(cached.label);
        label.setTextColor(Color.WHITE);
        label.setTextSize(11f);
        label.setSingleLine(true);
        label.setGravity(Gravity.CENTER);
        row.addView(icon, new LinearLayout.LayoutParams(dp(48), dp(48)));
        row.addView(label, new LinearLayout.LayoutParams(
                dp(64), LinearLayout.LayoutParams.WRAP_CONTENT));
        row.setContentDescription(cached.label);
        row.setOnClickListener(v -> {
            closePanel();
            if (isKeyguardLocked()) return;
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch == null) return;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            try {
                startActivity(launch);
            } catch (Exception e) {
                Log.e(TAG, "launch failed: " + pkg, e);
            }
        });
        return row;
    }

    private void closePanel() {
        mHandler.removeCallbacks(mAutoClose);
        if (mPanelAdded && mPanel != null) {
            try { mWm.removeView(mPanel); } catch (Exception e) {
                Log.e(TAG, "panel removeView failed", e);
            }
        }
        mPanelAdded = false;
        mPanel = null;
    }

    @Override public void onDestroy() {
        try { unregisterReceiver(mScreenReceiver); } catch (Exception ignored) { }
        if (mObserver != null) {
            getContentResolver().unregisterContentObserver(mObserver);
        }
        mHandler.removeCallbacksAndMessages(null);
        closePanel();
        removeHandle();
        super.onDestroy();
    }
}
