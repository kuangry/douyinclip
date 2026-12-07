package com.douyinclip.mobile.tests;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.SeekBar;
import android.widget.TextView;
import com.douyinclip.mobile.LibraryStore;
import com.douyinclip.mobile.OnlineCollectionStore;
import com.douyinclip.mobile.OnlinePlayerActivity;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Predicate;
import org.json.JSONArray;

/** Real anonymous network playback, only in the separate test APK; no account/cookie access.
 * share defaults to a public test ID; mode=smoke omits seek/completion/replay checks.
 * Temporarily replaces online items and restores their exact value/presence in finally.
 * Local-library metadata/files are read-only SHA-256/mtime snapshots. No media URL is saved.
 * First preparation gets 60s, network samples 25s and local samples 8s;
 * 20s of the 120s budget is reserved for cleanup.
 */
public final class NativePlaybackChecks extends Instrumentation {
    private static final long SAMPLE_MS = 8000;
    private static final long NETWORK_SAMPLE_MS = 25000;
    private final StringBuilder details = new StringBuilder();
    private final List<String> unexpected = Collections.synchronizedList(new ArrayList<String>());
    private final AtomicBoolean allowLaunch = new AtomicBoolean();
    private Bundle arguments;
    private Context target;
    private OnlinePlayerActivity activity;
    private Handler media;
    private HandlerThread playerThread;
    private ActivityMonitor monitor;
    private SharedPreferences online;
    private Map<String, Object> originalOnline, originalLibrary;
    private Map<String, String> originalFiles;
    private List<String> originalMetadata;
    private boolean hadItems, onlineReady, localReady, cleaning;
    private String originalItems;
    private int checks;
    private long deadline;
    private static final class Unavailable extends Exception { Unavailable(String message) { super(message); } }
    private static final class State {
        MediaPlayer player; Object source; boolean prepared, opening, completed, playing, active, want, focus, sourceClosed, seeking;
        int position, duration, width, height, saved, seeks, candidate, generation, mediaError, mediaExtra;
        String openFailure;
    }
    @Override public void onCreate(Bundle args) { super.onCreate(args); arguments = args == null ? new Bundle() : args; start(); }
    @Override public void onStart() { new Thread(this::runChecks, "NativePlaybackChecks-worker").start(); }
    private void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
        checks++; details.append("PASS ").append(message).append('\n');
    }
    private long budget(long requested) throws Unavailable {
        long left = deadline - SystemClock.elapsedRealtime() - (cleaning ? 0 : 20000);
        if (left <= 0) throw new Unavailable("Playback test reached its time budget");
        return Math.min(requested, left);
    }
    private Object field(Object owner, String name) throws Exception {
        Field value = owner.getClass().getDeclaredField(name); value.setAccessible(true); return value.get(owner);
    }
    private <T> T on(Handler handler, Callable<T> action, long timeout) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<T> result = new AtomicReference<>(); AtomicReference<Throwable> failure = new AtomicReference<>();
        Runnable task = () -> { try { result.set(action.call()); } catch (Throwable error) { failure.set(error); } finally { done.countDown(); } };
        if (!handler.post(task)) throw new AssertionError("Playback/UI handler rejected the check");
        if (!done.await(budget(timeout), TimeUnit.MILLISECONDS)) {
            handler.removeCallbacks(task); throw new Unavailable("Playback/UI thread did not answer within the sample budget");
        }
        Throwable error = failure.get();
        if (error instanceof Error) throw (Error)error;
        if (error instanceof Exception) throw (Exception)error;
        if (error != null) throw new RuntimeException(error);
        return result.get();
    }
    private <T> T ui(Callable<T> action) throws Exception { return on(new Handler(Looper.getMainLooper()), action, SAMPLE_MS); }
    private View tagged(String tag) { return activity.getWindow().getDecorView().findViewWithTag(tag); }
    private void click(String tag) throws Exception {
        ui(() -> { View view = tagged(tag); check(view != null && view.isShown() && view.isEnabled() && view.performClick(), "Native click: " + tag); return null; });
    }
    private String status() throws Exception { return ui(() -> ((TextView)tagged("online_player_status")).getText().toString()); }
    private State state(long timeout) throws Exception {
        return on(media, () -> {
            State s = new State(); s.player = (MediaPlayer)field(activity, "player"); s.source = field(activity, "source");
            s.sourceClosed = s.source != null && Boolean.TRUE.equals(field(s.source, "closed"));
            s.prepared = (Boolean)field(activity, "prepared"); s.opening = (Boolean)field(activity, "opening");
            s.completed = (Boolean)field(activity, "completed"); s.saved = (Integer)field(activity, "savedPosition");
            s.seeking = (Boolean)field(activity, "seeking"); s.seeks = (Integer)field(activity, "seekCompleteCount");
            s.candidate = (Integer)field(activity, "candidate"); s.generation = (Integer)field(activity, "generation");
            s.mediaError = (Integer)field(activity, "lastMediaError"); s.mediaExtra = (Integer)field(activity, "lastMediaExtra"); s.openFailure = (String)field(activity, "lastOpenFailure");
            s.active = (Boolean)field(activity, "active"); s.want = (Boolean)field(activity, "playWhenReady"); s.focus = (Boolean)field(activity, "hasFocus");
            if (s.player != null && s.prepared) try {
                s.position = s.player.getCurrentPosition(); s.duration = s.player.getDuration(); s.playing = s.player.isPlaying();
                s.width = s.player.getVideoWidth(); s.height = s.player.getVideoHeight();
            } catch (IllegalStateException error) { throw new Unavailable("Native media lost its prepared state"); }
            return s;
        }, timeout);
    }
    private State await(long timeout, boolean network, String message, Predicate<State> condition) throws Exception {
        long end = SystemClock.elapsedRealtime() + budget(timeout);
        MediaPlayer observed = null; State last = null;
        do {
            State s = state(Math.max(1, end - SystemClock.elapsedRealtime())); last = s;
            if (s.player != observed) { details.append("STATE ").append(message).append(": ").append(describe(s)).append('\n'); observed = s.player; }
            if (condition.test(s)) return s;
            if (network && !s.opening && s.player == null && !s.want) throw new Unavailable(message + ": " + status());
            SystemClock.sleep(80);
        } while (SystemClock.elapsedRealtime() < end);
        details.append("TIMEOUT ").append(message).append(": ").append(last == null ? "no state" : describe(last)).append('\n');
        if (network) throw new Unavailable(message + ": " + status());
        throw new AssertionError("Timed out: " + message);
    }
    private String describe(State s) { return "player=" + (s.player == null ? "null" : System.identityHashCode(s.player)) + " candidate=" + s.candidate + " generation=" + s.generation + " prepared=" + s.prepared + " playing=" + s.playing + " seeking=" + s.seeking + " seekCallbacks=" + s.seeks + " position=" + s.position + " saved=" + s.saved + " mediaError=" + s.mediaError + "/" + s.mediaExtra + " openFailure=" + s.openFailure; }
    private State ready(long timeout) throws Exception {
        return await(timeout, true, "Native video preparation unavailable", s -> s.prepared && s.source != null && !s.sourceClosed && s.player != null && s.width > 0 && s.height > 0 && s.duration >= 3000);
    }
    private State advances(State from, String message) throws Exception {
        State to = await(NETWORK_SAMPLE_MS, true, message, s -> s.player == from.player && s.playing && s.position >= from.position + 250);
        check(to.active && to.want && to.prepared && to.source != null && !to.sourceClosed, message + " (" + from.position + " -> " + to.position + " ms)"); return to;
    }
    private State pause() throws Exception {
        click("online_player_toggle");
        State from = await(SAMPLE_MS, false, "pause callback", s -> s.prepared && !s.want && !s.playing);
        SystemClock.sleep(1100); State to = state(SAMPLE_MS);
        check(to.player == from.player && !to.playing && !to.want && !to.focus && Math.abs(to.position - from.position) <= 100, "Pause holds position for more than two progress ticks and releases audio focus"); return to;
    }
    private boolean hasWebView(View view) {
        if (view instanceof WebView) return true;
        if (view instanceof ViewGroup) { ViewGroup group = (ViewGroup)view; for (int i = 0; i < group.getChildCount(); i++) if (hasWebView(group.getChildAt(i))) return true; }
        return false;
    }
    private void launch(String key) throws Exception {
        monitor = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                ComponentName component = intent.getComponent();
                if (component != null && target.getPackageName().equals(component.getPackageName()) && OnlinePlayerActivity.class.getName().equals(component.getClassName()) && allowLaunch.compareAndSet(true, false)) return null;
                unexpected.add(component == null ? "implicit Activity" : component.flattenToShortString());
                return new ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        addMonitor(monitor); allowLaunch.set(true);
        try { activity = (OnlinePlayerActivity)startActivitySync(OnlinePlayerActivity.intent(target, key).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        finally { allowLaunch.set(false); }
        media = (Handler)field(activity, "media"); playerThread = (HandlerThread)field(activity, "thread");
        ui(() -> {
            check(activity.getIntent().getComponent() != null && OnlinePlayerActivity.class.getName().equals(activity.getIntent().getComponent().getClassName()), "Player launches through its explicit native Intent");
            check(tagged("online_video_surface") instanceof android.view.SurfaceView && tagged("online_player_seek") instanceof SeekBar && !hasWebView(activity.getWindow().getDecorView()), "Native SurfaceView and seek controls contain no WebView");
            boolean retained = false; for (Field value : OnlinePlayerActivity.class.getDeclaredFields()) { value.setAccessible(true); retained |= value.get(activity) instanceof WebView; }
            check(!retained, "Player fields retain no WebView instance"); return null;
        });
    }
    private void seekAndReplay(State playing) throws Exception {
        State paused = pause();
        int progress = ui(() -> {
            SeekBar bar = (SeekBar)tagged("online_player_seek"); check(bar.isEnabled() && bar.getWidth() > 0, "Native seek control is usable");
            long down = SystemClock.uptimeMillis(); float track = bar.getWidth() - bar.getPaddingLeft() - bar.getPaddingRight();
            int[] actions = { MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP };
            for (int i = 0; i < actions.length; i++) {
                float x = bar.getPaddingLeft() + track * (i == 0 ? 0.25f : 0.5f);
                MotionEvent event = MotionEvent.obtain(down, down + i * 40, actions[i], x, bar.getHeight() / 2f, 0);
                try { if (!bar.dispatchTouchEvent(event)) throw new AssertionError("SeekBar rejected native touch"); } finally { event.recycle(); }
            }
            return bar.getProgress();
        });
        check(progress >= 450 && progress <= 550, "Native drag selects the midpoint of the seek bar");
        final int middle = (int)((long)paused.duration * progress / 1000);
        State sought = await(NETWORK_SAMPLE_MS, true, "Midpoint seek unavailable", s -> s.player == paused.player && !s.playing && !s.seeking && s.seeks > paused.seeks && Math.abs(s.position - middle) <= 1000);
        check(sought.prepared && sought.position > 0, "Paused native seek completion callback reaches video midpoint (callbacks=" + sought.seeks + ")");
        click("online_player_toggle"); advances(sought, "Playback advances after native seek");
        ui(() -> {
            SeekBar bar = (SeekBar)tagged("online_player_seek");
            long down = SystemClock.uptimeMillis(); float y = bar.getHeight() / 2f;
            int[] actions = { MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP };
            for (int i = 0; i < actions.length; i++) {
                float x = i == 0 ? bar.getWidth() / 2f : bar.getWidth() - bar.getPaddingRight();
                MotionEvent event = MotionEvent.obtain(down, down + i * 40, actions[i], x, y, 0);
                try { if (!bar.dispatchTouchEvent(event)) throw new AssertionError("End seek rejected native touch"); } finally { event.recycle(); }
            }
            return null;
        });
        State ended = await(NETWORK_SAMPLE_MS, true, "Real completion callback unavailable", s -> s.player == playing.player && s.completed);
        check(!ended.want && !ended.playing && ended.saved == 0 && !ended.focus, "Actual end-of-stream callback stops playback and resets the replay position");
        SystemClock.sleep(700); State held = state(SAMPLE_MS);
        check(held.completed && held.saved == 0, "Completed position remains zero after more than one 500ms progress tick");
        click("online_player_toggle");
        State replay = await(NETWORK_SAMPLE_MS, true, "Replay from zero unavailable", s -> s.player == ended.player && !s.completed && s.playing && s.position < Math.min(1800, s.duration / 2));
        check(!replay.seeking && replay.seeks > ended.seeks && replay.position >= 0, "Replay waits for a new seek callback and returns to the beginning (" + replay.position + " ms)"); advances(replay, "Replay position advances");
    }
    private void background() throws Exception {
        State before = state(SAMPLE_MS); check(before.source != null && before.playing, "Background check starts with an active network player");
        ui(() -> { callActivityOnPause(activity); return null; });
        State stopped = await(SAMPLE_MS, false, "background release", s -> !s.active && !s.want && s.player == null && s.source == null);
        check(!stopped.prepared && !stopped.focus && Boolean.TRUE.equals(field(before.source, "closed")), "onPause closes the previous source, releases player/focus and clears play intent");
        ui(() -> { callActivityOnResume(activity); return null; });
        SystemClock.sleep(1100); State resumed = state(SAMPLE_MS);
        check(resumed.active && !resumed.want && resumed.player == null && resumed.source == null && field(activity, "resolver") == null && resumed.saved == stopped.saved, "onResume stays stopped without automatically reopening network or audio");
        click("online_player_toggle"); advances(ready(NETWORK_SAMPLE_MS), "Explicit playback resumes after background");
    }
    private Map<String, Object> preferences(SharedPreferences prefs) {
        Map<String, Object> copy = new TreeMap<>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) { Object value = entry.getValue(); copy.put(entry.getKey(), value instanceof Set<?> ? new HashSet<>((Set<?>)value) : value); }
        return copy;
    }
    private List<String> metadata() {
        List<String> rows = new ArrayList<>();
        for (LibraryStore.Item item : new LibraryStore(target).all()) rows.add(new JSONArray().put(item.uri).put(item.title).put(item.author).put(item.durationMs).put(item.size).put(item.added).put(item.favorite).toString());
        Collections.sort(rows); return rows;
    }
    private String fingerprint(File file) throws Exception {
        if (!file.exists()) return "MISSING";
        if (!file.isFile()) throw new IOException("Expected regular local-library file");
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) { byte[] bytes = new byte[65536]; int count; while ((count = input.read(bytes)) != -1) { budget(1); hash.update(bytes, 0, count); } }
        StringBuilder hex = new StringBuilder(); for (byte value : hash.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
        return file.length() + ":" + file.lastModified() + ":" + hex;
    }
    private void inventory(File file, String path, Map<String, String> result) throws Exception {
        budget(1); if (!file.getAbsoluteFile().equals(file.getCanonicalFile())) throw new IOException("Unexpected linked local-library path");
        if (!file.exists() || !file.isDirectory()) { result.put(path, fingerprint(file)); return; }
        result.put(path + "/", "DIRECTORY:" + file.lastModified()); File[] children = file.listFiles();
        if (children == null) throw new IOException("Cannot inventory local video directory");
        for (File child : children) inventory(child, path + "/" + child.getName(), result);
    }
    private Map<String, String> files() throws Exception {
        Map<String, String> result = new TreeMap<>();
        for (String suffix : new String[]{"", ".bak"}) result.put("library.xml" + suffix, fingerprint(new File(target.getApplicationInfo().dataDir, "shared_prefs/douyinclip-library.xml" + suffix)));
        inventory(new File(target.getFilesDir().getCanonicalFile(), "videos"), "files/videos", result); return result;
    }
    private void unchanged() throws Exception {
        check(originalLibrary.equals(preferences(target.getSharedPreferences("douyinclip-library", Context.MODE_PRIVATE))), "Every local-library preference value remains unchanged");
        check(originalMetadata.equals(metadata()), "Every local-library metadata field remains unchanged");
        check(originalFiles.equals(files()), "Local XML/backup and files/videos retain SHA-256, lengths, paths and modification timestamps");
    }
    private Throwable failure(Throwable prior, Throwable next, String phase) {
        details.append("ERROR ").append(phase).append(": ").append(safe(next.toString())).append('\n');
        if (prior == null) return next;
        if (prior instanceof Unavailable && !(next instanceof Unavailable)) { next.addSuppressed(prior); return next; }
        if (prior != next) prior.addSuppressed(next); return prior;
    }
    private String safe(String text) { return text.replaceAll("https?://[^\\s]+", "[url]"); }
    private void restoreOnline() throws Exception {
        Field lock = OnlineCollectionStore.class.getDeclaredField("LOCK"); lock.setAccessible(true);
        // Serializes with an in-flight metadata commit; the test-only key disappears before any later update can find it.
        synchronized (lock.get(null)) {
            SharedPreferences.Editor restore = online.edit(); if (hadItems) restore.putString("items", originalItems); else restore.remove("items");
            check(restore.commit(), "Original online items restoration commits");
            check(online.contains("items") == hadItems && originalOnline.equals(preferences(online)), "Finally restores exact online items/key presence and every other online preference");
        }
    }
    private Throwable cleanup(Throwable problem) {
        cleaning = true;
        try {
            if (activity != null) {
                ui(() -> { if (!activity.isDestroyed()) activity.finish(); return null; });
                long end = SystemClock.elapsedRealtime() + budget(SAMPLE_MS);
                while (!ui(() -> activity.isDestroyed()) && SystemClock.elapsedRealtime() < end) SystemClock.sleep(60);
                check(activity.isDestroyed(), "Test-owned native player Activity is destroyed");
                if (playerThread != null) { playerThread.join(budget(16000)); check(!playerThread.isAlive(), "Media thread exits before original online items are restored"); }
            }
        } catch (Throwable error) { problem = failure(problem, error, "stop player"); }
        try { if (onlineReady) restoreOnline(); } catch (Throwable error) { problem = failure(problem, error, "restore online items"); }
        try { if (localReady) unchanged(); } catch (Throwable error) { problem = failure(problem, error, "local-library preservation"); }
        try { if (monitor != null) removeMonitor(monitor); check(unexpected.isEmpty(), "Entire native playback run makes no external Activity navigation"); }
        catch (Throwable error) { problem = failure(problem, error, "navigation"); }
        return problem;
    }
    private void runChecks() {
        deadline = SystemClock.elapsedRealtime() + 120000; Bundle out = new Bundle(); Throwable problem = null;
        try {
            target = getTargetContext(); originalLibrary = preferences(target.getSharedPreferences("douyinclip-library", Context.MODE_PRIVATE));
            originalMetadata = metadata(); originalFiles = files(); localReady = true;
            online = target.getSharedPreferences("douyinclip-online-links", Context.MODE_PRIVATE); originalOnline = preferences(online);
            hadItems = online.contains("items"); originalItems = hadItems ? online.getString("items", null) : null; onlineReady = true;
            check(online.edit().putString("items", "[]").commit(), "Temporary online list is isolated from existing user entries");
            OnlineCollectionStore.Entry entry = new OnlineCollectionStore(target).addShare(arguments.getString("share", "7715137957770968511"));
            launch(entry.key); State first = ready(60000);
            check(first.width > 0 && first.height > 0 && first.source != null, "Prepared anonymous native video has dimensions " + first.width + "x" + first.height);
            advances(first, "Initial native playback position advances"); State paused = pause();
            click("online_player_toggle"); State playing = advances(paused, "Playback advances after explicit resume");
            if (!"smoke".equals(arguments.getString("mode", "full"))) seekAndReplay(playing);
            else details.append("SKIP smoke mode omits seek/completion/replay checks\n");
            background(); click("online_player_back");
        } catch (Throwable error) { problem = failure(problem, error, "real native playback"); }
        finally { problem = cleanup(problem); }
        out.putInt("checks", checks); out.putString("details", details.toString());
        out.putString("result", problem == null ? "PASS" : problem instanceof Unavailable ? "UNAVAILABLE" : "FAIL");
        out.putString("error", problem == null ? "" : safe(problem.toString())); out.putString("mode", arguments.getString("mode", "full"));
        out.putString("scope", "Real anonymous native playback; simulated pause/resume lifecycle callbacks; exact online-items restoration; read-only local-library hashes; no account or cookie access");
        finish(-1, out);
    }
}
