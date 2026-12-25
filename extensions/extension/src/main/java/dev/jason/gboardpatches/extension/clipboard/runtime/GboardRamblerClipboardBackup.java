package dev.jason.gboardpatches.extension.clipboard;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettings;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Copies each Rambler dictation result into Gboard's clipboard history.
 *
 * <p>Transcript rows are tracked in a small preferences file so the clipboard prune hook can
 * expire only those rows after one hour, while ordinary clipboard items keep the user's
 * configured retention.</p>
 */
public final class GboardRamblerClipboardBackup {
    public static final long TRANSCRIPT_TTL_MS = 3_600_000L;
    static final String PREF_KEY_IDS = "pref_rambler_clipboard_transcript_ids";
    private static final String TAG = "GboardRamblerClipboard";
    private static final int MAX_TRANSCRIPT_CHARS = 20_000;
    private static final int DELETE_CHUNK = 200;
    private static volatile Context applicationContext;

    private GboardRamblerClipboardBackup() {
    }

    /** Called from the fiw constructor when Gboard has committed a Rambler result. */
    public static void recordRamblerTranscript(String textToCommit, String targetText) {
        try {
            String text = textToCommit;
            if (text == null || text.trim().isEmpty()) {
                return;
            }
            if (text.length() > MAX_TRANSCRIPT_CHARS) {
                text = text.substring(0, MAX_TRANSCRIPT_CHARS);
            }
            Context context = resolveContext();
            if (context == null) {
                return;
            }
            SharedPreferences preferences = preferences(context);
            if (preferences == null
                    || !GboardClipboardSettings.readClipboardEnabled(context)) {
                return;
            }
            Uri uri = clipboardUri(context);
            if (uri == null) {
                return;
            }
            if (clipboardHasText(context, uri, text)) {
                return;
            }
            long now = System.currentTimeMillis();
            long id = allocateId(context, uri, now);
            if (id <= 0L) {
                return;
            }
            ContentValues values = new ContentValues();
            values.put("_id", id);
            values.put("text", text);
            values.putNull("html_text");
            values.put("timestamp", now);
            values.put("item_type", 0);
            values.put("entity_type", 0);
            values.putNull("uri");
            values.put("sensitive", false);
            ContentResolver resolver = context.getContentResolver();
            resolver.insert(uri, values);
            if (!rowExists(context, uri, id)) {
                return;
            }
            Set<String> ids = new LinkedHashSet<>(readIdStrings(preferences));
            ids.add(Long.toString(id));
            preferences.edit().putStringSet(PREF_KEY_IDS, ids).apply();
            Log.i(TAG, "Stored Rambler transcript in clipboard history id=" + id
                    + ", chars=" + text.length());
        } catch (Throwable failure) {
            Log.w(TAG, "Failed to store Rambler transcript", failure);
        }
    }

    /** Returns the clipboard row ids recorded as Rambler transcripts. */
    public static Set<Long> readTranscriptIds(Context context) {
        Set<Long> result = new LinkedHashSet<>();
        if (context == null) {
            return result;
        }
        for (String raw : readIdStrings(preferences(context))) {
            try {
                result.add(Long.valueOf(Long.parseLong(raw)));
            } catch (Throwable ignored) {
                // Ignore malformed ids left in storage.
            }
        }
        return result;
    }

    /** Removes ids that were deleted from the clipboard database. */
    public static void forgetTranscriptIds(Context context, Collection<Long> deletedIds) {
        if (context == null || deletedIds == null || deletedIds.isEmpty()) {
            return;
        }
        try {
            SharedPreferences preferences = preferences(context);
            if (preferences == null) {
                return;
            }
            Set<String> ids = new LinkedHashSet<>(readIdStrings(preferences));
            for (Long id : deletedIds) {
                if (id != null) {
                    ids.remove(Long.toString(id.longValue()));
                }
            }
            preferences.edit().putStringSet(PREF_KEY_IDS, ids).apply();
        } catch (Throwable failure) {
            Log.w(TAG, "Failed to prune transcript id bookkeeping", failure);
        }
    }

