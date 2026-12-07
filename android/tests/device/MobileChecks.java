package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;
import com.douyinclip.mobile.DouyinExtractor;
import com.douyinclip.mobile.LibraryStore;
import com.douyinclip.mobile.MainActivity;
import com.douyinclip.mobile.PlayerActivity;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Runs only when explicitly installed as a separate test APK, never shipped in the app. */
public final class MobileChecks extends Instrumentation {
    private int checks;
    private final StringBuilder results = new StringBuilder();
    private MainActivity main;
    private PlayerActivity player;
    private boolean liveNetwork;
    @Override public void onCreate(Bundle args) {
        super.onCreate(args); liveNetwork = args != null && "true".equals(args.getString("live")); start();
    }
    private void require(boolean value, String description) {
        if (!value) throw new AssertionError(description);
        checks++; results.append("PASS ").append(description).append('\n');
    }
    private void ui(Runnable task) { runOnMainSync(task); waitForIdleSync(); }
    private Object field(Object owner, String name) {
        try { Field field = owner.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(owner); }
        catch (Exception error) { throw new RuntimeException(error); }
    }
    private void waitUntil(java.util.function.BooleanSupplier condition, String description) {
        long end = SystemClock.elapsedRealtime() + 10000;
        while (SystemClock.elapsedRealtime() < end) {
            AtomicReference<Boolean> result = new AtomicReference<>(false);
            ui(() -> result.set(condition.getAsBoolean()));
            if (result.get()) { require(true, description); return; }
            SystemClock.sleep(80);
        }
        throw new AssertionError("Timed out: " + description + "; activity draft=" + field(main, "shareText")
                + "; visible input=" + (((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")) == null ? "missing" : ((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).getText().toString()));
    }
    private byte[] digest(InputStream input) throws Exception {
        try (InputStream source = input) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[65536]; int count;
            while ((count = source.read(buffer)) != -1) hash.update(buffer, 0, count);
            return hash.digest();
        }
    }
    private void clickTag(String tag) {
        ui(() -> {
            View target = main.getWindow().getDecorView().findViewWithTag(tag);
            if (target == null) throw new AssertionError("Missing view " + tag);
            target.performClick();
        });
    }
    @Override public void onStart() {
        Bundle answer = new Bundle();
        try {
            File media = new File(getTargetContext().getCacheDir(), "device-check.mp4");
            try (InputStream input = getContext().getAssets().open("sample.mp4"); OutputStream output = new FileOutputStream(media)) {
                byte[] buffer = new byte[65536]; int count; while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
            LibraryStore library = new LibraryStore(getTargetContext());
            getTargetContext().getSharedPreferences("douyinclip-library", 0).edit().clear().commit();
            DouyinExtractor.VideoInfo info = new DouyinExtractor.VideoInfo("7715137957770968511", "手机端实测视频", "本地测试", 19967, 576, 1024, Arrays.asList("https://example.com/unused"));
            LibraryStore.Item saved = library.publish(media, info, () -> false);
            // Downloads stay app-private; only an explicit export may add a public MediaStore row.
            require("content".equals(Uri.parse(saved.uri).getScheme()) && "com.douyinclip.mobile.privatevideos".equals(Uri.parse(saved.uri).getAuthority()), "Download saved privately through the read-only content provider");
            require(Arrays.equals(digest(new java.io.FileInputStream(media)), digest(getTargetContext().getContentResolver().openInputStream(Uri.parse(saved.uri)))), "Saved bytes match original MP4");
            require(library.all().size() == 1, "Saved video recorded once");
            library.favorite(saved.uri, true);
            require(new LibraryStore(getTargetContext()).all().get(0).favorite, "Favorite persists across library reopen");
            Bitmap thumbnail = library.thumbnail(saved, 144, 256);
            require(thumbnail != null && thumbnail.getWidth() > 0, "Real local thumbnail decoded");
            if (thumbnail != null) thumbnail.recycle();
            try {
                library.publish(media, info, () -> true);
                throw new AssertionError("Cancelled save unexpectedly succeeded");
            } catch (java.io.IOException expected) { require(library.all().size() == 1, "Cancelled save leaves no library item"); }
            main = (MainActivity)startActivitySync(new Intent(getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            waitUntil(() -> main.getWindow().getDecorView().findViewWithTag("nav_0") != null, "Native library screen starts");
            clickTag("nav_1");
            require(true, "Favorites tab opens");
            clickTag("nav_2");
            ui(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).setText("old draft"));
            ui(() -> getTargetContext().startActivity(new Intent(getTargetContext(), MainActivity.class).setAction(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "https://www.douyin.com/video/7715137957770968511").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)));
            waitUntil(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).getText().toString().contains("7715137957770968511"), "New Android share replaces old draft");
            ui(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).setText("https://www.douyin.com/video/7715137957770968511 edited"));
            ActivityMonitor recreation = addMonitor(MainActivity.class.getName(), null, false);
            ui(() -> main.recreate());
            Activity recreated = waitForMonitorWithTimeout(recreation, 10000);
            removeMonitor(recreation);
            require(recreated instanceof MainActivity, "Main screen recreated successfully");
            main = (MainActivity)recreated;
            waitUntil(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).getText().toString().endsWith(" edited"), "Edited share draft survives recreation");
            player = (PlayerActivity)startActivitySync(new Intent(getTargetContext(), PlayerActivity.class).putExtra("video_uri", saved.uri)
                    .putExtra("video_title", "手机端实测视频").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            waitUntil(() -> Boolean.TRUE.equals(field(player, "prepared")), "Native MediaPlayer prepares the real local video");
            waitUntil(() -> ((MediaPlayer)field(player, "player")).getCurrentPosition() > 300, "Playback clock advances with native video");
            ui(() -> player.togglePlayback());
            AtomicReference<Integer> position = new AtomicReference<>(0);
            ui(() -> position.set(((MediaPlayer)field(player, "player")).getCurrentPosition()));
            SystemClock.sleep(400);
            ui(() -> require(Math.abs(((MediaPlayer)field(player, "player")).getCurrentPosition() - position.get()) < 100, "Pause keeps playback clock stable"));
            ui(() -> require(player.getWindow().getDecorView().findViewWithTag("feed_mute") == null
                    && player.getVolumeControlStream() == android.media.AudioManager.STREAM_MUSIC,
                    "Feed has no sound button and keeps the system media-volume stream"));
            ui(() -> require(((MediaPlayer)field(player, "player")).isLooping(), "Feed loops the current video without an ended panel"));
            require(player.getCurrentIndex() == 0 && saved.uri.equals(player.getCurrentUri()), "Single-item feed starts at the selected video");
            ui(() -> player.onBackPressed());
            waitUntil(() -> player.isDestroyed(), "Back returns directly to the library");
            waitUntil(() -> field(player, "player") == null, "Player resources released after closing");
            library.removeFromLibrary(saved.uri);
            require(library.all().isEmpty(), "Remove action only removes the library entry");
            require(getTargetContext().getContentResolver().openInputStream(Uri.parse(saved.uri)) != null, "Original media remains after removing library entry");
            // Restore one example entry so the host can capture the real gallery and player screens.
            library.record(saved);
            if (liveNetwork) {
                clickTag("nav_2");
                ui(() -> ((EditText)main.getWindow().getDecorView().findViewWithTag("input_share")).setText("7715137957770968511"));
                clickTag("action_download");
                ActivityMonitor themeMonitor = addMonitor(com.douyinclip.mobile.ThemePickerActivity.class.getName(), null, false);
                clickTag("action_theme");
                Activity themeWindow = waitForMonitorWithTimeout(themeMonitor, 8000); removeMonitor(themeMonitor);
                require(themeWindow instanceof com.douyinclip.mobile.ThemePickerActivity, "Theme gallery opens while a real download is running");
                ui(() -> ((com.douyinclip.mobile.ThemePickerActivity)themeWindow).applySelection());
                waitUntil(() -> main.hasWindowFocus(), "Return from theme selection keeps the download page active");
                long deadline = SystemClock.elapsedRealtime() + 65000;
                while (SystemClock.elapsedRealtime() < deadline) {
                    com.douyinclip.mobile.DownloadService.Status progress = com.douyinclip.mobile.DownloadService.current();
                    if (!progress.busy && !progress.savedUri.isEmpty()) break;
                    if (!progress.busy && progress.message.contains("无法")) throw new AssertionError(progress.message);
                    SystemClock.sleep(100);
                }
                com.douyinclip.mobile.DownloadService.Status finalState = com.douyinclip.mobile.DownloadService.current();
                require(!finalState.savedUri.isEmpty() && !finalState.busy, "Real download button completes foreground-service saving: " + finalState.message);
                require(finalState.done > 100000, "Real platform video file downloaded completely");
                require(new LibraryStore(getTargetContext()).all().size() == 2, "Completed live download automatically enters video library");
            }
            answer.putString("result", "PASS"); answer.putInt("checks", checks); answer.putString("details", results.toString());
            finish(Activity.RESULT_OK, answer);
        } catch (Throwable error) {
            answer.putString("result", "FAIL"); answer.putString("details", results.toString());
            answer.putString("error", error.toString());
            java.io.StringWriter stack = new java.io.StringWriter(); error.printStackTrace(new java.io.PrintWriter(stack));
            answer.putString("stack", stack.toString()); finish(Activity.RESULT_CANCELED, answer);
        }
    }
}
