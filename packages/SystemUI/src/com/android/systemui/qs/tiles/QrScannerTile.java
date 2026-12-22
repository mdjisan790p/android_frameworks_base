package com.android.systemui.qs.tiles;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.util.Log;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.android.internal.logging.MetricsLogger;
import com.android.internal.logging.nano.MetricsProto.MetricsEvent;
import com.android.systemui.R;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.BooleanState;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;

import javax.inject.Inject;

/**
 * Xandroid QR scanner tile. Action tile (not a toggle): a tap launches
 * a real scanner, resolved at tap time in this order:
 *   1. Google Lens in Velvet. Velvet is in the ROM
 *      (vendor/partner_gms/products/gms.mk -> product/priv-app/Velvet,
 *      com.google.android.googlequicksearchbox) and its
 *      com.google.android.apps.lens.MainActivity alias is exported,
 *      targeting LensExportedActivity. Its intent-filter is
 *      ACTION_VIEW + CATEGORY_DEFAULT + data google://lens, so the
 *      data URI is part of the launch contract: the previous version
 *      sent ACTION_VIEW with an explicit component and no data, which
 *      resolved and started, but Lens finished immediately with
 *      nothing visible (shade dismissed, launcher lost top-resumed,
 *      no scanner). The data URI must stay.
 *   2. GMS platform QR scanner
 *      (com.google.android.gms.mlkit_barcode_ui.SCAN_QR_CODE ->
 *      PlatformBarcodeScanningActivityProxy in com.google.android.gms).
 *      GmsCore is in the ROM (product/priv-app/GmsCore) but that
 *      activity is android:enabled=false in the shipped manifest;
 *      it is only used if GMS has runtime-enabled it and it resolves.
 *      It is second, not first, so a half-ready GMS module can never
 *      shadow the working Lens entry point.
 *   3. Nothing else. The still-image camera intent was removed:
 *      TranssionCamera declares STILL_IMAGE_CAMERA but no QR/scan
 *      mode, so opening it from a "QR scanner" tile would be a fake
 *      scanner. The Play Store fallback was removed for the same
 *      reason. If neither real scanner is usable, the tile logs why
 *      and toasts that no QR scanner was found.
 * Stock SmartScan is not shipped in Xandroid, so it is not used.
 */
public class QrScannerTile extends QSTileImpl<BooleanState> {
    private static final String TAG = "QrScannerTile";

    private static final ComponentName LENS_COMPONENT = new ComponentName(
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.lens.MainActivity");
    private static final Uri LENS_DATA = Uri.parse("google://lens");

    private static final String GMS_PACKAGE = "com.google.android.gms";
    private static final String GMS_SCAN_ACTION =
            "com.google.android.gms.mlkit_barcode_ui.SCAN_QR_CODE";
    private static final ComponentName GMS_COMPONENT = new ComponentName(
            GMS_PACKAGE,
            "com.google.android.gms.mlkit.barcode.ui.PlatformBarcodeScanningActivityProxy");

    private final Icon mIcon = ResourceIcon.get(R.drawable.ic_qs_qr_scanner);

    @Inject public QrScannerTile(QSHost host, @Background Looper bg, @Main Handler main,
            FalsingManager f, MetricsLogger m, StatusBarStateController s,
            ActivityStarter a, QSLogger q) {
        super(host, bg, main, f, m, s, a, q);
    }

    @Override public BooleanState newTileState() {
        BooleanState st = new BooleanState();
        st.handlesLongClick = false;
        return st;
    }

    private boolean resolves(Intent intent) {
        try {
            boolean ok = mContext.getPackageManager().resolveActivity(intent,
                    PackageManager.MATCH_DEFAULT_ONLY) != null;
            if (!ok) {
                Log.w(TAG, "does not resolve: " + intent);
            }
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "resolve failed for " + intent, e);
            return false;
        }
    }

    /** True only if the component exists, is enabled and is exported. */
    private boolean componentUsable(ComponentName component) {
        try {
            ActivityInfo info = mContext.getPackageManager()
                    .getActivityInfo(component, 0);
            boolean ok = info.enabled && info.exported;
            if (!ok) {
                Log.w(TAG, component.flattenToShortString()
                        + " not usable: enabled=" + info.enabled
                        + " exported=" + info.exported);
            }
            return ok;
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, component.flattenToShortString() + " not found", e);
            return false;
        }
    }

    private Intent scannerIntent() {
        Intent lens = new Intent(Intent.ACTION_VIEW, LENS_DATA)
                .setComponent(LENS_COMPONENT)
                .addCategory(Intent.CATEGORY_DEFAULT);
        if (componentUsable(LENS_COMPONENT) && resolves(lens)) {
            return lens;
        }
        Intent gms = new Intent(GMS_SCAN_ACTION).setPackage(GMS_PACKAGE);
        if (componentUsable(GMS_COMPONENT) && resolves(gms)) {
            return gms;
        }
        return null;
    }

    @Override protected void handleClick(@Nullable View v) {
        Intent intent = scannerIntent();
        if (intent == null) {
            Log.w(TAG, "no real QR scanner usable (Lens/GMS unavailable)");
            Toast.makeText(mContext, R.string.xa_qs_qr_scanner_unavailable,
                    Toast.LENGTH_LONG).show();
            return;
        }
        Log.i(TAG, "launching scanner: component=" + intent.getComponent()
                + " action=" + intent.getAction() + " data=" + intent.getData());
        try {
            mActivityStarter.startActivity(intent, true /* dismissShade */);
        } catch (Exception e) {
            Log.w(TAG, "scanner launch failed: " + intent, e);
            Toast.makeText(mContext, R.string.xa_qs_qr_scanner_unavailable,
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override public Intent getLongClickIntent() {
        return null;
    }

    @Override protected void handleUpdateState(BooleanState st, Object arg) {
        st.value = false;
        st.label = mContext.getString(R.string.xa_qs_qr_scanner_label);
        st.secondaryLabel = mContext.getString(R.string.xa_qs_qr_scanner_secondary);
        st.icon = mIcon;
        st.contentDescription = st.label;
        st.state = Tile.STATE_INACTIVE;
    }

    @Override public CharSequence getTileLabel() {
        return mContext.getString(R.string.xa_qs_qr_scanner_label);
    }

    @Override protected String composeChangeAnnouncement() {
        return mContext.getString(R.string.xa_qs_qr_scanner_label);
    }

    @Override public int getMetricsCategory() {
        return MetricsEvent.CRDROID_SETTINGS;
    }
}
