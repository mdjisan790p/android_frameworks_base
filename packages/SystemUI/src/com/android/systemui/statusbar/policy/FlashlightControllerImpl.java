/*
 * Copyright (C) 2014 The Android Open Source Project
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

package com.android.systemui.statusbar.policy;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.provider.Settings.Secure;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;

import com.android.systemui.dagger.SysUISingleton;
import com.android.systemui.dump.DumpManager;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.lang.ref.WeakReference;
import java.util.ArrayList;

import javax.inject.Inject;

/**
 * Manages the flashlight.
 *
 * Xandroid (Infinix Hot 30i X669C): the rear torch does NOT go
 * through CameraManager.setTorchMode. v15 device evidence at
 * 11%/8% battery: CameraService reported torch ON
 * (onTorchStatusChangedLocked newStatus=2) while the LED stayed
 * dark -- the stock vendor HAL/kernel strobe path silently
 * blocks the rear torch below ~15% battery, the same stock
 * low-battery block the front flash already bypasses. A root
 * write to /sys/class/torch/torch/torch_level lights it at any
 * charge (operator verified), so this controller uses the front
 * flash route: sys.xandroid.rear_torch (0/2, level 2 = high, no
 * Low/High setting) -> root daemon (xandroid-otg-gpu.sh) writes
 * the node and publishes the readback as
 * sys.xandroid.rear_torch_state; Settings.Secure mirror
 * xandroid_rear_torch keeps tile/lockscreen/Extra/power-hold in
 * sync and is corrected by the daemon if a node write fails.
 *
 * Camera conflict: the camera app still owns the LED through
 * the HAL. When the rear camera opens (availability or torch
 * unavailable callback) the daemon torch is turned off so the
 * HAL flash path starts from a clean node. Torch turned on by
 * another app through the HAL is reported as enabled too
 * (mHalEnabled), and setFlashlight(false) clears both routes,
 * so the tile never claims off while the LED is lit or the
 * reverse.
 */
@SysUISingleton
public class FlashlightControllerImpl implements FlashlightController {

    private static final String TAG = "FlashlightController";
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

    private static final int DISPATCH_ERROR = 0;
    private static final int DISPATCH_CHANGED = 1;
    private static final int DISPATCH_AVAILABILITY_CHANGED = 2;

    private static final String ACTION_FLASHLIGHT_CHANGED =
        "com.android.settings.flashlight.action.FLASHLIGHT_CHANGED";

    static final String PROP_REAR_TORCH = "sys.xandroid.rear_torch";
    static final String PROP_REAR_TORCH_STATE = "sys.xandroid.rear_torch_state";
    static final String SECURE_REAR_TORCH = "xandroid_rear_torch";

    private final CameraManager mCameraManager;
    private final Context mContext;
    /** Call {@link #ensureHandler()} before using */
    private Handler mHandler;

    /** Lock on mListeners when accessing */
    private final ArrayList<WeakReference<FlashlightListener>> mListeners = new ArrayList<>(1);

    /** Lock on {@code this} when accessing */
    private boolean mDaemonEnabled;
    /** Lock on {@code this} when accessing */
    private boolean mHalEnabled;

    private String mCameraId;
    private boolean mTorchAvailable;
    private boolean mAvailabilityKnown;

    @Inject
    public FlashlightControllerImpl(Context context, DumpManager dumpManager) {
        mContext = context;
        mCameraManager = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);

