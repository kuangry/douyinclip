package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.TextView;
import com.douyinclip.mobile.DouyinExtractor;
import com.douyinclip.mobile.OnlineCollectionActivity;
import com.douyinclip.mobile.OnlineCollectionStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Account-free, offline checks for the native link collection, in the separate test APK.
 * No resolver, player, share action, WebView instance, network request or media write is used.
 * Only the online preference's items value is temporarily replaced with random fixtures;
 * its exact original value/presence is restored in finally after Activity writers stop.
 * The real local-library preferences and files/videos are read-only fingerprint snapshots.
 */
public final class NativeOnlineChecks extends Instrumentation {
    private static final long TIMEOUT_MS = 10000;
    private final String token = UUID.randomUUID().toString().replace("-", "");
    private final String secret = "native-offline-secret-" + token;
    private final String mediaUrl = "https://media-" + token + ".invalid/video.mp4?token=" + secret;
    private final SecureRandom random = new SecureRandom();
    private final Set<String> generatedIds = new HashSet<>();
    private final List<OnlineCollectionActivity> activities = new ArrayList<>();
    private final List<ExecutorService> writers = new ArrayList<>();
    private final List<String> unexpectedIntents = Collections.synchronizedList(new ArrayList<String>());
    private final AtomicBoolean allowCollectionLaunch = new AtomicBoolean();
    private final StringBuilder details = new StringBuilder();
    private Context target;
    private OnlineCollectionActivity online;
    private ActivityMonitor navigationMonitor;
    private SharedPreferences onlinePreferences;
    private Map<String, Object> originalOnlinePreferences;
    private boolean hadItems, onlineSnapshotReady, localSnapshotReady;
    private String originalItems;
    private Map<String, Object> originalLibraryPreferences;
    private String originalLibraryFile, originalLibraryBackup;
    private Map<String, String> originalVideos;
    private int checks;

    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }

    @Override public void onStart() {
        // Keep all polling and startActivitySync calls off the application's UI thread.
        new Thread(this::runChecks, "NativeOnlineChecks-worker").start();
    }

    private void check(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
        checks++; details.append("PASS ").append(description).append('\n');
    }

    private void ui(Runnable task) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try { task.run(); }
            catch (Throwable error) { failure.set(error); }
        });
        waitForIdleSync();
        Throwable error = failure.get();
        if (error instanceof Error) throw (Error)error;
        if (error instanceof RuntimeException) throw (RuntimeException)error;
        if (error != null) throw new RuntimeException(error);
    }

    private void waitUi(BooleanSupplier condition, String description) {
        long deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            AtomicBoolean ready = new AtomicBoolean();
            ui(() -> ready.set(condition.getAsBoolean()));
            if (ready.get()) return;
            SystemClock.sleep(60);
        }
        throw new AssertionError("Timed out: " + description);
    }

    private Object field(Object owner, String name) {
        try {
            Field value = owner.getClass().getDeclaredField(name);
            value.setAccessible(true); return value.get(owner);
        } catch (Exception error) { throw new RuntimeException(error); }
    }

    private void resumeCollection() {
        ui(() -> {
            try {
                Method resume = OnlineCollectionActivity.class.getDeclaredMethod("onResume");
                resume.setAccessible(true); resume.invoke(online);
            } catch (Exception error) { throw new RuntimeException(error); }
        });
    }

    private View tagged(String tag) { return online.getWindow().getDecorView().findViewWithTag(tag); }
    private ViewGroup rows() { return (ViewGroup)tagged("online_rows"); }
    private EditText input() { return (EditText)tagged("online_share_input"); }
    private EditText search() { return (EditText)tagged("online_search"); }
    private String status() { return ((TextView)tagged("online_list_status")).getText().toString(); }
    private View card(OnlineCollectionStore.Entry entry) { return tagged("online_entry_" + entry.key); }

    private void click(String tag) {
        ui(() -> {
            View view = tagged(tag);
            if (view == null || !view.isShown() || !view.isEnabled() || !view.performClick())
                throw new AssertionError("Missing or unclickable native view: " + tag);
        });
    }

    private boolean containsText(View view, String expected) {
        if (view instanceof TextView && ((TextView)view).getText().toString().contains(expected)) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i = 0; i < group.getChildCount(); i++)
                if (containsText(group.getChildAt(i), expected)) return true;
        }
        return false;
    }

    private boolean hasWebView(View view) {
        if (view instanceof WebView) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i = 0; i < group.getChildCount(); i++) if (hasWebView(group.getChildAt(i))) return true;
        }
        return false;
    }

    private boolean hasWebViewField() {
        try {
            for (Field value : OnlineCollectionActivity.class.getDeclaredFields()) {
                value.setAccessible(true);
                if (value.get(online) instanceof WebView) return true;
            }
            return false;
        } catch (Exception error) { throw new RuntimeException(error); }
    }

    @SuppressWarnings("unchecked")
    private List<OnlineCollectionStore.Entry> displayedEntries() {
        return (List<OnlineCollectionStore.Entry>)field(online, "entries");
    }

    private int cardCount() {
        int result = 0;
        for (int i = 0; i < rows().getChildCount(); i++) {
            Object tag = rows().getChildAt(i).getTag();
            if (tag instanceof String && ((String)tag).startsWith("online_entry_")) result++;
        }
        return result;
    }

    private boolean showsId(String id) {
        for (OnlineCollectionStore.Entry entry : displayedEntries())
            if (id.equals(entry.videoId)) return card(entry) != null;
        return false;
    }

    private void watchNavigation() {
        navigationMonitor = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                ComponentName destination = intent.getComponent();
                if (destination != null && target.getPackageName().equals(destination.getPackageName())
                        && OnlineCollectionActivity.class.getName().equals(destination.getClassName())
                        && allowCollectionLaunch.compareAndSet(true, false)) return null;
                // Block unexpected launches before they could open an app, browser or network player.
                unexpectedIntents.add(intent.getAction() + " -> "
                        + (destination == null ? "implicit activity" : destination.flattenToShortString()));
                return new ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        addMonitor(navigationMonitor);
    }

    private OnlineCollectionActivity launch(int expectedCount) {
        allowCollectionLaunch.set(true);
        try {
            online = (OnlineCollectionActivity)startActivitySync(new Intent(target, OnlineCollectionActivity.class)
                    .putExtra("theme", 0).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } finally { allowCollectionLaunch.set(false); }
        activities.add(online);
        ui(() -> writers.add((ExecutorService)field(online, "writes")));
        waitUi(() -> tagged("online_share_input") instanceof EditText && tagged("online_rows") instanceof ViewGroup
                && online.hasWindowFocus(), "native collection window");
        // onResume posts reload() onto the writer and then posts render() back to the UI.
        // Merely waiting for the window or for an idle UI queue is not sufficient.
        waitUi(() -> displayedEntries().size() == expectedCount && cardCount() == expectedCount,
                "initial asynchronous onResume reload");
        return online;
    }

    private String videoId() {
        while (true) {
            StringBuilder result = new StringBuilder("8");
            for (int i = 0; i < 18; i++) result.append(random.nextInt(10));
            if (generatedIds.add(result.toString())) return result.toString();
        }
    }

    private String share(String id) { return "https://www.douyin.com/video/" + id; }
    private String items() { return onlinePreferences.getString("items", "[]"); }
    private void installItems(String value) throws IOException {
        if (!onlinePreferences.edit().putString("items", value).commit())
            throw new IOException("Cannot save isolated online-link fixtures");
    }

    private interface IoAction { void run() throws IOException; }
    private void rejects(IoAction action, String description) throws IOException {
        try { action.run(); }
        catch (IOException expected) { check(true, description); return; }
        throw new AssertionError(description + ": expected IOException");
    }

    private boolean missing(OnlineCollectionStore store, String key) throws IOException {
        for (OnlineCollectionStore.Entry entry : store.all()) if (key.equals(entry.key)) return false;
        return true;
    }

    private OnlineCollectionStore.Entry byId(OnlineCollectionStore store, String id) throws IOException {
        for (OnlineCollectionStore.Entry entry : store.all()) if (id.equals(entry.videoId)) return entry;
        throw new AssertionError("Missing this run's offline fixture ID: " + id);
    }

    private boolean sameEntry(OnlineCollectionStore.Entry left, OnlineCollectionStore.Entry right) {
        return left.key.equals(right.key) && left.shareUrl.equals(right.shareUrl) && left.videoId.equals(right.videoId)
                && left.title.equals(right.title) && left.author.equals(right.author) && left.added == right.added;
    }

    private DouyinExtractor.VideoInfo metadata(String id, String title, String author) {
        // Deliberately unusable .invalid stream/token sentinels must never enter preferences.
        return new DouyinExtractor.VideoInfo(id, title, author, 12345, 576, 1024, Arrays.asList(mediaUrl));
    }

    private void metadataOnly(String description) throws Exception {
        Set<String> expected = new HashSet<>(Arrays.asList("key", "share", "videoId", "title", "author", "added"));
        JSONArray saved = new JSONArray(items());
        boolean schemaMatches = true;
        for (int i = 0; i < saved.length(); i++) {
            JSONObject row = saved.getJSONObject(i);
            Set<String> names = new HashSet<>();
            Iterator<String> keys = row.keys();
            while (keys.hasNext()) names.add(keys.next());
            schemaMatches &= expected.equals(names) && row.get("key") instanceof String
                    && row.get("share") instanceof String && row.get("videoId") instanceof String
                    && row.get("title") instanceof String && row.get("author") instanceof String
                    && row.get("added") instanceof Number;
        }
        check(schemaMatches, description + " persists only the six link/metadata fields");
        check(!items().contains(mediaUrl) && !items().contains(secret) && !items().contains("media-" + token)
                && !items().contains("\"urls\"") && !items().contains("\"token\""),
                description + " never persists the synthetic media URLs or token");
    }

    private void capacityChecks(OnlineCollectionStore first, OnlineCollectionStore second) throws Exception {
        check(OnlineCollectionStore.LIMIT == 300, "Native link collection limit is 300");
        JSONArray full = new JSONArray();
        for (int i = 0; i < OnlineCollectionStore.LIMIT; i++) {
            String id = videoId();
            full.put(new JSONObject().put("key", "NativeOnlineChecks-" + token + "-" + i)
                    .put("share", share(id)).put("videoId", id).put("title", "离线容量检查 " + i)
                    .put("author", "").put("added", 1L + i));
        }
        installItems(full.toString());
        check(first.all().size() == 300 && second.all().size() == 300, "Both store instances read exactly 300 isolated fixtures");
        String fullItems = items();
        rejects(() -> first.addShare(videoId()), "A 301st distinct link is rejected");
        check(fullItems.equals(items()), "Capacity rejection preserves the complete online list");
        OnlineCollectionStore.Entry existing = first.all().get(0);
        check(existing.key.equals(second.addShare(existing.videoId).key), "Duplicate lookup still succeeds at capacity");
        check(fullItems.equals(items()), "A duplicate at capacity does not rewrite saved metadata");
        full.put(new JSONObject().put("key", "NativeOnlineChecks-" + token + "-overflow").put("share", share(videoId())));
        installItems(full.toString());
        String overLimitItems = items();
        rejects(() -> second.all(), "Reading an over-limit list reports IOException");
        check(overLimitItems.equals(items()), "An over-limit read never repairs or truncates preferences");
        installItems("[]");
        check(first.all().isEmpty() && second.all().isEmpty(), "Both existing instances see the reset isolated online fixture list");
    }

    private void storeChecks(OnlineCollectionStore first, OnlineCollectionStore second) throws Exception {
        String id = videoId();
        long before = System.currentTimeMillis();
        OnlineCollectionStore.Entry primary = first.addShare("  " + id + "\n");
        check(share(id).equals(primary.shareUrl) && id.equals(primary.videoId), "Adding a bare video ID creates the canonical HTTPS share link");
        check(!primary.key.isEmpty() && primary.added >= before && primary.added <= System.currentTimeMillis(),
                "New link receives its own key and addition timestamp");
        check(primary.title.equals("作品 " + id) && primary.author.isEmpty(), "ID add uses local placeholder metadata without resolving");
        check(sameEntry(primary, second.find(primary.key)), "A separately created store immediately reads every new entry field");
        check(primary.key.equals(second.addShare(id).key) && first.all().size() == 1, "Adding the same ID twice returns one saved entry");
        check(primary.key.equals(first.addShare("复制链接 HTTP://WWW.DOUYIN.COM:80/video/" + id
                + "?source=offline#fragment ，打开抖音").key) && second.all().size() == 1,
                "A different share URL for the same known video ID is deduplicated");

        String sharedId = videoId();
        String normalized = share(sharedId) + "?from=native-offline";
        OnlineCollectionStore.Entry shared = second.addShare("离线分享文字 HTTP://WWW.DOUYIN.COM:80/video/" + sharedId
                + "?from=native-offline#discarded ，复制打开抖音。");
        check(normalized.equals(shared.shareUrl) && sharedId.equals(shared.videoId),
                "Full share text normalizes scheme, host, port, fragment and surrounding punctuation");
        check(first.all().size() == 2 && sameEntry(shared, first.find(shared.key)), "An existing store sees another instance's add");

        String shortUrl = "https://v.douyin.com/NativeOffline" + token + "/";
        OnlineCollectionStore.Entry shortEntry = first.addShare("离线短链测试 " + shortUrl + " ，仅保存不解析");
        check(shortUrl.equals(shortEntry.shareUrl) && shortEntry.videoId.isEmpty(), "Random shortlink is stored without resolving its video ID");
        check("待播放的作品".equals(shortEntry.title) && shortEntry.author.isEmpty(), "Unresolved shortlink retains local placeholder title and author");
        check(shortEntry.key.equals(second.addShare("重复同一分享 " + shortUrl + " " + shortUrl).key)
                && first.all().size() == 3, "Repeated identical shortlinks deduplicate to one entry");
        check(shortEntry.key.equals(second.addShare(shortUrl.replace("https://", "http://") + " " + shortUrl).key),
                "Equivalent HTTP and HTTPS copies normalize to the same saved shortlink");

        String tooLong = new String(new char[12001]).replace('\0', 'x');
        String[] invalid = {
            null, "", "file:///sdcard/NativeOnlineChecks-" + token + ".mp4",
            "https://www.douyin.com.evil.invalid/video/" + id,
            "https://notdouyin.com/video/" + id,
            "https://www.douyin.com@evil.invalid/video/" + id,
            "https://evil.invalid@www.douyin.com/video/" + id,
            share(id) + " " + share(sharedId),
            shortUrl + " https://example.invalid/" + token,
            tooLong
        };
        String[] reasons = { "null input", "empty input", "file URL", "lookalike host suffix", "lookalike host prefix",
                "fake host with userinfo", "userinfo on an official host", "two different official links",
                "official plus external link", "overlong share text" };
        for (int i = 0; i < invalid.length; i++) {
            final String candidate = invalid[i];
            String saved = items();
            rejects(() -> first.addShare(candidate), "Reject " + reasons[i]);
            check(saved.equals(items()), "Rejected " + reasons[i] + " leaves online items byte-for-byte unchanged");
        }
        metadataOnly("Before metadata update");

        String title = "原生离线标题 " + token;
        String author = "离线作者 " + token;
        first.updateMetadata(primary.key, metadata(id, title, author));
        OnlineCollectionStore.Entry updated = second.find(primary.key);
        check(title.equals(updated.title) && author.equals(updated.author) && id.equals(updated.videoId), "Matching metadata updates persist title, author and ID across store instances");
        check(primary.key.equals(updated.key) && primary.shareUrl.equals(updated.shareUrl) && primary.added == updated.added,
                "Metadata updates preserve key, original share link and original addition timestamp");
        check(primary.key.equals(second.addShare(id).key) && sameEntry(updated, first.find(primary.key)),
                "Deduplicating a known ID preserves the saved metadata");
        metadataOnly("After metadata update");
        String unchanged = items();
        String differentId = videoId();
        rejects(() -> second.updateMetadata(primary.key, metadata(differentId, "错误编号", "错误作者")),
                "Metadata with a different known video ID is rejected");
        check(unchanged.equals(items()) && sameEntry(updated, first.find(primary.key)), "Mismatched metadata cannot alter any persisted entry field");

        first.updateMetadata(shortEntry.key, metadata(differentId, "短链离线标题 " + token, "短链离线作者"));
        OnlineCollectionStore.Entry identified = second.find(shortEntry.key);
        check(differentId.equals(identified.videoId) && identified.title.equals("短链离线标题 " + token), "Supplied offline metadata can identify an unresolved shortlink");
        check(shortUrl.equals(identified.shareUrl) && shortEntry.added == identified.added, "Identifying a shortlink preserves its original link and timestamp");
        check(identified.key.equals(second.addShare(differentId).key) && first.all().size() == 3, "Adding an identified shortlink's video ID deduplicates across instances");
        metadataOnly("After shortlink identification");

        second.remove(shared.key);
        check(missing(first, shared.key) && first.all().size() == 2, "Removal through one instance is immediately visible to another");
        rejects(() -> first.find(shared.key), "Finding a removed link reports IOException");
        unchanged = items();
        first.updateMetadata(shared.key, metadata(sharedId, "已移除条目", "离线作者"));
        check(unchanged.equals(items()) && missing(second, shared.key), "Late metadata after removal never resurrects or rewrites the deleted link");
        String otherId = videoId();
        OnlineCollectionStore.Entry other = second.addShare(otherId);
        check(sameEntry(other, first.find(other.key)), "Already open store instances continue to observe later additions");
        first.remove(other.key);
        check(missing(second, other.key) && second.all().size() == 2, "Already open store instances continue to observe later removals");
        unchanged("Store checks");
    }

    private void uiChecks(OnlineCollectionStore store) throws Exception {
        launch(2);
        ui(() -> {
            Intent launch = online.getIntent();
            check(launch.getComponent() != null && OnlineCollectionActivity.class.getName().equals(launch.getComponent().getClassName())
                    && launch.getIntExtra("theme", -1) == 0, "Native collection starts by explicit Intent with theme 0");
            check(tagged("online_share_input") instanceof EditText && tagged("online_add") != null
                    && tagged("online_rows") instanceof ViewGroup && tagged("online_search") instanceof EditText
                    && tagged("online_list_back") != null && tagged("online_list_status") instanceof TextView,
                    "Native input, add, rows, search, back and status expose their automation tags");
            check(!hasWebView(online.getWindow().getDecorView()) && !hasWebViewField(), "Native collection contains no attached or retained WebView instance");
            check(containsText(online.getWindow().getDecorView(), "尚未自动同步抖音账号收藏"), "Native page explicitly says account collections have not been synchronized");
            check(containsText(online.getWindow().getDecorView(), "只保存链接与标题，不保存视频文件")
                    && containsText(online.getWindow().getDecorView(), "播放会使用网络流量"), "Native page states the link-only storage and playback network boundary");
            check(cardCount() == 2 && displayedEntries().size() == 2, "Initial onResume asynchronously renders the existing isolated fixtures");
        });
        check(unexpectedIntents.isEmpty(), "Opening the native collection launches no other Activity");

        String uiId = videoId();
        ui(() -> input().setText("复制打开抖音 " + share(uiId) + " ，原生离线添加检查"));
        click("online_add");
        waitUi(() -> tagged("online_add").isEnabled() && input().length() == 0 && showsId(uiId)
                && displayedEntries().size() == 3, "asynchronous UI add and subsequent list reload");
        OnlineCollectionStore.Entry added = byId(store, uiId);
        ui(() -> {
            check(card(added) != null && containsText(card(added), "作品 " + uiId), "UI add renders the newly saved fixture's placeholder title");
            check(input().length() == 0 && status().contains("已保存链接"), "Successful UI add clears the draft and reports a saved link");
            check(tagged("online_play_" + added.key) != null, "Only this run's added fixture has an inspected native play control; it is never clicked");
        });
        check(share(uiId).equals(added.shareUrl) && added.author.isEmpty(), "UI add persists only the normalized link and unresolved local metadata");

        ui(() -> search().setText(uiId));
        waitUi(() -> cardCount() == 1 && card(added) != null, "ID search filters to this run's newly added fixture");
        ui(() -> check(cardCount() == 1 && containsText(card(added), uiId), "Searching by video ID displays exactly the added fixture"));
        ui(() -> search().setText("no-match-" + token));
        waitUi(() -> cardCount() == 0 && containsText(rows(), "没有找到匹配的作品"), "nonmatching query empty state");
        ui(() -> check(cardCount() == 0 && containsText(rows(), "没有找到匹配的作品"), "A nonmatching search shows the native empty state"));
        ui(() -> search().setText(""));
        waitUi(() -> cardCount() == 3, "clear search restores all isolated fixture rows");
        ui(() -> check(cardCount() == 3 && card(added) != null, "Clearing search restores the added fixture alongside the existing fixtures"));

        String title = "UI离线标题" + token;
        String author = "UI离线作者" + token;
        store.updateMetadata(added.key, metadata(uiId, title, author));
        resumeCollection();
        waitUi(() -> card(added) != null && containsText(card(added), title) && containsText(card(added), author),
                "onResume asynchronous metadata reload");
        ui(() -> check(containsText(card(added), title) && containsText(card(added), author), "onResume reload eventually displays supplied offline title and author"));
        ui(() -> search().setText(title));
        waitUi(() -> cardCount() == 1 && card(added) != null, "title search after reload");
        ui(() -> check(cardCount() == 1 && containsText(card(added), title), "Title search displays the updated fixture"));
        ui(() -> search().setText(author));
        waitUi(() -> cardCount() == 1 && card(added) != null, "author search after reload");
        ui(() -> check(cardCount() == 1 && containsText(card(added), author), "Author search displays the updated fixture"));

        String saved = items();
        ui(() -> { search().setText(""); input().setText(uiId); });
        click("online_add");
        waitUi(() -> tagged("online_add").isEnabled() && input().length() == 0 && cardCount() == 3,
                "duplicate UI add completes");
        check(saved.equals(items()) && store.all().size() == 3, "A duplicate UI add preserves both the saved list and updated metadata");
        String invalid = "file:///sdcard/NativeOnlineChecks-" + token + ".mp4";
        ui(() -> input().setText(invalid));
        click("online_add");
        waitUi(() -> tagged("online_add").isEnabled() && !status().contains("已保存链接"), "invalid UI input reports a native error");
        ui(() -> check(invalid.equals(input().getText().toString()) && !status().isEmpty(), "Rejected UI input retains the draft and displays a native error"));
        check(saved.equals(items()) && store.all().size() == 3, "Rejected UI input leaves all saved links untouched");
        metadataOnly("After native UI add and search");
        ui(() -> check(!hasWebView(online.getWindow().getDecorView()) && !hasWebViewField(), "Add, search and metadata reload keep the entire collection native"));
        check(unexpectedIntents.isEmpty(), "Add, search and resume do not open another app, browser, share sheet or player");
        unchanged("Native UI checks");

        OnlineCollectionActivity first = online;
        click("online_list_back");
        waitUi(first::isDestroyed, "toolbar return finishes native collection");
        check(first.isFinishing() && first.isDestroyed(), "Native toolbar return exits the collection directly");
        launch(3);
        OnlineCollectionActivity second = online;
        ui(second::onBackPressed);
        waitUi(second::isDestroyed, "system back finishes native collection");
        check(second.isFinishing() && second.isDestroyed(), "System back also returns from the native collection directly");
        check(unexpectedIntents.isEmpty(), "Both collection return paths avoid external navigation");
    }

    private Map<String, Object> preferenceSnapshot(SharedPreferences preferences) {
        Map<String, Object> result = new TreeMap<>();
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
            Object value = entry.getValue();
            result.put(entry.getKey(), value instanceof Set<?> ? new HashSet<>((Set<?>)value) : value);
        }
        return result;
    }

    private SharedPreferences libraryPreferences() {
        return target.getSharedPreferences("douyinclip-library", Context.MODE_PRIVATE);
    }

    private String libraryPreferenceFile(String suffix) throws Exception {
        return fingerprint(new File(target.getApplicationInfo().dataDir, "shared_prefs/douyinclip-library.xml" + suffix));
    }

    private String fingerprint(File file) throws Exception {
        if (!file.exists()) return "MISSING";
        if (!file.isFile()) throw new IOException("Expected regular file: " + file);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[65536]; int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
        return file.length() + ":" + file.lastModified() + ":" + hex;
    }

    private Map<String, String> videos() throws Exception {
        Map<String, String> result = new TreeMap<>();
        inventory(new File(target.getFilesDir().getCanonicalFile(), "videos"), "", result);
        return result;
    }

    private void inventory(File file, String path, Map<String, String> result) throws Exception {
        if (!file.getAbsoluteFile().equals(file.getCanonicalFile())) throw new IOException("Unexpected linked video path: " + file);
        if (!file.exists()) { result.put(path, "MISSING"); return; }
        if (!file.isDirectory()) { result.put(path, fingerprint(file)); return; }
        result.put(path + "/", "DIRECTORY:" + file.lastModified());
        File[] children = file.listFiles();
        if (children == null) throw new IOException("Cannot inventory private videos: " + file);
        for (File child : children) inventory(child, path + "/" + child.getName(), result);
    }

    private void unchanged(String phase) throws Exception {
        check(originalLibraryPreferences.equals(preferenceSnapshot(libraryPreferences())), phase + " preserves every real local-library preference value");
        check(originalLibraryFile.equals(libraryPreferenceFile("")) && originalLibraryBackup.equals(libraryPreferenceFile(".bak")),
                phase + " preserves local-library XML/backup bytes, lengths and modification timestamps");
        check(originalVideos.equals(videos()), phase + " preserves files/videos paths, bytes, lengths and file/directory modification timestamps");
    }

    private void closeActivities() throws Exception {
        Throwable failure = null;
        try {
            ui(() -> {
                for (OnlineCollectionActivity activity : activities)
                    if (!activity.isDestroyed() && !activity.isFinishing()) activity.finish();
            });
            waitUi(() -> {
                for (OnlineCollectionActivity activity : activities) if (!activity.isDestroyed()) return false;
                return true;
            }, "all test-owned native collection Activities destroyed");
        } catch (Throwable error) { failure = recordFailure(failure, error, "finish test-owned native Activities"); }
        // Even if a lifecycle assertion fails, drain or cancel every known writer before
        // touching the original items. Never leave a queued UI add behind restoration.
        for (ExecutorService writer : writers) {
            try {
                writer.shutdown();
                if (!writer.awaitTermination(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    writer.shutdownNow();
                    if (!writer.awaitTermination(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                        throw new AssertionError("Native collection writer did not stop before online items restoration");
                }
            } catch (Throwable error) {
                writer.shutdownNow();
                failure = recordFailure(failure, error, "stop native collection writer");
            }
        }
        if (failure instanceof Error) throw (Error)failure;
        if (failure instanceof Exception) throw (Exception)failure;
        if (failure != null) throw new RuntimeException(failure);
    }

    private Throwable recordFailure(Throwable prior, Throwable error, String phase) {
        details.append("FAIL ").append(phase).append(": ").append(error).append('\n');
        if (prior == null) return error;
        if (prior != error) prior.addSuppressed(error);
        return prior;
    }

    private Throwable cleanup(Throwable failure) {
        try {
            closeActivities();
            check(true, "All test-owned Activity writers stop before original online items are restored");
        } catch (Throwable error) { failure = recordFailure(failure, error, "close native collection Activities"); }
        try {
            if (onlineSnapshotReady) {
                SharedPreferences.Editor restore = onlinePreferences.edit();
                if (hadItems) restore.putString("items", originalItems);
                else restore.remove("items");
                if (!restore.commit()) throw new IOException("Could not restore original online items");
                check(onlinePreferences.contains("items") == hadItems
                                && (!hadItems || originalItems.equals(onlinePreferences.getString("items", null))),
                        "Finally restores the exact original online items string and key presence");
                check(originalOnlinePreferences.equals(preferenceSnapshot(onlinePreferences)), "Finally preserves every other online preference value");
            }
        } catch (Throwable error) { failure = recordFailure(failure, error, "restore original online preferences"); }
        try { if (localSnapshotReady) unchanged("Finally cleanup"); }
        catch (Throwable error) { failure = recordFailure(failure, error, "verify real local library remains unchanged"); }
        try {
            if (navigationMonitor != null) removeMonitor(navigationMonitor);
            check(unexpectedIntents.isEmpty(), "Entire offline run contains no unexpected Activity navigation");
        } catch (Throwable error) { failure = recordFailure(failure, error, "remove offline navigation guard"); }
        return failure;
    }

    private void runChecks() {
        Bundle out = new Bundle(); Throwable failure = null;
        try {
            target = getTargetContext();
            originalLibraryPreferences = preferenceSnapshot(libraryPreferences());
            originalLibraryFile = libraryPreferenceFile(""); originalLibraryBackup = libraryPreferenceFile(".bak");
            originalVideos = videos(); localSnapshotReady = true;
            onlinePreferences = target.getSharedPreferences("douyinclip-online-links", Context.MODE_PRIVATE);
            originalOnlinePreferences = preferenceSnapshot(onlinePreferences);
            hadItems = onlinePreferences.contains("items");
            originalItems = hadItems ? onlinePreferences.getString("items", null) : null;
            onlineSnapshotReady = true;
            installItems("[]");
            OnlineCollectionStore first = new OnlineCollectionStore(target);
            OnlineCollectionStore second = new OnlineCollectionStore(target);
            capacityChecks(first, second);
            storeChecks(first, second);
            watchNavigation();
            uiChecks(second);
        } catch (Throwable error) { failure = recordFailure(failure, error, "native offline checks"); }
        finally { failure = cleanup(failure); }
        out.putInt("checks", checks); out.putString("details", details.toString());
        out.putString("scope", "Account-free offline native link-store/UI checks, restoring original online items; "
                + "real local-library preferences and files/videos are read-only hash/timestamp snapshots; "
                + "no resolver, player, account login, account sync or real playback is exercised");
        out.putString("result", failure == null ? "PASS" : "FAIL");
        if (failure != null) {
            out.putString("error", failure.toString());
            java.io.StringWriter stack = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(stack)); out.putString("stack", stack.toString());
        }
        // The host script reads result/error; always complete with the Instrumentation success code.
        finish(-1, out);
    }
}
