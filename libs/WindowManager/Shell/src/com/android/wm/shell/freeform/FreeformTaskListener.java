/*
 * Copyright (C) 2021 The Android Open Source Project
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

package com.android.wm.shell.freeform;

import static android.content.pm.PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT;
import static android.provider.Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT;

import android.app.ActivityManager.RunningTaskInfo;
import android.content.Context;
import android.graphics.Point;
import android.graphics.Rect;
import android.provider.Settings;
import android.util.Slog;
import android.util.SparseArray;
import android.view.SurfaceControl;

import com.android.internal.protolog.common.ProtoLog;
import com.android.wm.shell.R;
import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.SyncTransactionQueue;
import com.android.wm.shell.protolog.ShellProtoLogGroup;

import java.io.PrintWriter;

/**
 * {@link ShellTaskOrganizer.TaskListener} for {@link
 * ShellTaskOrganizer#TASK_LISTENER_TYPE_FREEFORM}.
 */
public class FreeformTaskListener implements ShellTaskOrganizer.TaskListener {
    private static final String TAG = "FreeformTaskListener";

    private final Context mContext;
    private final SyncTransactionQueue mSyncQueue;
    // Xandroid freeform decor: rounded corners + soft blue glass border.
    private final int mCornerRadiusPx;
    private final int mShadowRadiusPx;

    private final SparseArray<State> mTasks = new SparseArray<>();

    private static class State {
        RunningTaskInfo mTaskInfo;
        SurfaceControl mLeash;
        FreeformDecor mDecor;
    }

    public FreeformTaskListener(Context context, SyncTransactionQueue syncQueue) {
        mContext = context;
        mSyncQueue = syncQueue;
        mCornerRadiusPx = context.getResources()
                .getDimensionPixelSize(R.dimen.freeform_corner_radius);
        mShadowRadiusPx = context.getResources()
                .getDimensionPixelSize(R.dimen.freeform_shadow_radius);
    }

    @Override
    public void onTaskAppeared(RunningTaskInfo taskInfo, SurfaceControl leash) {
        if (mTasks.get(taskInfo.taskId) != null) {
            throw new RuntimeException("Task appeared more than once: #" + taskInfo.taskId);
        }
        ProtoLog.v(ShellProtoLogGroup.WM_SHELL_TASK_ORG, "Freeform Task Appeared: #%d",
                taskInfo.taskId);
        final State state = new State();
        state.mTaskInfo = taskInfo;
        state.mLeash = leash;
        mTasks.put(taskInfo.taskId, state);

        final Rect taskBounds = taskInfo.configuration.windowConfiguration.getBounds();
        ensureDecor(state, taskInfo.displayId, taskBounds);
        mSyncQueue.runInSync(t -> {
            Point taskPosition = taskInfo.positionInParent;
            t.setPosition(leash, taskPosition.x, taskPosition.y)
                    .setWindowCrop(leash, taskBounds.width(), taskBounds.height())
                    .setCornerRadius(leash, cornerRadiusFor(taskBounds))
                    .setShadowRadius(leash, mShadowRadiusPx)
                    .show(leash);
            if (state.mDecor != null) {
                state.mDecor.applyShow(t);
            }
        });
    }

    @Override
    public void onTaskVanished(RunningTaskInfo taskInfo) {
        State state = mTasks.get(taskInfo.taskId);
        if (state == null) {
            Slog.e(TAG, "Task already vanished: #" + taskInfo.taskId);
            return;
        }
        ProtoLog.v(ShellProtoLogGroup.WM_SHELL_TASK_ORG, "Freeform Task Vanished: #%d",
                taskInfo.taskId);
        mTasks.remove(taskInfo.taskId);
        if (state.mDecor != null) {
            final FreeformDecor decor = state.mDecor;
            state.mDecor = null;
            mSyncQueue.runInSync(decor::release);
        }
    }

    @Override
    public void onTaskInfoChanged(RunningTaskInfo taskInfo) {
        State state = mTasks.get(taskInfo.taskId);
        if (state == null) {
            throw new RuntimeException(
                    "Task info changed before appearing: #" + taskInfo.taskId);
        }
        ProtoLog.v(ShellProtoLogGroup.WM_SHELL_TASK_ORG, "Freeform Task Info Changed: #%d",
                taskInfo.taskId);
        state.mTaskInfo = taskInfo;

        final Rect taskBounds = taskInfo.configuration.windowConfiguration.getBounds();
        final SurfaceControl leash = state.mLeash;
        ensureDecor(state, taskInfo.displayId, taskBounds);
        if (state.mDecor != null) {
            state.mDecor.resize(taskBounds.width(), taskBounds.height(),
                    (int) cornerRadiusFor(taskBounds));
        }
        mSyncQueue.runInSync(t -> {
            Point taskPosition = taskInfo.positionInParent;
            t.setPosition(leash, taskPosition.x, taskPosition.y)
                    .setWindowCrop(leash, taskBounds.width(), taskBounds.height())
                    .setCornerRadius(leash, cornerRadiusFor(taskBounds))
                    .setShadowRadius(leash, mShadowRadiusPx)
                    .show(leash);
            if (state.mDecor != null) {
                state.mDecor.applyShow(t);
            }
        });
    }

    /** Corner radius capped so a very small floating window stays sane. */
    private float cornerRadiusFor(Rect taskBounds) {
        final int maxRadius = Math.min(taskBounds.width(), taskBounds.height()) / 2;
        return Math.max(0, Math.min(mCornerRadiusPx, maxRadius));
    }

    /**
     * Creates the blue glass border for this task on first use. Decor is
     * cosmetic: any failure is logged and the floating window keeps working
     * with just the rounded corners/shadow on the leash.
     */
    private void ensureDecor(State state, int displayId, Rect taskBounds) {
        if (state.mDecor != null || taskBounds.width() <= 0 || taskBounds.height() <= 0) {
            return;
        }
        try {
            final FreeformDecor decor = new FreeformDecor(mContext, state.mLeash,
                    (int) cornerRadiusFor(taskBounds));
            decor.show(mContext, displayId, taskBounds.width(), taskBounds.height());
            state.mDecor = decor;
        } catch (RuntimeException e) {
            Slog.e(TAG, "Failed to create freeform decor, continuing without border", e);
            state.mDecor = null;
        }
    }

    @Override
    public void dump(PrintWriter pw, String prefix) {
        final String innerPrefix = prefix + "  ";
        pw.println(prefix + this);
        pw.println(innerPrefix + mTasks.size() + " tasks");
    }

    @Override
    public String toString() {
        return TAG;
    }

    /**
     * Checks if freeform support is enabled in system.
     *
     * @param context context used to check settings and package manager.
     * @return {@code true} if freeform is enabled, {@code false} if not.
     */
    public static boolean isFreeformEnabled(Context context) {
        return context.getPackageManager().hasSystemFeature(FEATURE_FREEFORM_WINDOW_MANAGEMENT)
                || Settings.Global.getInt(context.getContentResolver(),
                DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT, 0) != 0;
    }
}
