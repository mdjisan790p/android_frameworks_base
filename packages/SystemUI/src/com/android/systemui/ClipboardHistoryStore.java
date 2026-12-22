package com.android.systemui;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Xandroid clipboard history storage: a JSON file in SystemUI's private
 * app data (files/clipboard_history.json). Local only, never network,
 * never Settings.Secure (Secure values are readable by any app, which
 * would leak the history). Settings reaches this only through
 * ClipboardHistoryProvider, guarded by WRITE_SECURE_SETTINGS.
 *
 * Cap: 30 entries; pinned entries are exempt from eviction (if all 30
 * are pinned, new unpinned clips are dropped instead of evicting a pin).
 * Each clip is truncated to 4000 chars for storage.
 */
public final class ClipboardHistoryStore {
    private static final String TAG = "ClipboardHistory";
    private static final String FILE_NAME = "clipboard_history.json";
    public static final int MAX_ENTRIES = 30;
    public static final int MAX_TEXT_LENGTH = 4000;

    private static final Object LOCK = new Object();

    public static final class Entry {
        public final String text;
        public final boolean pinned;
        public final long time;

        Entry(String text, boolean pinned, long time) {
            this.text = text;
            this.pinned = pinned;
            this.time = time;
        }
    }

    private ClipboardHistoryStore() { }

    private static File file(Context context) {
        return new File(context.getFilesDir(), FILE_NAME);
    }

    private static List<Entry> loadLocked(Context context) {
        List<Entry> out = new ArrayList<>();
        File f = file(context);
        if (!f.exists()) return out;
        // 30 entries x 4000 chars is well under this even escaped;
        // anything bigger is corrupt and must not OOM SystemUI.
        if (f.length() > 1024 * 1024) {
            Log.e(TAG, "history file too large, ignoring: " + f.length());
            return out;
        }
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) break;
                read += n;
            }
            JSONArray array = new JSONArray(
                    new String(buf, 0, read, StandardCharsets.UTF_8));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                String text = o.optString("text", "");
                if (!text.isEmpty()) {
                    out.add(new Entry(text, o.optBoolean("pinned", false),
                            o.optLong("time", 0)));
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "history load failed", e);
        }
        return out;
    }

    private static void saveLocked(Context context, List<Entry> entries) {
        try {
            JSONArray array = new JSONArray();
            for (Entry e : entries) {
                JSONObject o = new JSONObject();
                o.put("text", e.text);
                o.put("pinned", e.pinned);
                o.put("time", e.time);
                array.put(o);
            }
            File tmp = new File(context.getFilesDir(), FILE_NAME + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(array.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file(context))) {
                Log.e(TAG, "history rename failed");
            }
        } catch (Exception e) {
            Log.e(TAG, "history save failed", e);
        }
    }

    public static List<Entry> list(Context context) {
        synchronized (LOCK) {
            return loadLocked(context);
        }
    }

    /** Adds a clip at the top, deduped by exact text. */
    public static void add(Context context, String rawText) {
        if (rawText == null) return;
        String text = rawText.length() > MAX_TEXT_LENGTH
                ? rawText.substring(0, MAX_TEXT_LENGTH) : rawText;
        if (text.trim().isEmpty()) return;
        synchronized (LOCK) {
            List<Entry> entries = loadLocked(context);
            boolean wasPinned = false;
            for (int i = entries.size() - 1; i >= 0; i--) {
                if (entries.get(i).text.equals(text)) {
                    wasPinned = entries.get(i).pinned;
                    entries.remove(i);
                }
            }
            entries.add(0, new Entry(text, wasPinned,
                    System.currentTimeMillis()));
            // Evict oldest unpinned beyond the cap.
            while (entries.size() > MAX_ENTRIES) {
                int victim = -1;
                for (int i = entries.size() - 1; i >= 0; i--) {
                    if (!entries.get(i).pinned) {
                        victim = i;
                        break;
                    }
                }
                if (victim < 0) {
                    // Everything pinned: drop the new clip rather
                    // than evicting a pin.
                    entries.remove(0);
                    break;
                }
                entries.remove(victim);
            }
            saveLocked(context, entries);
        }
    }

    public static void setPinned(Context context, String text,
            boolean pinned) {
        synchronized (LOCK) {
            List<Entry> entries = loadLocked(context);
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                if (e.text.equals(text)) {
                    entries.set(i, new Entry(e.text, pinned, e.time));
                }
            }
            saveLocked(context, entries);
        }
    }

    public static void delete(Context context, String text) {
        synchronized (LOCK) {
            List<Entry> entries = loadLocked(context);
            entries.removeIf(e -> e.text.equals(text));
            saveLocked(context, entries);
        }
    }

    /** Clears unpinned entries; pinned entries are kept. */
    public static void clearUnpinned(Context context) {
        synchronized (LOCK) {
            List<Entry> entries = loadLocked(context);
            entries.removeIf(e -> !e.pinned);
            saveLocked(context, entries);
        }
    }
}
