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

    /** First transaction code. Keep these values stable within a build. */
    public static final int TRANSACTION_VALIDATE_TOKEN = IBinder.FIRST_CALL_TRANSACTION;
    public static final int TRANSACTION_UNLOCK_WITH_PIN = IBinder.FIRST_CALL_TRANSACTION + 1;
    public static final int TRANSACTION_UNLOCK_WITH_BIOMETRIC =
            IBinder.FIRST_CALL_TRANSACTION + 2;
    public static final int TRANSACTION_CANCEL = IBinder.FIRST_CALL_TRANSACTION + 3;

    public static final int RESULT_OK = 0;
    public static final int RESULT_INVALID_TOKEN = 1;
    public static final int RESULT_WRONG_PIN = 2;
    public static final int RESULT_LOCKED_OUT = 3;
    public static final int RESULT_NOT_ALLOWED = 4;
    public static final int RESULT_ERROR = 5;

    private XandroidAppLockContract() {
    }
}
