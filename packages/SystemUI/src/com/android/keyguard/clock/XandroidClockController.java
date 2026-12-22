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
package com.android.keyguard.clock;

import android.Manifest;
import android.app.AlarmManager;
import android.app.WallpaperManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Paint.Style;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.UserHandle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.format.DateFormat;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.android.internal.colorextraction.ColorExtractor;
import com.android.systemui.Dependency;
import com.android.systemui.R;
import com.android.systemui.colorextraction.SysuiColorExtractor;
import com.android.systemui.plugins.ClockPlugin;
import com.android.systemui.statusbar.policy.KeyguardStateController;
import com.android.systemui.util.Utils;

import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Xandroid lock clock, operator redesign: huge centred stacked HH over
 * MM over AM/PM (e.g. 01 / 17 / PM), two-tone condensed digits (hour
 * white, minute and AM/PM grey, no colon), date centred above, and two
 * rounded translucent widget cards below (steps, alarm) split left and
 * right so the centred lock icon sits in the gap between them. The
 * HH+MM+AM/PM block is translated so its centre is the exact screen
 * centre; see centreBigClock() and xandroid_clock_big.xml.
 *
 * This is a builtin {@link ClockPlugin}: {@link ClockManager} returns it when
 * no custom clock face is selected, so it is the default lock clock while the
 * stock face and any other plugin stay selectable through the existing
 * LOCK_SCREEN_CUSTOM_CLOCK_FACE setting.
 *
 * Large form is only shown by the keyguard clock switch when there are
 * no notifications and no active media; with notifications the small
 * centred two-tone HHMM form (small grey AM/PM suffix in 12-hour
 * format, same 64dp box as before) sits above them and the
 * slice/status area (date) stays visible. On AOD (dark amount) the
 * widget cards and date go invisible (layout height is kept, so the
 * digits do not jump) and the digit and AM/PM lines dim, so the large
 * clock does not burn in at full brightness with lit cards; the
 * existing AOD burn-in shift/scale of the large frame still applies.
 *
 * Widget data honesty: next alarm is real ({@link AlarmManager}); steps are
 * real when a step-counter sensor exists and ACTIVITY_RECOGNITION is granted
 * (declared in the SystemUI manifest, default-granted fixed), otherwise "--".
 * Weather/timer cards were removed: no weather provider and no public timer
 * API in this ROM, so they only ever showed permanent placeholders.
 *
 * No resident cost while unlocked: the step sensor and the keyguard-state
 * callback are only registered while the big view is attached, the keyguard
 * is showing and the device is not dozing; everything else updates on the
 * existing keyguard time tick.
 */
public class XandroidClockController implements ClockPlugin {

    private static final String PREFS_NAME = "xandroid_lock_clock";
    private static final String PREF_STEP_DAY = "step_day";
    private static final String PREF_STEP_BASELINE = "step_baseline";

    private final Context mContext;
    private final Resources mResources;
    private final LayoutInflater mLayoutInflater;
    private final SysuiColorExtractor mColorExtractor;
    private final ViewPreviewer mRenderer = new ViewPreviewer();

    // Minute-line grey, shared by the big layout colour and the small
    // clock span so both forms stay the same two-tone.
    private static final int MINUTE_GREY = 0xFFA7ADB5;

    private View mBigView;
    private TextView mBigHour;
    private TextView mBigMinute;
    private TextView mBigAmPm;
    private TextView mDate;
    private View mWidgets;
    private TextView mSteps;
    private TextView mAlarm;

    private View mSmallView;
    private TextView mSmallTime;

