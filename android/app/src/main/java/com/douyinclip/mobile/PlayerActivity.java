package com.douyinclip.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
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
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/** Local-only player. All playback, surface and UI state is owned by this Activity. */
public class PlayerActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final int PANEL = Color.argb(190, 17, 22, 29);
    private static final int TEXT = Color.rgb(245, 247, 250);
    private static final int MUTED = Color.rgb(190, 200, 213);
    private static final int ACCENT = Color.rgb(102, 221, 198);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private TextureView texture;
    private LinearLayout header;
    private LinearLayout controls;
    private TextView status;
    private TextView clock;
    private TextView volumeLabel;
    private Button playButton;
    private Button muteButton;
    private Button fullButton;
    private Button replayButton;
    private SeekBar timeline;
    private SeekBar volumeBar;
    private GestureDetector gestures;
    private MediaPlayer player;
    private Surface surface;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private OnBackInvokedCallback backCallback;
    private Uri videoUri;
    private boolean prepared;
    private boolean destroyed;
    private boolean active;
    private boolean playWhenReady = true;
    private boolean resumeAfterSurface;
    private boolean completed;
    private boolean failed;
    private boolean dragging;
    private boolean volumeDragging;
    private boolean resumeAfterSeek;
    private boolean fullscreen;
    private boolean controlsVisible = true;
    private boolean muted;
    private boolean hasFocus;
    private float volume = 0.8f;
    private int savedPosition;
    private int duration;
    private int videoWidth;
    private int videoHeight;

    private final Runnable hideControls = new Runnable() {
        @Override public void run() {
            if (isPlaying() && !dragging && !volumeDragging) setControlsVisible(false);
        }
    };
    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            if (destroyed || !active) return;
            updateProgress();
            handler.postDelayed(this, 250);
        }
    };
    private final AudioManager.OnAudioFocusChangeListener focusListener =
            new AudioManager.OnAudioFocusChangeListener() {
        @Override public void onAudioFocusChange(int change) {
            if (change == AudioManager.AUDIOFOCUS_LOSS
                    || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                // A phone call or another app must never leave this video audibly playing.
                hasFocus = false;
                pausePlayback();
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        if (state != null) {
            savedPosition = state.getInt("position", 0);
            volume = state.getFloat("volume", 0.8f);
            muted = state.getBoolean("muted", false);
            fullscreen = state.getBoolean("fullscreen", false);
            playWhenReady = state.getBoolean("playing", false);
        }
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setOnAudioFocusChangeListener(focusListener, handler)
                .setWillPauseWhenDucked(true).build();
        buildViews();
        applyFullscreen();
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = new OnBackInvokedCallback() {
                @Override public void onBackInvoked() { handleBack(); }
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        try {
            videoUri = validatedUri(getIntent().getStringExtra("video_uri"));
        } catch (Exception exception) {
            fail("无法打开视频\n请选择媒体库中的本地视频。");
        }
    }

    private void buildViews() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(6, 9, 13));
        texture = new TextureView(this);
        texture.setSurfaceTextureListener(this);
        root.addView(texture, new FrameLayout.LayoutParams(-1, -1));
        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent event) {
                setControlsVisible(!controlsVisible || !isPlaying());
                scheduleHide();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent event) {
                toggleFullscreen();
                return true;
            }
        });
        texture.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent event) {
                return gestures.onTouchEvent(event);
            }
        });
        status = text("正在打开视频…", 16, TEXT);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(24), dp(18), dp(24), dp(18));
        status.setBackground(panel(16));
        status.setClickable(false);
        FrameLayout.LayoutParams messageParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        messageParams.setMargins(dp(24), dp(24), dp(24), dp(24));
        root.addView(status, messageParams);

        header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(4), dp(16), dp(4));
        header.setBackground(panel(16));
        Button back = button("返回", "back", new View.OnClickListener() {
            @Override public void onClick(View view) { handleBack(); }
        });
        header.addView(back, new LinearLayout.LayoutParams(dp(84), dp(48)));
        String title = getIntent().getStringExtra("video_title");
        TextView titleView = text(TextUtils.isEmpty(title) ? "本地视频" : title, 16, TEXT);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setMaxLines(1);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        root.addView(header, top);

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(12), dp(8), dp(12), dp(8));
        controls.setBackground(panel(18));
        clock = text("0:00 / 0:00", 13, TEXT);
        clock.setTypeface(Typeface.MONOSPACE);
        clock.setPadding(dp(4), 0, 0, 0);
        controls.addView(clock, new LinearLayout.LayoutParams(-1, dp(24)));
        timeline = slider();
        timeline.setContentDescription("播放进度，单位秒");
        timeline.setEnabled(false);
        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar seekBar) {
                dragging = true;
                resumeAfterSeek = isPlaying();
                if (resumeAfterSeek) pausePlayerOnly();
                showControls();
            }
            @Override public void onProgressChanged(SeekBar seekBar, int seconds, boolean fromUser) {
                if (fromUser) clock.setText(formatTime(seconds * 1000L) + " / " + formatTime(duration));
            }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                if (prepared && player != null) {
                    seekTo((int) Math.min((long) duration, seekBar.getProgress() * 1000L));
                    completed = false;
                    status.setVisibility(View.GONE);
                }
                dragging = false;
                if (resumeAfterSeek && active) startPlayback();
                resumeAfterSeek = false;
                updateButtons();
                scheduleHide();
            }
        });
        controls.addView(timeline, new LinearLayout.LayoutParams(-1, dp(48)));
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        playButton = button("播放", "play", new View.OnClickListener() {
            @Override public void onClick(View view) { togglePlayback(); }
        });
        replayButton = button("重播", "replay", new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (prepared) {
                    seekTo(0);
                    completed = false;
                    startPlayback();
                }
            }
        });
        muteButton = button("静音", "volume", new View.OnClickListener() {
            @Override public void onClick(View view) {
                muted = !muted;
                applyVolume();
                updateVolumeLabel();
                updateButtons();
                showControls();
            }
        });
        fullButton = button("全屏", "full", new View.OnClickListener() {
            @Override public void onClick(View view) { toggleFullscreen(); }
        });
        for (Button action : new Button[]{playButton, replayButton, muteButton, fullButton}) {
            actions.addView(action, new LinearLayout.LayoutParams(0, dp(52), 1));
        }
        controls.addView(actions, new LinearLayout.LayoutParams(-1, dp(52)));
        LinearLayout volumeRow = new LinearLayout(this);
        volumeRow.setGravity(Gravity.CENTER_VERTICAL);
        volumeLabel = text("音量 80%", 12, MUTED);
        volumeRow.addView(volumeLabel, new LinearLayout.LayoutParams(dp(78), dp(24)));
        volumeBar = slider();
        volumeBar.setMax(100);
        volumeBar.setProgress(Math.round(volume * 100));
        volumeBar.setContentDescription("视频音量，不改变系统音量");
        volumeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar seekBar) {
                volumeDragging = true;
                showControls();
            }
            @Override public void onProgressChanged(SeekBar seekBar, int value, boolean fromUser) {
                if (fromUser) {
                    volume = value / 100f;
                    muted = value == 0;
                    applyVolume();
                    updateVolumeLabel();
                    updateButtons();
                }
            }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                volumeDragging = false;
                scheduleHide();
            }
        });
        volumeRow.addView(volumeBar, new LinearLayout.LayoutParams(0, dp(48), 1));
        controls.addView(volumeRow, new LinearLayout.LayoutParams(-1, dp(48)));
        FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(controls, bottom);
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                int left, right, top, bottom;
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    android.graphics.Insets gestures = insets.getInsets(WindowInsets.Type.systemGestures());
                    left = Math.max(bars.left, gestures.left);
                    right = Math.max(bars.right, gestures.right);
                    top = bars.top;
                    bottom = Math.max(bars.bottom, gestures.bottom);
                } else {
                    left = insets.getSystemWindowInsetLeft();
                    right = insets.getSystemWindowInsetRight();
                    top = insets.getSystemWindowInsetTop();
                    bottom = insets.getSystemWindowInsetBottom();
                    if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                        left = Math.max(left, insets.getDisplayCutout().getSafeInsetLeft());
                        right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
                        top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
                        bottom = Math.max(bottom, insets.getDisplayCutout().getSafeInsetBottom());
                    }
                }
                FrameLayout.LayoutParams hp = (FrameLayout.LayoutParams) header.getLayoutParams();
                hp.setMargins(left + dp(12), top + dp(12), right + dp(12), 0);
                header.setLayoutParams(hp);
                FrameLayout.LayoutParams cp = (FrameLayout.LayoutParams) controls.getLayoutParams();
                cp.setMargins(left + dp(12), 0, right + dp(12), bottom + dp(12));
                controls.setLayoutParams(cp);
                return insets;
            }
        });
        setContentView(root);
        updateButtons();
        updateVolumeLabel();
    }

    private Uri validatedUri(String value) throws IOException {
        if (value == null || value.trim().isEmpty()) throw new IOException("Missing local URI");
        Uri uri = Uri.parse(value);
        if ("content".equalsIgnoreCase(uri.getScheme()) && !TextUtils.isEmpty(uri.getAuthority())) return uri;
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
            File target = new File(uri.getPath()).getCanonicalFile();
            File[] allowed = new File[]{getFilesDir(), getCacheDir(), getExternalFilesDir(null), getExternalCacheDir()};
            for (File directory : allowed) {
                if (directory != null && target.getPath().startsWith(directory.getCanonicalPath() + File.separator)
                        && target.isFile()) return Uri.fromFile(target);
            }
        }
        throw new IOException("Only local content or application files are accepted");
    }

    private void openPlayer() {
        if (player != null || destroyed || failed || videoUri == null || surface == null) return;
        MediaPlayer next = new MediaPlayer();
        player = next;
        next.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
        next.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                if (destroyed || mp != player) return;
                prepared = true;
                duration = Math.max(0, mp.getDuration());
                timeline.setMax((int) Math.min(Integer.MAX_VALUE, (duration + 999L) / 1000));
                timeline.setEnabled(duration > 0);
                videoWidth = mp.getVideoWidth();
                videoHeight = mp.getVideoHeight();
                fitVideo();
                applyVolume();
                if (savedPosition > 0) seekTo(Math.min(savedPosition, duration));
                status.setVisibility(View.GONE);
                updateButtons();
                updateProgress();
                if (playWhenReady && active && surface != null) startPlayback();
            }
        });
        next.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
            @Override public void onVideoSizeChanged(MediaPlayer mp, int width, int height) {
                videoWidth = width;
                videoHeight = height;
                fitVideo();
            }
        });
        next.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer mp) {
                if (mp != player || destroyed) return;
                completed = true;
                playWhenReady = false;
                savedPosition = duration;
                timeline.setProgress(timeline.getMax());
                clock.setText(formatTime(duration) + " / " + formatTime(duration));
                status.setText("播放结束 · 点击下方重播");
                status.setVisibility(View.VISIBLE);
                abandonFocus();
                updateButtons();
                showControls();
            }
        });
        next.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                if (mp == player && !destroyed) fail("无法播放此视频\n文件可能已移动、损坏或格式不受支持。");
                return true;
            }
        });
        next.setOnInfoListener(new MediaPlayer.OnInfoListener() {
            @Override public boolean onInfo(MediaPlayer mp, int what, int extra) {
                if (destroyed || mp != player || failed) return false;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    status.setText("正在读取视频…");
                    status.setVisibility(View.VISIBLE);
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END
                        || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    status.setVisibility(View.GONE);
                }
                return false;
            }
        });
        try {
            next.setSurface(surface);
            next.setDataSource(this, videoUri);
            next.prepareAsync();
        } catch (SecurityException exception) {
            fail("无权读取此视频\n请返回媒体库重新选择并授权访问。");
        } catch (IOException | IllegalArgumentException | IllegalStateException exception) {
            fail("无法打开视频\n请确认本地文件仍然存在，或重新导入视频。");
        }
    }

    private void fail(String message) {
        failed = true;
        prepared = false;
        playWhenReady = false;
        handler.removeCallbacks(hideControls);
        releasePlayer();
        abandonFocus();
        status.setText(message);
        status.setVisibility(View.VISIBLE);
        timeline.setEnabled(false);
        updateButtons();
        showControls();
    }

    private boolean isPlaying() {
        if (!prepared || player == null) return false;
        try { return player.isPlaying(); } catch (IllegalStateException exception) { return false; }
    }

    private void togglePlayback() {
        if (isPlaying()) pausePlayback();
        else startPlayback();
    }

    private void startPlayback() {
        if (!prepared || player == null || destroyed || !active || surface == null) return;
        if (!hasFocus) {
            hasFocus = audioManager != null && audioManager.requestAudioFocus(focusRequest)
                    == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (!hasFocus) {
                status.setText("其他应用正在使用音频\n稍后点按播放继续。");
                status.setVisibility(View.VISIBLE);
                showControls();
                return;
            }
        }
        try {
            if (completed) seekTo(0);
            completed = false;
            player.start();
            playWhenReady = true;
            status.setVisibility(View.GONE);
            updateButtons();
            showControls();
        } catch (IllegalStateException exception) {
            fail("播放器状态异常\n请返回后重新打开视频。");
        }
    }

    private void pausePlayerOnly() {
        if (isPlaying()) {
            try {
                player.pause();
                savedPosition = player.getCurrentPosition();
            } catch (IllegalStateException ignored) { }
        }
        updateButtons();
    }

    private void pausePlayback() {
        playWhenReady = false;
        resumeAfterSeek = false;
        resumeAfterSurface = false;
        pausePlayerOnly();
        abandonFocus();
        showControls();
    }

    private void seekTo(int position) {
        if (!prepared || player == null) return;
        try {
            savedPosition = Math.max(0, position);
            player.seekTo(savedPosition, MediaPlayer.SEEK_CLOSEST);
        } catch (IllegalStateException exception) {
            fail("无法跳转播放进度\n请重新打开视频。");
        }
    }

    private void applyVolume() {
        if (player != null) {
            try {
                float level = muted ? 0 : Math.max(0, Math.min(1, volume));
                player.setVolume(level, level);
            } catch (IllegalStateException ignored) { }
        }
    }

    private void updateVolumeLabel() {
        volumeLabel.setText(muted ? "音量 已静音" : "音量 " + Math.round(volume * 100) + "%");
    }

    private void updateProgress() {
        if (!prepared || player == null || dragging || completed) return;
        try {
            savedPosition = player.getCurrentPosition();
            timeline.setProgress(savedPosition / 1000);
            clock.setText(formatTime(savedPosition) + " / " + formatTime(duration));
        } catch (IllegalStateException ignored) { }
    }

    private void updateButtons() {
        boolean playing = isPlaying();
        if (playing) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (playButton == null) return;
        playButton.setText(playing ? "暂停" : completed ? "重播" : "播放");
        setIcon(playButton, playing ? "pause" : "play");
        playButton.setEnabled(prepared && !failed);
        replayButton.setEnabled(prepared && !failed);
        muteButton.setText(muted ? "取消静音" : "静音");
        setIcon(muteButton, muted ? "mute" : "volume");
        fullButton.setText(fullscreen ? "退出全屏" : "全屏");
        setIcon(fullButton, fullscreen ? "restore" : "full");
        if (!playing) handler.removeCallbacks(hideControls);
    }

    private void showControls() {
        setControlsVisible(true);
        scheduleHide();
    }

    private void setControlsVisible(boolean visible) {
        controlsVisible = visible;
        header.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        controls.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
    }

    private void scheduleHide() {
        handler.removeCallbacks(hideControls);
        if (controlsVisible && isPlaying() && !dragging && !volumeDragging)
            handler.postDelayed(hideControls, 2500);
    }

    private void toggleFullscreen() {
        fullscreen = !fullscreen;
        applyFullscreen();
        updateButtons();
        showControls();
    }

    @SuppressWarnings("deprecation")
    private void applyFullscreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                if (fullscreen) controller.hide(WindowInsets.Type.systemBars());
                else controller.show(WindowInsets.Type.systemBars());
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (fullscreen) flags |= View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
        if (root != null) root.requestApplyInsets();
    }

    private void handleBack() {
        if (fullscreen) toggleFullscreen();
        else finish();
    }

    @Override public void onBackPressed() { handleBack(); }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event.getRepeatCount() == 0 && (keyCode == KeyEvent.KEYCODE_SPACE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
            togglePlayback();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (prepared) {
                int direction = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
                seekTo((int) Math.max(0, Math.min((long) duration, savedPosition + direction * 5000L)));
                completed = false;
                updateProgress();
                showControls();
            }
            return true;
        }
        // Hardware volume keys affect this video only, just like the on-screen slider.
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            int delta = keyCode == KeyEvent.KEYCODE_VOLUME_UP ? 5 : -5;
            int value = Math.max(0, Math.min(100, Math.round(volume * 100) + delta));
            volume = value / 100f;
            muted = value == 0;
            volumeBar.setProgress(value);
            applyVolume();
            updateVolumeLabel();
            updateButtons();
            showControls();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_SPACE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return true;
        return super.onKeyUp(keyCode, event);
    }

    @Override protected void onStart() {
        super.onStart();
        active = true;
        handler.removeCallbacks(progressTick);
        handler.post(progressTick);
        if (texture.isAvailable() && surface == null) onSurfaceTextureAvailable(texture.getSurfaceTexture(),
                texture.getWidth(), texture.getHeight());
    }

    @Override protected void onStop() {
        active = false;
        dragging = false;
        volumeDragging = false;
        pausePlayback();
        handler.removeCallbacks(progressTick);
        handler.removeCallbacks(hideControls);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        updateProgress();
        state.putInt("position", savedPosition);
        state.putBoolean("playing", isPlaying() || (dragging && resumeAfterSeek));
        state.putFloat("volume", volume);
        state.putBoolean("muted", muted);
        state.putBoolean("fullscreen", fullscreen);
        super.onSaveInstanceState(state);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        texture.post(new Runnable() { @Override public void run() { fitVideo(); } });
        applyFullscreen();
        showControls();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && root != null) applyFullscreen();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture available, int width, int height) {
        if (destroyed || surface != null) return;
        surface = new Surface(available);
        if (player == null) openPlayer();
        else {
            try {
                player.setSurface(surface);
                if (resumeAfterSurface && active) startPlayback();
            } catch (IllegalStateException exception) {
                fail("无法恢复视频画面\n请重新打开视频。");
            }
            resumeAfterSurface = false;
        }
        fitVideo();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture changed, int width, int height) { fitVideo(); }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture updated) { }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture removed) {
        resumeAfterSurface = isPlaying();
        pausePlayerOnly();
        if (player != null) {
            try { player.setSurface(null); } catch (IllegalStateException ignored) { }
        }
        if (surface != null) { surface.release(); surface = null; }
        return true;
    }

    private void fitVideo() {
        int width = texture.getWidth();
        int height = texture.getHeight();
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
        float scale = Math.min(width / (float) videoWidth, height / (float) videoHeight);
        Matrix transform = new Matrix();
        transform.setScale(videoWidth * scale / width, videoHeight * scale / height, width / 2f, height / 2f);
        texture.setTransform(transform);
    }

    private void abandonFocus() {
        if (audioManager != null && focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        hasFocus = false;
    }

    private void releasePlayer() {
        prepared = false;
        if (player != null) {
            player.setOnPreparedListener(null);
            player.setOnVideoSizeChangedListener(null);
            player.setOnCompletionListener(null);
            player.setOnErrorListener(null);
            player.setOnInfoListener(null);
            player.release();
            player = null;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override protected void onDestroy() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        texture.setSurfaceTextureListener(null);
        texture.setOnTouchListener(null);
        releasePlayer();
        if (surface != null) { surface.release(); surface = null; }
        abandonFocus();
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null)
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        super.onDestroy();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private static String formatTime(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        if (seconds >= 3600) return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600,
                (seconds / 60) % 60, seconds % 60);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private GradientDrawable panel(int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(PANEL);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setFontFeatureSettings("tnum");
        return view;
    }

    private SeekBar slider() {
        SeekBar seekBar = new SeekBar(this);
        seekBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        seekBar.setThumbTintList(ColorStateList.valueOf(ACCENT));
        seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.rgb(94, 107, 120)));
        seekBar.setPadding(dp(8), 0, dp(8), 0);
        return seekBar;
    }

    private Button button(String label, String icon, final View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextColor(TEXT);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setPadding(dp(3), dp(2), dp(3), dp(2));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(Color.argb(65, 102, 221, 198)), null, panel(10)));
        setIcon(button, icon);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                listener.onClick(view);
                scheduleHide();
            }
        });
        return button;
    }

    private void setIcon(Button button, String name) {
        Glyph drawable = new Glyph(name, dp(20));
        drawable.setBounds(0, 0, dp(20), dp(20));
        // Stack the icon above the label so 44+ dp buttons remain readable on narrow phones.
        if ("back".equals(name)) button.setCompoundDrawables(drawable, null, null, null);
        else button.setCompoundDrawables(null, drawable, null, null);
        button.setCompoundDrawablePadding(dp(2));
        button.setContentDescription(button.getText());
    }

    /** Small system-independent glyphs avoid emoji and missing font characters. */
    private static final class Glyph extends Drawable {
        private final String name;
        private final int size;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Glyph(String name, int size) { this.name = name; this.size = size; paint.setColor(TEXT); }
        @Override public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            int save = canvas.save();
            canvas.translate(bounds.left, bounds.top);
            canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
            paint.setStrokeWidth(1.8f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStyle(Paint.Style.STROKE);
            Path path = new Path();
            if ("play".equals(name)) {
                path.moveTo(8, 4); path.lineTo(20, 12); path.lineTo(8, 20); path.close();
                paint.setStyle(Paint.Style.FILL); canvas.drawPath(path, paint);
            } else if ("pause".equals(name)) {
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRoundRect(6, 4, 10, 20, 1, 1, paint);
                canvas.drawRoundRect(14, 4, 18, 20, 1, 1, paint);
            } else if ("back".equals(name)) {
                path.moveTo(15, 5); path.lineTo(8, 12); path.lineTo(15, 19); canvas.drawPath(path, paint);
            } else if ("replay".equals(name)) {
                canvas.drawArc(4, 4, 20, 20, -65, 300, false, paint);
                path.moveTo(4, 3); path.lineTo(4, 9); path.lineTo(10, 9); canvas.drawPath(path, paint);
            } else if ("full".equals(name) || "restore".equals(name)) {
                if ("full".equals(name)) {
                    path.moveTo(4, 9); path.lineTo(4, 4); path.lineTo(9, 4);
                    path.moveTo(15, 4); path.lineTo(20, 4); path.lineTo(20, 9);
                    path.moveTo(20, 15); path.lineTo(20, 20); path.lineTo(15, 20);
                    path.moveTo(9, 20); path.lineTo(4, 20); path.lineTo(4, 15);
                } else {
                    path.moveTo(4, 9); path.lineTo(9, 9); path.lineTo(9, 4);
                    path.moveTo(15, 4); path.lineTo(15, 9); path.lineTo(20, 9);
                    path.moveTo(20, 15); path.lineTo(15, 15); path.lineTo(15, 20);
                    path.moveTo(9, 20); path.lineTo(9, 15); path.lineTo(4, 15);
                }
                canvas.drawPath(path, paint);
            } else {
                path.moveTo(3, 9); path.lineTo(7, 9); path.lineTo(12, 5); path.lineTo(12, 19);
                path.lineTo(7, 15); path.lineTo(3, 15); path.close(); canvas.drawPath(path, paint);
                if ("mute".equals(name)) {
                    canvas.drawLine(16, 9, 22, 15, paint); canvas.drawLine(16, 15, 22, 9, paint);
                } else {
                    canvas.drawArc(10, 5, 22, 19, -60, 120, false, paint);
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
