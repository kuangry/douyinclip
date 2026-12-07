package com.douyinclip.mobile;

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
import java.io.IOException;
import java.util.regex.Pattern;

/** Read-only, individually grantable access to completed private downloads. */
public final class PrivateVideoProvider extends ContentProvider {
    private static final String AUTHORITY_SUFFIX = ".privatevideos";
    private static final Pattern FILE_NAME = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.mp4");
    private static final String[] COLUMNS = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};

    @Override public boolean onCreate() { return getContext() != null; }

    static File videoDirectory(Context context) throws IOException {
        File files = context.getFilesDir().getCanonicalFile();
        File directory = new File(files, "videos");
        // Do not follow a substituted directory into cache, another private directory, or outside files/.
        if (!directory.equals(directory.getCanonicalFile())) throw new SecurityException("私有视频目录不合法。");
        return directory;
    }

    static File videoFile(Context context, String name) throws IOException {
        if (name == null || !FILE_NAME.matcher(name).matches()) throw new SecurityException("私有视频文件名不合法。");
        File directory = videoDirectory(context);
        File file = new File(directory, name);
        File canonical = file.getCanonicalFile();
        if (!directory.equals(canonical.getParentFile()) || !name.equals(canonical.getName())) throw new SecurityException("不允许访问此视频路径。");
        return canonical;
    }

    static Uri uriForFile(Context context, File file) throws IOException {
        File permitted = videoFile(context, file.getName());
        if (!permitted.equals(file.getCanonicalFile()) || !permitted.isFile()) throw new SecurityException("不允许访问此视频路径。");
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + AUTHORITY_SUFFIX).appendPath(permitted.getName()).build();
    }

    private File readableFile(Uri uri) throws FileNotFoundException {
        Context context = getContext();
        if (context == null || uri == null || !"content".equals(uri.getScheme())
                || !(context.getPackageName() + AUTHORITY_SUFFIX).equals(uri.getAuthority())
                || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null
                || uri.getPathSegments().size() != 1) throw new SecurityException("不允许访问此视频地址。");
        String name = uri.getPathSegments().get(0);
        // Require exactly the generated URI form: no encoded names, duplicate slashes or extra segments.
        if (!FILE_NAME.matcher(name).matches() || !("/" + name).equals(uri.getEncodedPath())) throw new SecurityException("不允许访问此视频地址。");
        try {
            File file = videoFile(context, name);
            if (!file.isFile()) throw new FileNotFoundException("视频不存在或已无法读取。");
            return file;
        } catch (IOException error) {
            FileNotFoundException missing = new FileNotFoundException("视频不存在或已无法读取。");
            missing.initCause(error);
            throw missing;
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try { file = readableFile(uri); }
        catch (FileNotFoundException error) { throw new IllegalArgumentException("视频不存在或已无法读取。", error); }
        String[] columns = projection == null ? COLUMNS.clone() : projection.clone();
        Object[] values = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = file.getName();
            else if (OpenableColumns.SIZE.equals(columns[i])) values[i] = file.length();
        }
        MatrixCursor cursor = new MatrixCursor(columns, 1);
        cursor.addRow(values);
        return cursor;
    }

    @Override public String getType(Uri uri) {
        try { readableFile(uri); }
        catch (FileNotFoundException error) { throw new IllegalArgumentException("视频不存在或已无法读取。", error); }
        return "video/mp4";
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("私有视频仅允许读取。");
        return ParcelFileDescriptor.open(readableFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("私有视频提供器只读。"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("私有视频提供器只读。"); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("私有视频提供器只读。"); }
}
