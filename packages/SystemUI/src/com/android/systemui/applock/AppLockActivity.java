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

package com.android.systemui.applock;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricManager.Authenticators;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import com.android.internal.app.XandroidAppLockContract;
import com.android.systemui.R;

/**
 * Full-screen App Lock prompt.
 *
 * <p>system_server creates a one-time pending-unlock token when it intercepts
 * a locked package and replaces the launch with this activity. The activity
 * never decides by itself that a package is unlocked: PIN verification,
 * master-password verification, and biometric-success recording all go
 * through the system service Binder. Neither credential is verified (or
 * stored) locally; the master password field is cleared on submit and on
 * mode switch. Only after the service accepts the token does this activity
 * send the original target {@link IntentSender} captured by system_server.
 */
public class AppLockActivity extends Activity {
    private static final String TAG = "XandroidAppLockActivity";
    private static final int PIN_MIN_LENGTH = 4;
    private static final int PIN_MAX_LENGTH = 16;
    private static final int MASTER_MIN_LENGTH = 10;
    private static final int MASTER_MAX_LENGTH = 16;

    private final StringBuilder mPin = new StringBuilder();

    private String mPackageName;
    private String mPackageLabel;
    private int mUserId = UserHandle.USER_NULL;
    private String mToken;
    private IntentSender mTargetIntentSender;
    private boolean mFingerprintEnabled;
    private boolean mMasterEnabled;
    private boolean mMasterMode;
    private boolean mSuccess;
    private boolean mVerifying;
    private boolean mBiometricShowing;
    private boolean mBiometricAttempted;
    private CancellationSignal mBiometricCancellation;

    private TextView mMessageView;
    private TextView mDotsView;
    private Button mFingerprintButton;
    private View mPinContainer;
    private View mMasterContainer;
    private EditText mMasterField;
    private Button mMasterButton;
    private Button mUsePinButton;

