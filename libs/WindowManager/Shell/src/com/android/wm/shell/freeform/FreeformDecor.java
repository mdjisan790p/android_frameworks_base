/*
 * Copyright (C) 2026 The Android Open Source Project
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

import static android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
import static android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
import static android.view.WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION;
import static android.view.WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY;
import static android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.os.Binder;
import android.view.Display;
import android.view.IWindow;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.SurfaceSession;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowlessWindowManager;

import com.android.wm.shell.R;

/**
 * Xandroid soft blue glass border for one freeform (floating) task.
 *
 * <p>Android 12 Shell has no WindowDecoration, so this borrows the
 * SplitDecorManager pattern: a {@link SurfaceControlViewHost} whose surface is
 * parented to the freeform task leash owned by {@link FreeformTaskListener}.
 * Because the border is a child of the leash it moves/resizes in the same
 * SurfaceFlinger frame as the task itself -- no overlay window tracking the
 * bounds from SystemUI, so no drag lag and no resident cost while no floating
 * window exists. One instance lives per freeform task and is released when
 * the task vanishes.
 *
 * <p>The view only strokes a rounded ring (glow + main border + inner glass
 * hairline) just inside the task edge; the centre stays transparent and the
 * window is not touchable, so app input is untouched. The matching corner
 * clipping of the app surface itself is done by the listener via
 * {@code SurfaceControl.Transaction#setCornerRadius} on the leash.
 */
class FreeformDecor extends WindowlessWindowManager {
    private static final String TAG = "FreeformDecor";

    private final SurfaceControl mHostLeash;
    private final BorderView mBorderView;
    private SurfaceControl mDecorLeash;
    private SurfaceControlViewHost mViewHost;
    private int mWidth;
    private int mHeight;

    FreeformDecor(Context context, SurfaceControl hostLeash, int cornerRadiusPx) {
        super(context.getResources().getConfiguration(), null /* rootSurface */,
                null /* hostInputToken */);
        mHostLeash = hostLeash;
        mBorderView = new BorderView(context, cornerRadiusPx);
    }

    @Override
    protected void attachToParentSurface(IWindow window, SurfaceControl.Builder b) {
        // Can't set position/layer for the ViewRootImpl surface directly.
        // Create a leash under the task leash to manipulate instead.
        mDecorLeash = new SurfaceControl.Builder(new SurfaceSession())
                .setContainerLayer()
                .setName(TAG)
                .setHidden(true)
                .setParent(mHostLeash)
                .setCallsite("FreeformDecor#attachToParentSurface")
                .build();
        b.setParent(mDecorLeash);
    }

    /** Creates the border view sized to the task. Call once, on shell main thread. */
    void show(Context context, int displayId, int width, int height) {
        if (mViewHost != null || width <= 0 || height <= 0) {
            return;
        }
        final DisplayManager displayManager =
                context.getSystemService(DisplayManager.class);
        Display display = displayManager != null
                ? displayManager.getDisplay(displayId) : null;
        if (display == null && displayManager != null) {
            display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        }
        if (display == null) {
            display = context.getDisplay();
        }
        final Context windowContext = context.createWindowContext(
                display, TYPE_APPLICATION_OVERLAY, null /* options */);
        mViewHost = new SurfaceControlViewHost(windowContext, windowContext.getDisplay(), this);
        mWidth = width;
        mHeight = height;
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                width, height, TYPE_APPLICATION_OVERLAY,
                FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT);
        lp.token = new Binder();
        lp.setTitle(TAG);
        lp.privateFlags |= PRIVATE_FLAG_NO_MOVE_ANIMATION | PRIVATE_FLAG_TRUSTED_OVERLAY;
        mViewHost.setView(mBorderView, lp);
    }

    /** Resizes the border to new task bounds; no-op when the size is unchanged. */
    void resize(int width, int height, int cornerRadiusPx) {
        mBorderView.setCornerRadiusPx(cornerRadiusPx);
        if (mViewHost == null || width <= 0 || height <= 0
                || (width == mWidth && height == mHeight)) {
            return;
        }
        mWidth = width;
        mHeight = height;
        final WindowManager.LayoutParams lp =
                (WindowManager.LayoutParams) mViewHost.getView().getLayoutParams();
        lp.width = width;
        lp.height = height;
        mViewHost.relayout(lp);
    }

    /** Shows the border above the app surface inside the task leash. */
    void applyShow(SurfaceControl.Transaction t) {
        if (mDecorLeash != null) {
            t.setLayer(mDecorLeash, Integer.MAX_VALUE)
                    .setPosition(mDecorLeash, 0, 0)
                    .show(mDecorLeash);
        }
    }

    /** Tears the border down. Safe to call more than once. */
    void release(SurfaceControl.Transaction t) {
        if (mViewHost != null) {
            mViewHost.release();
            mViewHost = null;
        }
        if (mDecorLeash != null) {
            t.remove(mDecorLeash);
            mDecorLeash = null;
        }
    }

    /** Rounded ring only: soft outer glow, main blue border, inner glass hairline. */
    private static class BorderView extends View {
        private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mHairlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private float mCornerRadiusPx;
        private final float mGlowWidthPx;
        private final float mBorderWidthPx;
        private final float mHairlineWidthPx;

        BorderView(Context context, int cornerRadiusPx) {
            super(context);
            mCornerRadiusPx = cornerRadiusPx;
            mGlowWidthPx = context.getResources()
                    .getDimensionPixelSize(R.dimen.freeform_glow_width);
            mBorderWidthPx = context.getResources()
                    .getDimensionPixelSize(R.dimen.freeform_border_width);
            mHairlineWidthPx = Math.max(1f, mBorderWidthPx / 2f);
            mGlowPaint.setStyle(Paint.Style.STROKE);
            mGlowPaint.setStrokeWidth(mGlowWidthPx);
            mGlowPaint.setColor(context.getColor(R.color.freeform_glow_color));
            mBorderPaint.setStyle(Paint.Style.STROKE);
            mBorderPaint.setStrokeWidth(mBorderWidthPx);
            mBorderPaint.setColor(context.getColor(R.color.freeform_border_color));
            mHairlinePaint.setStyle(Paint.Style.STROKE);
            mHairlinePaint.setStrokeWidth(mHairlineWidthPx);
            mHairlinePaint.setColor(context.getColor(R.color.freeform_hairline_color));
            setWillNotDraw(false);
        }

        void setCornerRadiusPx(int cornerRadiusPx) {
            if (mCornerRadiusPx != cornerRadiusPx) {
                mCornerRadiusPx = cornerRadiusPx;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            final float w = getWidth();
            final float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            // Strokes are centred on the path, so inset by half the stroke
            // width to keep the whole ring inside the task bounds (the leash
            // crop would clip anything drawn outside) and shrink the path
            // radius by the same inset so it stays concentric with the
            // corner radius applied to the leash.
            drawRing(canvas, mGlowPaint, mGlowWidthPx / 2f, w, h);
            drawRing(canvas, mBorderPaint, mBorderWidthPx / 2f, w, h);
            drawRing(canvas, mHairlinePaint, mBorderWidthPx + mHairlineWidthPx / 2f, w, h);
        }

        private void drawRing(Canvas canvas, Paint paint, float inset, float w, float h) {
            mRect.set(inset, inset, w - inset, h - inset);
            final float radius = Math.max(0f, mCornerRadiusPx - inset);
            canvas.drawRoundRect(mRect, radius, radius, paint);
        }
    }
}
