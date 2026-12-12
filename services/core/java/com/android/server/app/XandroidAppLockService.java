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

package com.android.server.app;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.app.IActivityTaskManager;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.app.TaskStackListener;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArraySet;
import android.util.Slog;

import com.android.internal.app.XandroidAppLockContract;
import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.wm.ActivityAssistInfo;
import com.android.server.wm.ActivityInterceptorCallback;
import com.android.server.wm.ActivityTaskManagerInternal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Xandroid App Lock enforcement service.
 *
 * <p>Configuration comes from the Part 1 Settings UI through Settings.Secure:
 * <ul>
 *   <li>{@code app_lock_pin_hash}: {@code saltHex:sha256Hex}</li>
 *   <li>{@code app_lock_master_hash}: {@code saltHex:sha256Hex} for the
 *       optional 10-16 character master password, which also unlocks locked
 *       apps and is the recovery path for a forgotten PIN. A master password
 *       alone does not enable App Lock; enforcement still requires a PIN.</li>
 *   <li>{@code app_lock_packages}: comma-separated package names</li>
 *   <li>{@code app_lock_fingerprint}: int 1/0</li>
 *   <li>{@code app_lock_relock}: 0 every time, 1 two minutes after leaving,
 *       2 after phone lock</li>
 * </ul>
 *
 * <p>Activity starts are intercepted through the framework's existing
 * {@link ActivityInterceptorCallback} mechanism, the same hook used by
 * SyberiaOS/AOSP-Krypton App Lock on Android 12.1. A locked start is replaced
 * with SystemUI's AppLockActivity and the original intent is preserved in a
 * one-shot IntentSender. A TaskStackListener covers tasks that return to the
 * foreground without a fresh activity start (recents, device unlock, split
 * screen visibility changes).
 *
 * <p>Unlock state and one-time tokens live only in this process. SystemUI
 * sends the PIN/master password (or a biometric-success assertion) through a
 * small Binder protocol and verification happens here; there is no
 * persistent "unlocked" Settings value for another app to replay. PIN and
 * master-password failures share one counter and lockout per user/package,
 * so alternating credentials does not multiply the guess budget.
 */
public final class XandroidAppLockService extends SystemService {
    private static final String TAG = "XandroidAppLockService";

    private static final String KEY_PIN_HASH = "app_lock_pin_hash";
    private static final String KEY_MASTER_HASH = "app_lock_master_hash";
    private static final String KEY_PACKAGES = "app_lock_packages";
    private static final String KEY_FINGERPRINT = "app_lock_fingerprint";
    private static final String KEY_RELOCK = "app_lock_relock";

    private static final int RELOCK_EVERY_TIME = 0;
    private static final int RELOCK_AFTER_2_MINUTES = 1;
    private static final int RELOCK_AFTER_PHONE_LOCK = 2;

    private static final long PENDING_TOKEN_TIMEOUT_MS = 5 * 60 * 1000L;
    private static final long UNLOCK_START_GRACE_MS = 15 * 1000L;
    private static final long RELOCK_AFTER_LEAVING_MS = 2 * 60 * 1000L;
    /** Shared by PIN and master-password attempts. */
    private static final int MAX_CREDENTIAL_FAILURES = 5;
    private static final long CREDENTIAL_LOCKOUT_MS = 30 * 1000L;

    private static final Set<String> ALWAYS_EXCLUDED_PACKAGES = new ArraySet<>();
    private static final Set<String> CALL_PACKAGES = new ArraySet<>();

    static {
        ALWAYS_EXCLUDED_PACKAGES.add("android");
        ALWAYS_EXCLUDED_PACKAGES.add("com.android.systemui");
        ALWAYS_EXCLUDED_PACKAGES.add("com.android.settings");
        ALWAYS_EXCLUDED_PACKAGES.add("com.android.permissioncontroller");
        ALWAYS_EXCLUDED_PACKAGES.add("com.android.packageinstaller");
        ALWAYS_EXCLUDED_PACKAGES.add("com.google.android.packageinstaller");

        CALL_PACKAGES.add("com.android.incallui");
        CALL_PACKAGES.add("com.android.phone");
        CALL_PACKAGES.add("com.android.server.telecom");
        CALL_PACKAGES.add("com.android.telecom");
    }

    private final Context mContext;
    private final Object mLock = new Object();
    private final SecureRandom mSecureRandom = new SecureRandom();
    private final HandlerThread mHandlerThread;
    private final Handler mHandler;

