package com.silentexec.android;

import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import java.io.File;
import java.util.Map;

/**
 * Read-only synthetic mission counter owned by the disposable instrumentation APK.
 * Querying this provider can start its process, but never starts the Activity
 * or writes a counter. No production provider, grant, shell identity or real data.
 */
public final class LocalSearchMissionFixtureCounterProvider extends ContentProvider {
    private static final String HOST = "com.silentexec.android.debug";
    private static final String FIXTURE = "com.silentexec.android.debug.test";
    private static final String PREFS = "local_search_mission_fixture";
    private static final Uri COUNTER = Uri.parse(
        "content://com.silentexec.android.debug.test.local_search_mission_fixture/counter");

    @Override public boolean onCreate() {
        // The Activity and provider intentionally share the ordinary fixture
        // APK process and its private SharedPreferences instance.
        Context context = getContext();
        return context != null && FIXTURE.equals(context.getPackageName())
            && FIXTURE.equals(Application.getProcessName());
    }

    private Context checkedCaller(Uri uri) {
        Context context = getContext();
        if (context == null || !COUNTER.equals(uri) ||
            !FIXTURE.equals(context.getPackageName()) ||
            !FIXTURE.equals(Application.getProcessName()) ||
            !HOST.equals(getCallingPackage())) {
            throw new SecurityException("Synthetic counter caller or URI rejected");
        }
        int caller = Binder.getCallingUid();
        try {
            int hostUid = context.getPackageManager().getApplicationInfo(HOST, 0).uid;
            if (caller != hostUid || caller == Process.myUid() ||
                !UserHandle.getUserHandleForUid(caller).equals(Process.myUserHandle()) ||
                context.getApplicationInfo().uid != Process.myUid()) {
                throw new SecurityException("Synthetic counter caller identity rejected");
            }
        } catch (PackageManager.NameNotFoundException e) {
            throw new SecurityException("Synthetic counter caller unavailable");
        }
        return context;
    }

    private static void requireReadableDirectory(File data, File dir) {
        if (!data.isDirectory() || !data.canRead() || !data.canExecute() ||
            (dir.exists() && (!dir.isDirectory() || !dir.canRead() || !dir.canExecute()))) {
            throw new IllegalStateException("Synthetic counter directory unavailable");
        }
    }

    private static long checkedFileSize(File file) {
        long size = file.length();
        if (!file.isFile() || !file.canRead() || size <= 0L) {
            throw new IllegalStateException("Synthetic counter file unavailable");
        }
        return size;
    }

    private static long checkedFileModified(File file) {
        long modified = file.lastModified();
        if (modified <= 0L) {
            throw new IllegalStateException("Synthetic counter modification metadata unavailable");
        }
        return modified;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        Context context = checkedCaller(uri);
        if (projection != null || selection != null || selectionArgs != null || sortOrder != null) {
            throw new IllegalArgumentException("Synthetic counter accepts only the fixed read");
        }

        // Inspect exact storage before even acquiring SharedPreferences:
        // its loader can automatically restore a pending .bak file.
        File data = new File(context.getApplicationInfo().dataDir);
        File dir = new File(data, "shared_prefs");
        requireReadableDirectory(data, dir);
        File file = new File(dir, PREFS + ".xml");
        File backup = new File(file.getPath() + ".bak");
        if (backup.exists()) {
            throw new IllegalStateException("Synthetic counter backup unavailable");
        }
        boolean presentBefore = file.exists();
        long sizeBefore = presentBefore ? checkedFileSize(file) : 0L;
        long modifiedBefore = presentBefore ? checkedFileModified(file) : 0L;

        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Map<String, ?> values = prefs.getAll();

        // Fail closed if a file appeared/disappeared or changed during the
        // read, or if a backup appeared. The fixture's Activity commits its
        // counts synchronously before exposing the independently read marker.
        requireReadableDirectory(data, dir);
        if (backup.exists() || file.exists() != presentBefore ||
            (presentBefore && (checkedFileSize(file) != sizeBefore ||
                checkedFileModified(file) != modifiedBefore))) {
            throw new IllegalStateException("Synthetic counter storage changed during read");
        }
        int initialized;
        String[] keys = {"starts", "invalid", "clicks", "text_changes", "exact_text", "submits"};
        int[] counts = new int[keys.length];
        if (values.isEmpty() && !file.exists() && !backup.exists()) {
            initialized = 0;
        } else {
            if (!file.isFile() || backup.exists() || values.size() != keys.length)
                throw new IllegalStateException("Synthetic counter storage unavailable");
            initialized = 1;
            for (int i = 0; i < keys.length; i++) {
                Object raw = values.get(keys[i]);
                if (!(raw instanceof Integer) || (Integer) raw < 0)
                    throw new IllegalStateException("Synthetic counter values invalid");
                counts[i] = (Integer) raw;
            }
            if (counts[0] < 1 || counts[1] > counts[0] || counts[4] > counts[3])
                throw new IllegalStateException("Synthetic counter values invalid");
        }
        MatrixCursor result = new MatrixCursor(
            new String[]{"initialized", "starts", "invalid", "clicks", "text_changes", "exact_text", "submits", "owner_uid"}, 1);
        result.addRow(new Object[]{initialized, counts[0], counts[1], counts[2], counts[3], counts[4], counts[5], Process.myUid()});
        return result;
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        throw new SecurityException("Only fixed read permitted");
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new SecurityException("Read only"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new SecurityException("Read only");
    }
    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new SecurityException("Read only");
    }
}
