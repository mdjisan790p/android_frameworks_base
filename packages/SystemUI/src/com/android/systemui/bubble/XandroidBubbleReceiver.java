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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;

/**
 * Receives the freeform-caption minimize broadcast (sent from the app
 * process by DecorCaptionView) and forwards it to XandroidBubbleService.
 *
 * The broadcast is explicit-component. Sender identity is not available to
 * a manifest receiver, so the service validates the package (must exist,
 * must be launchable, never SystemUI/Settings) before showing a bubble.
 * Worst case of a spoofed broadcast is a bubble icon for another app;
 * tapping it only launches that app.
 */
public class XandroidBubbleReceiver extends BroadcastReceiver {

    public static final String ACTION_SHOW =
            "com.android.systemui.action.XANDROID_BUBBLE_SHOW";
    public static final String EXTRA_PACKAGE = "package";
    public static final String EXTRA_USER = "user";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!ACTION_SHOW.equals(intent.getAction())) {
            return;
        }
        final String pkg = intent.getStringExtra(EXTRA_PACKAGE);
        if (TextUtils.isEmpty(pkg)) {
            return;
        }
        final Intent service = new Intent(context, XandroidBubbleService.class);
        service.setAction(XandroidBubbleService.ACTION_SHOW);
        service.putExtra(EXTRA_PACKAGE, pkg);
        service.putExtra(EXTRA_USER, intent.getIntExtra(EXTRA_USER, 0));
        context.startService(service);
    }
}
