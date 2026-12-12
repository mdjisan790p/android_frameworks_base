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

package com.android.systemui.xandroidextra;

import android.app.KeyguardManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.fingerprint.FingerprintManager;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.WindowManager;

import com.android.internal.util.ScreenshotHelper;

/**
 * Xandroid extra features: shake and fingerprint double-tap gestures.
 *
 * Each gesture is an action selector in Settings.Secure written by
 * Extra features settings (crDroidSettings):
 *   xandroid_shake_action           String none|torch|screenshot
 *   xandroid_fingerprint_dt_action  String none|torch|screenshot
 * None (the default) means the feature is off: no accelerometer
 * listener and no fingerprint session are registered for it.
 *
 * Legacy boolean keys from the first spec are honoured only when the
 * selector key is absent:
 *   xandroid_torch_shake / xandroid_screenshot_shake
 *   xandroid_torch_fingerprint_dt / xandroid_screenshot_fingerprint_dt
 * Int selector values 0/1/2 are also accepted for the action keys.
 *
 * Power long-press torch is NOT handled here; it lives in
 * PhoneWindowManager (see patches/PhoneWindowManager.java.patch),
 * which already owns the power key and the Lineage torch gesture.
 *
 * Torch goes through CameraManager.setTorchMode, the same path
 * FlashlightControllerImpl and PhoneWindowManager.toggleTorch use.
 * FlashlightControllerImpl's TorchCallback observes the change, so
 * the QS tile and Settings.Secure.FLASHLIGHT_ENABLED stay in sync.
 * FlashlightController itself is a Dagger singleton with no static
 * accessor suitable for a plain Service, so it is not used directly.
 *
 * Screenshot goes through com.android.internal.util.ScreenshotHelper,
 * which binds TakeScreenshotService over Messenger. There is no
 * TAKE_SCREENSHOT broadcast to send.
 *
 * Fingerprint double-tap: FingerprintManager.detectFingerprint is
 * not usable here - FingerprintService only honours it while the
 * user is encrypted/lockdown (keyguard), and rejects it once
 * unlocked. So while the screen is on, the device is unlocked and
 * the action is not None, this service keeps an authenticate()
 * session armed and treats two onAuthenticationSucceeded callbacks
 * within DOUBLE_TAP_WINDOW_MS as a double-tap. Only an enrolled
 * finger counts as a tap. The session is cancelled on screen off,
 * on lock, and when the action becomes None, so keyguard unlock
 * always owns the sensor. If another client (BiometricPrompt, app
 * lock) preempts the session we get FINGERPRINT_ERROR_CANCELED and
 * re-arm after a backoff instead of fighting it immediately.
 */
public class XandroidExtraFeaturesService extends Service {

    private static final String TAG = "XandroidExtra";

    static final String KEY_SHAKE_ACTION = "xandroid_shake_action";
    static final String KEY_FINGERPRINT_DT_ACTION = "xandroid_fingerprint_dt_action";
    static final String KEY_TORCH_SHAKE = "xandroid_torch_shake";
    static final String KEY_SCREENSHOT_SHAKE = "xandroid_screenshot_shake";
    static final String KEY_TORCH_FINGERPRINT_DT = "xandroid_torch_fingerprint_dt";
    static final String KEY_SCREENSHOT_FINGERPRINT_DT = "xandroid_screenshot_fingerprint_dt";

    private static final int ACTION_NONE = 0;
    private static final int ACTION_TORCH = 1;
    private static final int ACTION_SCREENSHOT = 2;

    // Shake: resultant acceleration above this many g counts as a shake.
    private static final float SHAKE_THRESHOLD_G = 3.0f;
    private static final long SHAKE_DEBOUNCE_MS = 1000;
    // Ignore the settling burst right after registering the listener.
    private static final long SHAKE_ARM_DELAY_MS = 500;

    private static final long DOUBLE_TAP_WINDOW_MS = 700;
    // After another fingerprint client preempts us, wait before
    // re-arming so we do not steal the sensor back from a prompt.
    private static final long FINGERPRINT_REARM_BACKOFF_MS = 5000;
    private static final long FINGERPRINT_LOCKOUT_RETRY_MS = 35000;

    private HandlerThread mThread;
    private Handler mHandler;
    private Handler mMainHandler;

    private SensorManager mSensorManager;
    private Sensor mAccelerometer;
    private CameraManager mCameraManager;
    private FingerprintManager mFingerprintManager;
    private KeyguardManager mKeyguardManager;
    private PowerManager mPowerManager;
    private Vibrator mVibrator;
    private ScreenshotHelper mScreenshotHelper;

