package io.llmhub.monitor.shell;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Serves the verified staged update APK over a content:// URI so the
 * system package installer can read it (§13.8: the install intent runs
 * through the shell helper + a FileProvider-style hand-off; modern
 * Android forbids file:// URIs across apps).
 *
 * <p>The project carries no external runtime dependencies (plan §13.2:
 * the Android SDK plus the framework org.json only), so androidx.core's
 * FileProvider is unavailable — this is the hand-rolled provider of the
 * rig-web kiosk reference pattern (net/UpdateApkProvider), the same
 * contract: exported=false, read access only via
 * FLAG_GRANT_READ_URI_PERMISSION on the install intent, and exactly one
 * readable file — the cache-dir staged APK named
 * {@link UpdateInstallHelper#STAGED_APK_NAME}. Everything else 404s.</p>
 */
public final class UpdateApkProvider extends ContentProvider {

    /** Authority declared in the manifest; UpdateInstallHelper builds
     *  the install URIs from it. */
    public static final String AUTHORITY = "io.llmhub.monitor.update";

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
        if (!UpdateInstallHelper.STAGED_APK_NAME.equals(uri.getLastPathSegment())) {
            throw new FileNotFoundException("not the staged APK: " + uri);
        }
        File apk = new File(getContext().getCacheDir(),
                UpdateInstallHelper.STAGED_APK_NAME);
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
