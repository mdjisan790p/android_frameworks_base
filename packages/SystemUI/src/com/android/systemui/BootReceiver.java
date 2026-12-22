/*
 * Copyright (C) 2011 The Android Open Source Project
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

package com.android.systemui;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;

/**
 * Performs a number of miscellaneous, non-system-critical actions
 * after the system has finished booting.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "SystemUIBootReceiver";
    private Handler mHandler = new Handler();
    private SettingsObserver mSettingsObserver;
    private Context mContext;

    private class SettingsObserver extends ContentObserver {
        SettingsObserver(Handler handler) {
            super(handler);
        }

        void observe() {
            mContext.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                    Settings.Secure.SHOW_CPU_OVERLAY),
                    false, this);
            mContext.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                    Settings.Secure.SHOW_FPS_OVERLAY),
                    false, this);
            update();
        }

        @Override
        public void onChange(boolean selfChange) {
            update();
        }

        public void update() {
            Intent cpuinfo = new Intent(mContext, com.android.systemui.CPUInfoService.class);
            Intent fpsinfo = new Intent(mContext, com.android.systemui.FPSInfoService.class);
            if (Settings.Secure.getInt(mContext.getContentResolver(), Settings.Secure.SHOW_CPU_OVERLAY, 0) != 0) {
                mContext.startService(cpuinfo);
            } else {
                mContext.stopService(cpuinfo);
            }
            if (Settings.Secure.getInt(mContext.getContentResolver(), Settings.Secure.SHOW_FPS_OVERLAY, 0) != 0) {
                mContext.startService(fpsinfo);
            } else {
                mContext.stopService(fpsinfo);
    	    }
        }
    }

    @Override
    public void onReceive(final Context context, Intent intent) {
        try {
            mContext = context;
            if (mSettingsObserver ==  null) {
                mSettingsObserver = new SettingsObserver(mHandler);
                mSettingsObserver.observe();
            }

            // CPU/FPS overlays: SettingsObserver.observe() above already
            // called update(), which starts/stops both from the same
            // keys. The duplicate reads + startService calls that used
            // to sit here did the same work twice on the main thread.

            // Xandroid boot work (Secure reads/writes, service starts,
            // one-time overlay binder call) runs off the main thread:
            // BOOT_COMPLETED is delivered on SystemUI main, and none of
            // this is needed for the first frame. Order inside the
            // thread is unchanged.
            new Thread(() -> {
            // Xandroid: shake / fingerprint double-tap gestures. The
            // service observes its own Settings.Secure action keys and
            // registers nothing while both actions are None, so it is
            // always safe to start.
            // Xandroid front flash does NOT survive reboot (node and
            // sys.xandroid.front_flash reset), but its Secure mirror
            // does: clear it so tile/Extra never show on with the
            // LED off (first tap would otherwise just turn it off).
            if (Settings.Secure.getInt(mContext.getContentResolver(),
                    "xandroid_front_flash", 0) != 0) {
                Settings.Secure.putInt(mContext.getContentResolver(),
                        "xandroid_front_flash", 0);
            }
            // Same for the rear torch daemon route: node and
            // sys.xandroid.rear_torch reset at reboot, Secure
            // mirrors survive; clear them (daemon also does at
            // start) so QS tile/lockscreen never show on dark.
            if (Settings.Secure.getInt(mContext.getContentResolver(),
                    "xandroid_rear_torch", 0) != 0) {
                Settings.Secure.putInt(mContext.getContentResolver(),
                        "xandroid_rear_torch", 0);
            }
            if (Settings.Secure.getInt(mContext.getContentResolver(),
                    Settings.Secure.FLASHLIGHT_ENABLED, 0) != 0) {
                Settings.Secure.putInt(mContext.getContentResolver(),
                        Settings.Secure.FLASHLIGHT_ENABLED, 0);
            }

            // Xandroid: AFA overlay survives reboot if it was on.
            if (Settings.Secure.getInt(mContext.getContentResolver(),
                    "xandroid_afa_overlay", 0) != 0) {
                mContext.startService(new Intent(mContext,
                        com.android.systemui.AFAOverlayService.class));
            }

            // Xandroid: edge sidebar / clipboard history survive
            // reboot only if they were on (default off = not started).
            if (Settings.Secure.getInt(mContext.getContentResolver(),
                    "xandroid_edge_sidebar", 0) != 0) {
                mContext.startService(new Intent(mContext,
                        com.android.systemui.EdgeSidebarService.class));
            }
            if (Settings.Secure.getInt(mContext.getContentResolver(),
                    "xandroid_clipboard_history", 0) != 0) {
                mContext.startService(new Intent(mContext,
                        com.android.systemui.ClipboardHistoryService.class));
            }

            Intent extraFeatures = new Intent(mContext,
                    com.android.systemui.xandroidextra.XandroidExtraFeaturesService.class);
            mContext.startService(extraFeatures);

            // Xandroid v8 one-time navigation repair (v7: only side-back
            // worked, no bottom pill, home/recents dead, QS pulldown dead
            // unlocked). Base config now defaults to gestural, but a
            // carried-over userdata can still hold an enabled 3-button /
            // hidden-hint overlay state that overrides the base. Force
            // gestural + hint ON exactly once (flagged); afterwards the
            // user can switch navigation mode freely in Settings.
            // Also log provisioned/setup state: user_setup_complete=0
            // disables QS expand/home/recents in PhoneWindowManager
            // while back + lockscreen QS still work, so the next boot
            // log settles whether that was part of the v7 state.
            try {
                android.content.ContentResolver resolver =
                        mContext.getContentResolver();
                Log.i(TAG, "Xandroid nav state: user_setup_complete="
                        + Settings.Secure.getInt(resolver,
                                Settings.Secure.USER_SETUP_COMPLETE, -1)
                        + " device_provisioned=" + Settings.Global.getInt(
                                resolver, Settings.Global.DEVICE_PROVISIONED, -1)
                        + " navigation_mode=" + Settings.Secure.getInt(
                                resolver, Settings.Secure.NAVIGATION_MODE, -1));
                if (Settings.Secure.getInt(resolver,
                        "xandroid_nav_gestural_v8", 0) == 0) {
                    // Hint first: NavigationBarInflaterView.updateHint()
                    // re-enables the hidden-pill overlay whenever hint
                    // is off, so it must already be on before the
                    // exclusive gestural overlay is applied.
                    lineageos.providers.LineageSettings.System.putIntForUser(
                            resolver,
                            lineageos.providers.LineageSettings.System
                                    .NAVIGATION_BAR_HINT,
                            1, android.os.UserHandle.USER_CURRENT);
                    android.content.om.IOverlayManager iom =
                            android.content.om.IOverlayManager.Stub.asInterface(
                                    android.os.ServiceManager.getService(
                                            Context.OVERLAY_SERVICE));
                    if (iom != null) {
                        iom.setEnabledExclusiveInCategory(
                                android.view.WindowManagerPolicyConstants
                                        .NAV_BAR_MODE_GESTURAL_OVERLAY,
                                android.os.UserHandle.USER_CURRENT);
                    }
                    Settings.Secure.putInt(resolver,
                            "xandroid_nav_gestural_v8", 1);
                    Log.i(TAG, "Xandroid nav migration applied (gestural+pill)");
                }
            } catch (Exception e) {
                Log.e(TAG, "Xandroid nav migration failed", e);
            }
            }, "XandroidBootReceiver").start();

        } catch (Exception e) {
            Log.e(TAG, "Can't start load average service", e);
        }
    }
}
