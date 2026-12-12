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

package com.android.systemui.bubble;

import android.app.ActivityOptions;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.IBinder;
import android.os.UserHandle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.HashMap;
import java.util.Map;

/**
 * Xandroid floating bubble for minimized freeform windows.
 *
 * When the user taps minimize on a freeform caption, DecorCaptionView
 * broadcasts to XandroidBubbleReceiver, which starts this service. The
 * service shows a draggable bubble (app icon) in an overlay window that
 * stays on top of other apps. Tap = relaunch the app in freeform mode
 * and remove the bubble. Long-press or drag to the bottom X zone =
 * remove the bubble without launching.
 */
public class XandroidBubbleService extends Service {

    private static final String TAG = "XandroidBubble";
    public static final String ACTION_SHOW =
            "com.android.systemui.action.XANDROID_BUBBLE_SHOW";

    // WindowConfiguration.WINDOWING_MODE_FREEFORM
    private static final int WINDOWING_MODE_FREEFORM = 5;

    private WindowManager mWindowManager;
    private final Map<String, View> mBubbles = new HashMap<>();

    @Override
    public void onCreate() {
        super.onCreate();
        mWindowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_SHOW.equals(intent.getAction())) {
            final String pkg = intent.getStringExtra(
                    XandroidBubbleReceiver.EXTRA_PACKAGE);
            final int user = intent.getIntExtra(
                    XandroidBubbleReceiver.EXTRA_USER, UserHandle.myUserId());
            if (!TextUtils.isEmpty(pkg)) {
                showBubble(pkg, user);
            }
        }
        return START_STICKY;
    }

    private void showBubble(String pkg, int userId) {
        if (mBubbles.containsKey(pkg)) {
            return;
        }
        // Guard: never bubble SystemUI/Settings, package must exist and
        // be launchable.
        if ("com.android.systemui".equals(pkg)
                || "com.android.settings".equals(pkg)) {
            return;
        }
        final PackageManager pm = getPackageManager();
        final Intent launch = pm.getLaunchIntentForPackage(pkg);
        if (launch == null) {
            Log.w(TAG, "No launch intent for " + pkg);
            return;
        }
        Drawable icon;
        try {
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            icon = pm.getApplicationIcon(info);
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "Package not found: " + pkg);
            return;
        }

        final int size = dp(56);
        final FrameLayout bubble = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xE61C1B20);
        bg.setStroke(dp(2), 0xFF4D8DFF);
        bubble.setBackground(bg);
        bubble.setElevation(dp(6));

        ImageView iconView = new ImageView(this);
        iconView.setImageDrawable(icon);
        int pad = dp(10);
        iconView.setPadding(pad, pad, pad, pad);
        bubble.addView(iconView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        final WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = getResources().getDisplayMetrics().widthPixels - size - dp(12);
        params.y = dp(160) + mBubbles.size() * (size + dp(12));

        bubble.setOnTouchListener(new BubbleTouchListener(pkg, userId, bubble, params));
        try {
            mWindowManager.addView(bubble, params);
            mBubbles.put(pkg, bubble);
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to add bubble for " + pkg, e);
        }
    }

    private void removeBubble(String pkg) {
        View bubble = mBubbles.remove(pkg);
        if (bubble != null) {
            try {
                mWindowManager.removeView(bubble);
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to remove bubble for " + pkg, e);
            }
        }
        if (mBubbles.isEmpty()) {
            stopSelf();
        }
    }

    private void launchFreeform(String pkg, int userId) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        ActivityOptions options = ActivityOptions.makeBasic();
        options.setLaunchWindowingMode(WINDOWING_MODE_FREEFORM);
        try {
            startActivityAsUser(launch, options.toBundle(),
                    UserHandle.of(userId));
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to launch " + pkg, e);
            // Fall back to a normal launch.
            try {
                startActivityAsUser(launch, UserHandle.of(userId));
            } catch (RuntimeException ignored) {
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private class BubbleTouchListener implements View.OnTouchListener {
        private final String mPkg;
        private final int mUserId;
        private final View mBubble;
        private final WindowManager.LayoutParams mParams;
        private final int mTouchSlop;
        private int mDownX;
        private int mDownY;
        private int mStartX;
        private int mStartY;
        private long mDownTime;
        private boolean mDragging;

        BubbleTouchListener(String pkg, int userId, View bubble,
                WindowManager.LayoutParams params) {
            mPkg = pkg;
            mUserId = userId;
            mBubble = bubble;
            mParams = params;
            mTouchSlop = ViewConfiguration.get(XandroidBubbleService.this)
                    .getScaledTouchSlop();
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = (int) event.getRawX();
                    mDownY = (int) event.getRawY();
                    mStartX = mParams.x;
                    mStartY = mParams.y;
                    mDownTime = event.getEventTime();
                    mDragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int dx = (int) event.getRawX() - mDownX;
                    int dy = (int) event.getRawY() - mDownY;
                    if (Math.abs(dx) > mTouchSlop || Math.abs(dy) > mTouchSlop) {
                        mDragging = true;
                    }
                    if (mDragging) {
                        mParams.x = mStartX + dx;
                        mParams.y = mStartY + dy;
                        mWindowManager.updateViewLayout(mBubble, mParams);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    long held = event.getEventTime() - mDownTime;
                    int screenH = getResources().getDisplayMetrics().heightPixels;
                    if (mDragging && event.getRawY() > screenH - dp(120)) {
                        // Dragged to bottom X zone: dismiss.
                        removeBubble(mPkg);
                    } else if (!mDragging && held >= 500) {
                        // Long press: dismiss without launching.
                        removeBubble(mPkg);
                    } else if (!mDragging) {
                        // Tap: reopen in freeform.
                        removeBubble(mPkg);
                        launchFreeform(mPkg, mUserId);
                    } else {
                        // Snap to nearest side edge.
                        int screenW = getResources().getDisplayMetrics().widthPixels;
                        mParams.x = (mParams.x + mBubble.getWidth() / 2 < screenW / 2)
                                ? dp(8) : screenW - mBubble.getWidth() - dp(8);
                        mWindowManager.updateViewLayout(mBubble, mParams);
                    }
                    return true;
                default:
                    return false;
            }
        }
    }
}