        dumpManager.registerDumpable(getClass().getSimpleName(), this);
        mDaemonEnabled = daemonTorchOn();
        ensureHandler();
        // Extra gestures / power-hold / daemon give-up sync all
        // write the Secure mirror; follow it so tile and
        // lockscreen state stay honest whoever toggled.
        mContext.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(SECURE_REAR_TORCH), false,
                mMirrorObserver, UserHandle.USER_ALL);
        tryInitCamera();
    }

    /** Daemon readback is the authority; mirror is the fallback
     *  before the daemon has published a state this boot. */
    private boolean daemonTorchOn() {
        String state = SystemProperties.get(PROP_REAR_TORCH_STATE, "");
        if (!state.isEmpty()) {
            try {
                return Integer.parseInt(state.trim()) != 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return Settings.Secure.getInt(mContext.getContentResolver(),
                SECURE_REAR_TORCH, 0) != 0;
    }

    private void tryInitCamera() {
        try {
            mCameraId = getCameraId();
        } catch (Throwable e) {
            Log.e(TAG, "Couldn't initialize.", e);
            return;
        }

        if (mCameraId != null) {
            ensureHandler();
            mCameraManager.registerTorchCallback(mTorchCallback, mHandler);
            mCameraManager.registerAvailabilityCallback(mAvailabilityCallback, mHandler);
        }
    }

    public synchronized void initFlashLight() {
        if (mCameraId == null) {
            tryInitCamera();
        }
    }

    public void setFlashlight(boolean enabled) {
        boolean pendingError = false;
        boolean changed;
        synchronized (this) {
            boolean wasEnabled = mDaemonEnabled || mHalEnabled;
            if (enabled && mCameraId != null && mAvailabilityKnown && !mTorchAvailable) {
                // Rear camera in use: the HAL owns the LED, do not
                // fight it with a node write.
                Log.w(TAG, "setFlashlight(true) while camera in use, refusing");
                pendingError = true;
            } else if (enabled) {
                if (!writeDaemonTorch(true)) {
                    pendingError = true;
                } else {
                    mDaemonEnabled = true;
                }
            } else {
                writeDaemonTorch(false);
                mDaemonEnabled = false;
                if (mHalEnabled && mCameraId != null) {
                    // Torch lit by another app via the HAL: clear
                    // that route too or the tile would claim off
                    // with the LED still on.
                    try {
                        mCameraManager.setTorchMode(mCameraId, false);
                    } catch (CameraAccessException e) {
                        Log.e(TAG, "Couldn't clear HAL torch mode", e);
                    }
                    mHalEnabled = false;
                }
            }
            changed = wasEnabled != (mDaemonEnabled || mHalEnabled);
        }
        syncSecureEnabled();
        if (changed) {
            dispatchModeChanged(isEnabled());
            mContext.sendBroadcast(new Intent(ACTION_FLASHLIGHT_CHANGED));
        }
        if (pendingError) {
            dispatchError();
        }
    }

    /** Prop request + Secure mirror; daemon writes the node. */
    private boolean writeDaemonTorch(boolean on) {
        try {
            SystemProperties.set(PROP_REAR_TORCH, on ? "2" : "0");
        } catch (Exception e) {
            Log.e(TAG, "set " + PROP_REAR_TORCH + " failed", e);
            return false;
        }
        Settings.Secure.putInt(mContext.getContentResolver(),
                SECURE_REAR_TORCH, on ? 1 : 0);
        return true;
    }

    private void syncSecureEnabled() {
        Settings.Secure.putInt(mContext.getContentResolver(),
                Secure.FLASHLIGHT_ENABLED, isEnabled() ? 1 : 0);
    }

    public boolean hasFlashlight() {
        return mContext.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH);
    }

    public synchronized boolean isEnabled() {
        return mDaemonEnabled || mHalEnabled;
    }

    public synchronized boolean isAvailable() {
        if (mCameraId == null) {
            // Daemon route needs no camera HAL; available once the
            // daemon has published a node readback this boot.
            return !SystemProperties.get(PROP_REAR_TORCH_STATE, "").isEmpty();
        }
        return !mAvailabilityKnown || mTorchAvailable;
    }

    @Override
    public void addCallback(@NonNull FlashlightListener l) {
        synchronized (mListeners) {
            if (mCameraId == null) {
                tryInitCamera();
            }
            cleanUpListenersLocked(l);
            mListeners.add(new WeakReference<>(l));
            l.onFlashlightAvailabilityChanged(isAvailable());
            l.onFlashlightChanged(isEnabled());
        }
    }

    @Override
    public void removeCallback(@NonNull FlashlightListener l) {
        synchronized (mListeners) {
            cleanUpListenersLocked(l);
        }
    }

    private synchronized void ensureHandler() {
        if (mHandler == null) {
            HandlerThread thread = new HandlerThread(TAG, Process.THREAD_PRIORITY_BACKGROUND);
            thread.start();
            mHandler = new Handler(thread.getLooper());
        }
    }

    private String getCameraId() throws CameraAccessException {
        String[] ids = mCameraManager.getCameraIdList();
        for (String id : ids) {
            CameraCharacteristics c = mCameraManager.getCameraCharacteristics(id);
            Boolean flashAvailable = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            Integer lensFacing = c.get(CameraCharacteristics.LENS_FACING);
            if (flashAvailable != null && flashAvailable
                    && lensFacing != null && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        return null;
    }

    private void dispatchModeChanged(boolean enabled) {
        dispatchListeners(DISPATCH_CHANGED, enabled);
    }

    private void dispatchError() {
        dispatchListeners(DISPATCH_CHANGED, false /* argument (ignored) */);
    }

    private void dispatchAvailabilityChanged(boolean available) {
        dispatchListeners(DISPATCH_AVAILABILITY_CHANGED, available);
    }

    private void dispatchListeners(int message, boolean argument) {
        synchronized (mListeners) {
            final int N = mListeners.size();
            boolean cleanup = false;
            for (int i = 0; i < N; i++) {
                FlashlightListener l = mListeners.get(i).get();
                if (l != null) {
                    if (message == DISPATCH_ERROR) {
                        l.onFlashlightError();
                    } else if (message == DISPATCH_CHANGED) {
                        l.onFlashlightChanged(argument);
                    } else if (message == DISPATCH_AVAILABILITY_CHANGED) {
                        l.onFlashlightAvailabilityChanged(argument);
                    }
                } else {
                    cleanup = true;
                }
            }
            if (cleanup) {
                cleanUpListenersLocked(null);
            }
        }
    }

    private void cleanUpListenersLocked(FlashlightListener listener) {
        for (int i = mListeners.size() - 1; i >= 0; i--) {
            FlashlightListener found = mListeners.get(i).get();
            if (found == null || found == listener) {
                mListeners.remove(i);
            }
        }
    }

    private final ContentObserver mMirrorObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange) {
            boolean changed;
            synchronized (FlashlightControllerImpl.this) {
                boolean wasEnabled = mDaemonEnabled || mHalEnabled;
                mDaemonEnabled = Settings.Secure.getInt(
                        mContext.getContentResolver(), SECURE_REAR_TORCH, 0) != 0;
                changed = wasEnabled != (mDaemonEnabled || mHalEnabled);
            }
            if (changed) {
                syncSecureEnabled();
                dispatchModeChanged(isEnabled());
                mContext.sendBroadcast(new Intent(ACTION_FLASHLIGHT_CHANGED));
            }
        }
    };

    /** Rear camera opened/closed: HAL owns the LED while open. */
    private final CameraManager.AvailabilityCallback mAvailabilityCallback =
            new CameraManager.AvailabilityCallback() {
        @Override
        public void onCameraUnavailable(@NonNull String cameraId) {
            if (TextUtils.equals(cameraId, mCameraId)) {
                onRearCameraInUse();
            }
        }

        @Override
        public void onCameraAvailable(@NonNull String cameraId) {
            if (TextUtils.equals(cameraId, mCameraId)) {
                setCameraAvailable(true);
            }
        }
    };

    private void onRearCameraInUse() {
        boolean changed;
        synchronized (this) {
            boolean wasEnabled = mDaemonEnabled || mHalEnabled;
            if (mDaemonEnabled) {
                // Turn the daemon torch off before the camera app
                // drives the same LED through the HAL.
                writeDaemonTorch(false);
                mDaemonEnabled = false;
            }
            mHalEnabled = false;
            changed = wasEnabled != (mDaemonEnabled || mHalEnabled);
        }
        setCameraAvailable(false);
        syncSecureEnabled();
        if (changed) {
            dispatchModeChanged(isEnabled());
            mContext.sendBroadcast(new Intent(ACTION_FLASHLIGHT_CHANGED));
        }
    }

    private void setCameraAvailable(boolean available) {
        boolean changed;
        synchronized (this) {
            changed = !mAvailabilityKnown || mTorchAvailable != available;
            mAvailabilityKnown = true;
            mTorchAvailable = available;
        }
        Settings.Secure.putInt(mContext.getContentResolver(),
                Settings.Secure.FLASHLIGHT_AVAILABLE, available ? 1 : 0);
        if (changed) {
            if (DEBUG) Log.d(TAG, "dispatchAvailabilityChanged(" + available + ")");
            dispatchAvailabilityChanged(available);
        }
    }

    private final CameraManager.TorchCallback mTorchCallback =
            new CameraManager.TorchCallback() {

        @Override
        public void onTorchModeUnavailable(String cameraId) {
            if (TextUtils.equals(cameraId, mCameraId)) {
                onRearCameraInUse();
            }
        }

        @Override
        public void onTorchModeChanged(String cameraId, boolean enabled) {
            if (TextUtils.equals(cameraId, mCameraId)) {
                setCameraAvailable(true);
                boolean changed;
                synchronized (FlashlightControllerImpl.this) {
                    boolean wasEnabled = mDaemonEnabled || mHalEnabled;
                    mHalEnabled = enabled;
                    changed = wasEnabled != (mDaemonEnabled || mHalEnabled);
                }
                syncSecureEnabled();
                if (changed) {
                    if (DEBUG) Log.d(TAG, "dispatchModeChanged(" + isEnabled() + ")");
                    dispatchModeChanged(isEnabled());
                    mContext.sendBroadcast(new Intent(ACTION_FLASHLIGHT_CHANGED));
                }
            }
        }
    };

    public void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        pw.println("FlashlightController state:");

        pw.print("  mCameraId=");
        pw.println(mCameraId);
        pw.print("  mDaemonEnabled=");
        pw.println(mDaemonEnabled);
        pw.print("  mHalEnabled=");
        pw.println(mHalEnabled);
        pw.print("  rear_torch_state=");
        pw.println(SystemProperties.get(PROP_REAR_TORCH_STATE, ""));
        pw.print("  mTorchAvailable=");
        pw.println(mTorchAvailable);
        pw.print("  mAvailabilityKnown=");
        pw.println(mAvailabilityKnown);
    }
}