    /**
     * Deletes tracked transcript rows older than {@link #TRANSCRIPT_TTL_MS} and forgets ids
     * whose rows are gone or pinned.
     */
    public static void pruneExpiredTranscripts(Context context) {
        if (context == null) {
            return;
        }
        try {
            SharedPreferences preferences = preferences(context);
            if (preferences == null) {
                return;
            }
            Set<String> rawIds = new LinkedHashSet<>(readIdStrings(preferences));
            if (rawIds.isEmpty()) {
                return;
            }
            Uri uri = clipboardUri(context);
            if (uri == null) {
                return;
            }
            long now = System.currentTimeMillis();
            long cutoff = now - TRANSCRIPT_TTL_MS;
            Set<String> keep = new LinkedHashSet<>();
            List<Long> expired = new ArrayList<>();
            List<String> all = new ArrayList<>(rawIds);
            for (int start = 0; start < all.size(); start += DELETE_CHUNK) {
                List<String> chunk = all.subList(start, Math.min(all.size(), start + DELETE_CHUNK));
                queryChunk(context, uri, chunk, cutoff, keep, expired);
            }
            if (!expired.isEmpty()) {
                for (int start = 0; start < expired.size(); start += DELETE_CHUNK) {
                    List<Long> chunk = expired.subList(start,
                            Math.min(expired.size(), start + DELETE_CHUNK));
                    deleteIds(context, uri, chunk);
                }
            }
            if (!keep.equals(rawIds)) {
                preferences.edit().putStringSet(PREF_KEY_IDS, keep).apply();
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Failed to prune expired transcripts", failure);
        }
    }

    private static void queryChunk(Context context, Uri uri, List<String> chunk, long cutoff,
            Set<String> keep, List<Long> expired) {
        if (chunk.isEmpty()) {
            return;
        }
        StringBuilder selection = new StringBuilder("_id IN (");
        String[] args = new String[chunk.size()];
        for (int i = 0; i < chunk.size(); i++) {
            if (i > 0) {
                selection.append(',');
            }
            selection.append('?');
            args[i] = chunk.get(i);
        }
        selection.append(')');
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(uri,
                    new String[] { "_id", "timestamp", "item_type" },
                    selection.toString(), args, null);
            if (cursor == null) {
                keep.addAll(chunk);
                return;
            }
            int idColumn = cursor.getColumnIndexOrThrow("_id");
            int timestampColumn = cursor.getColumnIndexOrThrow("timestamp");
            int typeColumn = cursor.getColumnIndexOrThrow("item_type");
            cursor.moveToFirst();
            while (!cursor.isAfterLast()) {
                long id = cursor.getLong(idColumn);
                long timestamp = cursor.getLong(timestampColumn);
                int itemType = cursor.getInt(typeColumn);
                String rawId = Long.toString(id);
                boolean pinned = (itemType & 1) != 0;
                if (pinned) {
                    // Pinned rows never auto-expire; stop tracking them.
                } else if (timestamp <= cutoff) {
                    expired.add(Long.valueOf(id));
                } else {
                    keep.add(rawId);
                }
                cursor.moveToNext();
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Failed to query transcript ids", failure);
            keep.addAll(chunk);
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        // Ids missing from the database are dropped by simply not adding them to keep.
    }

    private static void deleteIds(Context context, Uri uri, List<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        try {
            StringBuilder selection = new StringBuilder("_id IN (");
            String[] args = new String[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                if (i > 0) {
                    selection.append(',');
                }
                selection.append('?');
                args[i] = Long.toString(ids.get(i).longValue());
            }
            selection.append(')');
            context.getContentResolver().delete(uri, selection.toString(), args);
        } catch (Throwable failure) {
            Log.w(TAG, "Failed to delete expired transcripts", failure);
        }
    }

    private static boolean clipboardHasText(Context context, Uri uri, String text) {
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(uri, new String[] { "_id" },
                    "text = ?", new String[] { text }, null);
            return cursor != null && cursor.getCount() > 0;
        } catch (Throwable failure) {
            return false;
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static long allocateId(Context context, Uri uri, long start) {
        long id = start;
        for (int attempt = 0; attempt < 50; attempt++, id++) {
            if (!rowExists(context, uri, id)) {
                return id;
            }
        }
        return -1L;
    }

    private static boolean rowExists(Context context, Uri uri, long id) {
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(uri, new String[] { "_id" },
                    "_id = ?", new String[] { Long.toString(id) }, null);
            return cursor != null && cursor.moveToFirst();
        } catch (Throwable failure) {
            return false;
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Set<String> readIdStrings(SharedPreferences preferences) {
        if (preferences == null) {
            return new HashSet<>();
        }
        try {
            Set<String> stored = preferences.getStringSet(PREF_KEY_IDS, null);
            return stored == null ? new HashSet<>() : new HashSet<>(stored);
        } catch (Throwable unreadable) {
            return new HashSet<>();
        }
    }

    private static SharedPreferences preferences(Context context) {
        return GboardPatchesSettings.preferencesOrNull(context);
    }

    private static Uri clipboardUri(Context context) {
        String authority = context.getPackageName() + ".clipboard_content";
        return new Uri.Builder().scheme("content").authority(authority)
                .appendPath("clips").build();
    }

    private static Context resolveContext() {
        Context cached = applicationContext;
        if (cached != null) {
            return cached;
        }
        Context resolved = reflectedApplicationContext(
                "android.app.ActivityThread", "currentApplication");
        if (resolved == null) {
            resolved = reflectedApplicationContext(
                    "android.app.AppGlobals", "getInitialApplication");
        }
        applicationContext = resolved;
        return resolved;
    }

    private static Context reflectedApplicationContext(String className, String methodName) {
        try {
            Class<?> owner = Class.forName(className);
            Method method = owner.getMethod(methodName);
            Object value = method.invoke(null);
            if (!(value instanceof Context)) {
                return null;
            }
            Context context = (Context) value;
            Context app = context.getApplicationContext();
            return app != null ? app : context;
        } catch (Throwable failure) {
            return null;
        }
    }
}
