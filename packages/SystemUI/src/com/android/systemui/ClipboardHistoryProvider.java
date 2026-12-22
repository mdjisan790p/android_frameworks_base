package com.android.systemui;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import java.util.List;

/**
 * Xandroid clipboard history bridge for Settings.
 *
 * The history file lives in SystemUI's private data; Settings cannot
 * read it directly, and Settings.Secure was rejected because Secure
 * values are readable by any app. This provider is exported behind
 * WRITE_SECURE_SETTINGS (signature|privileged|development; Settings
 * and SystemUI hold it, normal apps do not). call() additionally
 * re-checks the calling permission explicitly, since the manifest
 * permission alone does not gate every provider entry point.
 *
 * call() protocol (authority com.android.systemui.clipboardhistory):
 *   "list"      -> Bundle: texts String[], pinned boolean[],
 *                  times long[] (newest first)
 *   "setPinned" -> extras: text String, pinned boolean
 *   "delete"    -> extras: text String
 *   "clear"     -> clears unpinned entries; pinned are kept
 *
 * The provider object lives in the always-resident SystemUI process;
 * it registers no listener and does no work until Settings calls it,
 * so the feature being off costs nothing beyond this class existing.
 */
public class ClipboardHistoryProvider extends ContentProvider {
    private static final String TAG = "ClipboardHistory";
    public static final String AUTHORITY =
            "com.android.systemui.clipboardhistory";

    @Override public boolean onCreate() {
        return true;
    }

    private boolean callerAllowed() {
        return getContext() != null
                && getContext().checkCallingPermission(
                        "android.permission.WRITE_SECURE_SETTINGS")
                        == PackageManager.PERMISSION_GRANTED;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (method == null || getContext() == null) return null;
        if (!callerAllowed()) {
            Log.w(TAG, "provider call denied: " + method);
            return null;
        }
        switch (method) {
            case "list": {
                List<ClipboardHistoryStore.Entry> entries =
                        ClipboardHistoryStore.list(getContext());
                String[] texts = new String[entries.size()];
                boolean[] pinned = new boolean[entries.size()];
                long[] times = new long[entries.size()];
                for (int i = 0; i < entries.size(); i++) {
                    texts[i] = entries.get(i).text;
                    pinned[i] = entries.get(i).pinned;
                    times[i] = entries.get(i).time;
                }
                Bundle out = new Bundle();
                out.putStringArray("texts", texts);
                out.putBooleanArray("pinned", pinned);
                out.putLongArray("times", times);
                return out;
            }
            case "setPinned":
                if (extras != null && extras.getString("text") != null) {
                    ClipboardHistoryStore.setPinned(getContext(),
                            extras.getString("text"),
                            extras.getBoolean("pinned", false));
                }
                return new Bundle();
            case "delete":
                if (extras != null && extras.getString("text") != null) {
                    ClipboardHistoryStore.delete(getContext(),
                            extras.getString("text"));
                }
                return new Bundle();
            case "clear":
                ClipboardHistoryStore.clearUnpinned(getContext());
                return new Bundle();
            default:
                return null;
        }
    }

    @Override public Cursor query(Uri uri, String[] projection,
            String selection, String[] selectionArgs, String sortOrder) {
        return new MatrixCursor(new String[] {"_id"});
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override public int delete(Uri uri, String selection,
            String[] selectionArgs) {
        return 0;
    }

    @Override public int update(Uri uri, ContentValues values,
            String selection, String[] selectionArgs) {
        return 0;
    }
}