    /** Guarded by mLock. */
    private final Map<Integer, Config> mConfigs = new HashMap<>();
    /** Guarded by mLock. Key is userId + ":" + packageName. */
    private final Map<String, PendingUnlock> mPendingUnlocks = new HashMap<>();
    /** Guarded by mLock. Key is userId + ":" + packageName. */
    private final Map<String, UnlockState> mUnlockStates = new HashMap<>();
    /** Guarded by mLock. Key is userId + ":" + packageName. */
    /** Shared PIN + master-password failure state. */
    private final Map<String, CredentialFailureState> mCredentialFailures =
            new HashMap<>();
    /** Guarded by mLock. */
    private final Map<Integer, String> mHomePackages = new HashMap<>();
    /** Guarded by mLock. Packages currently top-visible for the current user. */
    private final Set<String> mTopPackages = new HashSet<>();

    private volatile boolean mKeyguardLocked = true;
    private volatile boolean mScreenOn = true;
    private volatile int mCurrentUserId = UserHandle.USER_SYSTEM;

    private ActivityTaskManagerInternal mAtmInternal;
    private KeyguardManager mKeyguardManager;

    private final Binder mBinder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code < IBinder.FIRST_CALL_TRANSACTION
                    || code > IBinder.LAST_CALL_TRANSACTION) {
                return super.onTransact(code, data, reply, flags);
            }
            data.enforceInterface(XandroidAppLockContract.DESCRIPTOR);
            String packageName = data.readString();
            int userId = data.readInt();
            String token = data.readString();
            boolean hasCredential =
                    code == XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_PIN
                            || code == XandroidAppLockContract
                                    .TRANSACTION_UNLOCK_WITH_MASTER;
            String credential = hasCredential ? data.readString() : null;

            if (!isTrustedCaller()) {
                Slog.w(TAG, "Rejecting app lock transaction from uid "
                        + Binder.getCallingUid());
                writeResult(reply, XandroidAppLockContract.RESULT_NOT_ALLOWED, 0L);
                return true;
            }

            long[] retryAfterMillis = new long[1];
            int result;
            switch (code) {
                case XandroidAppLockContract.TRANSACTION_VALIDATE_TOKEN:
                    result = validateToken(packageName, userId, token)
                            ? XandroidAppLockContract.RESULT_OK
                            : XandroidAppLockContract.RESULT_INVALID_TOKEN;
                    break;
                case XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_PIN:
                    result = unlockWithCredential(packageName, userId, token,
                            credential, false /* master */, retryAfterMillis);
                    break;
                case XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_MASTER:
                    result = unlockWithCredential(packageName, userId, token,
                            credential, true /* master */, retryAfterMillis);
                    break;
                case XandroidAppLockContract.TRANSACTION_UNLOCK_WITH_BIOMETRIC:
                    result = unlockWithBiometric(packageName, userId, token);
                    break;
                case XandroidAppLockContract.TRANSACTION_CANCEL:
                    cancelPending(packageName, userId, token);
                    result = XandroidAppLockContract.RESULT_OK;
                    break;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
            writeResult(reply, result, retryAfterMillis[0]);
            return true;
        }

        private void writeResult(Parcel reply, int result, long retryAfterMillis) {
            reply.writeNoException();
            reply.writeInt(result);
            reply.writeLong(retryAfterMillis);
        }
    };

    private final XandroidAppLockInternal mInternal = new XandroidAppLockInternal() {
        @Override
        public boolean shouldHideTaskSnapshot(String packageName, int userId) {
            if (packageName == null) {
                return false;
            }
            synchronized (mLock) {
                Config config = mConfigs.get(userId);
                return config != null && config.hasPin
                        && config.lockedPackages.contains(packageName);
            }
        }
    };

    private final ActivityInterceptorCallback mInterceptor =
            new ActivityInterceptorCallback() {
                @Override
                public Intent intercept(ActivityInterceptorInfo info) {
                    return interceptActivityStart(info);
                }
            };

    private final TaskStackListener mTaskStackListener = new TaskStackListener() {
        @Override
        public void onTaskStackChanged() {
            mHandler.post(XandroidAppLockService.this::onTaskStackChanged);
        }

        @Override
        public void onActivityUnpinned() {
            mHandler.post(XandroidAppLockService.this::onTaskStackChanged);
        }

        @Override
        public void onActivityPinned(String packageName, int userId, int taskId,
                int rootTaskId) {
            // Picture-in-picture keeps locked content visible after the
            // activity leaves the normal foreground. Re-check immediately;
            // if it is not unlocked, the foreground check will prompt/home.
            mHandler.post(XandroidAppLockService.this::onTaskStackChanged);
        }
    };

    private final ContentObserver mSettingsObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            mHandler.post(() -> reloadKnownConfigs());
        }
    };

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                mScreenOn = false;
                mKeyguardLocked = true;
                handleScreenOffUnlocks();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                mScreenOn = true;
                updateKeyguardState();
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                mScreenOn = true;
                mKeyguardLocked = false;
                mHandler.post(XandroidAppLockService.this::onTaskStackChanged);
            } else if (Intent.ACTION_PACKAGE_REMOVED.equals(action)) {
                if (!intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                    String packageName = intent.getData() != null
                            ? intent.getData().getSchemeSpecificPart() : null;
                    if (packageName != null) {
                        clearPackageState(packageName);
                    }
                }
            }
        }
    };

    public XandroidAppLockService(Context context) {
        super(context);
        mContext = context;
        mHandlerThread = new HandlerThread(TAG);
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());
    }

    @Override
    public void onStart() {
        publishBinderService(XandroidAppLockContract.SERVICE_NAME, mBinder);
        LocalServices.addService(XandroidAppLockInternal.class, mInternal);

        mAtmInternal = LocalServices.getService(ActivityTaskManagerInternal.class);
        mKeyguardManager = mContext.getSystemService(KeyguardManager.class);
        updateKeyguardState();

        if (mAtmInternal != null) {
            mAtmInternal.registerActivityStartInterceptor(
                    ActivityInterceptorCallback.APP_LOCK_ORDERED_ID, mInterceptor);
        } else {
            Slog.e(TAG, "ActivityTaskManagerInternal unavailable; app lock disabled");
        }

        try {
            IActivityTaskManager atm = ActivityTaskManager.getService();
            if (atm != null) {
                atm.registerTaskStackListener(mTaskStackListener);
            }
        } catch (RemoteException e) {
            Slog.e(TAG, "Could not register task stack listener", e);
        }

        ContentResolver resolver = mContext.getContentResolver();
        String[] keys = {KEY_PIN_HASH, KEY_MASTER_HASH, KEY_PACKAGES,
                KEY_FINGERPRINT, KEY_RELOCK};
        for (String key : keys) {
            resolver.registerContentObserver(Settings.Secure.getUriFor(key),
                    false /* notifyForDescendants */, mSettingsObserver,
                    UserHandle.USER_ALL);
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        mContext.registerReceiver(mReceiver, filter);

        IntentFilter packageFilter = new IntentFilter(Intent.ACTION_PACKAGE_REMOVED);
        packageFilter.addDataScheme(IntentFilter.SCHEME_PACKAGE);
        mContext.registerReceiverForAllUsers(mReceiver, packageFilter, null, null);

        // SystemServer starts this service after SettingsProvider is ready.
        // Load synchronously so the interceptor never has an empty-config
        // window once third-party apps can start.
        mCurrentUserId = ActivityManager.getCurrentUser();
        loadConfig(mCurrentUserId);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == PHASE_ACTIVITY_MANAGER_READY
                || phase == PHASE_THIRD_PARTY_APPS_CAN_START) {
            mHandler.post(() -> {
                mCurrentUserId = ActivityManager.getCurrentUser();
                loadConfig(mCurrentUserId);
                updateKeyguardState();
                onTaskStackChanged();
            });
        }
    }

    @Override
    public void onUserStarting(TargetUser user) {
        int userId = user.getUserIdentifier();
        mHandler.post(() -> loadConfig(userId));
    }

    @Override
    public void onUserSwitching(TargetUser from, TargetUser to) {
        int userId = to.getUserIdentifier();
        mCurrentUserId = userId;
        synchronized (mLock) {
            mTopPackages.clear();
        }
        mHandler.post(() -> {
            loadConfig(userId);
            updateKeyguardState();
            onTaskStackChanged();
        });
    }

    @Override
    public void onUserStopping(TargetUser user) {
        clearUserState(user.getUserIdentifier(), true /* removeConfig */);
    }

    private Intent interceptActivityStart(ActivityInterceptorCallback.ActivityInterceptorInfo info) {
        if (info == null || info.aInfo == null || info.intent == null) {
            return null;
        }
        String packageName = info.aInfo.packageName;
        int userId = info.userId;
        if (packageName == null || isExcluded(packageName, info)) {
            return null;
        }

        String token;
        boolean fingerprintEnabled;
        boolean masterEnabled;
        synchronized (mLock) {
            Config config = mConfigs.get(userId);
            if (config == null || !config.hasPin
                    || !config.lockedPackages.contains(packageName)) {
                return null;
            }
            if (isUnlockedLocked(packageName, userId)) {
                return null;
            }
            token = getOrCreatePendingTokenLocked(packageName, userId);
            fingerprintEnabled = config.fingerprintEnabled;
            masterEnabled = config.hasMaster;
        }

        if (mAtmInternal == null) {
            return null;
        }
        Intent originalIntent = new Intent(info.intent);
        android.os.Bundle options = info.checkedOptions != null
                ? info.checkedOptions.toBundle()
                : ActivityOptions.makeBasic().toBundle();
        IBinder senderBinder = mAtmInternal.getIntentSender(
                ActivityManager.INTENT_SENDER_ACTIVITY,
                info.callingPackage,
                info.callingFeatureId,
                info.realCallingUid,
                userId,
                null /* token */,
                null /* resultWho */,
                0 /* requestCode */,
                new Intent[] {originalIntent},
                new String[] {info.resolvedType},
                PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_ONE_SHOT
                        | PendingIntent.FLAG_IMMUTABLE,
                options);
        if (senderBinder == null) {
            Slog.e(TAG, "Could not create target IntentSender for " + packageName);
            return null;
        }

        return createLockIntent(packageName, userId, token,
                new IntentSender(senderBinder), fingerprintEnabled, masterEnabled);
    }

    private Intent createLockIntent(String packageName, int userId, String token,
            IntentSender targetSender, boolean fingerprintEnabled,
            boolean masterEnabled) {
        Intent intent = new Intent();
        intent.setComponent(XandroidAppLockContract.LOCK_ACTIVITY);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(XandroidAppLockContract.EXTRA_PACKAGE_NAME, packageName);
        intent.putExtra(XandroidAppLockContract.EXTRA_USER_ID, userId);
        intent.putExtra(XandroidAppLockContract.EXTRA_TOKEN, token);
        intent.putExtra(XandroidAppLockContract.EXTRA_FINGERPRINT_ENABLED,
                fingerprintEnabled);
        intent.putExtra(XandroidAppLockContract.EXTRA_MASTER_ENABLED, masterEnabled);
        if (targetSender != null) {
            intent.putExtra(XandroidAppLockContract.EXTRA_TARGET_INTENT_SENDER,
                    targetSender);
        }
        return intent;
    }

    private boolean isExcluded(String packageName,
            ActivityInterceptorCallback.ActivityInterceptorInfo info) {
        if (ALWAYS_EXCLUDED_PACKAGES.contains(packageName)) {
            return true;
        }
        if (info.intent.hasCategory(Intent.CATEGORY_HOME)
                || Intent.ACTION_MAIN.equals(info.intent.getAction())
                        && info.intent.hasCategory(Intent.CATEGORY_HOME)) {
            return true;
        }
        synchronized (mLock) {
            if (packageName.equals(mHomePackages.get(info.userId))) {
                return true;
            }
        }
        if (CALL_PACKAGES.contains(packageName)) {
            return true;
        }
        String className = info.aInfo.name != null ? info.aInfo.name : "";
        boolean dialerPackage = "com.android.dialer".equals(packageName)
                || "com.google.android.dialer".equals(packageName);
        if (dialerPackage && (className.contains("InCall")
                || className.contains("CallActivity"))) {
            return true;
        }
        String action = info.intent.getAction();
        return Intent.ACTION_CALL_EMERGENCY.equals(action)
                || "android.intent.action.CALL_EMERGENCY".equals(action);
    }

    private void onTaskStackChanged() {
        if (mAtmInternal == null) {
            return;
        }
        int userId = ActivityManager.getCurrentUser();
        mCurrentUserId = userId;
        synchronized (mLock) {
            if (!mConfigs.containsKey(userId)) {
                // Avoid a stale empty config after user-switch races. The
                // reload re-runs the foreground check when it completes.
                mHandler.post(() -> {
                    loadConfig(userId);
                    onTaskStackChanged();
                });
            }
        }
        Set<String> currentTop = new HashSet<>();
        List<ActivityAssistInfo> topActivities = mAtmInternal.getTopVisibleActivities();
        if (topActivities != null) {
            for (ActivityAssistInfo assistInfo : topActivities) {
                ComponentName component = mAtmInternal.getActivityName(
                        assistInfo.getActivityToken());
                if (component != null) {
                    currentTop.add(component.getPackageName());
                }
            }
        }

        String packageToPrompt = null;
        String promptToken = null;
        boolean fingerprintEnabled = true;
        boolean masterEnabled = false;
        synchronized (mLock) {
            updateForegroundStatesLocked(userId, currentTop);
            mTopPackages.clear();
            mTopPackages.addAll(currentTop);

            Config config = mConfigs.get(userId);
            if (config == null || !config.hasPin || mKeyguardLocked || !mScreenOn) {
                return;
            }
            for (String packageName : currentTop) {
                if (ALWAYS_EXCLUDED_PACKAGES.contains(packageName)
                        || CALL_PACKAGES.contains(packageName)
                        || packageName.equals(mHomePackages.get(userId))) {
                    continue;
                }
                if (!config.lockedPackages.contains(packageName)) {
                    continue;
                }
                if (isUnlockedLocked(packageName, userId)) {
                    continue;
                }
                String key = stateKey(userId, packageName);
                if (mPendingUnlocks.containsKey(key)) {
                    continue;
                }
                packageToPrompt = packageName;
                promptToken = getOrCreatePendingTokenLocked(packageName, userId);
                fingerprintEnabled = config.fingerprintEnabled;
                masterEnabled = config.hasMaster;
                break;
            }
        }

        if (packageToPrompt != null) {
            Intent intent = createLockIntent(packageToPrompt, userId, promptToken,
                    null /* targetSender */, fingerprintEnabled, masterEnabled);
            try {
                mContext.startActivityAsUser(intent, UserHandle.of(userId));
            } catch (RuntimeException e) {
                Slog.e(TAG, "Could not start app lock prompt for "
                        + packageToPrompt, e);
                cancelPending(packageToPrompt, userId, promptToken);
                mAtmInternal.startHomeActivity(userId, "xandroid-app-lock-failed");
            }
        }
    }

    private void updateForegroundStatesLocked(int userId, Set<String> currentTop) {
        // Transient system surfaces (biometric prompt, permission dialog)
        // should not count as leaving the unlocked app. Home is deliberately
        // not in this set: going Home is a real leave for relock purposes.
        boolean onlyTransientSystemSurface = !currentTop.isEmpty();
        for (String packageName : currentTop) {
            if (!"com.android.systemui".equals(packageName)
                    && !"com.android.permissioncontroller".equals(packageName)
                    && !"com.google.android.permissioncontroller".equals(packageName)) {
                onlyTransientSystemSurface = false;
                break;
            }
        }
        if (onlyTransientSystemSurface) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        Config config = mConfigs.get(userId);
        int relockMode = config != null ? config.relockMode : RELOCK_EVERY_TIME;
        Set<String> keysToRemove = new HashSet<>();
        for (Map.Entry<String, UnlockState> entry : mUnlockStates.entrySet()) {
            UnlockState state = entry.getValue();
            if (state.userId != userId || !state.unlocked) {
                continue;
            }
            boolean foreground = currentTop.contains(state.packageName);
            if (foreground) {
                state.foreground = true;
                state.expiryElapsedRealtime = Long.MAX_VALUE;
            } else if (state.foreground) {
                state.foreground = false;
                if (relockMode == RELOCK_EVERY_TIME) {
                    keysToRemove.add(entry.getKey());
                } else if (relockMode == RELOCK_AFTER_2_MINUTES) {
                    state.expiryElapsedRealtime = now + RELOCK_AFTER_LEAVING_MS;
                } else {
                    state.expiryElapsedRealtime = Long.MAX_VALUE;
                }
            } else if (state.expiryElapsedRealtime != Long.MAX_VALUE
                    && now >= state.expiryElapsedRealtime) {
                keysToRemove.add(entry.getKey());
            }
        }
        for (String key : keysToRemove) {
            mUnlockStates.remove(key);
        }
    }

    private boolean isUnlockedLocked(String packageName, int userId) {
        String key = stateKey(userId, packageName);
        UnlockState state = mUnlockStates.get(key);
        if (state == null || !state.unlocked) {
            return false;
        }
        if (state.expiryElapsedRealtime != Long.MAX_VALUE
                && SystemClock.elapsedRealtime() >= state.expiryElapsedRealtime) {
            mUnlockStates.remove(key);
            return false;
        }
        return true;
    }

    private String getOrCreatePendingTokenLocked(String packageName, int userId) {
        String key = stateKey(userId, packageName);
        long now = SystemClock.elapsedRealtime();
        PendingUnlock pending = mPendingUnlocks.get(key);
        if (pending != null && now - pending.createdElapsedRealtime
                <= PENDING_TOKEN_TIMEOUT_MS) {
            pending.createdElapsedRealtime = now;
            return pending.token;
        }
        byte[] tokenBytes = new byte[16];
        mSecureRandom.nextBytes(tokenBytes);
        String token = toHex(tokenBytes);
        mPendingUnlocks.put(key, new PendingUnlock(packageName, userId, token, now));
        return token;
    }

    private boolean validateToken(String packageName, int userId, String token) {
        synchronized (mLock) {
            return getValidPendingLocked(packageName, userId, token) != null;
        }
    }

    /**
     * Verifies a PIN ({@code master == false}) or the master password
     * ({@code master == true}) against its salted hash. Both credentials
     * share {@link #mCredentialFailures}: one counter and one lockout per
     * user/package, whichever credential was mistyped.
     */
    private int unlockWithCredential(String packageName, int userId, String token,
            String credential, boolean master, long[] retryAfterMillis) {
        synchronized (mLock) {
            PendingUnlock pending = getValidPendingLocked(packageName, userId, token);
            if (pending == null) {
                return XandroidAppLockContract.RESULT_INVALID_TOKEN;
            }
            Config config = mConfigs.get(userId);
            String storedHash = config == null ? null
                    : (master ? config.masterHash : config.pinHash);
            if (TextUtils.isEmpty(storedHash)) {
                // No such credential configured (for example, master unlock
                // attempted before a master password was set). Not counted
                // as a failure: there is nothing to guess against.
                return XandroidAppLockContract.RESULT_NOT_ALLOWED;
            }
            String key = stateKey(userId, packageName);
            CredentialFailureState failures = mCredentialFailures.get(key);
            long now = SystemClock.elapsedRealtime();
            if (failures != null && now < failures.lockoutUntilElapsedRealtime) {
                retryAfterMillis[0] = failures.lockoutUntilElapsedRealtime - now;
                return XandroidAppLockContract.RESULT_LOCKED_OUT;
            }
            if (credential == null || !verifyCredential(storedHash, credential)) {
                if (failures == null) {
                    failures = new CredentialFailureState();
                    mCredentialFailures.put(key, failures);
                }
                failures.failedAttempts++;
                if (failures.failedAttempts >= MAX_CREDENTIAL_FAILURES) {
                    failures.lockoutUntilElapsedRealtime =
                            now + CREDENTIAL_LOCKOUT_MS;
                    retryAfterMillis[0] = CREDENTIAL_LOCKOUT_MS;
                    return XandroidAppLockContract.RESULT_LOCKED_OUT;
                }
                return master ? XandroidAppLockContract.RESULT_WRONG_MASTER
                        : XandroidAppLockContract.RESULT_WRONG_PIN;
            }
            mCredentialFailures.remove(key);
            completeUnlockLocked(pending);
            return XandroidAppLockContract.RESULT_OK;
        }
    }

    private int unlockWithBiometric(String packageName, int userId, String token) {
        synchronized (mLock) {
            PendingUnlock pending = getValidPendingLocked(packageName, userId, token);
            if (pending == null) {
                return XandroidAppLockContract.RESULT_INVALID_TOKEN;
            }
            Config config = mConfigs.get(userId);
            if (config == null || !config.fingerprintEnabled) {
                return XandroidAppLockContract.RESULT_NOT_ALLOWED;
            }
            mCredentialFailures.remove(stateKey(userId, packageName));
            completeUnlockLocked(pending);
            return XandroidAppLockContract.RESULT_OK;
        }
    }

    private void completeUnlockLocked(PendingUnlock pending) {
        String key = stateKey(pending.userId, pending.packageName);
        mPendingUnlocks.remove(key);
        UnlockState state = new UnlockState(pending.packageName, pending.userId);
        state.unlocked = true;
        state.foreground = mTopPackages.contains(pending.packageName)
                && pending.userId == mCurrentUserId;
        state.expiryElapsedRealtime = state.foreground
                ? Long.MAX_VALUE
                : SystemClock.elapsedRealtime() + UNLOCK_START_GRACE_MS;
        mUnlockStates.put(key, state);
    }

    private void cancelPending(String packageName, int userId, String token) {
        synchronized (mLock) {
            PendingUnlock pending = getValidPendingLocked(packageName, userId, token);
            if (pending != null) {
                mPendingUnlocks.remove(stateKey(userId, packageName));
            }
        }
    }

    private PendingUnlock getValidPendingLocked(String packageName, int userId,
            String token) {
        if (packageName == null || token == null) {
            return null;
        }
        String key = stateKey(userId, packageName);
        PendingUnlock pending = mPendingUnlocks.get(key);
        if (pending == null) {
            return null;
        }
        if (SystemClock.elapsedRealtime() - pending.createdElapsedRealtime
                > PENDING_TOKEN_TIMEOUT_MS) {
            mPendingUnlocks.remove(key);
            return null;
        }
        boolean tokenMatches = MessageDigest.isEqual(
                pending.token.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
        return tokenMatches ? pending : null;
    }

    private boolean isTrustedCaller() {
        int callingUid = Binder.getCallingUid();
        if (callingUid == Process.SYSTEM_UID) {
            return true;
        }
        String[] packages = mContext.getPackageManager().getPackagesForUid(callingUid);
        if (packages == null) {
            return false;
        }
        for (String packageName : packages) {
            if ("com.android.systemui".equals(packageName)) {
                return true;
            }
        }
        return false;
    }

    private void reloadKnownConfigs() {
        Set<Integer> userIds = new HashSet<>();
        synchronized (mLock) {
            userIds.addAll(mConfigs.keySet());
        }
        userIds.add(ActivityManager.getCurrentUser());
        for (int userId : userIds) {
            loadConfig(userId);
        }
        onTaskStackChanged();
    }

    private void loadConfig(int userId) {
        ContentResolver resolver = mContext.getContentResolver();
        String pinHash = Settings.Secure.getStringForUser(resolver, KEY_PIN_HASH, userId);
        String masterHash = Settings.Secure.getStringForUser(resolver,
                KEY_MASTER_HASH, userId);
        String packagesValue = Settings.Secure.getStringForUser(resolver, KEY_PACKAGES,
                userId);
        boolean fingerprintEnabled = Settings.Secure.getIntForUser(resolver,
                KEY_FINGERPRINT, 1, userId) != 0;
        int relockMode = Settings.Secure.getIntForUser(resolver, KEY_RELOCK,
                RELOCK_EVERY_TIME, userId);
        if (relockMode < RELOCK_EVERY_TIME || relockMode > RELOCK_AFTER_PHONE_LOCK) {
            relockMode = RELOCK_EVERY_TIME;
        }

        Set<String> lockedPackages = new HashSet<>();
        if (!TextUtils.isEmpty(packagesValue)) {
            for (String packageName : packagesValue.split(",")) {
                String trimmed = packageName.trim();
                if (!trimmed.isEmpty()
                        && !ALWAYS_EXCLUDED_PACKAGES.contains(trimmed)
                        && !CALL_PACKAGES.contains(trimmed)) {
                    lockedPackages.add(trimmed);
                }
            }
        }
        Config newConfig = new Config(pinHash, masterHash, lockedPackages,
                fingerprintEnabled, relockMode);

        String homePackage = null;
        if (mAtmInternal != null) {
            ComponentName home = mAtmInternal.getHomeActivityForUser(userId);
            if (home != null) {
                homePackage = home.getPackageName();
            }
        }

        synchronized (mLock) {
            Config oldConfig = mConfigs.put(userId, newConfig);
            if (homePackage != null) {
                mHomePackages.put(userId, homePackage);
                newConfig.lockedPackages.remove(homePackage);
            }
            if (oldConfig != null
                    && (!TextUtils.equals(oldConfig.pinHash, newConfig.pinHash)
                            || !TextUtils.equals(oldConfig.masterHash,
                                    newConfig.masterHash)
                            || oldConfig.relockMode != newConfig.relockMode)) {
                // Credential or relock-mode change: existing unlocks and
                // pending prompts were granted under the old credential.
                clearUserUnlocksLocked(userId);
            }
            Set<String> keysToRemove = new HashSet<>();
            for (Map.Entry<String, UnlockState> entry : mUnlockStates.entrySet()) {
                UnlockState state = entry.getValue();
                if (state.userId == userId
                        && !newConfig.lockedPackages.contains(state.packageName)) {
                    keysToRemove.add(entry.getKey());
                }
            }
            for (String key : keysToRemove) {
                mUnlockStates.remove(key);
            }
            keysToRemove.clear();
            for (Map.Entry<String, PendingUnlock> entry : mPendingUnlocks.entrySet()) {
                PendingUnlock pending = entry.getValue();
                if (pending.userId == userId
                        && !newConfig.lockedPackages.contains(pending.packageName)) {
                    keysToRemove.add(entry.getKey());
                }
            }
            for (String key : keysToRemove) {
                mPendingUnlocks.remove(key);
            }
        }
    }

    private void handleScreenOffUnlocks() {
        long now = SystemClock.elapsedRealtime();
        synchronized (mLock) {
            Set<String> keysToRemove = new HashSet<>();
            for (Map.Entry<String, UnlockState> entry : mUnlockStates.entrySet()) {
                UnlockState state = entry.getValue();
                Config config = mConfigs.get(state.userId);
                if (config == null) {
                    continue;
                }
                if (config.relockMode == RELOCK_AFTER_PHONE_LOCK
                        || config.relockMode == RELOCK_EVERY_TIME) {
                    // Screen off ends the foreground session. For
                    // "every time" this is a leave; for "after phone lock"
                    // it is the relock event itself.
                    keysToRemove.add(entry.getKey());
                } else if (state.foreground) {
                    state.foreground = false;
                    state.expiryElapsedRealtime = now + RELOCK_AFTER_LEAVING_MS;
                }
            }
            for (String key : keysToRemove) {
                mUnlockStates.remove(key);
            }
            mTopPackages.clear();
        }
    }

    private void clearPackageState(String packageName) {
        synchronized (mLock) {
            mUnlockStates.entrySet().removeIf(
                    entry -> packageName.equals(entry.getValue().packageName));
            mPendingUnlocks.entrySet().removeIf(
                    entry -> packageName.equals(entry.getValue().packageName));
            mCredentialFailures.entrySet().removeIf(
                    entry -> entry.getKey().endsWith(":" + packageName));
        }
        mHandler.post(this::reloadKnownConfigs);
    }

    private void clearUserState(int userId, boolean removeConfig) {
        synchronized (mLock) {
            clearUserUnlocksLocked(userId);
            if (removeConfig) {
                mConfigs.remove(userId);
                mHomePackages.remove(userId);
            }
        }
    }

    private void clearUserUnlocksLocked(int userId) {
        mUnlockStates.entrySet().removeIf(entry -> entry.getValue().userId == userId);
        mPendingUnlocks.entrySet().removeIf(entry -> entry.getValue().userId == userId);
    }

    private void updateKeyguardState() {
        if (mKeyguardManager != null) {
            mKeyguardLocked = mKeyguardManager.isKeyguardLocked();
        }
    }

    private static String stateKey(int userId, String packageName) {
        return userId + ":" + packageName;
    }

    /**
     * Same salted SHA-256 format as Part 1 AppLockUtils, for both the PIN
     * and the master password. Constant-time comparison of the hex digest.
     */
    private static boolean verifyCredential(String storedHash, String credential) {
        if (TextUtils.isEmpty(storedHash) || credential == null) {
            return false;
        }
        String[] parts = storedHash.split(":", 2);
        if (parts.length != 2) {
            return false;
        }
        String candidate = sha256Hex(parts[0] + ":" + credential);
        if (candidate == null) {
            return false;
        }
        return MessageDigest.isEqual(
                candidate.getBytes(StandardCharsets.UTF_8),
                parts[1].getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static final class Config {
        final String pinHash;
        final boolean hasPin;
        final String masterHash;
        final boolean hasMaster;
        final Set<String> lockedPackages;
        final boolean fingerprintEnabled;
        final int relockMode;

        Config(String pinHash, String masterHash, Set<String> lockedPackages,
                boolean fingerprintEnabled, int relockMode) {
            this.pinHash = pinHash;
            this.hasPin = !TextUtils.isEmpty(pinHash);
            this.masterHash = masterHash;
            this.hasMaster = !TextUtils.isEmpty(masterHash);
            this.lockedPackages = lockedPackages;
            this.fingerprintEnabled = fingerprintEnabled;
            this.relockMode = relockMode;
        }
    }

    private static final class PendingUnlock {
        final String packageName;
        final int userId;
        final String token;
        long createdElapsedRealtime;

        PendingUnlock(String packageName, int userId, String token,
                long createdElapsedRealtime) {
            this.packageName = packageName;
            this.userId = userId;
            this.token = token;
            this.createdElapsedRealtime = createdElapsedRealtime;
        }
    }

    private static final class UnlockState {
        final String packageName;
        final int userId;
        boolean unlocked;
        boolean foreground;
        long expiryElapsedRealtime;

        UnlockState(String packageName, int userId) {
            this.packageName = packageName;
            this.userId = userId;
        }
    }

    private static final class CredentialFailureState {
        int failedAttempts;
        long lockoutUntilElapsedRealtime;
    }
}
