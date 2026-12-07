package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Rect;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;
import com.douyinclip.mobile.LibraryStore;
import com.douyinclip.mobile.MainActivity;
import com.douyinclip.mobile.PlaybackQueue;
import com.douyinclip.mobile.PlayerActivity;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Real touch events and native decoding, in a separate test APK on dedicated emulators only. */
public final class FeedChecks extends Instrumentation {
    private PlayerActivity player;
    private MainActivity main;
    private LibraryStore store;
    private final List<LibraryStore.Item> testFixtures = new ArrayList<>();
    private int checks;
    private final StringBuilder details = new StringBuilder();
    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }
    private void ui(Runnable task) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try { task.run(); } catch (Throwable error) { failure.set(error); }
        });
        waitForIdleSync();
        Throwable error = failure.get();
        if (error instanceof Error) throw (Error)error;
        if (error instanceof RuntimeException) throw (RuntimeException)error;
        if (error != null) throw new RuntimeException(error);
    }
    private Object field(Object owner, String name) {
        try { Field value = owner.getClass().getDeclaredField(name); value.setAccessible(true); return value.get(owner); }
        catch (Exception error) { throw new RuntimeException(error); }
    }
    private void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
        checks++; details.append("PASS ").append(message).append('\n');
    }
    private void waitFor(java.util.function.BooleanSupplier condition, String message) {
        long end = SystemClock.elapsedRealtime() + 12000;
        while (SystemClock.elapsedRealtime() < end) {
            AtomicReference<Boolean> pass = new AtomicReference<>(false);
            ui(() -> pass.set(condition.getAsBoolean()));
            if (pass.get()) { check(true, message); return; }
            SystemClock.sleep(40);
        }
        throw new AssertionError("Timed out: " + message + "; current=" + (player == null ? "none" : player.getCurrentIndex()));
    }
    private View find(String tag) { return player.getWindow().getDecorView().findViewWithTag(tag); }
    private boolean containsText(View view, String expected) {
        if (view instanceof TextView && expected.contentEquals(((TextView)view).getText())) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), expected)) return true;
        }
        return false;
    }
    private MediaPlayer media() { return (MediaPlayer)field(player, "player"); }
    private boolean ready() { return Boolean.TRUE.equals(field(player, "prepared")); }
    private void tapTag(String tag) { ui(() -> { View view = find(tag); if (view == null) throw new AssertionError(tag); view.performClick(); }); }
    private float[] point(float x, float y) {
        AtomicReference<float[]> result = new AtomicReference<>();
        ui(() -> { View view = find("feed_surface"); int[] at = new int[2]; view.getLocationOnScreen(at); result.set(new float[]{at[0] + view.getWidth() * x, at[1] + view.getHeight() * y}); });
        return result.get();
    }
    private void event(long down, int action, float[] point) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point[0], point[1], 0);
        sendPointerSync(event); event.recycle();
    }
    private void tap(float[] at) {
        long down = SystemClock.uptimeMillis(); event(down, MotionEvent.ACTION_DOWN, at); SystemClock.sleep(30); event(down, MotionEvent.ACTION_UP, at);
    }
    private void swipe(boolean next) {
        float[] from = point(.33f, next ? .61f : .30f), to = point(.33f, next ? .28f : .63f);
        long down = SystemClock.uptimeMillis(); event(down, MotionEvent.ACTION_DOWN, from);
        for (int i = 1; i <= 12; i++) {
            SystemClock.sleep(15); event(down, MotionEvent.ACTION_MOVE, new float[]{from[0], from[1] + (to[1] - from[1]) * i / 12});
        }
        event(down, MotionEvent.ACTION_UP, to);
    }
    private PlayerActivity open(List<LibraryStore.Item> list, String uri) throws Exception {
        Intent intent = PlaybackQueue.intent(getTargetContext(), list, uri, "滑动回归测试").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PlayerActivity result = (PlayerActivity)startActivitySync(intent); player = result;
        return result;
    }
    private void closePlayer() {
        PlayerActivity closing = player; ui(() -> closing.finish());
        waitFor(() -> field(closing, "player") == null && closing.isDestroyed(), "Feed closes and releases its only media player");
    }
    private void cleanupStaleFixtures() {
        try {
            String cache = getTargetContext().getCacheDir().getCanonicalPath() + File.separator;
            for (LibraryStore.Item item : store.all()) {
                if (!item.title.startsWith("竖滑测试 ") || !"file".equals(Uri.parse(item.uri).getScheme())) continue;
                File fixture = new File(Uri.parse(item.uri).getPath()).getCanonicalFile();
                if (fixture.getPath().startsWith(cache) && fixture.getName().startsWith("feed-fixture-")) {
                    store.removeFromLibrary(item.uri);
                    fixture.delete();
                }
            }
        } catch (Exception ignored) { }
    }
    private void cleanupTestFixtures() {
        try {
            ui(() -> {
                if (player != null && !player.isFinishing()) player.finish();
                if (main != null && !main.isFinishing()) main.finish();
            });
            if (player != null) {
                java.util.concurrent.ExecutorService writes = (java.util.concurrent.ExecutorService)field(player, "writes");
                if (!writes.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("Player preference writes did not stop before fixture cleanup");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(error);
        }
        if (store != null) for (LibraryStore.Item fixture : new ArrayList<>(testFixtures)) {
            try {
                File file = new File(Uri.parse(fixture.uri).getPath()).getCanonicalFile();
                String cache = getTargetContext().getCacheDir().getCanonicalPath() + File.separator;
                if (!file.getPath().startsWith(cache) || !file.getName().startsWith("feed-fixture-"))
                    throw new IllegalStateException("Refusing to delete a non-fixture file");
                store.removeFromLibrary(fixture.uri);
                if (file.exists() && !file.delete()) throw new IllegalStateException("Cannot remove fixture file");
            } catch (Exception error) { throw new RuntimeException(error); }
        }
        testFixtures.clear();
    }
    private boolean sameLibrary(List<LibraryStore.Item> before, List<LibraryStore.Item> after) {
        if (before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            LibraryStore.Item a = before.get(i), b = after.get(i);
            if (!a.uri.equals(b.uri) || !a.title.equals(b.title) || !a.author.equals(b.author)
                    || a.durationMs != b.durationMs || a.size != b.size || a.added != b.added
                    || a.favorite != b.favorite) return false;
        }
        return true;
    }
    @Override public void onStart() {
        Bundle answer = new Bundle();
        try {
            store = new LibraryStore(getTargetContext());
            cleanupStaleFixtures();
            List<LibraryStore.Item> savedLibrary = store.all();
            List<LibraryStore.Item> list = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                File video = new File(getTargetContext().getCacheDir(), "feed-fixture-" + SystemClock.elapsedRealtime() + "-" + i + ".mp4");
                try (InputStream input = getContext().getAssets().open("sample.mp4"); FileOutputStream output = new FileOutputStream(video)) {
                    byte[] data = new byte[65536]; int count; while ((count = input.read(data)) != -1) output.write(data, 0, count);
                }
                String title = i == 1 ? "竖滑测试 2 · 这是一个用于验证本地视频播放页紧凑底部文案的超长标题，用来检查点击标题后可以展开完整内容并再次收起。" : "竖滑测试 " + (i + 1);
                LibraryStore.Item item = new LibraryStore.Item(Uri.fromFile(video).toString(), title, "本地实测", 19967, video.length(), 10000 - i, false);
                testFixtures.add(item);
                store.record(item); store.favorite(item.uri, false); list.add(item);
            }
            Intent queue = PlaybackQueue.intent(getTargetContext(), list, list.get(1).uri, "当前筛选");
            PlaybackQueue loaded = PlaybackQueue.load(getTargetContext(), queue);
            check(loaded.items.size() == 3 && loaded.startIndex == 1, "Private queue keeps exact order and tapped starting item");
            check(!queue.hasExtra("video_list"), "Queue is app-private rather than a Binder-sized video list");
            try {
                PlaybackQueue.load(getTargetContext(), new Intent().putExtra("feed_queue", new File(getTargetContext().getFilesDir(), "outside.queue").getPath()));
                throw new AssertionError("External queue path accepted");
            } catch (java.io.IOException expected) { check(true, "Queue path outside its private directory is rejected"); }
            open(list, list.get(1).uri);
            waitFor(() -> ready() && media().isPlaying(), "Tapped middle video starts native playback");
            check(player.getCurrentIndex() == 1 && player.getCurrentUri().equals(list.get(1).uri), "Feed starts at the selected middle cover");
            ui(() -> check(media().isLooping(), "Current video loops instead of displaying an ended panel"));
            ui(() -> {
                View decor = player.getWindow().getDecorView();
                check(find("feed_author") == null && !containsText(decor, "本地实测"), "Playback overlay does not render the item author");
                TextView title = (TextView)find("feed_title");
                check(title != null && title.getText().toString().startsWith("竖滑测试 2 · 这是一个用于验证本地视频播放页") && title.getMaxLines() == 2, "Long playback title starts compact and can expand on demand");
                check(title.getLayout() != null && title.getLayout().getLineCount() == 2, "Long title occupies no more than two rendered lines when collapsed");
                View compactMetadata = find("feed_metadata");
                check(compactMetadata != null && compactMetadata.getHeight() <= Math.round(72 * getTargetContext().getResources().getDisplayMetrics().density), "Collapsed title and hint fit in a compact measured footer");
                title.performClick();
                check(title.getMaxLines() == 7, "Long playback title expands when tapped");
                title.performClick();
                check(title.getMaxLines() == 2, "Expanded playback title collapses when tapped again");
                check(find("feed_hint") != null && ((TextView)find("feed_hint")).getMaxLines() == 1, "Playback hint stays on one compact line");
                check(find("feed_position") != null && find("feed_progress") != null && find("feed_favorite") != null, "Feed has compact position progress and side actions");
                float density = getTargetContext().getResources().getDisplayMetrics().density;
                check(find("feed_favorite").getWidth() >= Math.round(64 * density) && find("feed_favorite").getHeight() >= Math.round(72 * density)
                        && find("feed_share").getWidth() >= Math.round(64 * density) && find("feed_share").getHeight() >= Math.round(72 * density), "Favorite and share keep at least 64x72dp touch targets");
                check(find("feed_progress").getHeight() >= Math.round(48 * density), "Progress retains at least a 48dp touch target");
            });
            boolean authorPreserved = false;
            for (LibraryStore.Item item : store.all())
                if (item.uri.equals(list.get(1).uri) && "本地实测".equals(item.author)) authorPreserved = true;
            check(authorPreserved, "Library metadata retains the item author for search and identification");
            ui(() -> check(player.getWindow().getDecorView().findViewWithTag("fullscreen") == null, "No legacy fullscreen toolbar is required to watch"));
            tap(point(.33f, .40f));
            waitFor(() -> ready() && !media().isPlaying(), "Single tap on the real surface pauses playback");
            tap(point(.33f, .40f));
            waitFor(() -> ready() && media().isPlaying(), "Single tap continues playback");
            float[] start = point(.33f, .55f), moved = point(.33f, .47f);
            long down = SystemClock.uptimeMillis(); event(down, MotionEvent.ACTION_DOWN, start); event(down, MotionEvent.ACTION_MOVE, moved);
            ui(() -> check(Math.abs(((View)field(player, "currentPage")).getTranslationY()) > 10, "Video page follows the finger before release"));
            event(down, MotionEvent.ACTION_CANCEL, moved);
            waitFor(() -> Math.abs(((View)field(player, "currentPage")).getTranslationY()) < 1, "Cancelled drag springs back without changing pages");
            check(player.getCurrentIndex() == 1, "Cancelled drag preserves selected video");
            MediaPlayer old = media(); swipe(true);
            waitFor(() -> player.getCurrentIndex() == 2 && ready() && media().isPlaying(), "Up swipe switches to next video and starts it");
            check(media() != old && player.getCurrentUri().equals(list.get(2).uri), "Next page owns a new player and the correct local URI");
            swipe(true); SystemClock.sleep(300);
            check(player.getCurrentIndex() == 2, "Last-page upward swipe stays at the end without wrapping");
            swipe(false);
            waitFor(() -> player.getCurrentIndex() == 1 && ready(), "Down swipe returns to the preceding video");
            swipe(false);
            waitFor(() -> player.getCurrentIndex() == 0 && ready(), "A second down swipe reaches the first video");
            swipe(false); SystemClock.sleep(300);
            check(player.getCurrentIndex() == 0, "First-page downward swipe stays at the beginning");
            int[] dimensions = new int[2];
            ui(() -> { ViewGroup pages = (ViewGroup)find("feed_surface"); dimensions[0] = pages.getChildCount(); });
            check(dimensions[0] <= 3, "Only neighboring pages are kept in the feed view hierarchy");
            float[] doubleAt = point(.32f, .40f); tap(doubleAt); SystemClock.sleep(70); tap(doubleAt);
            waitFor(() -> find("feed_favorite").getContentDescription().toString().contains("已收藏"), "Double tap marks the current video as a favorite");
            waitFor(() -> { for (LibraryStore.Item item : store.all()) if (item.uri.equals(list.get(0).uri)) return item.favorite; return false; }, "Favorite is durably saved to the local video library");
            tap(doubleAt); SystemClock.sleep(70); tap(doubleAt); SystemClock.sleep(360);
            check(find("feed_favorite").getContentDescription().toString().contains("已收藏"), "Repeated double tap keeps favorite enabled rather than toggling it off");
            ui(() -> check(find("feed_mute") == null && find("feed_favorite") != null && find("feed_share") != null,
                    "Side actions contain favorite and share without a sound button"));
            android.media.AudioManager audio = (android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
            int originalVolume = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            int volumeKey = originalVolume > 0 ? android.view.KeyEvent.KEYCODE_VOLUME_DOWN : android.view.KeyEvent.KEYCODE_VOLUME_UP;
            try {
                sendKeyDownUpSync(volumeKey);
                waitFor(() -> audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != originalVolume,
                        "Hardware volume key changes the system media volume during playback");
            } finally {
                sendKeyDownUpSync(originalVolume > 0 ? android.view.KeyEvent.KEYCODE_VOLUME_UP : android.view.KeyEvent.KEYCODE_VOLUME_DOWN);
            }
            final int seekIndex = player.getCurrentIndex();
            AtomicReference<float[]> seek = new AtomicReference<>();
            ui(() -> { View view = find("feed_progress"); int[] at = new int[2]; view.getLocationOnScreen(at); seek.set(new float[]{at[0] + view.getWidth() * .65f, at[1] + view.getHeight() / 2f}); });
            tap(seek.get());
            waitFor(() -> ready() && media().getCurrentPosition() > 9000, "Thin progress bar has a real draggable/tappable seek target");
            check(player.getCurrentIndex() == seekIndex, "Seeking does not trigger a vertical page change");
            for (int target : new int[]{2, 0, 2, 1, 0}) ui(() -> player.moveTo(target));
            waitFor(() -> player.getCurrentIndex() == 0 && ready() && media().isPlaying(), "Rapid programmatic page changes cannot revive old players");
            ActivityMonitor recreatedMonitor = addMonitor(PlayerActivity.class.getName(), null, false);
            ui(() -> player.recreate());
            Activity recreated = waitForMonitorWithTimeout(recreatedMonitor, 10000); removeMonitor(recreatedMonitor);
            check(recreated instanceof PlayerActivity, "Feed activity can be recreated"); player = (PlayerActivity)recreated;
            waitFor(() -> ready() && player.getCurrentIndex() == 0 && media().isPlaying(), "Recreated feed restores its current URI and playing intent");
            check(find("feed_favorite").getContentDescription().toString().contains("已收藏"), "Favorite UI survives activity recreation");
            // End-of-file behavior is exercised on actual MediaPlayer, not a mock.
            ui(() -> { media().seekTo(media().getDuration() - 300, MediaPlayer.SEEK_CLOSEST); if (!media().isPlaying()) player.togglePlayback(); });
            waitFor(() -> ready() && media().isPlaying() && media().getCurrentPosition() < 5000, "Video reaches its end and loops without leaving the page");
            check(player.getCurrentIndex() == 0, "Looping does not automatically advance the local feed");
            closePlayer();
            List<LibraryStore.Item> broken = Arrays.asList(new LibraryStore.Item("content://com.douyinclip.missing/video/1", "失效授权", "本地测试", 0, 0, 1, false), list.get(1));
            open(broken, broken.get(0).uri);
            waitFor(() -> find("feed_error").getVisibility() == View.VISIBLE, "Unreadable URI displays a friendly in-feed error");
            swipe(true);
            waitFor(() -> player.getCurrentIndex() == 1 && ready(), "An unreadable item can be swiped away to a playable video");
            closePlayer();
            open(Arrays.asList(list.get(1)), list.get(1).uri);
            waitFor(this::ready, "A single-video feed remains playable"); swipe(true); SystemClock.sleep(300);
            check(player.getCurrentIndex() == 0, "Single-video feed safely handles both boundaries"); closePlayer();
            // The MainActivity entry must preserve the current search/favorites ordering too.
            main = (MainActivity)startActivitySync(new Intent(getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            ui(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_search")).setText("竖滑测试"));
            ActivityMonitor entryMonitor = addMonitor(PlayerActivity.class.getName(), null, false);
            ui(() -> main.openItem(list.get(1)));
            Activity entry = waitForMonitorWithTimeout(entryMonitor, 10000); removeMonitor(entryMonitor);
            check(entry instanceof PlayerActivity, "Library cover opens the vertical feed instead of an external player"); player = (PlayerActivity)entry;
            waitFor(() -> ready() && player.getCurrentUri().equals(list.get(1).uri), "Search-filtered entry starts at exactly the tapped video");
            check(((List<?>)field(player, "items")).size() == 3 && player.getCurrentIndex() == 1, "Feed queue keeps the search order and selected middle index");
            closePlayer();
            cleanupTestFixtures();
            check(sameLibrary(savedLibrary, store.all()), "Feed checks preserve all pre-existing library metadata");
            answer.putString("result", "PASS"); answer.putInt("checks", checks); answer.putString("details", details.toString()); finish(Activity.RESULT_OK, answer);
        } catch (Throwable error) {
            try { cleanupTestFixtures(); } catch (Throwable cleanupError) { error.addSuppressed(cleanupError); }
            answer.putString("result", "FAIL"); answer.putString("details", details.toString()); answer.putString("error", error.toString());
            java.io.StringWriter stack = new java.io.StringWriter(); error.printStackTrace(new java.io.PrintWriter(stack)); answer.putString("stack", stack.toString()); finish(Activity.RESULT_CANCELED, answer);
        }
    }
}
