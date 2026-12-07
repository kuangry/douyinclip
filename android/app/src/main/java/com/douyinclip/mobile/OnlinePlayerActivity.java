package com.douyinclip.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Native anonymous streaming, kept separate from the local-video player and library. */
public final class OnlinePlayerActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler media;
    private volatile int generation;
    private volatile boolean active, destroyed, playWhenReady = true;
    private volatile Surface output;
    private volatile DouyinExtractor resolver;
    private volatile OnlineMediaSource source;
    private volatile OnlineMediaDispatcher transport;
    // MediaPlayer and these session fields are accessed only by the media thread.
    private MediaPlayer player;
    private boolean prepared, opening, refreshed, completed, seeking;
    private int pendingSeek = -1, seekCompleteCount;
    private int candidate, duration, lastMediaError, lastMediaExtra;
    private String lastOpenFailure = "";
    private volatile int savedPosition;
    private List<String> urls = new ArrayList<>();
    private OnlineCollectionStore.Entry entry;
    private OnlineCollectionStore store;
    private String key;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private boolean hasFocus;
    private SurfaceView video;
    private FrameLayout stage;
    private TextView title, author, status, elapsed;
    private Button toggle, retry;
    private SeekBar seek;
    private boolean dragging;
    private int videoWidth, videoHeight;

    public static Intent intent(Context context, String key) {
        return new Intent(context, OnlinePlayerActivity.class).putExtra("entry_key", key);
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        key = getIntent().getStringExtra("entry_key"); store = new OnlineCollectionStore(this);
        if (state != null) { savedPosition = state.getInt("position", 0); playWhenReady = false; }
        thread = new HandlerThread("online-playback"); thread.start(); media = new Handler(thread.getLooper());
        audio = (AudioManager)getSystemService(AUDIO_SERVICE);
        build();
    }
    private void build() {
        getWindow().setStatusBarColor(Color.BLACK); getWindow().setNavigationBarColor(Color.BLACK);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(Color.BLACK);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) { android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()); v.setPadding(bars.left, bars.top, bars.right, bars.bottom); }
            else v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout top = new LinearLayout(this); top.setGravity(Gravity.CENTER_VERTICAL); top.setPadding(dp(12), dp(5), dp(16), dp(5));
        Button back = button("返回片单"); back.setTag("online_player_back"); back.setOnClickListener(v -> finish()); top.addView(back);
        TextView label = text("在线播放", 16, Color.WHITE); label.setPadding(dp(16), 0, 0, 0); top.addView(label); root.addView(top);
        stage = new FrameLayout(this); stage.setTag("online_video_stage"); video = new SurfaceView(this); video.setTag("online_video_surface");
        stage.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)); root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        video.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) { output = holder.getSurface(); maybeOpen(); }
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { fitVideo(); }
            public void surfaceDestroyed(SurfaceHolder holder) { output = null; playWhenReady = false; stopSession(); toggle.setText("播放"); status.setText("画面已停止，点击播放继续"); }
        });
        stage.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> { if (r-l != or-ol || b-t != ob-ot) fitVideo(); });
        LinearLayout controls = new LinearLayout(this); controls.setOrientation(LinearLayout.VERTICAL); controls.setPadding(dp(20), dp(10), dp(20), dp(16));
        title = text("正在读取作品…", 18, Color.WHITE); title.setMaxLines(2); title.setTag("online_player_title"); controls.addView(title);
        author = text("链接解析后在本页播放", 12, 0xffaaaaaa); author.setPadding(0, dp(5), 0, dp(8)); controls.addView(author);
        status = text("正在连接 · 不保存视频文件", 13, 0xffdddddd); status.setTag("online_player_status"); controls.addView(status);
        seek = new SeekBar(this); seek.setMax(1000); seek.setEnabled(false); seek.setTag("online_player_seek"); controls.addView(seek, new LinearLayout.LayoutParams(-1, dp(42)));
        elapsed = text("00:00 / 00:00", 12, 0xffaaaaaa); controls.addView(elapsed);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            public void onProgressChanged(SeekBar bar, int progress, boolean user) { }
            public void onStopTrackingTouch(SeekBar bar) { dragging = false; final int fraction = bar.getProgress(), token = generation; media.post(() -> {
                if (valid(token) && prepared && player != null && duration > 0) requestSeek(token, (int)((long)duration * fraction / 1000));
            }); }
        });
        LinearLayout actions = new LinearLayout(this); actions.setPadding(0, dp(8), 0, 0);
        toggle = button("暂停"); toggle.setTag("online_player_toggle"); toggle.setOnClickListener(v -> toggle()); actions.addView(toggle, new LinearLayout.LayoutParams(0, dp(48), 1));
        retry = button("重新解析"); retry.setTag("online_player_retry"); retry.setOnClickListener(v -> restart()); LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0, dp(48), 1); rp.setMarginStart(dp(10)); actions.addView(retry, rp); controls.addView(actions);
        TextView note = text("仅内存缓冲 · 使用网络流量 · 退出或切到后台即停止", 11, 0xff999999); note.setPadding(0, dp(12), 0, 0); controls.addView(note); root.addView(controls);
        setContentView(root); root.requestApplyInsets();
    }
    private boolean valid(int token) { return !destroyed && active && generation == token && output != null; }
    private void maybeOpen() {
        if (!active || destroyed || output == null || !playWhenReady) return;
        final int token = generation;
        media.post(() -> { if (!valid(token) || opening || player != null) return; opening = true; refreshed = false; resolve(token); });
    }
    private void resolve(int token) {
        if (!valid(token)) return;
        update(token, "正在解析公开作品链接…");
        DouyinExtractor operation = new DouyinExtractor(null); resolver = operation;
        try {
            if (!valid(token)) { operation.cancel(); return; }
            entry = store.find(key);
            showEntry(token, entry.title, entry.author);
            DouyinExtractor.VideoInfo info = operation.resolve(entry.shareUrl);
            if (!valid(token)) return;
            store.updateMetadata(key, info);
            showEntry(token, info.title, info.author);
            urls = new ArrayList<>(info.urls.subList(0, Math.min(8, info.urls.size()))); candidate = 0;
            openCandidate(token);
        } catch (Exception error) { if (valid(token)) fail(token, "暂时无法播放此作品。需要登录、验证或已失效的作品暂不支持。可返回更换公开链接后重试。"); }
        finally { if (resolver == operation) resolver = null; }
    }
    private void openCandidate(int token) {
        if (!valid(token)) return;
        releasePlayer();
        if (candidate >= urls.size()) {
            if (!refreshed) { refreshed = true; resolve(token); }
            else fail(token, "这条作品暂时无法在线播放。可能是链接已失效、网络限制，或视频格式暂不支持。可点重新解析再试。");
            return;
        }
        update(token, "正在缓冲视频…");
        try {
            OnlineMediaSource nextSource = OnlineMediaSource.unopened(urls.get(candidate++), () -> !valid(token));
            source = nextSource;
            if (!valid(token)) { nextSource.close(); return; }
            OnlineMediaDispatcher nextTransport = new OnlineMediaDispatcher(nextSource);
            transport = nextTransport;
            if (!valid(token)) { nextTransport.close(); return; }
            nextTransport.getSize();
            if (!valid(token)) { nextTransport.close(); return; }
            MediaPlayer next = new MediaPlayer(); player = next;
            next.setAudioAttributes(attributes()); next.setSurface(output);
            next.setOnPreparedListener(mp -> {
                if (!valid(token) || player != mp) return;
                prepared = true; opening = false; completed = false; duration = Math.max(0, mp.getDuration());
                final int w = mp.getVideoWidth(), h = mp.getVideoHeight();
                ui.post(() -> { if (valid(token)) { videoWidth = w; videoHeight = h; fitVideo(); seek.setEnabled(duration > 0); } });
                if (savedPosition > 0) requestSeek(token, savedPosition);
                else if (playWhenReady) start(token); else update(token, "已暂停");
                tick(token, mp);
            });
            next.setOnSeekCompleteListener(mp -> {
                if (!valid(token) || player != mp || !seeking) return;
                seeking = false; seekCompleteCount++;
                if (pendingSeek >= 0) { int target = pendingSeek; pendingSeek = -1; requestSeek(token, target); return; }
                try { savedPosition = mp.getCurrentPosition(); }
                catch (IllegalStateException ignored) { return; }
                if (playWhenReady) start(token); else update(token, "已暂停");
            });
            next.setOnVideoSizeChangedListener((mp,w,h) -> ui.post(() -> { if (valid(token) && player == mp) { videoWidth = w; videoHeight = h; fitVideo(); } }));
            next.setOnErrorListener((mp,what,extra) -> { if (valid(token) && player == mp) { lastMediaError = what; lastMediaExtra = extra; media.post(() -> { if (valid(token) && player == mp) openCandidate(token); }); } return true; });
            next.setOnInfoListener((mp,what,extra) -> { if (valid(token) && player == mp) {
                if (seeking) return false;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) update(token, "网络缓冲中…");
                else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) update(token, playWhenReady ? "正在播放 · 不保存视频文件" : "已暂停");
            } return false; });
            next.setOnCompletionListener(mp -> { if (valid(token) && player == mp && !seeking) { playWhenReady = false; completed = true; savedPosition = 0; abandonFocus(); update(token, "播放结束，点击播放可重看"); } });
            next.setDataSource(nextTransport); next.prepareAsync();
        } catch (Exception error) { lastOpenFailure = error.getClass().getSimpleName(); if (valid(token)) media.post(() -> openCandidate(token)); }
    }
    private AudioAttributes attributes() { return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(); }
    private void requestSeek(int token, int position) {
        if (!valid(token) || !prepared || player == null || duration <= 0) return;
        savedPosition = Math.max(0, Math.min(position, duration - 1));
        completed = false;
        if (seeking) { pendingSeek = savedPosition; return; }
        try {
            if (player.isPlaying()) player.pause();
            seeking = true;
            update(token, "正在定位…");
            player.seekTo(savedPosition, MediaPlayer.SEEK_CLOSEST);
        } catch (IllegalStateException error) { seeking = false; openCandidate(token); }
    }
    private void start(int token) {
        if (!valid(token) || !prepared || player == null || seeking) return;
        if (completed) { requestSeek(token, 0); return; }
        if (!hasFocus && audio != null) {
            if (focus == null) focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes()).setOnAudioFocusChangeListener(change -> {
                if (change < 0 && player != null) { playWhenReady = false; try { if (prepared) player.pause(); } catch (IllegalStateException ignored) { } hasFocus = false; update(generation, "音频被其他应用占用，点击播放继续"); }
            }, media).build();
            hasFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        if (!hasFocus) { playWhenReady = false; update(token, "其他应用正在使用声音，点击播放重试"); return; }
        try { player.start(); update(token, "正在播放 · 不保存视频文件"); }
        catch (IllegalStateException error) { openCandidate(token); }
    }
    private void toggle() {
        playWhenReady = !playWhenReady;
        if (playWhenReady) {
            final int token = generation;
            media.post(() -> { if (!valid(token)) return; if (player != null && prepared) start(token); else if (!opening) { opening = true; refreshed = false; resolve(token); } });
        } else { final int token = generation; media.post(() -> { if (valid(token) && player != null && prepared) { try { player.pause(); } catch (IllegalStateException ignored) { } abandonFocus(); } update(token, "已暂停"); }); }
        toggle.setText(playWhenReady ? "暂停" : "播放");
    }
    private void restart() { stopSession(); playWhenReady = true; maybeOpen(); }
    private void tick(int token, MediaPlayer expected) {
        if (!valid(token) || player != expected || !prepared) return;
        try {
            if (!seeking && !completed) {
            final int position = player.getCurrentPosition(), length = duration; savedPosition = position;
            ui.post(() -> { if (valid(token) && !dragging) { seek.setProgress(length > 0 ? (int)((long)position * 1000 / length) : 0); elapsed.setText(time(position) + " / " + time(length)); } });
            }
        } catch (IllegalStateException ignored) { }
        media.postDelayed(() -> tick(token, expected), 500);
    }
    private void fail(int token, String message) { releasePlayer(); opening = false; playWhenReady = false; update(token, message); }
    private void update(int token, String message) { ui.post(() -> { if (valid(token)) { status.setText(message); toggle.setText(playWhenReady ? "暂停" : "播放"); } }); }
    private void showEntry(int token, String value, String by) { ui.post(() -> { if (valid(token)) { title.setText(value == null || value.isEmpty() ? "在线作品" : value); author.setText(by == null || by.isEmpty() ? "公开分享链接" : by); } }); }
    private void abandonFocus() { if (focus != null && audio != null) audio.abandonAudioFocusRequest(focus); hasFocus = false; }
    private void releasePlayer() {
        MediaPlayer old = player; player = null; prepared = false; seeking = false; pendingSeek = -1;
        OnlineMediaDispatcher previousTransport = transport; transport = null; if (previousTransport != null) previousTransport.close();
        OnlineMediaSource previous = source; source = null; if (previous != null) previous.close();
        if (old != null) { try { old.setOnErrorListener(null); old.setOnPreparedListener(null); old.setOnSeekCompleteListener(null); old.setOnCompletionListener(null); old.release(); } catch (RuntimeException ignored) { } }
        abandonFocus();
    }
    private void stopSession() {
        generation++;
        DouyinExtractor pending = resolver; if (pending != null) pending.cancel();
        OnlineMediaDispatcher currentTransport = transport; if (currentTransport != null) currentTransport.close();
        OnlineMediaSource current = source; if (current != null) current.close();
        if (media != null) media.post(() -> { releasePlayer(); opening = false; urls.clear(); });
    }
    private void fitVideo() {
        if (stage == null || videoWidth <= 0 || videoHeight <= 0 || stage.getWidth() <= 0 || stage.getHeight() <= 0) return;
        int width = stage.getWidth(), height = stage.getHeight(); float ratio = Math.min((float)width/videoWidth, (float)height/videoHeight);
        int w = Math.max(1, Math.round(videoWidth * ratio)), h = Math.max(1, Math.round(videoHeight * ratio));
        if (video.getLayoutParams().width != w || video.getLayoutParams().height != h) video.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
    }
    private TextView text(String value, int size, int color) { TextView v = new TextView(this); v.setText(value); v.setTextSize(size); v.setTextColor(color); return v; }
    private Button button(String value) { Button b = new Button(this); b.setText(value); b.setTextColor(Color.WHITE); b.setTextSize(13); b.setAllCaps(false); b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff292929)); return b; }
    private String time(int millis) { int seconds = Math.max(0,millis/1000); return String.format(Locale.ROOT, "%02d:%02d", seconds/60, seconds%60); }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    @Override protected void onResume() { super.onResume(); active = true; maybeOpen(); if (!playWhenReady) { status.setText("已停止联网，点击播放继续"); toggle.setText("播放"); } }
    @Override protected void onPause() { active = false; playWhenReady = false; stopSession(); super.onPause(); }
    @Override protected void onSaveInstanceState(Bundle state) { state.putInt("position", savedPosition); super.onSaveInstanceState(state); }
    @Override protected void onDestroy() { destroyed = true; stopSession(); if (media != null) media.post(() -> thread.quitSafely()); ui.removeCallbacksAndMessages(null); super.onDestroy(); }
}
