// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/**
 * The logs' archives (LogShare) to the app they are shared with: the files of
 * cache/<package>/logs, read-only, to an app the share's intent grants the one it names. Not
 * exported.
 */
public final class LogProvider extends ContentProvider {
    static final String AUTHORITY = "dev.idroid.panel.logs";

    /**
     * The authority this app's manifest gives the provider: the project's, or a copy's own
     * (`dev.idroid.panel.fork.logs`, scripts/build-apk.sh). A share's URI is built from this, and
     * a URI of another app's authority reaches nothing: the copy's "share the logs" would open a
     * share sheet whose archive the chosen app cannot read.
     */
    static String authority(Context c) {
        List<android.content.pm.ProviderInfo> providers =
                c.getPackageManager().queryContentProviders(null, android.os.Process.myUid(), 0);
        String name = LogProvider.class.getName();
        if (providers != null)
            for (android.content.pm.ProviderInfo p : providers)
                if (name.equals(p.name) && c.getPackageName().equals(p.packageName)) return p.authority;
        return AUTHORITY;
    }

    /**
     * Where the archives are made. A copy of iDroid installed as another package of the same
     * user id lives in the same user, and so the same cache: its own package's subdirectory, so
     * that one copy's archives are not the other's to share.
     */
    static File dir(Context c) {
        return new File(new File(c.getCacheDir(), c.getPackageName()), "logs");
    }

    static Uri uri(Context c, File f) {
        return new Uri.Builder().scheme("content").authority(authority(c)).appendPath(f.getName()).build();
    }

    private File file(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.startsWith(".")) throw new FileNotFoundException(String.valueOf(uri));
        File f = new File(dir(getContext()), name);
        if (!f.isFile()) throw new FileNotFoundException(String.valueOf(uri));
        return f;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return "application/zip";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("read-only: " + uri);
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        File f;
        try {
            f = file(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        if (projection == null) projection = new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        java.util.List<String> columns = new java.util.ArrayList<>();
        java.util.List<Object> values = new java.util.ArrayList<>();
        for (String col : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) { columns.add(col); values.add(f.getName()); }
            else if (OpenableColumns.SIZE.equals(col)) { columns.add(col); values.add(f.length()); }
        }
        MatrixCursor c = new MatrixCursor(columns.toArray(new String[0]), 1);
        c.addRow(values.toArray());
        return c;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
