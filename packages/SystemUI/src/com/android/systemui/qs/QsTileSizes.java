package com.android.systemui.qs;

import android.app.ActivityManager;
import android.content.Context;
import android.provider.Settings;

import java.util.HashSet;
import java.util.Set;

/**
 * Xandroid per-tile QS size overrides. A tile spec listed in the wide set is a
 * 2-unit labelled pill, in the small set a 1-unit round icon tile. Specs in
 * neither set keep the default: the first four tiles wide, the rest small.
 *
 * Also holds the small-tile row count choice (2 or 3 rows per QS page).
 *
 * Values are loaded once and kept in memory: QS measure/layout/squish runs
 * per animation frame and must never hit Settings (binder IPC) on that path.
 * Own writes update the cache directly; {@link #refresh} re-reads once when
 * QS opens so external/user changes are picked up then, not per frame.
 */
public final class QsTileSizes {

    private static final String KEY_WIDE = "xandroid_qs_tile_wide";
    private static final String KEY_SMALL = "xandroid_qs_tile_small";
    private static final String KEY_SMALL_ROWS = "xandroid_qs_small_rows";
    public static final int SMALL_ROWS_DEFAULT = 2;

    private static final Set<String> sWide = new HashSet<>();
    private static final Set<String> sSmall = new HashSet<>();
    private static String sRawWide;
    private static String sRawSmall;
    private static int sSmallRows = SMALL_ROWS_DEFAULT;
    private static volatile boolean sLoaded;
    private static volatile int sVersion;

    private QsTileSizes() {
    }

    public static int getVersion(Context context) {
        // Per-frame caller (PagedTileLayout.setExpansion during the QS
        // swipe): once loaded this must not take the class lock or
        // touch Settings. Only the first load synchronizes.
        if (!sLoaded) {
            synchronized (QsTileSizes.class) {
                ensureLoaded(context);
            }
        }
        return sVersion;
    }

    public static synchronized boolean isWide(Context context, String spec, int defaultIndex) {
        if (spec == null) {
            return defaultIndex >= 0 && defaultIndex < 4;
        }
        ensureLoaded(context);
        if (sWide.contains(spec)) return true;
        if (sSmall.contains(spec)) return false;
        return defaultIndex >= 0 && defaultIndex < 4;
    }

    /** Small-tile rows per QS page: 2 (default) or 3. */
    public static synchronized int getSmallRows(Context context) {
        ensureLoaded(context);
        return sSmallRows;
    }

    /** Persist the small-tile row choice. Returns true if it changed. */
    public static synchronized boolean setSmallRows(Context context, int rows) {
        ensureLoaded(context);
        int clamped = rows >= 3 ? 3 : 2;
        if (clamped == sSmallRows) return false;
        sSmallRows = clamped;
        Settings.Secure.putIntForUser(context.getContentResolver(), KEY_SMALL_ROWS,
                clamped, ActivityManager.getCurrentUser());
        sVersion++;
        return true;
    }

    /** Flip the size of one tile and persist it. Returns the new wide state. */
    public static synchronized boolean toggle(Context context, String spec, boolean currentlyWide) {
        ensureLoaded(context);
        boolean nowWide = !currentlyWide;
        if (nowWide) {
            sWide.add(spec);
            sSmall.remove(spec);
        } else {
            sSmall.add(spec);
            sWide.remove(spec);
        }
        int user = ActivityManager.getCurrentUser();
        sRawWide = join(sWide);
        sRawSmall = join(sSmall);
        Settings.Secure.putStringForUser(context.getContentResolver(), KEY_WIDE, sRawWide, user);
        Settings.Secure.putStringForUser(context.getContentResolver(), KEY_SMALL, sRawSmall, user);
        sVersion++;
        return nowWide;
    }

    /**
     * Re-read persisted values once (QS opening). Returns true if anything
     * changed, so callers can redistribute tiles before the next frame.
     */
    public static synchronized boolean refresh(Context context) {
        int user = ActivityManager.getCurrentUser();
        String rawWide = Settings.Secure.getStringForUser(
                context.getContentResolver(), KEY_WIDE, user);
        String rawSmall = Settings.Secure.getStringForUser(
                context.getContentResolver(), KEY_SMALL, user);
        int rows = Settings.Secure.getIntForUser(context.getContentResolver(),
                KEY_SMALL_ROWS, SMALL_ROWS_DEFAULT, user);
        rows = rows >= 3 ? 3 : 2;
        boolean changed = !sLoaded || !equals(rawWide, sRawWide)
                || !equals(rawSmall, sRawSmall) || rows != sSmallRows;
        sLoaded = true;
        if (!changed) return false;
        sRawWide = rawWide;
        sRawSmall = rawSmall;
        sSmallRows = rows;
        parse(rawWide, sWide);
        parse(rawSmall, sSmall);
        sVersion++;
        return true;
    }

    private static void ensureLoaded(Context context) {
        if (!sLoaded) {
            refresh(context);
        }
    }

    private static void parse(String raw, Set<String> out) {
        out.clear();
        if (raw == null || raw.isEmpty()) return;
        for (String spec : raw.split(",")) {
            if (!spec.isEmpty()) out.add(spec);
        }
    }

    private static String join(Set<String> specs) {
        return String.join(",", specs);
    }

    private static boolean equals(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
