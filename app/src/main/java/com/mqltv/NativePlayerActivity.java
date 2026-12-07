package com.mqltv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Call;

public class NativePlayerActivity extends Activity {

    private static final String TAG = "NativePlayer";

    // Legacy STBs sometimes start audio earlier than video; we mitigate by muting
    // during start/buffering and unmuting after the first video frame is rendered.
    private boolean audioMuted = false;
    private boolean firstVideoFrameRendered = false;
    private boolean isBuffering = false;

    private FrameLayout videoContainer;
    private SurfaceView surfaceView;
    private ProgressBar loading;
    @Nullable private StreamLoadingHelper loadingHelper;
    private ImageButton playPause;

    private MediaPlayer mediaPlayer;
    private String url;
    private String title;
    private int currentVideoWidth = 0;
    private int currentVideoHeight = 0;
    private boolean surfaceAvailable = false;
    private boolean pausedByLifecycle = false;
    private long zapSequence = 0;
    @Nullable private volatile Call activeZapCall = null;
    private static final ExecutorService ZAP_EXECUTOR = Executors.newSingleThreadExecutor();

    private PlayerChannelOverlayController channelOverlay;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private AlertDialog idleDialog;
    private CountDownTimer idleCountDownTimer;

    private final Handler idleHandler = new Handler(Looper.getMainLooper());
    private final Runnable idleRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) return;
            showIdleConfirmationDialog();
        }
    };

    private void showIdleConfirmationDialog() {
        if (isFinishing()) return;
        dismissIdleConfirmationDialog();

        int val = PlaybackPrefs.getIdleTimeoutHours(this);
        String timeStr = (val == PlaybackPrefs.IDLE_TIMEOUT_1_MIN) ? "1 menit" : val + " jam";

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("Apakah Anda Masih Nonton?");
        builder.setMessage("Tidak ada interaksi selama " + timeStr + ".\nSiaran akan ditutup dalam 30 detik.");

        builder.setPositiveButton("Lanjut Nonton", (dialog, which) -> {
            dismissIdleConfirmationDialog();
            resetIdleTimer();
        });

        builder.setNegativeButton("Keluar", (dialog, which) -> {
            dismissIdleConfirmationDialog();
            finish();
        });

        builder.setOnCancelListener(dialog -> {
            dismissIdleConfirmationDialog();
            resetIdleTimer();
        });

        idleDialog = builder.create();
        idleDialog.show();

        idleCountDownTimer = new CountDownTimer(30_000, 1000) {
            @Override
            public void onTick(long millisUntilFinished) {
                if (idleDialog != null && idleDialog.isShowing()) {
                    long seconds = (millisUntilFinished / 1000) + 1;
                    idleDialog.setMessage("Tidak ada interaksi selama " + timeStr + ".\nSiaran akan ditutup dalam " + seconds + " detik.");
                }
            }

            @Override
            public void onFinish() {
                dismissIdleConfirmationDialog();
                finish();
            }
        }.start();
    }

    private void dismissIdleConfirmationDialog() {
        if (idleCountDownTimer != null) {
            idleCountDownTimer.cancel();
            idleCountDownTimer = null;
        }
        if (idleDialog != null) {
            if (idleDialog.isShowing()) {
                try { idleDialog.dismiss(); } catch (Exception ignored) {}
            }
            idleDialog = null;
        }
    }

    private void resetIdleTimer() {
        idleHandler.removeCallbacks(idleRunnable);
        long timeoutMs = PlaybackPrefs.getIdleTimeoutMillis(this);
        if (timeoutMs > 0) {
            idleHandler.postDelayed(idleRunnable, timeoutMs);
        }
    }

    private void stopIdleTimer() {
        idleHandler.removeCallbacks(idleRunnable);
        dismissIdleConfirmationDialog();
    }

    private boolean accessCheckInFlight = false;
    private final Runnable accessTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) return;
            if (accessCheckInFlight) {
                mainHandler.postDelayed(this, 3000);
                return;
            }
            accessCheckInFlight = true;
            PlaybackAccessEnforcer.refreshThenEnforce(NativePlayerActivity.this, LoginActivity.DEST_LIVE_TV, () -> {
                accessCheckInFlight = false;
                if (!isFinishing()) mainHandler.postDelayed(accessTick, 30_000);
            });
        }
    };

    private boolean prepared = false;
    private boolean started = false;
    private boolean didResyncSeek = false;

    // Debounce buffering events to avoid repeated spinner display
    private boolean bufferingDebounceActive = false;

    private final Runnable showBufferingIfStillBuffering = new Runnable() {
        @Override
        public void run() {
            bufferingDebounceActive = false;
            if (mediaPlayer == null) return;
            if (!isBuffering) return;
            // If we're already playing smoothly, don't re-show spinner.
            try {
                if (firstVideoFrameRendered && mediaPlayer.isPlaying()) return;
            } catch (Throwable ignored) {
            }
            showLoading(true);
        }
    };

    // Basic freeze & buffering/prepare stall watchdog: restart if position doesn't advance or buffering/prepare hangs.
    private static final long NATIVE_STALL_TIMEOUT_MS = 15_000L;
    private long lastPositionMs = -1;
    private long lastPositionChangedAtMs = 0;
    private long waitingSinceMs = 0;
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            long now = android.os.SystemClock.elapsedRealtime();
            if (mediaPlayer == null) {
                waitingSinceMs = 0;
                mainHandler.postDelayed(this, 2000);
                return;
            }

            try {
                // Fallback: if video is playing, spinner should not be visible.
                if (started && firstVideoFrameRendered) {
                    try {
                        if (mediaPlayer.isPlaying()) {
                            showLoading(false);
                        }
                    } catch (Throwable ignored) {
                    }
                }

                boolean playing = prepared && started && mediaPlayer.isPlaying();
                if (playing) {
                    long pos = mediaPlayer.getCurrentPosition();
                    if (lastPositionMs >= 0 && pos != lastPositionMs) {
                        // Presentation clock is actively advancing (e.g. HiSilicon live stream with
                        // underrun=0 that emitted a spurious 701 without 702). Clear stale buffering state.
                        lastPositionMs = pos;
                        lastPositionChangedAtMs = now;
                        waitingSinceMs = 0;
                        if (isBuffering) {
                            isBuffering = false;
                            bufferingDebounceActive = false;
                            mainHandler.removeCallbacks(showBufferingIfStillBuffering);
                            showLoading(false);
                        }
                        if (firstVideoFrameRendered && audioMuted) {
                            setMuted(false);
                        }
                        mainHandler.postDelayed(this, 2000);
                        return;
                    }
                }

                if (!prepared || isBuffering || !playing) {
                    if (waitingSinceMs <= 0) {
                        waitingSinceMs = now;
                    } else if (now - waitingSinceMs > NATIVE_STALL_TIMEOUT_MS
                            && nativeErrorRetryCount < MAX_NATIVE_RETRIES) {
                        nativeErrorRetryCount++;
                        Log.w(TAG, "Watchdog: prepare/buffering stall > " + NATIVE_STALL_TIMEOUT_MS
                                + "ms; restarting (" + nativeErrorRetryCount + "/" + MAX_NATIVE_RETRIES + ")");
                        waitingSinceMs = 0;
                        restartPlayback();
                        mainHandler.postDelayed(this, 4000);
                        return;
                    }
                } else {
                    waitingSinceMs = 0;
                    long pos = mediaPlayer.getCurrentPosition();
                    if (lastPositionMs < 0) {
                        lastPositionMs = pos;
                        lastPositionChangedAtMs = now;
                    } else if (pos != lastPositionMs) {
                        lastPositionMs = pos;
                        lastPositionChangedAtMs = now;
                    } else {
                        // On live MPEG-TS/HLS streams some Stagefright/HiSilicon builds report a constant
                        // getCurrentPosition() (e.g. 0) even while playing; only treat as frozen if pos > 0.
                        if (pos > 0 && now - lastPositionChangedAtMs > 12000) {
                            Log.w(TAG, "Watchdog: playback appears stuck, restarting...");
                            restartPlayback();
                            // Give it some time before checking again.
                            mainHandler.postDelayed(this, 4000);
                            return;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Watchdog check failed", t);
            }

            mainHandler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        overridePendingTransition(0, 0);
        super.onCreate(savedInstanceState);

        if (!PlaybackAccessEnforcer.ensureAccessOrFinish(this, LoginActivity.DEST_LIVE_TV)) return;

        setContentView(R.layout.activity_native_player);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        videoContainer = findViewById(R.id.native_video_container);
        surfaceView = findViewById(R.id.native_surface_view);
        loading = findViewById(R.id.native_loading);
        loadingHelper = new StreamLoadingHelper(mainHandler, loading);
        View controls = findViewById(R.id.native_controls_container);
        playPause = findViewById(R.id.native_btn_play_pause);

        title = getIntent().getStringExtra(Constants.EXTRA_TITLE);
        url = getIntent().getStringExtra(Constants.EXTRA_URL);

        channelOverlay = new PlayerChannelOverlayController(this, this::switchChannelInPlace);
        int currentId = getIntent().getIntExtra(Constants.EXTRA_CHANNEL_ID, 0);
        channelOverlay.setCurrentChannelId(currentId);
        channelOverlay.showQuickInfoBannerForChannelId(currentId);

        PresenceReporter.startPlayback(getApplicationContext(), this, title, url);
        if (loadingHelper != null) {
            loadingHelper.setStreamUrl(url);
        }

        if (url == null || url.trim().isEmpty()) {
            Toast.makeText(this, "URL kosong", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        if (controls != null) {
            controls.setVisibility(View.GONE);
        }
        showLoading(true);

        if (playPause != null) {
            playPause.setOnClickListener(v -> togglePlayPause());
        }

        SurfaceHolder holder = surfaceView.getHolder();
        holder.addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(@NonNull SurfaceHolder holder) {
                Log.d(TAG, "surfaceCreated");
                surfaceAvailable = true;
                startPlayback(holder);
            }

            @Override
            public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
            }

            @Override
            public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
                Log.d(TAG, "surfaceDestroyed");
                surfaceAvailable = false;
                releasePlayer();
            }
        });

        mainHandler.postDelayed(watchdog, 2000);
    }

    public void switchChannelInPlace(@Nullable Channel channel) {
        if (channel == null || isFinishing()) return;

        int currentId = getIntent().getIntExtra(Constants.EXTRA_CHANNEL_ID, 0);
        if (currentId != 0 && channel.getId() == currentId) return;
        getIntent().putExtra(Constants.EXTRA_CHANNEL_ID, channel.getId());

        if (!LoginGuard.ensureLoggedIn(this, LoginActivity.DEST_LIVE_TV)) return;
        if (!SubscriptionGuard.ensureNotExpired(this, channel)) {
            finish();
            return;
        }

        nativeErrorRetryCount = 0;
        useLocalProxy = false;
        RecentChannelsStore.record(this, channel);

        if (channelOverlay != null) {
            channelOverlay.setCurrentChannelId(channel.getId());
            if (!channelOverlay.isVisible()) {
                channelOverlay.showQuickInfoBannerForChannelId(channel.getId());
            }
        }

        performNativeChannelStreamLoad(channel, false);
    }

    private void performNativeChannelStreamLoad(@NonNull Channel channel, boolean bypassCache) {
        final long currentZapSeq = ++zapSequence;

        Call prevCall = activeZapCall;
        if (prevCall != null) {
            try { prevCall.cancel(); } catch (Exception ignored) {}
        }

        setMuted(true);
        showLoading(true);

        final int targetId = channel.getId();
        final String targetTitle = channel.getTitle();

        if (!bypassCache) {
            StreamInfoCache.Entry cached = StreamInfoCache.get(targetId);
            if (cached != null) {
                applyResolvedNativeStream(channel, targetId, targetTitle, cached.streamUrl, cached.meta, currentZapSeq);
                return;
            }
        }

        ZAP_EXECUTOR.execute(() -> {
            if (currentZapSeq != zapSequence) return;
            Call call = ChannelStreamResolver.newStreamCall(NativePlayerActivity.this, targetId);
            activeZapCall = call;
            ChannelStreamResolver.Result result = ChannelStreamResolver.executeStreamCall(targetId, call);
            if (result.canceled) return;
            if (!result.success) {
                runOnUiThread(() -> {
                    if (isFinishing() || currentZapSeq != zapSequence) return;
                    showLoading(false);
                    setMuted(false);
                    if (result.subscriptionExpired) {
                        SubscriptionGuard.showExpired(NativePlayerActivity.this, channel);
                        finish();
                    } else {
                        Toast.makeText(NativePlayerActivity.this, result.errorMessage, Toast.LENGTH_LONG).show();
                    }
                });
                return;
            }
            runOnUiThread(() -> applyResolvedNativeStream(
                    channel, targetId, targetTitle, result.streamUrl, result.meta, currentZapSeq));
        });
    }

    private void applyResolvedNativeStream(@NonNull Channel channel, int targetId, String targetTitle,
                                           @NonNull String streamUrl, @Nullable ChannelPlaybackMeta meta,
                                           long currentZapSeq) {
        if (isFinishing() || currentZapSeq != zapSequence) return;

        if (DrmCapabilities.isDashClearKeyUnsupportedOnThisDevice(meta, streamUrl)) {
            showLoading(false);
            setMuted(false);
            Toast.makeText(NativePlayerActivity.this, DrmCapabilities.getDashClearKeyUnsupportedMessage(), Toast.LENGTH_LONG).show();
            return;
        }

        boolean isRadio = PlayerIntents.isRadioChannel(channel);
        boolean requiresDrm = meta != null && meta.requiresExoDrm();
        boolean useMx = PlaybackPrefs.isUseMxPlayer(this) && !requiresDrm;
        Class<?> target = PlayerIntents.getTargetPlayerActivity(this, meta, streamUrl);

        if (isRadio || requiresDrm || useMx || target != NativePlayerActivity.class) {
            releasePlayer();
            Intent intent = isRadio
                    ? PlayerIntents.createRadioPlayIntent(this, channel, streamUrl, meta)
                    : PlayerIntents.createPreferredPlayIntent(this, channel.getId(), channel.getTitle(), streamUrl, meta);
            startActivity(intent);
            finish();
            return;
        }

        title = targetTitle;
        url = streamUrl;
        setTitle(targetTitle);
        getIntent().putExtra(Constants.EXTRA_CHANNEL_ID, targetId);
        getIntent().putExtra(Constants.EXTRA_TITLE, targetTitle);
        getIntent().putExtra(Constants.EXTRA_URL, streamUrl);
        ChannelPlaybackMeta.putOrClearInIntent(getIntent(), meta);

        PresenceReporter.startPlayback(getApplicationContext(), this, targetTitle, streamUrl);
        if (loadingHelper != null) {
            loadingHelper.setStreamUrl(streamUrl);
        }

        releasePlayer();
        if (surfaceAvailable && surfaceView != null) {
            startPlayback(surfaceView.getHolder());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyNativeVideoDisplay();
        resetIdleTimer();
        if (!PlaybackAccessEnforcer.ensureAccessOrFinish(this, LoginActivity.DEST_LIVE_TV)) return;
        if (url != null && !url.trim().isEmpty()) {
            PresenceReporter.startPlayback(getApplicationContext(), this, title, url);
        }
        mainHandler.removeCallbacks(accessTick);
        mainHandler.post(accessTick);
        if (mediaPlayer == null && surfaceAvailable && surfaceView != null) {
            pausedByLifecycle = false;
            startPlayback(surfaceView.getHolder());
        } else if (pausedByLifecycle && mediaPlayer != null && prepared) {
            pausedByLifecycle = false;
            try {
                requestAudioFocus();
                mediaPlayer.start();
                started = true;
                updatePlayPauseUi();
            } catch (Throwable ignored) {}
        }
    }

    private int nativeErrorRetryCount = 0;
    private boolean useLocalProxy = false;
    private static final int MAX_NATIVE_RETRIES = 8;

    private final AudioManager.OnAudioFocusChangeListener audioFocusListener = focusChange -> {
        if (mediaPlayer == null) return;
        try {
            if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                mediaPlayer.setVolume(0.3f, 0.3f);
            } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN && !audioMuted) {
                applyNativeAudioChannelBalance(mediaPlayer);
            }
        } catch (Throwable ignored) {}
    };

    private void requestAudioFocus() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                am.requestAudioFocus(audioFocusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Throwable ignored) {}
    }

    private void abandonAudioFocus() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                am.abandonAudioFocus(audioFocusListener);
            }
        } catch (Throwable ignored) {}
    }

    private void startPlayback(SurfaceHolder holder) {
        if (mediaPlayer != null) return;

        requestAudioFocus();
        prepared = false;
        started = false;
        audioMuted = false;
        firstVideoFrameRendered = false;
        isBuffering = true;
        bufferingDebounceActive = false;
        lastPositionMs = -1;
        lastPositionChangedAtMs = 0;
        waitingSinceMs = android.os.SystemClock.elapsedRealtime();

        Log.i(TAG, "Starting native playback: " + title + " / " + url);

        try {
            MediaPlayer mp = new MediaPlayer();
            mediaPlayer = mp;

            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setScreenOnWhilePlaying(true);

            mp.setOnPreparedListener(player -> {
                prepared = true;
                // Keep loading visible until we actually see video rendering (for internet streams).
                if (loadingHelper == null && loading != null) loading.setVisibility(View.GONE);
                try {
                    // Configure HiSilicon HiMediaPlayer for live HTTP MPEG-TS/HLS so it does not
                    // pause avplay in underrun state waiting for a 12-second VOD buffer after frame 1.
                    applyHiSiliconLiveBufferConfig(player);

                    // Start muted only on legacy devices to avoid audio leading the first frames.
                    if (DeviceQuirks.isZteB760H() || Build.VERSION.SDK_INT <= 19) {
                        setMuted(true);
                    }
                    startNow(player);
                } catch (Throwable t) {
                    Log.e(TAG, "start() failed", t);
                    Toast.makeText(NativePlayerActivity.this, "Gagal start playback", Toast.LENGTH_SHORT).show();
                    finish();
                }
            });

            mp.setOnInfoListener((player, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    // With HiSilicon underrun=0 (cmd 316/5316), avplay keeps rendering real-time live video
                    // without pausing, yet HiMediaPlayer emits a one-way 701 at ~2s (without 702) whenever
                    // the live buffer stays below the 512 KB VOD threshold. Ignore it once video is rendering.
                    if (isHiSiliconMspDevice() && firstVideoFrameRendered) {
                        Log.d(TAG, "Ignoring HiSilicon live post-render BUFFERING_START (underrun=0)");
                        return false;
                    }
                    isBuffering = true;
                    mainHandler.removeCallbacks(showBufferingIfStillBuffering);
                    setMuted(true);
                    
                    // Debounce: only show spinner if buffering persists after a delay
                    if (!bufferingDebounceActive) {
                        bufferingDebounceActive = true;
                        // Increase delay to 1500ms to avoid showing spinner for brief hiccups
                        mainHandler.postDelayed(showBufferingIfStillBuffering, 1500);
                    }
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    isBuffering = false;
                    mainHandler.removeCallbacks(showBufferingIfStillBuffering);
                    bufferingDebounceActive = false;
                    // Always hide loading when buffering ends
                    showLoading(false);
                    // Don't unmute yet unless we already have video rendering.
                    // Some STBs report BUFFERING_END before the first frame, which causes audio lead.
                    if (firstVideoFrameRendered) {
                        mainHandler.postDelayed(() -> setMuted(false), getAudioPostBufferDelayMs());
                    }
                } else if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    firstVideoFrameRendered = true;
                    nativeErrorRetryCount = 0;
                    waitingSinceMs = 0;
                    // Standard UX: hide loading when the first frame is actually being rendered.
                    // Do this unconditionally; some devices never report BUFFERING_END.
                    isBuffering = false;
                    mainHandler.removeCallbacks(showBufferingIfStillBuffering);
                    bufferingDebounceActive = false;
                    showLoading(false);
                    // ZTE B760H sometimes has persistent A/V offset (audio leads).
                    // A seek-to-current-position forces a pipeline flush and often re-aligns.
                    if (DeviceQuirks.isZteB760H() && !didResyncSeek) {
                        didResyncSeek = true;
                        forceResyncSeek(player);
                        return false;
                    }
                    // Unmute after first video frame is actually rendering.
                    mainHandler.postDelayed(() -> setMuted(false), getAudioPostVideoRenderDelayMs());
                }
                return false;
            });

            mp.setOnErrorListener((player, what, extra) -> {
                Log.e(TAG, "MediaPlayer error what=" + what + " extra=" + extra + " proxy=" + useLocalProxy);
                int currentChannelId = getIntent().getIntExtra(Constants.EXTRA_CHANNEL_ID, 0);
                // MEDIA_ERROR_SERVER_DIED (100) indicates the native media server died.
                // In that case we should release and recreate the MediaPlayer instead
                // of finishing the Activity immediately.
                if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED || nativeErrorRetryCount < MAX_NATIVE_RETRIES) {
                    if (what != MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                        nativeErrorRetryCount++;
                        // Immediately route through LocalStreamProxy (OkHttp + Conscrypt) on retry
                        // so WiFi / TLS 1.2 HTTPS / DNS / custom-header quirks in mediaserver are bypassed
                        // while keeping smooth hardware Native decoding (no ExoPlayer frame drops on EC6108V8).
                        useLocalProxy = true;
                        Log.w(TAG, "Native error retry " + nativeErrorRetryCount + "/" + MAX_NATIVE_RETRIES + " (via LocalStreamProxy)");
                    }
                    final boolean refreshUrl = (what != MediaPlayer.MEDIA_ERROR_SERVER_DIED
                            && (nativeErrorRetryCount == 2 || nativeErrorRetryCount == 5)
                            && currentChannelId > 0);
                    long delayMs = (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED)
                            ? 500L
                            : (nativeErrorRetryCount == 1 ? 1000L : (nativeErrorRetryCount == 2 ? 2000L : 4000L));
                    mainHandler.postDelayed(() -> {
                        try {
                            if (isFinishing()) return;
                            if (refreshUrl) {
                                StreamInfoCache.invalidate(currentChannelId);
                                Channel ch = new Channel(currentChannelId, title != null ? title : "", "", "", true, 0);
                                performNativeChannelStreamLoad(ch, true);
                                return;
                            }
                            SurfaceHolder sh = surfaceView != null ? surfaceView.getHolder() : null;
                            releasePlayer();
                            if (sh != null && !isFinishing()) {
                                startPlayback(sh);
                            }
                        } catch (Throwable t) {
                            Log.e(TAG, "Failed to restart after error", t);
                            finish();
                        }
                    }, delayMs);
                    return true;
                }

                // On EC6108V8 (or explicit Native mode), do not dump into ExoPlayer where PAFF/H264 frame-drops.
                if (!DeviceQuirks.isHuaweiEc6108v8()
                        && PlaybackPrefs.getPlayerMode(NativePlayerActivity.this) == PlaybackPrefs.PLAYER_MODE_AUTO) {
                    fallbackToExoPlayer();
                    return true;
                }

                Toast.makeText(NativePlayerActivity.this, "Gagal memutar stream (Native error: " + what + ")", Toast.LENGTH_SHORT).show();
                finish();
                return true;
            });

            mp.setOnVideoSizeChangedListener((player, width, height) -> {
                if (width > 0 && height > 0) {
                    currentVideoWidth = width;
                    currentVideoHeight = height;
                    applyNativeVideoDisplay();
                }
            });

            mp.setOnCompletionListener(player -> {
                int dur = 0;
                try { dur = player.getDuration(); } catch (Throwable ignored) {}
                if (dur <= 0 && nativeErrorRetryCount < MAX_NATIVE_RETRIES && !isFinishing()) {
                    nativeErrorRetryCount++;
                    Log.w(TAG, "Live stream EOF/completion; reconnecting (" + nativeErrorRetryCount + "/" + MAX_NATIVE_RETRIES + ")");
                    mainHandler.postDelayed(this::restartPlayback, 1500L);
                    return;
                }
                Log.i(TAG, "Playback completed");
                finish();
            });

            mp.setDisplay(holder);

            ChannelPlaybackMeta meta = ChannelPlaybackMeta.fromIntent(getIntent());
            Map<String, String> headers = VisionPlusPlayback.mergedStreamHeaders(meta);
            if (shouldUseLocalProxy(url)) {
                LocalStreamProxy proxy = LocalStreamProxy.getInstance();
                if (proxy != null) {
                    String proxiedUrl = proxy.wrapUrl(url, headers);
                    Log.i(TAG, "Routing native playback via LocalStreamProxy: " + proxiedUrl);
                    mp.setDataSource(getApplicationContext(), Uri.parse(proxiedUrl));
                } else if (headers != null && !headers.isEmpty()) {
                    mp.setDataSource(getApplicationContext(), Uri.parse(url), headers);
                } else {
                    mp.setDataSource(getApplicationContext(), Uri.parse(url));
                }
            } else {
                Uri uri = Uri.parse(url);
                if (headers != null && !headers.isEmpty()) {
                    mp.setDataSource(getApplicationContext(), uri, headers);
                } else {
                    mp.setDataSource(getApplicationContext(), uri);
                }
            }

            // For some legacy devices, preparing async is safer.
            mp.prepareAsync();

        } catch (IOException e) {
            Log.e(TAG, "Failed to start playback", e);
            Toast.makeText(this, "Gagal buka stream", Toast.LENGTH_SHORT).show();
            finish();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start playback (unexpected)", t);
            Toast.makeText(this, "Native player crash", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private void applyNativeAudioChannelBalance(@Nullable MediaPlayer mp) {
        if (mp == null) return;
        try {
            int mode = PlaybackPrefs.getAudioChannelMode(this);
            if (mode == ChannelMixerAudioProcessor.MODE_LEFT_ONLY) {
                mp.setVolume(1f, 0f);
            } else if (mode == ChannelMixerAudioProcessor.MODE_RIGHT_ONLY) {
                mp.setVolume(0f, 1f);
            } else {
                mp.setVolume(1f, 1f);
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyNativeAudioChannelBalance failed", t);
        }
    }

    private void setMuted(boolean muted) {
        MediaPlayer mp = mediaPlayer;
        if (mp == null) return;
        if (audioMuted == muted) return;
        audioMuted = muted;
        try {
            if (muted) {
                mp.setVolume(0f, 0f);
            } else {
                applyNativeAudioChannelBalance(mp);
            }
        } catch (Throwable t) {
            Log.w(TAG, "setVolume failed", t);
        }
    }

    private void fallbackToExoPlayer() {
        if (isFinishing() || url == null || url.trim().isEmpty()) {
            Toast.makeText(this, "Native player error", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        try {
            releasePlayer();
            Intent exoIntent = new Intent(this, PlayerActivity.class);
            exoIntent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
            exoIntent.putExtra(Constants.EXTRA_CHANNEL_ID, getIntent().getIntExtra(Constants.EXTRA_CHANNEL_ID, 0));
            exoIntent.putExtra(Constants.EXTRA_TITLE, title);
            exoIntent.putExtra(Constants.EXTRA_URL, url);
            ChannelPlaybackMeta meta = ChannelPlaybackMeta.fromIntent(getIntent());
            if (meta != null) {
                meta.putInIntent(exoIntent);
            }
            startActivity(exoIntent);
            finish();
        } catch (Throwable t) {
            Log.e(TAG, "Fallback to ExoPlayer failed", t);
            Toast.makeText(this, "Native player error", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private void showLoading(boolean show) {
        if (loadingHelper != null) {
            if (show) {
                loadingHelper.scheduleShow(0L);
            } else {
                loadingHelper.hideNow();
            }
            return;
        }
        if (loading != null) loading.setVisibility(View.GONE);
    }

    // HiSilicon HiMediaPlayer invoke command IDs (verified from libhiplayer_adapter.so):
    // - Android 4.4+ (HiSTBAndroidV500R002/V600, e.g. EC6108V9): 5306 (size KB), 5308 (time ms), 5316 (underrun)
    // - Android 4.2  (HiSTBAndroidV500R001,      e.g. EC6108V8):  306 (size KB),  308 (time ms),  316 (underrun)
    private static final int HISI_V2_CMD_SET_BUFFER_SIZE_CONFIG = 5306;
    private static final int HISI_V2_CMD_SET_BUFFER_TIME_CONFIG = 5308;
    private static final int HISI_V2_CMD_SET_BUFFER_UNDERRUN = 5316;

    private static final int HISI_V1_CMD_SET_BUFFER_SIZE_CONFIG = 306;
    private static final int HISI_V1_CMD_SET_BUFFER_TIME_CONFIG = 308;
    private static final int HISI_V1_CMD_SET_BUFFER_UNDERRUN = 316;

    private static Boolean cachedHasHiSiliconMsp = null;

    private static boolean isHiSiliconMspDevice() {
        Boolean cached = cachedHasHiSiliconMsp;
        if (cached != null) return cached;
        boolean detected = DeviceQuirks.isHuaweiEc6108v8() || DeviceQuirks.isHuaweiEc6108v9();
        if (!detected) {
            try {
                detected = new java.io.File("/proc/msp").isDirectory();
            } catch (Throwable ignored) {}
        }
        cachedHasHiSiliconMsp = detected;
        return detected;
    }

    private static boolean invokeHiPlayerCommand(MediaPlayer mp, java.lang.reflect.Method newRequest,
                                                 java.lang.reflect.Method invoke, int cmd, int... args) {
        Parcel req = null;
        Parcel reply = null;
        try {
            req = (Parcel) newRequest.invoke(mp);
            reply = Parcel.obtain();
            if (req == null) return false;
            req.writeInt(cmd);
            for (int a : args) {
                req.writeInt(a);
            }
            invoke.invoke(mp, req, reply);
            int res = reply.dataAvail() >= 4 ? reply.readInt() : 0;
            Log.i(TAG, "HiPlayer invoke cmd=" + cmd + " ret=" + res);
            return res == 0;
        } catch (Throwable t) {
            Log.d(TAG, "HiPlayer invoke cmd=" + cmd + " unsupported/failed: " + t.getMessage());
            return false;
        } finally {
            if (req != null) {
                try { req.recycle(); } catch (Throwable ignored) {}
            }
            if (reply != null) {
                try { reply.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void invokeHiPlayerCommandCompat(MediaPlayer mp, java.lang.reflect.Method newRequest,
                                                    java.lang.reflect.Method invoke,
                                                    int v2Cmd, int v1Cmd, int... args) {
        // Android 4.2 (SDK <= 17, e.g. EC6108V8) uses 3xx IDs; Android 4.4+ (EC6108V9) uses 53xx IDs.
        int primary = Build.VERSION.SDK_INT <= 17 ? v1Cmd : v2Cmd;
        int secondary = Build.VERSION.SDK_INT <= 17 ? v2Cmd : v1Cmd;
        if (!invokeHiPlayerCommand(mp, newRequest, invoke, primary, args)) {
            invokeHiPlayerCommand(mp, newRequest, invoke, secondary, args);
        }
    }

    private boolean isWifiConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkInfo ni = cm.getActiveNetworkInfo();
                return ni != null && ni.isConnected() && ni.getType() == ConnectivityManager.TYPE_WIFI;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean shouldUseLocalProxy(@Nullable String rawUrl) {
        if (rawUrl == null) return false;
        String trimmed = rawUrl.trim().toLowerCase(java.util.Locale.US);
        if (trimmed.startsWith("http://127.0.0.1:") || trimmed.startsWith("file:") || trimmed.startsWith("content:")) {
            return false;
        }
        if (useLocalProxy) {
            return true;
        }
        // Legacy Stagefright / HiSilicon HiMediaPlayer (API <= 21) lacks TLS 1.2/Conscrypt for HTTPS,
        // and on EC6108V8 WiFi (wlan0) its native C HTTP/DNS stack frequently fails prepare/segments.
        if (trimmed.startsWith("https://") && (Build.VERSION.SDK_INT <= 21 || isHiSiliconMspDevice())) {
            return true;
        }
        if ((Build.VERSION.SDK_INT <= 19 || isHiSiliconMspDevice()) && isWifiConnected()) {
            return true;
        }
        return false;
    }

    private void applyHiSiliconLiveBufferConfig(MediaPlayer mp) {
        if (mp == null || !isHiSiliconMspDevice()) return;
        try {
            java.lang.reflect.Method newRequest = MediaPlayer.class.getMethod("newRequest");
            java.lang.reflect.Method invoke = MediaPlayer.class.getMethod("invoke", Parcel.class, Parcel.class);
            boolean wifi = isWifiConnected();
            int startKb = wifi ? 256 : 128;
            int enoughKb = wifi ? 768 : 512;
            // 1. Switch buffer thresholds to byte-size mode (KB): Total=8192 KB, Start=128/256 KB,
            //    Enough=512/768 KB, TimeOut=15000 ms (avoids broken MPEG-TS duration=0 / audio-only bps math).
            invokeHiPlayerCommandCompat(mp, newRequest, invoke,
                    HISI_V2_CMD_SET_BUFFER_SIZE_CONFIG, HISI_V1_CMD_SET_BUFFER_SIZE_CONFIG,
                    8192, startKb, enoughKb, 15000);
            // 2. Disable post-preroll underrun avplay pause AFTER buffer config so live streams
            //    never pause avplay at playtime=3s waiting for a 5s-12s VOD buffer.
            invokeHiPlayerCommandCompat(mp, newRequest, invoke,
                    HISI_V2_CMD_SET_BUFFER_UNDERRUN, HISI_V1_CMD_SET_BUFFER_UNDERRUN,
                    0);
        } catch (Throwable t) {
            Log.w(TAG, "HiPlayer live buffer config unavailable: " + t.getMessage());
        }
    }

    private void startNow(MediaPlayer player) {
        if (player == null) return;
        // Keep loading visible until VIDEO_RENDERING_START.
        player.start();
        started = true;
        updatePlayPauseUi();

        // HiSilicon HiMediaPlayer does not emit standard MEDIA_INFO_VIDEO_RENDERING_START (3);
        // poll briefly so spinner hides as soon as presentation clock advances (~300-600ms).
        if (isHiSiliconMspDevice()) {
            final Runnable quickRenderCheck = new Runnable() {
                int checks = 0;
                @Override
                public void run() {
                    if (mediaPlayer != player || firstVideoFrameRendered) return;
                    checks++;
                    try {
                        if (player.isPlaying() && (player.getCurrentPosition() > 0 || checks >= 4)) {
                            firstVideoFrameRendered = true;
                            isBuffering = false;
                            mainHandler.removeCallbacks(showBufferingIfStillBuffering);
                            bufferingDebounceActive = false;
                            showLoading(false);
                            setMuted(false);
                            return;
                        }
                    } catch (Throwable ignored) {}
                    if (checks < 8) {
                        mainHandler.postDelayed(this, 200);
                    }
                }
            };
            mainHandler.postDelayed(quickRenderCheck, 250);
        }

        // Fallback: if video is already playing but the device never sends VIDEO_RENDERING_START,
        // don't keep the spinner forever.
        mainHandler.postDelayed(() -> {
            if (mediaPlayer != player) return;
            if (loading != null && loading.getVisibility() == View.VISIBLE) {
                try {
                    if (player.isPlaying()) {
                        isBuffering = false;
                        showLoading(false);
                    }
                } catch (Throwable ignored) {
                }
            }
        }, 2500);

        // Fallback: if we don't get VIDEO_RENDERING_START, unmute after a delay.
        mainHandler.postDelayed(() -> {
            if (mediaPlayer == null) return;
            if (!firstVideoFrameRendered) {
                Log.w(TAG, "No VIDEO_RENDERING_START; unmuting via fallback delay");
                setMuted(false);
            }
        }, getAudioUnmuteFallbackDelayMs());
    }

    private void forceResyncSeek(MediaPlayer player) {
        if (player == null) return;
        if (mediaPlayer != player) return;

        try {
            setMuted(true);
            isBuffering = true;
            showLoading(true);
            final int pos = Math.max(0, player.getCurrentPosition());
            Log.w(TAG, "Resync: seekTo currentPosition=" + pos);

            final Runnable unmuteFallback = () -> {
                if (mediaPlayer != player) return;
                mainHandler.postDelayed(() -> {
                    setMuted(false);
                    isBuffering = false;
                    if (firstVideoFrameRendered) showLoading(false);
                }, 120);
            };

            player.setOnSeekCompleteListener(mp -> {
                // Remove listener to avoid repeated callbacks.
                try {
                    mp.setOnSeekCompleteListener(null);
                } catch (Throwable ignored) {
                }
                unmuteFallback.run();
            });

            player.seekTo(pos);
            // If seek complete never arrives, unmute anyway.
            mainHandler.postDelayed(unmuteFallback, 700);
        } catch (Throwable t) {
            Log.w(TAG, "Resync seek failed", t);
            mainHandler.postDelayed(() -> setMuted(false), 200);
        }
    }

    private long getAudioUnmuteFallbackDelayMs() {
        // Keep this reasonably low; too high makes audio feel "late".
        if (DeviceQuirks.isZteB760H()) return 800;
        if (Build.VERSION.SDK_INT <= 19) return 600;
        return 400;
    }

    private long getAudioPostBufferDelayMs() {
        // Unmute quickly after buffering; extra delay tends to create noticeable lag.
        DeviceQuirks.isZteB760H();
        return 0;
    }

    private long getAudioPostVideoRenderDelayMs() {
        // Small delay can help if audio still slightly leads, but keep it modest.
        if (DeviceQuirks.isZteB760H()) return 120;
        if (Build.VERSION.SDK_INT <= 19) return 80;
        return 50;
    }

    private void restartPlayback() {
        SurfaceHolder holder = surfaceView != null ? surfaceView.getHolder() : null;
        if (holder == null) return;

        if (loading != null) loading.setVisibility(View.GONE);
        releasePlayer();
        mainHandler.postDelayed(() -> startPlayback(holder), 400);
    }

    private int selectedAudioTrackOrder = 0;

    private void applyNativeVideoDisplay() {
        if (videoContainer == null || surfaceView == null) return;
        if (currentVideoWidth <= 0 || currentVideoHeight <= 0) return;
        videoContainer.post(() -> {
            if (isFinishing() || videoContainer == null || surfaceView == null) return;
            VideoDisplayHelper.applySurfaceLayout(
                    videoContainer,
                    surfaceView,
                    NativePlayerActivity.this,
                    currentVideoWidth,
                    currentVideoHeight,
                    1,
                    1);
        });
    }

    private void toggleNativeAudioTrack() {
        MediaPlayer mp = mediaPlayer;
        if (mp == null || !prepared) return;
        try {
            MediaPlayer.TrackInfo[] infos = mp.getTrackInfo();
            if (infos != null && infos.length > 0) {
                java.util.List<Integer> audioIndices = new java.util.ArrayList<>();
                java.util.List<String> audioLabels = new java.util.ArrayList<>();
                for (int i = 0; i < infos.length; i++) {
                    MediaPlayer.TrackInfo ti = infos[i];
                    if (ti != null && ti.getTrackType() == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                        audioIndices.add(i);
                        String lang = ti.getLanguage();
                        if (lang != null && !lang.trim().isEmpty() && !"und".equalsIgnoreCase(lang.trim())) {
                            audioLabels.add("Track " + audioIndices.size() + " (" + lang.trim().toUpperCase(java.util.Locale.US) + ")");
                        } else {
                            audioLabels.add("Track " + audioIndices.size());
                        }
                    }
                }
                if (audioIndices.size() > 1) {
                    selectedAudioTrackOrder = (selectedAudioTrackOrder + 1) % audioIndices.size();
                    int targetIdx = audioIndices.get(selectedAudioTrackOrder);
                    mp.selectTrack(targetIdx);
                    Toast.makeText(this, "Audio Track: " + audioLabels.get(selectedAudioTrackOrder), Toast.LENGTH_SHORT).show();
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Discrete track switch unsupported, falling back to L/R balance", t);
        }

        int curMode = PlaybackPrefs.getAudioChannelMode(this);
        int newMode = PlaybackPrefs.nextAudioChannelMode(curMode);
        PlaybackPrefs.setAudioChannelMode(this, newMode);
        if (!audioMuted) {
            applyNativeAudioChannelBalance(mp);
        }
        Toast.makeText(this, PlaybackPrefs.getAudioChannelModeLabel(newMode), Toast.LENGTH_SHORT).show();
    }

    private void releasePlayer() {
        if (loadingHelper != null) loadingHelper.hideNow();
        abandonAudioFocus();
        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        prepared = false;
        started = false;
        selectedAudioTrackOrder = 0;
        bufferingDebounceActive = false;
        mainHandler.removeCallbacks(showBufferingIfStillBuffering);

        if (mp != null) {
            try {
                mp.reset();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void togglePlayPause() {
        if (mediaPlayer == null || !prepared) return;
        try {
            if (mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
            } else {
                mediaPlayer.start();
                started = true;
            }
            updatePlayPauseUi();
        } catch (Throwable t) {
            Log.w(TAG, "togglePlayPause failed", t);
        }
    }

    private void updatePlayPauseUi() {
        if (playPause == null || mediaPlayer == null || !prepared) return;
        try {
            boolean playing = mediaPlayer.isPlaying();
            playPause.setImageResource(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (channelOverlay != null && channelOverlay.handleKeyEvent(event)) return true;

        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int keyCode = event.getKeyCode();
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (channelOverlay != null) {
                    channelOverlay.zapNextChannel();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (channelOverlay != null) {
                    channelOverlay.zapPrevChannel();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_SPACE) {
                togglePlayPause();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (channelOverlay != null && channelOverlay.isVisible()) {
            channelOverlay.hide();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        stopIdleTimer();
        mainHandler.removeCallbacks(accessTick);
        if (mediaPlayer != null && prepared) {
            try {
                if (mediaPlayer.isPlaying()) {
                    pausedByLifecycle = true;
                    mediaPlayer.pause();
                }
            } catch (Throwable ignored) {}
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        mainHandler.removeCallbacks(accessTick);
        Call prevCall = activeZapCall;
        if (prevCall != null) {
            try { prevCall.cancel(); } catch (Exception ignored) {}
            activeZapCall = null;
        }
        if (!isChangingConfigurations()) {
            PresenceReporter.stopPlayback(getApplicationContext(), this);
        }
        releasePlayer();
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (idleDialog != null && idleDialog.isShowing()) {
            dismissIdleConfirmationDialog();
        }
        resetIdleTimer();
    }

    @Override
    protected void onDestroy() {
        if (channelOverlay != null) {
            channelOverlay.destroy();
            channelOverlay = null;
        }
        super.onDestroy();
        PresenceReporter.stopPlayback(getApplicationContext(), this);
        mainHandler.removeCallbacks(accessTick);
        mainHandler.removeCallbacks(watchdog);
        releasePlayer();
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }
}