    private float mDarkAmount;
    private boolean mBigAttached;
    // Last text pushed to each view: onTimeTick must not setText
    // (layout/invalidate) values that did not change.
    private String mLastHourText;
    private String mLastMinuteText;
    private String mLastAmPmText;
    private String mLastSmallText;
    private String mLastDateText;
    private String mLastAlarmText;
    private boolean mStepSensorRegistered;
    // Cached step prefs/baseline: sensor events must not recreate a
    // device-protected context or re-read SharedPreferences each time.
    private SharedPreferences mStepPrefs;
    private int mStepBaselineDay = -1;
    private long mStepBaseline = -1L;
    private String mLastStepsText;
    private KeyguardStateController mKeyguardStateController;

    private final SensorEventListener mStepListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event.values != null && event.values.length > 0) {
                updateSteps(event.values[0]);
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    private final KeyguardStateController.Callback mKeyguardCallback =
            new KeyguardStateController.Callback() {
                @Override
                public void onKeyguardShowingChanged() {
                    updateStepSensorRegistration();
                    if (isKeyguardShowing()) {
                        updateAll();
                    }
                }
            };

    private final View.OnAttachStateChangeListener mBigAttachListener =
            new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    mBigAttached = true;
                    centreBigClock();
                    registerKeyguardCallback();
                    updateStepSensorRegistration();
                    updateAll();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    mBigAttached = false;
                    updateStepSensorRegistration();
                    unregisterKeyguardCallback();
                }
            };

    public XandroidClockController(Resources res, LayoutInflater inflater,
            SysuiColorExtractor colorExtractor) {
        mResources = res;
        mLayoutInflater = inflater;
        mContext = inflater.getContext();
        mColorExtractor = colorExtractor;
    }

    private void createViews() {
        if (mBigView == null) {
            mBigView = mLayoutInflater.inflate(R.layout.xandroid_clock_big, null);
            mBigView.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START));
            mBigHour = mBigView.findViewById(R.id.xandroid_clock_hour_big);
            mBigMinute = mBigView.findViewById(R.id.xandroid_clock_minute_big);
            mBigAmPm = mBigView.findViewById(R.id.xandroid_clock_ampm_big);
            mDate = mBigView.findViewById(R.id.xandroid_clock_date);
            mWidgets = mBigView.findViewById(R.id.xandroid_clock_widgets);
            mSteps = mBigView.findViewById(R.id.xandroid_clock_steps);
            mAlarm = mBigView.findViewById(R.id.xandroid_clock_alarm);
            // No scaleY stretch: at 292dp the condensed-medium glyphs
            // are already ~213dp tall in their 228dp boxes, and an
            // unstretched glyph stays crisp at this size.
            centreBigClock();
            mBigView.addOnAttachStateChangeListener(mBigAttachListener);
        }
        if (mSmallView == null) {
            mSmallView = mLayoutInflater.inflate(R.layout.xandroid_clock_small, null);
            mSmallView.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START));
            mSmallTime = mSmallView.findViewById(R.id.xandroid_clock_time_small);
            if (mSmallTime != null) {
                // Fixed 64dp box in the layout; mild centre-pivot stretch
                // only, matching the big clock's tall two-tone look.
                mSmallTime.setPivotY(32f * mResources.getDisplayMetrics().density);
                mSmallTime.setScaleY(1.12f);
            }
        }
        applyDarkAmount();
        updateAll();
    }

    @Override
    public void onDestroyView() {
        mBigAttached = false;
        updateStepSensorRegistration();
        unregisterKeyguardCallback();
        if (mBigView != null) {
            mBigView.removeOnAttachStateChangeListener(mBigAttachListener);
        }
        mBigView = null;
        mBigHour = null;
        mBigMinute = null;
        mBigAmPm = null;
        mDate = null;
        mWidgets = null;
        mSteps = null;
        mAlarm = null;
        mSmallView = null;
        mSmallTime = null;
        // Next inflated steps view starts at "--"; forget the last
        // pushed text or setStepsText would skip the first real value.
        mLastStepsText = null;
        mLastHourText = null;
        mLastMinuteText = null;
        mLastAmPmText = null;
        mLastSmallText = null;
        mLastDateText = null;
        mLastAlarmText = null;
    }

    @Override
    public String getName() {
        return "xandroid";
    }

    @Override
    public String getTitle() {
        return mResources.getString(R.string.clock_title_xandroid);
    }

    @Override
    public Bitmap getThumbnail() {
        // Drawn thumbnail (no binary asset): dark tile, huge centred
        // stacked two-tone HH over MM over PM, date above, split cards
        // below.
        int w = 360;
        int h = 640;
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.rgb(24, 28, 40));
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setColor(Color.argb(230, 255, 255, 255));
        paint.setTextSize(26f);
        canvas.drawText("Sat, Dec 19", w / 2f, 84f, paint);
        paint.setTextSize(210f);
        paint.setFakeBoldText(true);
        paint.setColor(Color.WHITE);
        canvas.drawText("01", w / 2f, 252f, paint);
        paint.setColor(MINUTE_GREY);
        canvas.drawText("17", w / 2f, 420f, paint);
        paint.setTextSize(52f);
        canvas.drawText("PM", w / 2f, 486f, paint);
        paint.setFakeBoldText(false);
        paint.setColor(Color.argb(51, 255, 255, 255));
        canvas.drawRoundRect(36f, 516f, 124f, 574f, 16f, 16f, paint);
        canvas.drawRoundRect(236f, 516f, 324f, 574f, 16f, 16f, paint);
        return bitmap;
    }

    @Override
    public Bitmap getPreview(int width, int height) {
        View view = getBigClockView();
        setDarkAmount(0f);
        if (mColorExtractor != null) {
            ColorExtractor.GradientColors colors = mColorExtractor.getColors(
                    WallpaperManager.FLAG_LOCK);
            if (colors != null) {
                setColorPalette(colors.supportsDarkText(),
                        colors.getColorPalette());
            }
        }
        onTimeTick();
        // The root translation centres the block on the real screen;
        // in the preview bitmap the view is laid out at 0,0, so centre
        // it on the preview height instead and restore afterwards.
        float savedTranslationY = view.getTranslationY();
        view.setTranslationY(height / 2f - blockCentreInRootPx());
        Bitmap preview = mRenderer.createPreview(view, width, height);
        view.setTranslationY(savedTranslationY);
        return preview;
    }

    @Override
    public View getView() {
        createViews();
        return mSmallView;
    }

    @Override
    public View getBigClockView() {
        createViews();
        return mBigView;
    }

    @Override
    public int getPreferredY(int totalHeight) {
        // The HH+MM+AM/PM block is centred on the screen centre.
        return totalHeight / 2;
    }

    /**
     * Translate the big clock root so the centre of the HH+MM+AM/PM
     * block sits on the exact screen centre.
     *
     * At rest (keyguard fully expanded, awake) the root's top edge is
     * at clockY + keyguard_large_clock_top_margin on screen, where
     * clockY is the keyguard header height plus
     * keyguard_clock_top_margin (KeyguardClockPositionAlgorithm with a
     * single user; the large frame's top margin is applied by
     * KeyguardClockSwitchController.updateClockLayout). On this panel
     * that is 40 + 40 - 112 = -32dp, the block centre is 292dp below
     * the root top (date 28 + margin 8 + half of 228+228+56), and the
     * screen centre is 403dp, so the translation is +143dp. Swipe-up,
     * QS expansion and AOD burn-in move the whole status view/frame
     * afterwards and are deliberately not compensated here.
     */
    /** Centre of the HH+MM+AM/PM block below the big root's top edge. */
    private int blockCentreInRootPx() {
        return mResources.getDimensionPixelSize(
                        R.dimen.xandroid_clock_date_height)
                + mResources.getDimensionPixelSize(
                        R.dimen.xandroid_clock_date_margin_bottom)
                + (2 * mResources.getDimensionPixelSize(
                                R.dimen.xandroid_clock_big_line_height)
                        + mResources.getDimensionPixelSize(
                                R.dimen.xandroid_clock_ampm_line_height)) / 2;
    }

    private void centreBigClock() {
        if (mBigView == null) {
            return;
        }
        int blockCentreInRoot = blockCentreInRootPx();
        int rootTopOnScreen = Utils.getStatusBarHeaderHeightKeyguard(mContext)
                + mResources.getDimensionPixelSize(R.dimen.keyguard_clock_top_margin)
                + mResources.getDimensionPixelSize(
                        R.dimen.keyguard_large_clock_top_margin);
        int screenCentre = mResources.getDisplayMetrics().heightPixels / 2;
        float translationY = screenCentre - blockCentreInRoot - rootTopOnScreen;
        if (Math.abs(mBigView.getTranslationY() - translationY) > 0.5f) {
            mBigView.setTranslationY(translationY);
        }
    }

    @Override
    public void setStyle(Style style) {
    }

    @Override
    public void setTextColor(int color) {
        // Two-tone white/grey regardless of wallpaper palette; a shadow
        // in the layout keeps it readable on light walls.
    }

    @Override
    public void setColorPalette(boolean supportsDarkText, int[] colorPalette) {
    }

    @Override
    public void setDarkAmount(float darkAmount) {
        boolean wasDozing = mDarkAmount > 0.5f;
        mDarkAmount = darkAmount;
        applyDarkAmount();
        updateStepSensorRegistration();
        if (wasDozing && darkAmount <= 0.5f) {
            // Date/alarm are not refreshed while dozing (invisible
            // on AOD); refresh them the moment they reappear.
            updateAll();
        }
    }

    private void applyDarkAmount() {
        if (mBigView == null) {
            return;
        }
        boolean dozing = mDarkAmount > 0.5f;
        // INVISIBLE, not GONE: the date sits above the digits and the
        // cards below, so removing them would shrink the measured height
        // and make the stacked digits jump on the AOD transition.
        int extrasVisibility = dozing ? View.INVISIBLE : View.VISIBLE;
        if (mWidgets != null) {
            mWidgets.setVisibility(extrasVisibility);
            mWidgets.setAlpha(1f - mDarkAmount);
        }
        if (mDate != null) {
            mDate.setVisibility(extrasVisibility);
            mDate.setAlpha(1f - mDarkAmount);
        }
        // Dim (not hide) both lines on AOD; burn-in shifting/scaling of
        // the large clock frame is handled by the keyguard position code.
        if (mBigHour != null) {
            mBigHour.setAlpha(1f - 0.5f * mDarkAmount);
        }
        if (mBigMinute != null) {
            mBigMinute.setAlpha(1f - 0.5f * mDarkAmount);
        }
        if (mBigAmPm != null) {
            // AM/PM is part of the time, so it dims with the digits on
            // AOD instead of going invisible like the date/cards.
            mBigAmPm.setAlpha(1f - 0.5f * mDarkAmount);
        }
        if (mSmallTime != null) {
            mSmallTime.setAlpha(1f - 0.5f * mDarkAmount);
        }
    }

    @Override
    public void onTimeTick() {
        updateAll();
    }

    @Override
    public void onTimeZoneChanged(TimeZone timeZone) {
        updateAll();
    }

    @Override
    public void onTimeFormatChanged(String timeFormat) {
        updateAll();
    }

    @Override
    public boolean shouldShowStatusArea() {
        // Date is part of the big clock; KeyguardClockSwitchController hides
        // the slice/status area while the large clock is awake and restores
        // it for the small clock and AOD notification icons.
        return false;
    }

    private void updateAll() {
        if (mBigHour == null && mBigMinute == null && mSmallTime == null) {
            return;
        }
        centreBigClock();
        boolean is24Hour = DateFormat.is24HourFormat(mContext);
        Calendar now = Calendar.getInstance();
        String hour = new SimpleDateFormat(is24Hour ? "HH" : "hh",
                Locale.getDefault()).format(now.getTime());
        String minute = new SimpleDateFormat("mm", Locale.getDefault())
                .format(now.getTime());
        CharSequence description = DateFormat.format(
                is24Hour ? "HH:mm" : "h:mm a", now);
        if (mBigHour != null && !hour.equals(mLastHourText)) {
            mLastHourText = hour;
            mBigHour.setText(hour);
            mBigHour.setContentDescription(description);
        }
        if (mBigMinute != null && !minute.equals(mLastMinuteText)) {
            mLastMinuteText = minute;
            mBigMinute.setText(minute);
            if (mBigHour != null) {
                // Hour line carries the full HH:mm description.
                mBigHour.setContentDescription(description);
            }
            // The hour line already carries the full time description.
            mBigMinute.setContentDescription(null);
        }
        // AM/PM line under MM, always Latin AM/PM as specified even if
        // the locale would localise it. In 24-hour format the line is
        // INVISIBLE (not GONE) so the block height and its exact
        // screen centre do not move.
        String amPm = is24Hour ? ""
                : new SimpleDateFormat("a", Locale.US).format(now.getTime())
                        .toUpperCase(Locale.US);
        if (mBigAmPm != null && !amPm.equals(mLastAmPmText)) {
            mLastAmPmText = amPm;
            mBigAmPm.setText(amPm);
            mBigAmPm.setVisibility(is24Hour ? View.INVISIBLE : View.VISIBLE);
            mBigAmPm.setContentDescription(null);
        }
        String smallText = hour + minute + amPm;
        if (mSmallTime != null && !smallText.equals(mLastSmallText)) {
            mLastSmallText = smallText;
            // Same two-tone as the big clock: white hour, grey minute,
            // plus a small grey AM/PM suffix in 12-hour format. The
            // small clock keeps its 64dp box above notifications.
            SpannableStringBuilder small = new SpannableStringBuilder(hour);
            small.append(minute);
            small.setSpan(new ForegroundColorSpan(MINUTE_GREY),
                    hour.length(), small.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (!amPm.isEmpty()) {
                int amPmStart = small.length();
                small.append(' ').append(amPm);
                small.setSpan(new ForegroundColorSpan(MINUTE_GREY),
                        amPmStart, small.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                small.setSpan(new RelativeSizeSpan(0.45f),
                        amPmStart, small.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            mSmallTime.setText(small);
            mSmallTime.setContentDescription(description);
        }
        // Date + alarm cards are INVISIBLE while dozing (AOD):
        // skip their formatting and the AlarmManager binder call
        // until wake (setDarkAmount refreshes on the transition).
        if (mDarkAmount <= 0.5f) {
            if (mDate != null) {
                String date = new SimpleDateFormat("EEE, MMM d",
                        Locale.getDefault()).format(now.getTime());
                if (!date.equals(mLastDateText)) {
                    mLastDateText = date;
                    mDate.setText(date);
                }
            }
            updateAlarm(is24Hour);
        }
    }

    private void updateAlarm(boolean is24Hour) {
        if (mAlarm == null) {
            return;
        }
        String text = "--:--";
        try {
            AlarmManager alarmManager = mContext.getSystemService(AlarmManager.class);
            AlarmManager.AlarmClockInfo info = alarmManager != null
                    ? alarmManager.getNextAlarmClock(UserHandle.USER_CURRENT) : null;
            if (info != null) {
                text = new SimpleDateFormat(is24Hour ? "HH:mm" : "h:mm a",
                        Locale.getDefault()).format(new Date(info.getTriggerTime()));
            }
        } catch (RuntimeException e) {
            // Keep the honest placeholder if the alarm service is unavailable.
            text = "--:--";
        }
        if (!text.equals(mLastAlarmText)) {
            mLastAlarmText = text;
            mAlarm.setText(text);
        }
    }

    private boolean isKeyguardShowing() {
        return mKeyguardStateController != null && mKeyguardStateController.isShowing();
    }

    private void registerKeyguardCallback() {
        if (mKeyguardStateController == null) {
            try {
                mKeyguardStateController = Dependency.get(KeyguardStateController.class);
            } catch (RuntimeException e) {
                mKeyguardStateController = null;
            }
        }
        if (mKeyguardStateController != null) {
            mKeyguardStateController.addCallback(mKeyguardCallback);
        }
    }

    private void unregisterKeyguardCallback() {
        if (mKeyguardStateController != null) {
            mKeyguardStateController.removeCallback(mKeyguardCallback);
        }
    }

    /**
     * Step sensor runs only while the big clock is attached, the keyguard is
     * showing and the device is awake. Nothing stays registered unlocked.
     */
    private void updateStepSensorRegistration() {
        boolean want = mBigAttached && isKeyguardShowing() && mDarkAmount <= 0.5f;
        if (want == mStepSensorRegistered) {
            return;
        }
        SensorManager sensorManager = mContext.getSystemService(SensorManager.class);
        if (sensorManager == null) {
            mStepSensorRegistered = false;
            return;
        }
        if (!want) {
            sensorManager.unregisterListener(mStepListener);
            mStepSensorRegistered = false;
            return;
        }
        if (mContext.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                != PackageManager.PERMISSION_GRANTED) {
            if (mSteps != null) {
                setStepsText("--");
            }
            return;
        }
        Sensor stepCounter = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
        if (stepCounter == null) {
            if (mSteps != null) {
                setStepsText("--");
            }
            return;
        }
        try {
            // maxReportLatencyUs 30s: let the sensor hub batch step
            // events instead of waking the AP for every step; the lock
            // clock only needs the count roughly current. (If the
            // hardware FIFO is smaller, events simply arrive sooner.)
            mStepSensorRegistered = sensorManager.registerListener(
                    mStepListener, stepCounter, SensorManager.SENSOR_DELAY_NORMAL,
                    30_000_000);
        } catch (RuntimeException e) {
            mStepSensorRegistered = false;
            if (mSteps != null) {
                setStepsText("--");
            }
        }
    }

    /**
     * TYPE_STEP_COUNTER is cumulative since reboot. Daily steps are the delta
     * from a baseline stored (device-protected, so it works before first
     * unlock) on the first reading of each day. Steps taken before the first
     * lock-screen reading of the day are therefore not counted.
     */
    private void setStepsText(String text) {
        if (mSteps == null || text.equals(mLastStepsText)) {
            return;
        }
        mLastStepsText = text;
        mSteps.setText(text);
    }

    private void updateSteps(float cumulative) {
        if (mSteps == null) {
            return;
        }
        Calendar now = Calendar.getInstance();
        int day = now.get(Calendar.YEAR) * 1000 + now.get(Calendar.DAY_OF_YEAR);
        long total = (long) cumulative;
        if (mStepBaselineDay != day || mStepBaseline < 0 || total < mStepBaseline) {
            // Cache miss only: new day, reboot (total went backwards)
            // or first reading. Consult the persisted baseline once,
            // then keep prefs + baseline in memory for later events.
            if (mStepPrefs == null) {
                mStepPrefs = mContext.createDeviceProtectedStorageContext()
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
            long baseline = -1L;
            if (mStepPrefs.getInt(PREF_STEP_DAY, -1) == day) {
                baseline = mStepPrefs.getLong(PREF_STEP_BASELINE, -1L);
            }
            if (baseline < 0 || total < baseline) {
                baseline = total;
                mStepPrefs.edit()
                        .putInt(PREF_STEP_DAY, day)
                        .putLong(PREF_STEP_BASELINE, baseline)
                        .apply();
            }
            mStepBaselineDay = day;
            mStepBaseline = baseline;
        }
        long steps = Math.max(0L, total - mStepBaseline);
        setStepsText(NumberFormat.getIntegerInstance(Locale.getDefault()).format(steps));
    }
}