    private final BiometricPrompt.AuthenticationCallback mBiometricCallback =
            new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationError(int errorCode, CharSequence errString) {
                    mBiometricShowing = false;
                    // The PIN pad remains available for cancel, lockout and
                    // hardware errors. Do not finish to the locked app.
                    if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                            && errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                            && errorCode
                                    != BiometricPrompt.BIOMETRIC_ERROR_NEGATIVE_BUTTON) {
                        showMessage(errString);
                    }
                }

                @Override
                public void onAuthenticationSucceeded(
                        BiometricPrompt.AuthenticationResult result) {
                    mBiometricShowing = false;
                    completeUnlock(XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_BIOMETRIC,
                            null /* credential */);
                }

                @Override
                public void onAuthenticationFailed() {
                    // A single non-matching finger is not a terminal error;
                    // BiometricPrompt keeps listening until success, cancel
                    // or its own lockout.
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.app_lock_activity);

        if (!readIntent(getIntent())) {
            goHomeAndFinish();
            return;
        }

        bindViews();
        updateDots();
        validateTokenAsync();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!readIntent(intent)) {
            goHomeAndFinish();
            return;
        }
        mPin.setLength(0);
        mMasterMode = false;
        mSuccess = false;
        mVerifying = false;
        mBiometricAttempted = false;
        bindViews();
        updateDots();
        validateTokenAsync();
    }

    @Override
    protected void onResume() {
        super.onResume();
        maybeShowBiometricPrompt();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!mSuccess && !mBiometricShowing && !isChangingConfigurations()
                && !isFinishing()) {
            // Leaving the prompt (Home, recents, another app) abandons this
            // attempt. The locked task remains behind Home/recents and will
            // be intercepted again when brought forward.
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        if (mBiometricCancellation != null) {
            mBiometricCancellation.cancel();
            mBiometricCancellation = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mMasterMode) {
            // Back from the master password field returns to the PIN pad;
            // back on the PIN pad cancels the attempt.
            setMasterMode(false);
            return;
        }
        cancelUnlockAsync();
        goHomeAndFinish();
    }

    private boolean readIntent(Intent intent) {
        if (intent == null) {
            return false;
        }
        mPackageName = intent.getStringExtra(XandroidAppLockContract.EXTRA_PACKAGE_NAME);
        CharSequence label = intent.getCharSequenceExtra(
                XandroidAppLockContract.EXTRA_PACKAGE_LABEL);
        mPackageLabel = TextUtils.isEmpty(label) ? mPackageName : label.toString();
        mUserId = intent.getIntExtra(XandroidAppLockContract.EXTRA_USER_ID,
                UserHandle.USER_NULL);
        mToken = intent.getStringExtra(XandroidAppLockContract.EXTRA_TOKEN);
        mTargetIntentSender = intent.getParcelableExtra(
                XandroidAppLockContract.EXTRA_TARGET_INTENT_SENDER);
        mFingerprintEnabled = intent.getBooleanExtra(
                XandroidAppLockContract.EXTRA_FINGERPRINT_ENABLED, true);
        mMasterEnabled = intent.getBooleanExtra(
                XandroidAppLockContract.EXTRA_MASTER_ENABLED, false);
        return !TextUtils.isEmpty(mPackageName) && !TextUtils.isEmpty(mToken)
                && mUserId != UserHandle.USER_NULL;
    }

    private void bindViews() {
        ImageView iconView = findViewById(R.id.xandroid_app_lock_icon);
        TextView appNameView = findViewById(R.id.xandroid_app_lock_app_name);
        mMessageView = findViewById(R.id.xandroid_app_lock_message);
        mDotsView = findViewById(R.id.xandroid_app_lock_dots);
        mFingerprintButton = findViewById(R.id.xandroid_app_lock_fingerprint);
        mPinContainer = findViewById(R.id.xandroid_app_lock_pin_container);
        mMasterContainer = findViewById(R.id.xandroid_app_lock_master_container);
        mMasterField = findViewById(R.id.xandroid_app_lock_master_field);
        mMasterButton = findViewById(R.id.xandroid_app_lock_master);
        mUsePinButton = findViewById(R.id.xandroid_app_lock_use_pin);

        String label = loadTargetLabel();
        if (!TextUtils.isEmpty(label)) {
            mPackageLabel = label;
        }
        appNameView.setText(mPackageLabel);
        mMessageView.setText(getString(R.string.xandroid_app_lock_enter_pin, mPackageLabel));
        Drawable icon = loadTargetIcon();
        if (icon != null) {
            iconView.setImageDrawable(icon);
            iconView.setVisibility(View.VISIBLE);
        } else {
            iconView.setVisibility(View.GONE);
        }

        int[] digitIds = {
                R.id.xandroid_app_lock_key_0,
                R.id.xandroid_app_lock_key_1,
                R.id.xandroid_app_lock_key_2,
                R.id.xandroid_app_lock_key_3,
                R.id.xandroid_app_lock_key_4,
                R.id.xandroid_app_lock_key_5,
                R.id.xandroid_app_lock_key_6,
                R.id.xandroid_app_lock_key_7,
                R.id.xandroid_app_lock_key_8,
                R.id.xandroid_app_lock_key_9,
        };
        for (int i = 0; i < digitIds.length; i++) {
            final int digit = i;
            Button key = findViewById(digitIds[i]);
            key.setOnClickListener(v -> appendDigit(digit));
        }
        Button delete = findViewById(R.id.xandroid_app_lock_key_delete);
        delete.setOnClickListener(v -> {
            if (!mVerifying && mPin.length() > 0) {
                mPin.deleteCharAt(mPin.length() - 1);
                updateDots();
            }
        });
        Button ok = findViewById(R.id.xandroid_app_lock_key_ok);
        ok.setOnClickListener(v -> submitPin());

        boolean fingerprintAvailable = mFingerprintEnabled && canUseFingerprint();
        mFingerprintButton.setVisibility(fingerprintAvailable ? View.VISIBLE : View.GONE);
        mFingerprintButton.setOnClickListener(v -> {
            mBiometricAttempted = false;
            maybeShowBiometricPrompt();
        });

        mMasterButton.setOnClickListener(v -> setMasterMode(true));
        mUsePinButton.setOnClickListener(v -> setMasterMode(false));
        Button masterUnlock = findViewById(R.id.xandroid_app_lock_master_unlock);
        masterUnlock.setOnClickListener(v -> submitMaster());
        mMasterField.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitMaster();
                return true;
            }
            return false;
        });
        // Applies the current mode (PIN on first bind / new intent) and
        // hides the master option entirely when no master password is set.
        setMasterMode(mMasterMode);
    }

    /**
     * Switches between the PIN pad and the master password field. Both
     * credentials are cleared on every switch so a half-typed PIN or master
     * password never survives into the other mode.
     */
    private void setMasterMode(boolean masterMode) {
        mMasterMode = masterMode && mMasterEnabled;
        mPin.setLength(0);
        updateDots();
        if (mMasterField != null) {
            mMasterField.setText("");
        }
        mPinContainer.setVisibility(mMasterMode ? View.GONE : View.VISIBLE);
        mMasterContainer.setVisibility(mMasterMode ? View.VISIBLE : View.GONE);
        mMasterButton.setVisibility(
                !mMasterMode && mMasterEnabled ? View.VISIBLE : View.GONE);
        mUsePinButton.setVisibility(mMasterMode ? View.VISIBLE : View.GONE);
        if (mMasterMode) {
            mFingerprintButton.setVisibility(View.GONE);
        } else {
            boolean fingerprintAvailable = mFingerprintEnabled && canUseFingerprint();
            mFingerprintButton.setVisibility(
                    fingerprintAvailable ? View.VISIBLE : View.GONE);
        }
        mMessageView.setText(getString(mMasterMode
                ? R.string.xandroid_app_lock_enter_master
                : R.string.xandroid_app_lock_enter_pin, mPackageLabel));
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) {
            if (mMasterMode) {
                mMasterField.requestFocus();
                imm.showSoftInput(mMasterField, InputMethodManager.SHOW_IMPLICIT);
            } else if (mMasterField.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(mMasterField.getWindowToken(), 0);
            }
        }
    }

    private String loadTargetLabel() {
        try {
            Context userContext = createContextAsUser(UserHandle.of(mUserId), 0);
            PackageManager pm = userContext.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(mPackageName, 0))
                    .toString();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return null;
        }
    }

    private Drawable loadTargetIcon() {
        try {
            Context userContext = createContextAsUser(UserHandle.of(mUserId), 0);
            return userContext.getPackageManager().getApplicationIcon(mPackageName);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w(TAG, "Could not load icon for " + mPackageName, e);
            return null;
        }
    }

    private void appendDigit(int digit) {
        if (mVerifying || mPin.length() >= PIN_MAX_LENGTH) {
            return;
        }
        mPin.append(digit);
        updateDots();
    }

    private void updateDots() {
        StringBuilder dots = new StringBuilder();
        for (int i = 0; i < mPin.length(); i++) {
            dots.append('●');
        }
        mDotsView.setText(dots.toString());
    }

    private void submitPin() {
        if (mVerifying) {
            return;
        }
        if (mPin.length() < PIN_MIN_LENGTH) {
            showMessage(getString(R.string.xandroid_app_lock_pin_too_short));
            return;
        }
        String pin = mPin.toString();
        mPin.setLength(0);
        updateDots();
        completeUnlock(XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_PIN, pin);
    }

    private void submitMaster() {
        if (mVerifying) {
            return;
        }
        String master = mMasterField.getText().toString();
        if (master.length() < MASTER_MIN_LENGTH) {
            // Local length check only, like the PIN pad: a too-short entry
            // is not sent, so it cannot burn the shared lockout counter.
            // The password itself is verified only in system_server.
            showMessage(getString(R.string.xandroid_app_lock_master_too_short));
            return;
        }
        if (master.length() > MASTER_MAX_LENGTH) {
            master = master.substring(0, MASTER_MAX_LENGTH);
        }
        mMasterField.setText("");
        completeUnlock(XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_MASTER, master);
    }

    private boolean canUseFingerprint() {
        BiometricManager manager = getSystemService(BiometricManager.class);
        return manager != null
                && manager.canAuthenticate(Authenticators.BIOMETRIC_STRONG)
                        == BiometricManager.BIOMETRIC_SUCCESS;
    }

    private void maybeShowBiometricPrompt() {
        KeyguardManager keyguardManager = getSystemService(KeyguardManager.class);
        if (!mFingerprintEnabled || mBiometricAttempted || mBiometricShowing
                || mSuccess || mVerifying || mMasterMode || !canUseFingerprint()
                || (keyguardManager != null && keyguardManager.isKeyguardLocked())) {
            // Device keyguard takes precedence. onResume runs again after
            // it is dismissed, and only then is the biometric prompt shown.
            return;
        }
        mBiometricAttempted = true;
        mBiometricShowing = true;
        mBiometricCancellation = new CancellationSignal();
        BiometricPrompt prompt = new BiometricPrompt.Builder(this)
                .setTitle(getString(R.string.xandroid_app_lock_fingerprint_title,
                        mPackageLabel))
                .setSubtitle(getString(R.string.xandroid_app_lock_fingerprint_subtitle))
                .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG)
                .setNegativeButton(getString(R.string.xandroid_app_lock_use_pin),
                        getMainExecutor(), (dialog, which) -> {
                            mBiometricShowing = false;
                        })
                .build();
        prompt.authenticate(mBiometricCancellation, getMainExecutor(), mBiometricCallback);
    }

    private void validateTokenAsync() {
        transactAsync(XandroidAppLockContract.TRANSACTION_VALIDATE_TOKEN,
                null /* credential */,
                (result, retryAfterMillis) -> {
                    if (result != XandroidAppLockContract.RESULT_OK && !mSuccess) {
                        Toast.makeText(this, R.string.xandroid_app_lock_unavailable,
                                Toast.LENGTH_SHORT).show();
                        goHomeAndFinish();
                    }
                });
    }

    private void completeUnlock(int transactionCode, String credential) {
        if (mVerifying || mSuccess) {
            return;
        }
        mVerifying = true;
        transactAsync(transactionCode, credential, (result, retryAfterMillis) -> {
            mVerifying = false;
            if (result == XandroidAppLockContract.RESULT_OK) {
                mSuccess = true;
                proceedToTarget();
            } else if (result == XandroidAppLockContract.RESULT_LOCKED_OUT) {
                long seconds = Math.max(1L, (retryAfterMillis + 999L) / 1000L);
                showMessage(getString(R.string.xandroid_app_lock_locked_out, seconds));
            } else if (result == XandroidAppLockContract.RESULT_WRONG_PIN) {
                showMessage(getString(R.string.xandroid_app_lock_wrong_pin));
            } else if (result == XandroidAppLockContract.RESULT_WRONG_MASTER) {
                showMessage(getString(R.string.xandroid_app_lock_wrong_master));
            } else {
                Toast.makeText(this, R.string.xandroid_app_lock_unavailable,
                        Toast.LENGTH_SHORT).show();
                goHomeAndFinish();
            }
        });
    }

    private void cancelUnlockAsync() {
        transactAsync(XandroidAppLockContract.TRANSACTION_CANCEL, null /* credential */,
                (result, retryAfterMillis) -> {
                });
    }

    private interface TransactionCallback {
        void onResult(int result, long retryAfterMillis);
    }

    private void transactAsync(int transactionCode, String credential,
            TransactionCallback callback) {
        final String packageName = mPackageName;
        final int userId = mUserId;
        final String token = mToken;
        new Thread(() -> {
            int result = XandroidAppLockContract.RESULT_ERROR;
            long retryAfterMillis = 0L;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                IBinder service = ServiceManager.getService(
                        XandroidAppLockContract.SERVICE_NAME);
                if (service == null) {
                    throw new RemoteException("App lock service unavailable");
                }
                data.writeInterfaceToken(XandroidAppLockContract.DESCRIPTOR);
                data.writeString(packageName);
                data.writeInt(userId);
                data.writeString(token);
                if (transactionCode
                                == XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_PIN
                        || transactionCode == XandroidAppLockContract
                                .TRANSACTION_UNLOCK_WITH_MASTER) {
                    data.writeString(credential);
                }
                service.transact(transactionCode, data, reply, 0);
                reply.readException();
                result = reply.readInt();
                retryAfterMillis = reply.readLong();
            } catch (RemoteException | RuntimeException e) {
                Log.e(TAG, "App lock transaction failed", e);
            } finally {
                reply.recycle();
                data.recycle();
            }
            final int finalResult = result;
            final long finalRetryAfterMillis = retryAfterMillis;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    callback.onResult(finalResult, finalRetryAfterMillis);
                }
            });
        }, "xandroid-app-lock-binder").start();
    }

    private void proceedToTarget() {
        if (mTargetIntentSender == null) {
            // The locked task was already behind this prompt (for example,
            // after device unlock or a recents relaunch). Finishing reveals
            // it now that system_server has recorded the unlock.
            finish();
            return;
        }
        try {
            mTargetIntentSender.sendIntent(this, 0, null /* intent */,
                    null /* onFinished */, null /* handler */);
            finish();
        } catch (IntentSender.SendIntentException e) {
            Log.e(TAG, "Could not start unlocked target", e);
            goHomeAndFinish();
        }
    }

    private void goHomeAndFinish() {
        if (mSuccess) {
            finish();
            return;
        }
        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            startActivity(home);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not start home", e);
        }
        finish();
    }

    private void showMessage(CharSequence message) {
        if (mMessageView != null && !TextUtils.isEmpty(message)) {
            mMessageView.setText(message);
        }
    }
}
