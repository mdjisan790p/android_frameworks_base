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

package com.android.internal.app;

import android.content.ComponentName;
import android.os.IBinder;

/**
 * Shared contract between the Xandroid App Lock system service and the
 * SystemUI lock activity.
 *
 * <p>This is deliberately a tiny manual Binder protocol instead of a public
 * AIDL API. The service only accepts transactions from SystemUI (or the
 * system UID), and every unlock attempt also has to present the one-time
 * token created when system_server intercepted the activity start. That
 * keeps unlock state authoritative in system_server and avoids using a
 * persistent Settings value as an unlock signal.
 *
 * <p>Parcel layout for every transaction: interface token, package name
 * (String), user id (int), pending token (String), and -- only for the two
 * credential transactions (PIN and master password) -- the credential
 * (String). Reply: no-exception, result code (int), retry-after millis
 * (long, non-zero only for {@link #RESULT_LOCKED_OUT}).
 *
 * <p>The master password gets its own transaction instead of a credential
 * type flag on the PIN transaction: the parcel shape stays explicit, the
 * PIN path is untouched, and each credential has its own wrong-credential
 * result code so the prompt can name what was mistyped. Both credentials
 * share one failure counter/lockout in system_server.
 *
 * @hide
 */
public final class XandroidAppLockContract {
    public static final String SERVICE_NAME = "xandroid_app_lock";
    public static final String DESCRIPTOR = "com.android.internal.app.XandroidAppLock";

    public static final ComponentName LOCK_ACTIVITY = new ComponentName(
            "com.android.systemui",
            "com.android.systemui.applock.AppLockActivity");

    public static final String EXTRA_PACKAGE_NAME = "xandroid.app_lock.extra.PACKAGE_NAME";
    public static final String EXTRA_PACKAGE_LABEL = "xandroid.app_lock.extra.PACKAGE_LABEL";
    public static final String EXTRA_USER_ID = "xandroid.app_lock.extra.USER_ID";
    public static final String EXTRA_TOKEN = "xandroid.app_lock.extra.TOKEN";
    public static final String EXTRA_TARGET_INTENT_SENDER =
            "xandroid.app_lock.extra.TARGET_INTENT_SENDER";
    public static final String EXTRA_FINGERPRINT_ENABLED =
            "xandroid.app_lock.extra.FINGERPRINT_ENABLED";
    /** Whether a master password is set; the prompt hides its master
     *  password option when this is false so unset-master attempts cannot
     *  burn the shared lockout counter. */
    public static final String EXTRA_MASTER_ENABLED =
            "xandroid.app_lock.extra.MASTER_ENABLED";

    /** First transaction code. Keep these values stable within a build. */
    public static final int TRANSACTION_VALIDATE_TOKEN = IBinder.FIRST_CALL_TRANSACTION;
    public static final int TRANSACTION_UNLOCK_WITH_PIN = IBinder.FIRST_CALL_TRANSACTION + 1;
    public static final int TRANSACTION_UNLOCK_WITH_BIOMETRIC =
            IBinder.FIRST_CALL_TRANSACTION + 2;
    public static final int TRANSACTION_CANCEL = IBinder.FIRST_CALL_TRANSACTION + 3;
    /** Unlock with the 10-16 character master password. Same parcel layout
     *  as {@link #TRANSACTION_UNLOCK_WITH_PIN}, with the master password in
     *  place of the PIN. Verified only in system_server. */
    public static final int TRANSACTION_UNLOCK_WITH_MASTER =
            IBinder.FIRST_CALL_TRANSACTION + 4;

    public static final int RESULT_OK = 0;
    public static final int RESULT_INVALID_TOKEN = 1;
    public static final int RESULT_WRONG_PIN = 2;
    public static final int RESULT_LOCKED_OUT = 3;
    public static final int RESULT_NOT_ALLOWED = 4;
    public static final int RESULT_ERROR = 5;
    public static final int RESULT_WRONG_MASTER = 6;

    private XandroidAppLockContract() {
    }
}
