package org.rigweb.kiosk.net;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Serves the user-mode staged update APK over a content:// URI so the
 * system package installer can read it (user request 2026-12-23: the
 * POCO C51 has no root, so the boot-script daemon cannot install the
 * staged APK silently — the installer screen takes one user tap
 * instead). The project stays dependency-free, so this is a hand-rolled
 * provider instead of androidx.core.content.FileProvider.
 *
 * Access control is deliberately minimal: exported=false, read access
 * only via FLAG_GRANT_READ_URI_PERMISSION on the install intent, and
 * exactly one readable file — the cache-dir staged APK named
 * {@link UpdateClient#STAGED_APK_NAME}. Everything else 404s.
 */
public final class UpdateApkProvider extends ContentProvider {

    /** Authority declared in the manifest; UpdateClient builds URIs from it. */
    public static final String AUTHORITY = "org.rigweb.kiosk.update";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        // Only the fixed staged name resolves to anything.
        if (!UpdateClient.STAGED_APK_NAME.equals(uri.getLastPathSegment())) {
            throw new FileNotFoundException("not the staged APK: " + uri);
        }
        File apk = new File(getContext().getCacheDir(),
                UpdateClient.STAGED_APK_NAME);
        if (!apk.isFile()) {
            throw new FileNotFoundException("no staged APK yet: " + uri);
        }
        return ParcelFileDescriptor.open(apk,
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    // The installer only ever reads the staged file; the write/query
    // paths exist because ContentProvider demands them and are unused.
    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}