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

/**
 * In-process interface used by WindowManager snapshot code.
 *
 * <p>Implementations must be fast and must not perform Binder or disk I/O:
 * callers may hold the window manager global lock.
 *
 * @hide
 */
public abstract class XandroidAppLockInternal {
    /**
     * Returns whether recents must avoid a real snapshot for this package.
     * This is intentionally based on the configured locked-package list, not
     * on whether the package is unlocked at this instant; a real snapshot
     * captured while unlocked would otherwise remain visible after relock.
     */
    public abstract boolean shouldHideTaskSnapshot(String packageName, int userId);
}