    private int mShakeAction = ACTION_NONE;
    private int mFingerprintAction = ACTION_NONE;
    private boolean mScreenOn;
    private boolean mShakeRegistered;
    private long mShakeArmedAt;
    private long mLastShakeAt;

    private String mRearFlashCameraId;
    private boolean mTorchEnabled;
    private boolean mTorchCallbackRegistered;

    private CancellationSignal mFingerprintCancel;
    private boolean mFingerprintArmed;
    private long mLastFingerprintTapAt;
    private final Runnable mRearmFingerprint = this::updateRegistrations;

    private final ContentObserver mSettingsObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange) {
            mHandler.post(() -> {
                readSettings();
                updateRegistrations();
            });
        }
    };

    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            mHandler.post(() -> {
                if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    mScreenOn = true;
                } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    mScreenOn = false;
                    mLastFingerprintTapAt = 0;
                }
                // ACTION_USER_PRESENT: just unlocked, fingerprint
                // double-tap may arm now.
                updateRegistrations();
            });
        }
    };

    private final SensorEventListener mShakeListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            final long now = SystemClock.uptimeMillis();
            if (now - mShakeArmedAt < SHAKE_ARM_DELAY_MS
                    || now - mLastShakeAt < SHAKE_DEBOUNCE_MS) {
                return;
            }
            final float x = event.values[0] / SensorManager.GRAVITY_EARTH;
            final float y = event.values[1] / SensorManager.GRAVITY_EARTH;
            final float z = event.values[2] / SensorManager.GRAVITY_EARTH;
            final float gForce = (float) Math.sqrt(x * x + y * y + z * z);
            if (gForce >= SHAKE_THRESHOLD_G) {
                mLastShakeAt = now;
                Log.d(TAG, "shake g=" + gForce + " action=" + mShakeAction);
                performAction(mShakeAction);
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    private final CameraManager.TorchCallback mTorchCallback =
            new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeChanged(String cameraId, boolean enabled) {
            if (TextUtils.equals(cameraId, mRearFlashCameraId)) {
                mTorchEnabled = enabled;
            }
        }

        @Override
        public void onTorchModeUnavailable(String cameraId) {
            if (TextUtils.equals(cameraId, mRearFlashCameraId)) {
                mTorchEnabled = false;
            }
        }
    };

    private final FingerprintManager.AuthenticationCallback mFingerprintCallback =
            new FingerprintManager.AuthenticationCallback() {
        @Override
        public void onAuthenticationSucceeded(
                FingerprintManager.AuthenticationResult result) {
            // Session ends on success; decide tap vs double-tap,
            // then re-arm for the next tap.
            mFingerprintArmed = false;
            mFingerprintCancel = null;
            final long now = SystemClock.uptimeMillis();
            if (mLastFingerprintTapAt != 0
                    && now - mLastFingerprintTapAt <= DOUBLE_TAP_WINDOW_MS) {
                mLastFingerprintTapAt = 0;
                Log.d(TAG, "fingerprint double-tap action=" + mFingerprintAction);
                performAction(mFingerprintAction);
            } else {
                mLastFingerprintTapAt = now;
            }
            mHandler.post(XandroidExtraFeaturesService.this::updateRegistrations);
        }

        @Override
        public void onAuthenticationFailed() {
            // Unenrolled finger or bad read: not a tap. The session
            // stays armed. Repeated failures count toward the
            // fingerprint lockout, same as at the lock screen.
            Log.d(TAG, "fingerprint tap not recognised");
        }

        @Override
        public void onAuthenticationError(int errorCode, CharSequence errString) {
            mFingerprintArmed = false;
            mFingerprintCancel = null;
            Log.d(TAG, "fingerprint session error " + errorCode + ": " + errString);
            if (errorCode == FingerprintManager.FINGERPRINT_ERROR_LOCKOUT
                    || errorCode == FingerprintManager.FINGERPRINT_ERROR_LOCKOUT_PERMANENT) {
                // Do not hammer a locked-out sensor; retry after the
                // lockout window (permanent lockout needs a PIN
                // unlock, after which USER_PRESENT re-arms us anyway).
                scheduleFingerprintRearm(FINGERPRINT_LOCKOUT_RETRY_MS);
            } else if (errorCode == FingerprintManager.FINGERPRINT_ERROR_CANCELED
                    || errorCode == FingerprintManager.FINGERPRINT_ERROR_USER_CANCELED) {
                // Preempted by keyguard / BiometricPrompt / app lock.
                scheduleFingerprintRearm(FINGERPRINT_REARM_BACKOFF_MS);
            } else {
                // Timeout and transient errors: re-arm promptly.
                scheduleFingerprintRearm(500);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mThread = new HandlerThread(TAG, Process.THREAD_PRIORITY_BACKGROUND);
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
        mMainHandler = new Handler(Looper.getMainLooper());

        mSensorManager = getSystemService(SensorManager.class);
        if (mSensorManager != null) {
            mAccelerometer = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }
        mCameraManager = getSystemService(CameraManager.class);
        mFingerprintManager = getSystemService(FingerprintManager.class);
        mKeyguardManager = getSystemService(KeyguardManager.class);
        mPowerManager = getSystemService(PowerManager.class);
        mVibrator = getSystemService(Vibrator.class);
        // ScreenshotHelper registers a receiver in its constructor
        // and never unregisters it; create exactly one instance.
        mScreenshotHelper = new ScreenshotHelper(this);
        mScreenOn = mPowerManager != null && mPowerManager.isInteractive();

        final ContentResolver resolver = getContentResolver();
        for (String key : new String[] {
                KEY_SHAKE_ACTION, KEY_FINGERPRINT_DT_ACTION,
                KEY_TORCH_SHAKE, KEY_SCREENSHOT_SHAKE,
                KEY_TORCH_FINGERPRINT_DT, KEY_SCREENSHOT_FINGERPRINT_DT}) {
            resolver.registerContentObserver(
                    Settings.Secure.getUriFor(key), false, mSettingsObserver,
                    UserHandle.USER_ALL);
        }

        final IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(mScreenReceiver, filter, null, mHandler);

        mHandler.post(() -> {
            readSettings();
            updateRegistrations();
        });
        Log.d(TAG, "created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Idempotent: BootReceiver starts us at boot, sticky restart
        // after a SystemUI process death lands here again.
        if (mHandler != null) {
            mHandler.post(() -> {
                readSettings();
                updateRegistrations();
            });
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        getContentResolver().unregisterContentObserver(mSettingsObserver);
        unregisterReceiver(mScreenReceiver);
        mHandler.removeCallbacks(mRearmFingerprint);
        unregisterShake();
        cancelFingerprint();
        if (mTorchCallbackRegistered && mCameraManager != null) {
            mCameraManager.unregisterTorchCallback(mTorchCallback);
            mTorchCallbackRegistered = false;
        }
        mThread.quitSafely();
        super.onDestroy();
    }

    private void readSettings() {
        final ContentResolver resolver = getContentResolver();
        mShakeAction = readAction(resolver, KEY_SHAKE_ACTION,
                KEY_TORCH_SHAKE, KEY_SCREENSHOT_SHAKE);
        mFingerprintAction = readAction(resolver, KEY_FINGERPRINT_DT_ACTION,
                KEY_TORCH_FINGERPRINT_DT, KEY_SCREENSHOT_FINGERPRINT_DT);
        Log.d(TAG, "shakeAction=" + mShakeAction
                + " fingerprintAction=" + mFingerprintAction);
    }

    private static int readAction(ContentResolver resolver, String actionKey,
            String legacyTorchKey, String legacyScreenshotKey) {
        final String value = Settings.Secure.getString(resolver, actionKey);
        if (value != null) {
            if ("torch".equals(value) || "1".equals(value)) {
                return ACTION_TORCH;
            }
            if ("screenshot".equals(value) || "2".equals(value)) {
                return ACTION_SCREENSHOT;
            }
            // "none", "0" and anything unknown: feature off.
            return ACTION_NONE;
        }
        if (Settings.Secure.getInt(resolver, legacyTorchKey, 0) != 0) {
            return ACTION_TORCH;
        }
        if (Settings.Secure.getInt(resolver, legacyScreenshotKey, 0) != 0) {
            return ACTION_SCREENSHOT;
        }
        return ACTION_NONE;
    }

    /**
     * Register exactly what the current actions need. None means no
     * sensor listener and no fingerprint session for that gesture.
     * Both gestures are screen-on only: shake in a pocket and
     * fingerprint taps on the lock screen must not fire actions,
     * and the accelerometer must not keep the AP awake.
     */
    private void updateRegistrations() {
        if (mShakeAction != ACTION_NONE && mScreenOn) {
            registerShake();
        } else {
            unregisterShake();
        }

        if (mFingerprintAction != ACTION_NONE && mScreenOn && !isKeyguardLocked()) {
            armFingerprint();
        } else {
            cancelFingerprint();
        }
    }

    private boolean isKeyguardLocked() {
        return mKeyguardManager != null && mKeyguardManager.isKeyguardLocked();
    }

    private void registerShake() {
        if (mShakeRegistered || mSensorManager == null || mAccelerometer == null) {
            return;
        }
        mShakeArmedAt = SystemClock.uptimeMillis();
        mShakeRegistered = mSensorManager.registerListener(
                mShakeListener, mAccelerometer, SensorManager.SENSOR_DELAY_GAME, mHandler);
        Log.d(TAG, "shake listener registered=" + mShakeRegistered);
    }

    private void unregisterShake() {
        if (mShakeRegistered && mSensorManager != null) {
            mSensorManager.unregisterListener(mShakeListener);
        }
        mShakeRegistered = false;
    }

    private void armFingerprint() {
        if (mFingerprintArmed || mFingerprintManager == null) {
            return;
        }
        if (!mFingerprintManager.isHardwareDetected()
                || !mFingerprintManager.hasEnrolledFingerprints()) {
            Log.d(TAG, "fingerprint unavailable or nothing enrolled");
            return;
        }
        mFingerprintCancel = new CancellationSignal();
        mFingerprintArmed = true;
        mFingerprintManager.authenticate(null /* crypto */, mFingerprintCancel,
                0 /* flags */, mFingerprintCallback, mHandler);
        Log.d(TAG, "fingerprint session armed");
    }

    private void cancelFingerprint() {
        mHandler.removeCallbacks(mRearmFingerprint);
        if (mFingerprintCancel != null) {
            mFingerprintCancel.cancel();
            mFingerprintCancel = null;
        }
        mFingerprintArmed = false;
        mLastFingerprintTapAt = 0;
    }

    private void scheduleFingerprintRearm(long delayMs) {
        mHandler.removeCallbacks(mRearmFingerprint);
        mHandler.postDelayed(mRearmFingerprint, delayMs);
    }

    private void performAction(int action) {
        switch (action) {
            case ACTION_TORCH:
                toggleTorch();
                break;
            case ACTION_SCREENSHOT:
                takeScreenshot();
                break;
            case ACTION_NONE:
            default:
                // None: do nothing.
                break;
        }
    }

    private void toggleTorch() {
        if (mCameraManager == null) {
            return;
        }
        try {
            final String cameraId = getRearFlashCameraId();
            if (cameraId == null) {
                Log.w(TAG, "no rear flash camera");
                return;
            }
            if (!mTorchCallbackRegistered) {
                mCameraManager.registerTorchCallback(mTorchCallback, mHandler);
                mTorchCallbackRegistered = true;
            }
            mCameraManager.setTorchMode(cameraId, !mTorchEnabled);
            mTorchEnabled = !mTorchEnabled;
            vibrate();
        } catch (CameraAccessException | IllegalArgumentException e) {
            // Camera in use or torch unavailable right now.
            Log.w(TAG, "toggleTorch failed", e);
        }
    }

    private String getRearFlashCameraId() throws CameraAccessException {
        if (mRearFlashCameraId != null) {
            return mRearFlashCameraId;
        }
        for (String id : mCameraManager.getCameraIdList()) {
            final CameraCharacteristics c = mCameraManager.getCameraCharacteristics(id);
            final Boolean flashAvailable = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            final Integer lensFacing = c.get(CameraCharacteristics.LENS_FACING);
            if (flashAvailable != null && flashAvailable
                    && lensFacing != null
                    && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                mRearFlashCameraId = id;
                break;
            }
        }
        return mRearFlashCameraId;
    }

    private void takeScreenshot() {
        if (!mScreenOn) {
            return;
        }
        vibrate();
        mScreenshotHelper.takeScreenshot(
                WindowManager.TAKE_SCREENSHOT_FULLSCREEN,
                true /* hasStatus */, true /* hasNav */,
                WindowManager.ScreenshotSource.SCREENSHOT_OTHER,
                mMainHandler, null /* completionConsumer */);
    }

    private void vibrate() {
        if (mVibrator != null && mVibrator.hasVibrator()) {
            mVibrator.vibrate(VibrationEffect.createOneShot(
                    50, VibrationEffect.DEFAULT_AMPLITUDE));
        }
    }
}
