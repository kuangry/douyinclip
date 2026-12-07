package com.douyinclip.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** User-added share links only. Never stores media URLs, credentials or video bytes. */
public final class OnlineCollectionStore {
    private static final Object LOCK = new Object();
    public static final int LIMIT = 300;
    private final SharedPreferences prefs;

    public static final class Entry {
        public final String key, shareUrl, videoId, title, author;
        public final long added;
        Entry(String key, String shareUrl, String videoId, String title, String author, long added) {
            this.key = key; this.shareUrl = shareUrl; this.videoId = videoId;
            this.title = title; this.author = author; this.added = added;
        }
        JSONObject json() throws Exception {
            return new JSONObject().put("key", key).put("share", shareUrl).put("videoId", videoId)
                    .put("title", title).put("author", author).put("added", added);
        }
    }

    public OnlineCollectionStore(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences("douyinclip-online-links", Context.MODE_PRIVATE);
    }

    public List<Entry> all() throws IOException {
        synchronized (LOCK) {
            List<Entry> result = new ArrayList<>();
            try {
                JSONArray array = new JSONArray(prefs.getString("items", "[]"));
                if (array.length() > LIMIT) throw new IOException("在线片单数据超出上限。");
                for (int i = 0; i < array.length(); i++) {
                    JSONObject row = array.getJSONObject(i);
                    String share = DouyinExtractor.extractShareUrl(row.getString("share"));
                    result.add(new Entry(row.getString("key"), share, row.optString("videoId"),
                            row.optString("title", "待播放的作品"), row.optString("author"), row.optLong("added")));
                }
            } catch (IOException error) { throw error; }
            catch (Exception error) { throw new IOException("在线片单无法读取，请勿清除应用数据；本地视频库不受影响。", error); }
            return result;
        }
    }

    public Entry find(String key) throws IOException {
        for (Entry entry : all()) if (entry.key.equals(key)) return entry;
        throw new IOException("这条作品链接已从片单移除，请返回重新选择。");
    }

    public Entry addShare(String text) throws IOException {
        if (text == null || text.length() > 12000) throw new IOException("分享文字过长，请只粘贴一个作品链接。");
        String share = DouyinExtractor.extractShareUrl(text);
        String id = DouyinExtractor.videoIdFromUrl(share);
        synchronized (LOCK) {
            List<Entry> entries = all();
            for (Entry entry : entries) if (entry.shareUrl.equals(share)
                    || (id != null && id.equals(entry.videoId))) return entry;
            if (entries.size() >= LIMIT) throw new IOException("片单最多保存 " + LIMIT + " 条链接，请先移除不需要的作品。");
            Entry entry = new Entry(UUID.randomUUID().toString(), share, id == null ? "" : id,
                    id == null ? "待播放的作品" : "作品 " + id, "", System.currentTimeMillis());
            entries.add(0, entry); save(entries); return entry;
        }
    }

    public void updateMetadata(String key, DouyinExtractor.VideoInfo info) throws IOException {
        synchronized (LOCK) {
            List<Entry> entries = all();
            Entry current = null;
            for (Entry entry : entries) if (entry.key.equals(key)) current = entry;
            if (current == null) return; // Removing a playing item must not recreate it.
            if (!current.videoId.isEmpty() && !current.videoId.equals(info.id))
                throw new IOException("作品编号不一致，未更新片单。");
            List<Entry> updated = new ArrayList<>();
            for (Entry entry : entries) {
                if (entry.key.equals(key)) updated.add(new Entry(key, current.shareUrl, info.id,
                        bounded(info.title), bounded(info.author), current.added));
                else if (!info.id.equals(entry.videoId)) updated.add(entry);
            }
            save(updated);
        }
    }

    public void rename(String key, String title) throws IOException {
        title = title == null ? "" : title.trim();
        if (title.isEmpty() || title.length() > 200) throw new IOException("请输入 1–200 字的名称。");
        synchronized (LOCK) {
            List<Entry> entries = all();
            for (int i = 0; i < entries.size(); i++) {
                Entry entry = entries.get(i);
                if (entry.key.equals(key)) entries.set(i, new Entry(entry.key, entry.shareUrl,
                        entry.videoId, title, entry.author, entry.added));
            }
            save(entries);
        }
    }

    public void remove(String key) throws IOException {
        synchronized (LOCK) {
            List<Entry> entries = all(); entries.removeIf(entry -> entry.key.equals(key)); save(entries);
        }
    }

    private static String bounded(String value) { return value == null ? "" : value.substring(0, Math.min(400, value.length())); }
    private void save(List<Entry> entries) throws IOException {
        try {
            JSONArray array = new JSONArray();
            for (Entry entry : entries) array.put(entry.json());
            if (!prefs.edit().putString("items", array.toString()).commit()) throw new IOException("在线片单未能保存，请检查存储空间。");
        } catch (IOException error) { throw error; }
        catch (Exception error) { throw new IOException("在线片单未能保存。", error); }
    }
}
