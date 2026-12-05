package com.douyinclip.mobile;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Local vertical feed. Exactly one MediaPlayer belongs to the current page. */
public class PlayerActivity extends Activity {
    private static final int WHITE = Color.rgb(250, 250, 250);
    private static final int SOFT = Color.rgb(206, 208, 213);
    private static final int HEART = Color.rgb(255, 76, 107);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(2);
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private final List<Future<?>> thumbnailTasks = new ArrayList<>();
    private final Map<String, Boolean> favorites = new HashMap<>();
    private List<LibraryStore.Item> items = Collections.emptyList();
    private LibraryStore library;
    private FrameLayout root;
    private FeedPager pager;
    private FrameLayout topShade, bottomShade;
    private LinearLayout header, bottom, metadata, actions;
    private TextView positionView, titleView, authorView, hint, error, pause, favorite, mute;
    private TextView heartFlash;
    private SeekBar timeline;
    private Page currentPage;
    private MediaPlayer player;
    private Surface surface;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private OnBackInvokedCallback backCallback;
    private boolean prepared, muted, destroyed;
    private boolean active, playWhenReady = true, hasFocus, failed, seeking, resumeAfterSeek, playIntentBeforeStop;
    private float volume = .8f;
    private int currentIndex, savedPosition, duration, videoWidth, videoHeight, generation;
    private String queueLabel = "本地视频";

    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            if (destroyed || !active) return;
            updateProgress();
            handler.postDelayed(this, 250);
        }
    };
    private final Runnable restoreHint = () -> {
        if (hint != null) hint.setText(items.size() > 1 ? "上滑下一条 · 双击收藏" : "点按暂停 · 双击收藏");
    };
    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            hasFocus = false;
            pausePlayback();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        library = new LibraryStore(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes()).setOnAudioFocusChangeListener(focusListener, handler)
                .setWillPauseWhenDucked(true).build();
        String loadError = null;
        try {
            PlaybackQueue queue = PlaybackQueue.load(this, getIntent());
            items = queue.items;
            currentIndex = Math.max(0, Math.min(queue.startIndex, items.size() - 1));
            if (!TextUtils.isEmpty(queue.label)) queueLabel = queue.label;
            for (LibraryStore.Item local : library.all()) favorites.put(local.uri, local.favorite);
        } catch (Exception exception) {
            loadError = "无法打开视频列表\n请返回媒体库重新选择。";
        }
        if (state != null) {
            currentIndex = Math.max(0, Math.min(state.getInt("index", currentIndex), items.size() - 1));
            String selected = state.getString("currentUri");
            for (int i = 0; i < items.size(); i++) if (items.get(i).uri.equals(selected)) currentIndex = i;
            savedPosition = state.getInt("position", 0);
            playWhenReady = !state.getBoolean("paused", false);
            muted = state.getBoolean("muted", false);
            volume = state.getFloat("volume", .8f);
            String favoriteUri = state.getString("favorite_uri");
            if (favoriteUri != null) favorites.put(favoriteUri, state.getBoolean("favorite_value"));
        }
        buildViews();
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::finish;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        if (items.isEmpty()) {
            fail(loadError == null ? "列表中没有可播放的视频\n请返回媒体库重新选择。" : loadError);
        } else bindPages();
    }

    private void buildViews() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        pager = new FeedPager(this, new FeedPager.Listener() {
            @Override public void onPage(int index) { moveTo(index); }
            @Override public void onBoundary(boolean first) { showHint(first ? "已经是第一条" : "已经是最后一条"); }
            @Override public void onTap() { if (active) togglePlayback(); }
            @Override public void onDoubleTap(float x, float y) {
                if (!active) return;
                setFavorite(true);
                animateHeart(x, y);
            }
        });
        root.addView(pager, new FrameLayout.LayoutParams(-1, -1));
        topShade = new FrameLayout(this);
        topShade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xb8000000, 0x00000000}));
        root.addView(topShade, new FrameLayout.LayoutParams(-1, dp(142), Gravity.TOP));
        bottomShade = new FrameLayout(this);
        bottomShade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0xd9000000}));
        root.addView(bottomShade, new FrameLayout.LayoutParams(-1, dp(290), Gravity.BOTTOM));
        header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = action("返回", "back", "feed_back", v -> finish());
        back.setCompoundDrawablesWithIntrinsicBounds(new Glyph("back", dp(24), WHITE), null, null, null);
        back.setGravity(Gravity.CENTER);
        back.setTextSize(14);
        header.addView(back, new LinearLayout.LayoutParams(dp(80), dp(52)));
        TextView label = text(queueLabel, 16, WHITE);
        label.setMaxLines(1);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(label, new LinearLayout.LayoutParams(0, dp(52), 1));
        positionView = text("0 / 0", 13, WHITE);
        positionView.setTag("feed_position");
        positionView.setGravity(Gravity.CENTER);
        header.addView(positionView, new LinearLayout.LayoutParams(dp(72), dp(52)));
        root.addView(header, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.BOTTOM);
        metadata = new LinearLayout(this);
        metadata.setOrientation(LinearLayout.VERTICAL);
        metadata.setPadding(dp(18), 0, dp(8), dp(2));
        authorView = text("", 16, WHITE);
        authorView.setTag("feed_author");
        authorView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        authorView.setMaxLines(1);
        authorView.setEllipsize(TextUtils.TruncateAt.END);
        metadata.addView(authorView, new LinearLayout.LayoutParams(-1, dp(32)));
        titleView = text("", 14, WHITE);
        titleView.setTag("feed_title");
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setLineSpacing(dp(3), 1);
        titleView.setOnClickListener(v -> titleView.setMaxLines(titleView.getMaxLines() == 2 ? 7 : 2));
        metadata.addView(titleView, new LinearLayout.LayoutParams(-1, -2));
        hint = text("", 11, SOFT);
        hint.setPadding(0, dp(10), 0, dp(4));
        metadata.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        row.addView(metadata, new LinearLayout.LayoutParams(0, -2, 1));
        actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(0, 0, dp(8), 0);
        favorite = action("收藏", "heart", "feed_favorite", v -> setFavorite(!isFavorite()));
        TextView share = action("分享", "share", "feed_share", v -> shareCurrent());
        mute = action("声音", "volume", "feed_mute", v -> {
            muted = !muted; applyVolume(); updateActions();
        });
        for (TextView view : new TextView[]{favorite, share, mute})
            actions.addView(view, new LinearLayout.LayoutParams(dp(64), dp(72)));
        row.addView(actions, new LinearLayout.LayoutParams(dp(76), -2));
        bottom.addView(row, new LinearLayout.LayoutParams(-1, -2));
        timeline = new SeekBar(this);
        timeline.setTag("feed_progress");
        timeline.setContentDescription("播放进度");
        timeline.setProgressTintList(ColorStateList.valueOf(WHITE));
        timeline.setProgressBackgroundTintList(ColorStateList.valueOf(0x70ffffff));
        GradientDrawable trackThumb = new GradientDrawable();
        trackThumb.setShape(GradientDrawable.OVAL); trackThumb.setColor(WHITE);
        trackThumb.setSize(dp(7), dp(7));
        timeline.setThumb(trackThumb);
        timeline.setThumbOffset(dp(3));
        timeline.setPadding(dp(18), 0, dp(18), 0);
        timeline.setEnabled(false);
        timeline.setMax(1000);
        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {
                seeking = true;
                resumeAfterSeek = playWhenReady;
                pausePlayerOnly();
            }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) {
                if (user) showHint(LibraryStore.time((long) duration * value / 1000) + " / " + LibraryStore.time(duration));
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                seekTo((int) ((long) duration * bar.getProgress() / 1000));
                seeking = false;
                if (resumeAfterSeek && active) startPlayback();
                resumeAfterSeek = false;
                updatePlaybackUi();
            }
        });
        bottom.addView(timeline, new LinearLayout.LayoutParams(-1, dp(48)));
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        pause = text("", 1, WHITE);
        pause.setTag("feed_pause");
        pause.setCompoundDrawablesWithIntrinsicBounds(null, new Glyph("play", dp(52), 0xd9ffffff), null, null);
        pause.setGravity(Gravity.CENTER);
        pause.setContentDescription("已暂停，点按画面继续播放");
        pause.setVisibility(View.GONE);
        // Kept above the centre so a paused portrait does not acquire a large panel over its subject.
        FrameLayout.LayoutParams pauseParams = new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER);
        root.addView(pause, pauseParams);
        error = text("", 14, WHITE);
        error.setTag("feed_error");
        error.setGravity(Gravity.CENTER);
        error.setPadding(dp(30), dp(16), dp(30), dp(16));
        error.setVisibility(View.GONE);
        root.addView(error, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        heartFlash = text("", 24, HEART);
        heartFlash.setCompoundDrawablesWithIntrinsicBounds(null, new Glyph("heart_fill", dp(88), HEART), null, null);
        heartFlash.setGravity(Gravity.CENTER);
        heartFlash.setVisibility(View.GONE);
        root.addView(heartFlash, new FrameLayout.LayoutParams(dp(100), dp(100)));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left, right, top, lower;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets gestures = insets.getInsets(WindowInsets.Type.systemGestures());
                left = Math.max(bars.left, gestures.left); right = Math.max(bars.right, gestures.right);
                top = bars.top; lower = Math.max(bars.bottom, gestures.bottom);
            } else {
                left = insets.getSystemWindowInsetLeft(); right = insets.getSystemWindowInsetRight();
                top = insets.getSystemWindowInsetTop(); lower = insets.getSystemWindowInsetBottom();
                android.graphics.Insets gestures = insets.getSystemGestureInsets();
                left = Math.max(left, gestures.left); right = Math.max(right, gestures.right);
                lower = Math.max(lower, gestures.bottom);
                if (insets.getDisplayCutout() != null) {
                    left = Math.max(left, insets.getDisplayCutout().getSafeInsetLeft());
                    right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
                    top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
                    lower = Math.max(lower, insets.getDisplayCutout().getSafeInsetBottom());
                }
            }
            FrameLayout.LayoutParams hp = (FrameLayout.LayoutParams) header.getLayoutParams();
            hp.setMargins(left, top, right, 0); header.setLayoutParams(hp);
            FrameLayout.LayoutParams bp = (FrameLayout.LayoutParams) bottom.getLayoutParams();
            bp.setMargins(left, 0, right, lower); bottom.setLayoutParams(bp);
            topShade.getLayoutParams().height = dp(142) + top; topShade.requestLayout();
            bottomShade.getLayoutParams().height = dp(290) + lower; bottomShade.requestLayout();
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();
        restoreHint.run();
    }

    public int getCurrentIndex() { return currentIndex; }
    public String getCurrentUri() { return items.isEmpty() ? null : items.get(currentIndex).uri; }

    public void moveTo(int index) {
        if (destroyed || items.isEmpty()) return;
        if (index < 0 || index >= items.size()) {
            showHint(index < 0 ? "已经是第一条" : "已经是最后一条");
            return;
        }
        if (index == currentIndex) { pager.cancelMotion(); return; }
        releaseCurrent();
        currentIndex = index;
        savedPosition = 0;
        duration = 0;
        playWhenReady = true;
        seeking = false;
        failed = false;
        bindPages();
    }

    private void bindPages() {
        generation++;
        for (Future<?> task : thumbnailTasks) task.cancel(true);
        thumbnailTasks.clear();
        Page previous = currentIndex > 0 ? new Page(currentIndex - 1) : null;
        currentPage = new Page(currentIndex);
        Page next = currentIndex + 1 < items.size() ? new Page(currentIndex + 1) : null;
        pager.setPages(currentIndex, items.size(), previous, currentPage, next);
        currentPage.attachVideo();
        if (previous != null) previous.loadThumbnail();
        currentPage.loadThumbnail();
        if (next != null) next.loadThumbnail();
        LibraryStore.Item item = items.get(currentIndex);
        positionView.setText((currentIndex + 1) + " / " + items.size());
        titleView.setText(TextUtils.isEmpty(item.title) ? "本地视频" : item.title);
        titleView.setMaxLines(2);
        authorView.setText(TextUtils.isEmpty(item.author) ? "本地视频" : "@" + item.author);
        error.setVisibility(View.GONE);
        timeline.setProgress(0);
        timeline.setEnabled(false);
        videoWidth = videoHeight = 0;
        restoreHint.run();
        updateActions();
        updatePlaybackUi();
    }

    private final class Page extends FrameLayout {
        final int index;
        final int token;
        final ImageView thumbnail;
        TextureView texture;
        boolean rendered;
        Page(int index) {
            super(PlayerActivity.this);
            this.index = index; token = generation;
            setBackgroundColor(Color.BLACK);
            thumbnail = new ImageView(PlayerActivity.this);
            thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
            addView(thumbnail, new FrameLayout.LayoutParams(-1, -1));
        }
        void loadThumbnail() {
            final LibraryStore.Item item = items.get(index);
            thumbnailTasks.add(thumbnails.submit(() -> {
                Bitmap bitmap = null;
                try {
                    validatedUri(item.uri);
                    if (!Thread.currentThread().isInterrupted()) bitmap = library.thumbnail(item, 640, 960);
                } catch (Exception ignored) { }
                final Bitmap result = bitmap;
                if (destroyed) return;
                handler.post(() -> {
                    if (!destroyed && token == generation && !rendered && result != null) thumbnail.setImageBitmap(result);
                });
            }));
        }
        void attachVideo() {
            texture = new TextureView(PlayerActivity.this);
            texture.setOpaque(false);
            texture.setAlpha(0);
            addView(texture, new FrameLayout.LayoutParams(-1, -1));
            texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture available, int width, int height) {
                    if (!isCurrent()) return;
                    if (surface != null) surface.release();
                    surface = new Surface(available);
                    if (player == null) openPlayer(Page.this);
                    else {
                        try { player.setSurface(surface); } catch (IllegalStateException exception) { fail("无法恢复视频画面\n上滑可继续观看其他视频。"); }
                        if (playWhenReady && active) startPlayback();
                    }
                    fitVideo();
                }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture changed, int width, int height) {
                    if (isCurrent()) fitVideo();
                }
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture removed) {
                    if (isCurrent()) {
                        pausePlayerOnly();
                        if (player != null) try { player.setSurface(null); } catch (IllegalStateException ignored) { }
                        if (surface != null) { surface.release(); surface = null; }
                    }
                    return true;
                }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture updated) { }
            });
        }
        boolean isCurrent() { return !destroyed && currentPage == this && token == generation; }
    }

    private AudioAttributes audioAttributes() {
        return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build();
    }

    private void openPlayer(final Page page) {
        if (destroyed || !page.isCurrent() || player != null || surface == null || failed) return;
        final MediaPlayer next = new MediaPlayer();
        player = next;
        next.setAudioAttributes(audioAttributes());
        next.setOnPreparedListener(mp -> {
            if (!validCallback(mp, page)) return;
            prepared = true;
            duration = Math.max(0, mp.getDuration());
            videoWidth = mp.getVideoWidth(); videoHeight = mp.getVideoHeight();
            mp.setLooping(true);
            fitVideo(); applyVolume();
            timeline.setEnabled(duration > 0);
            if (savedPosition > 0) seekTo(Math.min(savedPosition, duration));
            error.setVisibility(View.GONE);
            updateProgress();
            if (playWhenReady && active) startPlayback();
            else updatePlaybackUi();
        });
        next.setOnVideoSizeChangedListener((mp, width, height) -> {
            if (!validCallback(mp, page)) return;
            videoWidth = width; videoHeight = height; fitVideo();
        });
        next.setOnInfoListener((mp, what, extra) -> {
            if (!validCallback(mp, page)) return false;
            if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                page.rendered = true;
                page.texture.setAlpha(1);
                page.thumbnail.setImageDrawable(null);
                page.thumbnail.setVisibility(View.GONE);
            }
            return false;
        });
        next.setOnErrorListener((mp, what, extra) -> {
            if (validCallback(mp, page)) fail("此视频暂时无法播放\n文件可能已移动、损坏或授权已失效。\n上滑可继续观看其他视频。");
            return true;
        });
        try {
            Uri uri = validatedUri(items.get(currentIndex).uri);
            next.setSurface(surface);
            next.setDataSource(this, uri);
            next.prepareAsync();
        } catch (SecurityException exception) {
            fail("无权读取此视频\n请返回媒体库重新授权，或上滑观看下一条。");
        } catch (IOException | IllegalArgumentException | IllegalStateException exception) {
            fail("无法打开此本地视频\n请确认文件仍然存在，或上滑观看下一条。");
        }
    }

    private boolean validCallback(MediaPlayer mp, Page page) { return !destroyed && player == mp && page.isCurrent(); }

    private Uri validatedUri(String value) throws IOException {
        if (TextUtils.isEmpty(value)) throw new IOException("Missing local URI");
        Uri uri = Uri.parse(value);
        if ("content".equalsIgnoreCase(uri.getScheme()) && !TextUtils.isEmpty(uri.getAuthority())) return uri;
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
            File target = new File(uri.getPath()).getCanonicalFile();
            File[] allowed = {getFilesDir(), getCacheDir(), getExternalFilesDir(null), getExternalCacheDir()};
            for (File directory : allowed) if (directory != null && target.isFile()
                    && target.getPath().startsWith(directory.getCanonicalPath() + File.separator)) return Uri.fromFile(target);
        }
        throw new IOException("Only local content or application files are accepted");
    }

    public void togglePlayback() {
        if (destroyed || failed || items.isEmpty()) return;
        if (playWhenReady) pausePlayback();
        else { playWhenReady = true; startPlayback(); updatePlaybackUi(); }
    }

    private boolean isPlaying() {
        if (!prepared || player == null) return false;
        try { return player.isPlaying(); } catch (IllegalStateException ignored) { return false; }
    }

    private void startPlayback() {
        if (!prepared || player == null || !active || destroyed || surface == null || failed) return;
        if (!hasFocus) hasFocus = audioManager != null && audioManager.requestAudioFocus(focusRequest)
                == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!hasFocus) {
            playWhenReady = false;
            showHint("其他应用正在使用声音，点按画面继续");
            updatePlaybackUi();
            return;
        }
        try { player.start(); playWhenReady = true; updatePlaybackUi(); }
        catch (IllegalStateException exception) { fail("播放器暂时无法继续\n上滑观看下一条，或返回媒体库重新打开。"); }
    }

    private void pausePlayerOnly() {
        if (isPlaying()) try { player.pause(); savedPosition = player.getCurrentPosition(); }
        catch (IllegalStateException ignored) { }
        updatePlaybackUi();
    }
    private void pausePlayback() {
        playWhenReady = false;
        resumeAfterSeek = false;
        pausePlayerOnly();
        abandonFocus();
        updatePlaybackUi();
    }
    private void seekTo(int position) {
        if (!prepared || player == null) return;
        try {
            savedPosition = Math.max(0, position);
            player.seekTo(savedPosition, MediaPlayer.SEEK_CLOSEST);
        } catch (IllegalStateException exception) { fail("无法跳转进度\n上滑观看下一条，或重新打开此视频。"); }
    }
    private void updateProgress() {
        if (!prepared || player == null || seeking) return;
        try {
            savedPosition = player.getCurrentPosition();
            timeline.setProgress(duration > 0 ? (int) (savedPosition * 1000L / duration) : 0);
            timeline.setContentDescription("播放进度 " + LibraryStore.time(savedPosition) + " / " + LibraryStore.time(duration));
        } catch (IllegalStateException ignored) { }
    }
    private void applyVolume() {
        if (player != null) try {
            float level = muted ? 0 : Math.max(0, Math.min(1, volume));
            player.setVolume(level, level);
        } catch (IllegalStateException ignored) { }
    }
    private void updatePlaybackUi() {
        if (pause == null) return;
        pause.setVisibility(!playWhenReady && !failed && !items.isEmpty() ? View.VISIBLE : View.GONE);
        if (isPlaying()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private void fitVideo() {
        if (currentPage == null || currentPage.texture == null) return;
        TextureView texture = currentPage.texture;
        int width = texture.getWidth(), height = texture.getHeight();
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
        float scale = Math.min(width / (float) videoWidth, height / (float) videoHeight);
        Matrix transform = new Matrix();
        transform.setScale(videoWidth * scale / width, videoHeight * scale / height, width / 2f, height / 2f);
        texture.setTransform(transform);
    }
    private void fail(String message) {
        failed = true;
        playWhenReady = false;
        releasePlayer();
        abandonFocus();
        if (error != null) { error.setText(message); error.setVisibility(View.VISIBLE); }
        if (timeline != null) timeline.setEnabled(false);
        updatePlaybackUi();
    }
    private void releasePlayer() {
        prepared = false;
        MediaPlayer old = player;
        player = null;
        if (old != null) {
            old.setOnPreparedListener(null); old.setOnVideoSizeChangedListener(null);
            old.setOnInfoListener(null); old.setOnErrorListener(null);
            old.setOnCompletionListener(null);
            try { old.release(); } catch (RuntimeException ignored) { }
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private void releaseCurrent() {
        releasePlayer();
        abandonFocus();
        if (currentPage != null && currentPage.texture != null) currentPage.texture.setSurfaceTextureListener(null);
        if (surface != null) { surface.release(); surface = null; }
        currentPage = null;
    }
    private void abandonFocus() {
        if (audioManager != null && focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        hasFocus = false;
    }

    private boolean isFavorite() {
        String uri = getCurrentUri();
        if (uri == null) return false;
        Boolean stored = favorites.get(uri);
        return stored == null ? items.get(currentIndex).favorite : stored;
    }
    private void setFavorite(boolean value) {
        final String uri = getCurrentUri();
        if (destroyed || uri == null || value == isFavorite()) return;
        final boolean previous = isFavorite();
        favorites.put(uri, value);
        updateActions();
        writes.execute(() -> {
            try { library.favorite(uri, value); }
            catch (Exception exception) {
                if (destroyed) return;
                handler.post(() -> {
                    if (destroyed) return;
                    if (Boolean.valueOf(value).equals(favorites.get(uri))) favorites.put(uri, previous);
                    updateActions();
                    showHint("收藏未能保存，请稍后重试");
                });
            }
        });
    }
    private void updateActions() {
        if (favorite == null) return;
        boolean saved = isFavorite();
        favorite.setText(saved ? "已收藏" : "收藏");
        favorite.setTextColor(saved ? HEART : WHITE);
        favorite.setCompoundDrawablesWithIntrinsicBounds(null, new Glyph(saved ? "heart_fill" : "heart", dp(30), saved ? HEART : WHITE), null, null);
        favorite.setContentDescription(saved ? "已收藏，点按取消收藏" : "收藏视频");
        mute.setText(muted ? "已静音" : "声音");
        mute.setCompoundDrawablesWithIntrinsicBounds(null, new Glyph(muted ? "mute" : "volume", dp(29), WHITE), null, null);
        mute.setContentDescription(muted ? "取消静音" : "静音");
    }
    private void animateHeart(float x, float y) {
        heartFlash.animate().cancel();
        heartFlash.setX(Math.max(0, Math.min(root.getWidth() - dp(100), x - dp(50))));
        heartFlash.setY(Math.max(dp(80), Math.min(root.getHeight() - dp(130), y - dp(50))));
        heartFlash.setAlpha(1); heartFlash.setScaleX(.65f); heartFlash.setScaleY(.65f);
        heartFlash.setVisibility(View.VISIBLE);
        heartFlash.animate().scaleX(1.15f).scaleY(1.15f).alpha(0).setDuration(650)
                .withEndAction(() -> heartFlash.setVisibility(View.GONE)).start();
    }
    private void shareCurrent() {
        String value = getCurrentUri();
        if (value == null) return;
        try {
            Uri uri = validatedUri(value);
            if (!"content".equals(uri.getScheme())) { showHint("此应用内文件暂不支持分享，请先保存到手机"); return; }
            Intent share = new Intent(Intent.ACTION_SEND).setType("video/*")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            share.setClipData(ClipData.newRawUri("本地视频", uri));
            startActivity(Intent.createChooser(share, "分享视频"));
        } catch (Exception exception) { showHint("暂时无法分享此视频，请确认文件仍可读取"); }
    }
    private void showHint(String message) {
        if (hint == null) return;
        handler.removeCallbacks(restoreHint);
        hint.setText(message);
        handler.postDelayed(restoreHint, 2200);
    }

    @Override protected void onStart() {
        super.onStart(); active = true; playIntentBeforeStop = false;
        handler.removeCallbacks(progressTick); handler.post(progressTick);
        if (prepared && playWhenReady) startPlayback();
    }
    @Override protected void onStop() {
        playIntentBeforeStop = playWhenReady;
        active = false;
        if (pager != null) pager.cancelMotion();
        seeking = false;
        pausePlayback();
        handler.removeCallbacks(progressTick);
        super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        updateProgress();
        state.putString("currentUri", getCurrentUri()); state.putInt("index", currentIndex);
        state.putInt("position", savedPosition); state.putBoolean("paused", !(active ? playWhenReady : playIntentBeforeStop));
        state.putBoolean("muted", muted); state.putFloat("volume", volume);
        state.putString("favorite_uri", getCurrentUri()); state.putBoolean("favorite_value", isFavorite());
        super.onSaveInstanceState(state);
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        pager.cancelMotion();
        root.requestApplyInsets();
        root.post(this::fitVideo);
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
    }
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event.getRepeatCount() == 0 && (keyCode == KeyEvent.KEYCODE_SPACE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
            togglePlayback(); return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) { moveTo(currentIndex + 1); return true; }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) { moveTo(currentIndex - 1); return true; }
        return super.onKeyDown(keyCode, event);
    }
    @Override public void onBackPressed() { finish(); }
    @Override protected void onDestroy() {
        destroyed = true;
        if (pager != null) pager.cancelMotion();
        if (heartFlash != null) heartFlash.animate().cancel();
        releaseCurrent();
        for (Future<?> task : thumbnailTasks) task.cancel(true);
        thumbnails.shutdownNow();
        // Finish already accepted local preference writes; these never touch views off the UI thread.
        writes.shutdown();
        handler.removeCallbacksAndMessages(null);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null)
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        super.onDestroy();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value); view.setTextSize(size); view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setShadowLayer(dp(2), 0, dp(1), 0x90000000);
        return view;
    }
    private TextView action(String label, String icon, String tag, View.OnClickListener listener) {
        TextView view = text(label, 11, WHITE);
        view.setTag(tag); view.setGravity(Gravity.CENTER); view.setPadding(dp(4), dp(6), dp(4), dp(6));
        view.setCompoundDrawablesWithIntrinsicBounds(null, new Glyph(icon, dp(29), WHITE), null, null);
        view.setCompoundDrawablePadding(dp(3));
        view.setContentDescription(label); view.setOnClickListener(listener);
        view.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x35ffffff), null, null));
        return view;
    }

    /** Vector-like glyphs drawn locally, independent of device emoji fonts. */
    private static final class Glyph extends Drawable {
        private final String name;
        private final int size;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Glyph(String name, int size, int color) { this.name = name; this.size = size; paint.setColor(color); }
        @Override public void draw(Canvas canvas) {
            Rect bounds = getBounds(); int save = canvas.save();
            canvas.translate(bounds.left, bounds.top); canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(1.7f);
            paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND);
            Path path = new Path();
            if ("back".equals(name)) {
                path.moveTo(15, 4); path.lineTo(7, 12); path.lineTo(15, 20); canvas.drawPath(path, paint);
            } else if ("play".equals(name)) {
                path.moveTo(7, 3); path.lineTo(21, 12); path.lineTo(7, 21); path.close();
                paint.setStyle(Paint.Style.FILL); canvas.drawPath(path, paint);
            } else if (name.startsWith("heart")) {
                path.moveTo(12, 21); path.cubicTo(9, 18, 2, 13, 2, 7);
                path.cubicTo(2, 1, 10, 0, 12, 6); path.cubicTo(14, 0, 22, 1, 22, 7);
                path.cubicTo(22, 13, 15, 18, 12, 21); path.close();
                if ("heart_fill".equals(name)) paint.setStyle(Paint.Style.FILL);
                canvas.drawPath(path, paint);
            } else if ("share".equals(name)) {
                path.moveTo(14, 3); path.lineTo(22, 10); path.lineTo(14, 17); path.lineTo(14, 12);
                path.cubicTo(7, 12, 4, 15, 2, 21); path.cubicTo(2, 10, 6, 7, 14, 7); path.close();
                canvas.drawPath(path, paint);
            } else {
                path.moveTo(3, 9); path.lineTo(7, 9); path.lineTo(12, 5); path.lineTo(12, 19);
                path.lineTo(7, 15); path.lineTo(3, 15); path.close(); canvas.drawPath(path, paint);
                if ("mute".equals(name)) {
                    canvas.drawLine(16, 9, 22, 15, paint); canvas.drawLine(16, 15, 22, 9, paint);
                } else {
                    canvas.drawArc(10, 4, 23, 20, -60, 120, false, paint);
                    canvas.drawArc(12, 8, 18, 16, -60, 120, false, paint);
                }
            }
            canvas.restoreToCount(save);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
    }
}
