/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package com.android.systemui.qs;

import android.animation.ValueAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.view.animation.DecelerateInterpolator;
import android.widget.ScrollView;

/**
 * ScrollView that disallows intercepting for touches that can cause scrolling.
 *
 * Xandroid: when QS is fully expanded in the mixed tile layout, an extra
 * pull down past the top reveals names under the small icon-only tiles and
 * a swipe up hides them again. The gesture is claimed only after the touch
 * slop in the right direction, so tile taps/long-presses, horizontal page
 * swipes, brightness drags and swipe-up-to-collapse (names hidden) keep
 * their existing paths.
 */
public class NonInterceptingScrollView extends ScrollView {

    /** Receives the small-tile name reveal fraction, 0 (hidden) to 1. */
    public interface SmallLabelRevealListener {
        void onSmallLabelReveal(float fraction);
    }

    private final int mTouchSlop;
    private final float mRevealDistancePx;
    private float mDownY;
    private boolean mScrollEnabled = true;

    private SmallLabelRevealListener mRevealListener;
    private boolean mRevealEnabled;
    private boolean mQsFullyExpanded;
    private float mReveal;
    private float mDownX;
    private float mStartReveal;
    private boolean mRevealDragging;
    private boolean mGestureRejected;
    private ValueAnimator mSnapAnimator;

    public NonInterceptingScrollView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mRevealDistancePx = 72f * context.getResources().getDisplayMetrics().density;
    }

    public void setSmallLabelRevealListener(SmallLabelRevealListener listener) {
        mRevealListener = listener;
    }

    /** Only the mixed wide/small layout has nameless small tiles to reveal. */
    public void setSmallLabelRevealEnabled(boolean enabled) {
        mRevealEnabled = enabled;
        if (!enabled) {
            setReveal(0f);
        }
    }

    public void setQsFullyExpanded(boolean fullyExpanded) {
        mQsFullyExpanded = fullyExpanded;
        if (!fullyExpanded) {
            cancelSnap();
            mRevealDragging = false;
            setReveal(0f);
        }
    }

    private void setReveal(float fraction) {
        float clamped = Math.max(0f, Math.min(1f, fraction));
        if (Float.compare(mReveal, clamped) == 0) return;
        mReveal = clamped;
        if (mRevealListener != null) {
            mRevealListener.onSmallLabelReveal(clamped);
        }
    }

    private boolean revealGesturePossible() {
        return mRevealEnabled && mQsFullyExpanded;
    }

    private void cancelSnap() {
        if (mSnapAnimator != null) {
            mSnapAnimator.cancel();
            mSnapAnimator = null;
        }
    }

    private void snapReveal() {
        cancelSnap();
        float target = mReveal >= 0.5f ? 1f : 0f;
        if (Float.compare(mReveal, target) == 0) return;
        mSnapAnimator = ValueAnimator.ofFloat(mReveal, target);
        mSnapAnimator.setDuration(180);
        mSnapAnimator.setInterpolator(new DecelerateInterpolator());
        mSnapAnimator.addUpdateListener(
                animation -> setReveal((Float) animation.getAnimatedValue()));
        mSnapAnimator.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelSnap();
        mRevealDragging = false;
        setReveal(0f);
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (mRevealDragging) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE: {
                    float dy = ev.getY() - mDownY;
                    // Discount the slop already travelled so names do not jump.
                    dy -= Math.signum(dy) * mTouchSlop;
                    setReveal(mStartReveal + dy / mRevealDistancePx);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mRevealDragging = false;
                    snapReveal();
                    return true;
                default:
                    return true;
            }
        }
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (canScrollVertically(1)) {
                    // If we can scroll down, make sure we're not intercepted by the parent
                    final ViewParent parent = getParent();
                    if (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true);
                    }
                } else if (!canScrollVertically(-1)) {
                    // Don't pass on the touch to the view, because scrolling will unconditionally
                    // disallow interception even if we can't scroll.
                    // if a user can't scroll at all, we should never listen to the touch.
                    return false;
                }
                break;
        }
        return super.onTouchEvent(ev);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                mDownX = ev.getX();
                mDownY = ev.getY();
                mStartReveal = mReveal;
                mRevealDragging = false;
                mGestureRejected = false;
                if (revealGesturePossible()) {
                    cancelSnap();
                    // Hold the shade off until the direction is known; it is
                    // released below for every gesture that is not ours, so
                    // swipe-up-to-collapse still reaches it.
                    final ViewParent parent = getParent();
                    if (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true);
                    }
                } else if (canScrollVertically(1)) {
                    // If we can scroll down, make sure non of our parents intercepts us.
                    final ViewParent parent = getParent();
                    if (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (revealGesturePossible() && !mGestureRejected) {
                    float dx = ev.getX() - mDownX;
                    float dy = ev.getY() - mDownY;
                    if (Math.max(Math.abs(dx), Math.abs(dy)) > mTouchSlop) {
                        boolean ours = Math.abs(dy) > Math.abs(dx)
                                && ((dy > 0 && getScrollY() == 0 && mReveal < 1f)
                                        || (dy < 0 && mReveal > 0f));
                        if (ours) {
                            mRevealDragging = true;
                            return true;
                        }
                        mGestureRejected = true;
                        if (!canScrollVertically(1)) {
                            final ViewParent parent = getParent();
                            if (parent != null) {
                                parent.requestDisallowInterceptTouchEvent(false);
                            }
                        }
                    }
                }
                final int y = (int) ev.getY();
                final float yDiff = y - mDownY;
                if (yDiff < -mTouchSlop && !canScrollVertically(1)) {
                    // Don't intercept touches that are overscrolling.
                    return false;
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mGestureRejected = false;
                break;
        }
        return super.onInterceptTouchEvent(ev);
    }

    @Override
    public boolean canScrollVertically(int direction) {
        return mScrollEnabled && super.canScrollVertically(direction);
    }

    @Override
    public boolean canScrollHorizontally(int direction) {
        return mScrollEnabled && super.canScrollHorizontally(direction);
    }

    public int getScrollRange() {
        int scrollRange = 0;
        if (getChildCount() > 0) {
            View child = getChildAt(0);
            scrollRange = Math.max(0,
                    child.getHeight() - (getHeight() - mPaddingBottom - mPaddingTop));
        }
        return scrollRange;
    }

    /**
     * Enable scrolling for this view. Needed because the view might be clipped but still intercepts
     * touches on the lockscreen.
     */
    public void setScrollingEnabled(boolean enabled) {
        mScrollEnabled = enabled;
    }
}
