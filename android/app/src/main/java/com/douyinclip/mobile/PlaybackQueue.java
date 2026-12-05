package com.douyinclip.mobile;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A bounded snapshot of the currently visible local-video feed. */
public final class PlaybackQueue {
    private static final String EXTRA_QUEUE = "feed_queue";
    private static final String EXTRA_URI = "feed_uri";
    private static final int MAX_ITEMS = 5000;
    private static final long MAX_BYTES = 8L * 1024L * 1024L;
    public final List<LibraryStore.Item> items;
    public final int startIndex;
    public final String label;

    private PlaybackQueue(List<LibraryStore.Item> source, String selectedUri, String label) {
        this.items = java.util.Collections.unmodifiableList(new ArrayList<>(source));
        int selected = 0;
        for (int i = 0; i < source.size(); i++) {
            if (source.get(i).uri.equals(selectedUri)) { selected = i; break; }
        }
        this.startIndex = selected;
        this.label = label == null ? "本地视频" : label;
    }

    /** Writes an app-private bounded snapshot, then starts at the tapped item. */
    public static Intent intent(Context context, List<LibraryStore.Item> source, String selectedUri, String label) throws IOException {
        if (source == null || source.isEmpty()) throw new IOException("当前列表没有可播放的视频。");
        Map<String, LibraryStore.Item> unique = new LinkedHashMap<>();
        for (LibraryStore.Item item : source) {
            if (item != null && item.uri != null && !item.uri.isEmpty()) unique.put(item.uri, item);
            if (unique.size() > MAX_ITEMS) throw new IOException("当前列表超过 5000 条，请缩小搜索范围后重试。");
        }
        if (unique.isEmpty()) throw new IOException("当前列表没有可播放的视频。");
        if (selectedUri == null || !unique.containsKey(selectedUri)) throw new IOException("这个视频不在当前列表，请刷新后重试。");
        JSONArray values = new JSONArray();
        for (LibraryStore.Item item : unique.values()) {
            JSONObject value = new JSONObject();
            try {
                value.put("uri", item.uri);
                value.put("title", item.title);
                value.put("author", item.author);
                value.put("duration", item.durationMs);
                value.put("size", item.size);
                value.put("added", item.added);
                value.put("favorite", item.favorite);
                values.put(value);
            } catch (org.json.JSONException error) { throw new IOException("无法准备本地播放列表。", error); }
        }
        JSONObject document = new JSONObject();
        try { document.put("version", 1); document.put("label", label == null ? "本地视频" : label); document.put("items", values); }
        catch (org.json.JSONException error) { throw new IOException("无法准备本地播放列表。", error); }
        byte[] bytes = document.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("播放列表过大，请缩小搜索范围后重试。");
        File folder = new File(context.getCacheDir(), "video-feeds");
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("无法准备本地播放列表缓存。");
        cleanup(folder);
        File destination = File.createTempFile("feed-", ".json", folder);
        File target = new File(destination.getParentFile(), destination.getName().replace(".json", ".queue"));
        boolean ok = false;
        try {
            try (FileOutputStream output = new FileOutputStream(destination)) {
                output.write(bytes); output.getFD().sync();
            }
            if (!destination.renameTo(target)) throw new IOException("无法完成本地播放列表。");
            ok = true;
        } finally { if (!ok) destination.delete(); }
        Uri start = Uri.parse(selectedUri == null ? "" : selectedUri);
        return new Intent(context, PlayerActivity.class)
                .putExtra(EXTRA_QUEUE, target.getAbsolutePath())
                .putExtra(EXTRA_URI, start.toString());
    }

    public static PlaybackQueue load(Context context, Intent intent) throws IOException {
        String path = intent == null ? null : intent.getStringExtra(EXTRA_QUEUE);
        if (path == null || path.isEmpty()) {
            // Keep compatibility with old in-app intents and imported single videos.
            String uri = intent == null ? null : intent.getStringExtra("video_uri");
            if (uri == null || uri.trim().isEmpty()) throw new IOException("没有收到本地视频地址。");
            String title = intent.getStringExtra("video_title");
            LibraryStore store = new LibraryStore(context);
            for (LibraryStore.Item item : store.all()) if (uri.equals(item.uri))
                return new PlaybackQueue(java.util.Collections.singletonList(item), uri, "本地视频");
            LibraryStore.Item single = new LibraryStore.Item(uri, title == null ? "本地视频" : title, "本地视频", 0, 0,
                    System.currentTimeMillis(), false);
            return new PlaybackQueue(java.util.Collections.singletonList(single), uri, "本地视频");
        }
        File root = new File(context.getCacheDir(), "video-feeds").getCanonicalFile();
        File file = new File(path).getCanonicalFile();
        if (!file.getPath().startsWith(root.getPath() + File.separator) || !file.isFile() || file.length() <= 0 || file.length() > MAX_BYTES)
            throw new IOException("本地播放列表已失效，请返回视频库重新打开。");
        byte[] bytes;
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            bytes = new byte[(int)file.length()];
            int offset = 0, read;
            while (offset < bytes.length && (read = input.read(bytes, offset, bytes.length - offset)) >= 0) offset += read;
            if (offset != bytes.length) throw new IOException("本地播放列表读取不完整。");
        }
        JSONObject document;
        try { document = new JSONObject(new String(bytes, StandardCharsets.UTF_8)); }
        catch (org.json.JSONException error) { throw new IOException("本地播放列表格式无效。", error); }
        JSONArray values = document.optJSONArray("items");
        if (values == null || values.length() == 0 || values.length() > MAX_ITEMS) throw new IOException("本地播放列表中没有可播放的视频。");
        List<LibraryStore.Item> items = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject value = values.optJSONObject(i);
            if (value == null) continue;
            String uri = value.optString("uri", "");
            if (!"content".equals(Uri.parse(uri).getScheme()) && !"file".equals(Uri.parse(uri).getScheme())) continue;
            items.add(new LibraryStore.Item(uri, value.optString("title", "本地视频"), value.optString("author", ""),
                    Math.max(0, value.optLong("duration")), Math.max(0, value.optLong("size")),
                    Math.max(0, value.optLong("added")), value.optBoolean("favorite")));
        }
        if (items.isEmpty()) throw new IOException("本地播放列表中没有可播放的视频。");
        String selected = intent.getStringExtra(EXTRA_URI);
        return new PlaybackQueue(items, selected, document.optString("label", "本地视频"));
    }

    private static void cleanup(File folder) {
        File[] files = folder.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L;
        for (File file : files) if (file.isFile() && file.lastModified() < cutoff) file.delete();
        files = folder.listFiles();
        if (files != null && files.length > 32) {
            java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < files.length - 24; i++) if (files[i].isFile()) files[i].delete();
        }
    }
}
