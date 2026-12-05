package com.douyinclip.mobile;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Size;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Local metadata only. Importing never copies, moves or deletes the user's video. */
public final class LibraryStore {
    private static final Object LOCK = new Object();
    private final Context context;
    private final SharedPreferences prefs;

    public static final class Item {
        public final String uri, title, author;
        public final long durationMs, size, added;
        public final boolean favorite;
        public Item(String uri, String title, String author, long durationMs, long size, long added, boolean favorite) {
            this.uri = uri; this.title = title; this.author = author;
            this.durationMs = durationMs; this.size = size; this.added = added; this.favorite = favorite;
        }
        JSONObject json() throws Exception {
            JSONObject value = new JSONObject();
            value.put("uri", uri); value.put("title", title); value.put("author", author);
            value.put("duration", durationMs); value.put("size", size); value.put("added", added); value.put("favorite", favorite);
            return value;
        }
    }

    public LibraryStore(Context context) {
        this.context = context.getApplicationContext();
        prefs = this.context.getSharedPreferences("douyinclip-library", Context.MODE_PRIVATE);
    }

    public List<Item> all() {
        synchronized (LOCK) {
            List<Item> result = new ArrayList<>();
            try {
                JSONArray values = new JSONArray(prefs.getString("items", "[]"));
                for (int i = 0; i < values.length(); i++) {
                    JSONObject value = values.getJSONObject(i);
                    result.add(new Item(value.getString("uri"), value.optString("title", "本地视频"), value.optString("author"),
                            value.optLong("duration"), value.optLong("size"), value.optLong("added"), value.optBoolean("favorite")));
                }
            } catch (Exception ignored) { }
            Collections.sort(result, (a, b) -> Long.compare(b.added, a.added));
            return result;
        }
    }

    private void save(List<Item> items) throws Exception {
        JSONArray values = new JSONArray();
        for (Item item : items) values.put(item.json());
        if (!prefs.edit().putString("items", values.toString()).commit()) throw new java.io.IOException("视频库信息未能保存，请检查手机存储空间。");
    }

    public void record(Item value) throws Exception {
        synchronized (LOCK) {
            List<Item> items = all();
            Item previous = null;
            for (Item item : items) if (item.uri.equals(value.uri)) previous = item;
            final String key = value.uri;
            items.removeIf(item -> item.uri.equals(key));
            items.add(new Item(value.uri, value.title, value.author, value.durationMs, value.size,
                    previous == null ? value.added : previous.added, previous != null && previous.favorite || value.favorite));
            save(items);
        }
    }

    public void favorite(String uri, boolean favorite) throws Exception {
        synchronized (LOCK) {
            List<Item> items = all();
            for (int i = 0; i < items.size(); i++) {
                Item item = items.get(i);
                if (item.uri.equals(uri)) items.set(i, new Item(item.uri, item.title, item.author, item.durationMs, item.size, item.added, favorite));
            }
            save(items);
        }
    }

    public void removeFromLibrary(String uri) throws Exception {
        synchronized (LOCK) {
            List<Item> items = all();
            items.removeIf(item -> item.uri.equals(uri));
            save(items);
        }
    }

    public Item importVideo(Uri uri) throws Exception {
        if (!"content".equals(uri.getScheme()) && !"file".equals(uri.getScheme())) throw new java.io.IOException("请选择手机上的本地视频。");
        String title = uri.getLastPathSegment();
        long size = 0, duration = 0;
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    title = cursor.getString(0);
                    if (!cursor.isNull(1)) size = cursor.getLong(1);
                }
            }
        } else {
            File file = new File(uri.getPath());
            File root = context.getCacheDir().getCanonicalFile();
            if (!file.getCanonicalPath().startsWith(root.getPath() + File.separator)) throw new java.io.IOException("此文件不在可访问的位置。");
            title = file.getName(); size = file.length();
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            String raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            duration = raw == null ? 0 : Long.parseLong(raw);
        } catch (Exception ignored) {
            try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
                if (stream == null) throw new java.io.IOException("无法读取这个视频，请重新选择。");
            }
        } finally { try { retriever.release(); } catch (Exception ignored) { } }
        if (title == null || title.trim().isEmpty()) title = "本地视频";
        Item item = new Item(uri.toString(), title.replaceAll("(?i)\\.(mp4|mov|mkv|webm|m4v|3gp)$", ""), "本地导入", duration, size, System.currentTimeMillis(), false);
        record(item);
        return item;
    }

    public int importTree(Uri tree) throws Exception {
        Set<String> visited = new HashSet<>();
        List<Uri> pending = new ArrayList<>();
        pending.add(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)));
        int imported = 0;
        while (!pending.isEmpty() && visited.size() < 10000) {
            Uri folder = pending.remove(pending.size() - 1);
            String documentId = DocumentsContract.getDocumentId(folder);
            if (!visited.add(documentId)) continue;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId);
            try (Cursor cursor = context.getContentResolver().query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                while (cursor != null && cursor.moveToNext()) {
                    String id = cursor.getString(0), mime = cursor.getString(1), name = cursor.getString(2);
                    Uri child = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) pending.add(child);
                    else if (mime != null && mime.startsWith("video/") || name != null && name.matches("(?i).*\\.(mp4|mov|m4v|mkv|webm|3gp)$")) {
                        try { importVideo(child); imported++; } catch (Exception ignored) { }
                    }
                }
            }
        }
        return imported;
    }

    public Bitmap thumbnail(Item item, int width, int height) {
        try { return context.getContentResolver().loadThumbnail(Uri.parse(item.uri), new Size(width, height), null); }
        catch (Exception ignored) { }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, Uri.parse(item.uri));
            return retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height);
        } catch (Exception ignored) { return null; }
        finally { try { retriever.release(); } catch (Exception ignored) { } }
    }

    public Item publish(File source, DouyinExtractor.VideoInfo info, java.util.function.BooleanSupplier cancelled) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        String title = info.title.replaceAll("[\\p{Cntrl}<>:\"/\\\\|?*]", "_").trim();
        if (title.length() > 65) title = title.substring(0, 65);
        if (title.isEmpty()) title = "抖音视频";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, title + "_" + info.id + ".mp4");
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DouyinClip");
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new java.io.IOException("无法创建视频文件，请检查手机存储空间。");
        try {
            try (InputStream input = new FileInputStream(source); OutputStream output = resolver.openOutputStream(uri, "w")) {
                if (output == null) throw new java.io.IOException("无法写入手机视频目录。");
                byte[] buffer = new byte[65536]; int count;
                while ((count = input.read(buffer)) != -1) {
                    if (cancelled.getAsBoolean()) throw new java.io.IOException("任务已取消。");
                    output.write(buffer, 0, count);
                }
            }
            if (cancelled.getAsBoolean()) throw new java.io.IOException("任务已取消。");
            ContentValues complete = new ContentValues(); complete.put(MediaStore.Video.Media.IS_PENDING, 0);
            if (resolver.update(uri, complete, null, null) != 1) throw new java.io.IOException("保存视频未完成，请重试。");
            Item item = new Item(uri.toString(), info.title, info.author, info.durationMs, source.length(), System.currentTimeMillis(), false);
            record(item);
            return item;
        } catch (Exception error) { resolver.delete(uri, null, null); throw error; }
    }

    public static String time(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000), minutes = seconds / 60;
        return minutes >= 60 ? String.format(Locale.ROOT, "%d:%02d:%02d", minutes / 60, minutes % 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d", minutes, seconds % 60);
    }
}
