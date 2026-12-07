package com.mqltv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.source.MediaSource;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class RadioPlayerActivity extends Activity {

    private static final int MAX_RADIO_RETRIES = 3;
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor();

    private ExoPlayer player;
    private AudioVisualizerView visualizer;
    private TextView tvStatus;
    private TextView tvTitle;
    private ImageView imgLogo;
    private ImageView imgBg;

    private int channelId;
    private String url;
    private String title;
    private String logoUrl;
    private boolean pausedByLifecycle = false;
    private int retryCount = 0;
    @Nullable private volatile Call activeRefreshCall = null;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean accessCheckInFlight = false;
    private AlertDialog idleDialog;
    private CountDownTimer idleCountDownTimer;

    private final Runnable idleRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) return;
            showIdleConfirmationDialog();
        }
    };

    private final Runnable accessTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) return;
            if (accessCheckInFlight) {
                mainHandler.postDelayed(this, 3000);
                return;
            }
            accessCheckInFlight = true;
            PlaybackAccessEnforcer.refreshThenEnforce(RadioPlayerActivity.this, LoginActivity.DEST_LIVE_TV, () -> {
                accessCheckInFlight = false;
                if (!isFinishing()) mainHandler.postDelayed(accessTick, 30_000);
            });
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
        builder.setPositiveButton("Lanjut Dengar", (dialog, which) -> {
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
        mainHandler.removeCallbacks(idleRunnable);
        long timeoutMs = PlaybackPrefs.getIdleTimeoutMillis(this);
        if (timeoutMs > 0) {
            mainHandler.postDelayed(idleRunnable, timeoutMs);
        }
    }

    private void stopIdleTimer() {
        mainHandler.removeCallbacks(idleRunnable);
        dismissIdleConfirmationDialog();
    }
    private final Runnable retryRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || player == null) return;
            if (retryCount >= 2 && channelId > 0) {
                StreamInfoCache.invalidate(channelId);
                refreshRadioStreamAndPlay();
                return;
            }
            player.seekToDefaultPosition();
            player.prepare();
            player.play();
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        overridePendingTransition(0, 0);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_radio_player);

        visualizer = findViewById(R.id.visualizer);
        tvStatus = findViewById(R.id.tv_status);
        tvTitle = findViewById(R.id.tv_title);
        imgLogo = findViewById(R.id.img_logo);
        imgBg = findViewById(R.id.img_radio_bg);

        Intent intent = getIntent();
        channelId = intent.getIntExtra(Constants.EXTRA_CHANNEL_ID, 0);
        url = intent.getStringExtra(Constants.EXTRA_URL);
        title = intent.getStringExtra(Constants.EXTRA_TITLE);
        logoUrl = intent.getStringExtra(Constants.EXTRA_LOGO);

        if (title != null) tvTitle.setText(title);

        if (logoUrl != null && !logoUrl.isEmpty()) {
            loadImage(logoUrl);
        }
    }

    private void loadImage(String imageUrl) {
        IO_EXECUTOR.execute(() -> {
            try {
                Request req = new Request.Builder()
                        .url(imageUrl)
                        .header("User-Agent", "MQLTV/1.0")
                        .build();
                try (Response resp = NetworkClient.getStreamClient().newCall(req).execute()) {
                    ResponseBody body = resp.body();
                    if (!resp.isSuccessful() || body == null) return;
                    final Bitmap bitmap = BitmapFactory.decodeStream(body.byteStream());
                    if (bitmap != null) {
                        runOnUiThread(() -> {
                            if (!isFinishing() && imgLogo != null) {
                                imgLogo.setImageBitmap(bitmap);
                            }
                        });
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    @OptIn(markerClass = UnstableApi.class)
    private void initializePlayer() {
        if (player != null) return;
        if (url == null || url.isEmpty()) {
            Toast.makeText(this, "URL Audio tidak valid", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        retryCount = 0;
        ChannelPlaybackMeta meta = ChannelPlaybackMeta.fromIntent(getIntent());

        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(this) {
            @Override
            @Nullable
            protected AudioSink buildAudioSink(
                    android.content.Context context,
                    boolean enableFloatOutput,
                    boolean enableAudioTrackPlaybackParams) {
                AudioSink baseSink = new DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .build();
                return new DiscontinuityIgnoringAudioSink(baseSink);
            }
        };
        renderersFactory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER);

        player = new ExoPlayer.Builder(this)
                .setRenderersFactory(renderersFactory)
                .build();
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);
        player.setHandleAudioBecomingNoisy(true);

        MediaSource mediaSource = VisionPlusPlayback.buildMedia3Source(this, Uri.parse(url), meta);
        player.setMediaSource(mediaSource);
        player.prepare();
        player.setPlayWhenReady(true);

        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                switch (playbackState) {
                    case Player.STATE_BUFFERING:
                        tvStatus.setText("Memuat...");
                        visualizer.setPlaying(false);
                        break;
                    case Player.STATE_READY:
                        retryCount = 0;
                        mainHandler.removeCallbacks(retryRunnable);
                        if (player != null && player.getPlayWhenReady()) {
                            tvStatus.setText("Sedang Memutar");
                            visualizer.setPlaying(true);
                        } else {
                            tvStatus.setText("Dijeda");
                            visualizer.setPlaying(false);
                        }
                        break;
                    case Player.STATE_ENDED:
                        tvStatus.setText("Selesai");
                        visualizer.setPlaying(false);
                        break;
                    case Player.STATE_IDLE:
                        tvStatus.setText("Siap");
                        visualizer.setPlaying(false);
                        break;
                }
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                visualizer.setPlaying(isPlaying);
                if (isPlaying) {
                    tvStatus.setText("Sedang Memutar");
                } else if (player != null && player.getPlaybackState() != Player.STATE_BUFFERING) {
                    tvStatus.setText("Dijeda");
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && player != null) {
                    player.seekToDefaultPosition();
                    player.prepare();
                    player.play();
                    return;
                }
                if (retryCount < MAX_RADIO_RETRIES) {
                    retryCount++;
                    long delayMs = retryCount == 1 ? 1_500L : (retryCount == 2 ? 3_000L : 5_000L);
                    tvStatus.setText("Menghubungkan ulang (" + retryCount + "/" + MAX_RADIO_RETRIES + ")...");
                    visualizer.setPlaying(false);
                    mainHandler.removeCallbacks(retryRunnable);
                    mainHandler.postDelayed(retryRunnable, delayMs);
                    return;
                }
                tvStatus.setText("Gagal memutar: " + error.getErrorCodeName());
                visualizer.setPlaying(false);
            }
        });
    }

    @OptIn(markerClass = UnstableApi.class)
    private void refreshRadioStreamAndPlay() {
        Call prev = activeRefreshCall;
        if (prev != null) {
            try { prev.cancel(); } catch (Exception ignored) {}
        }
        IO_EXECUTOR.execute(() -> {
            Call call = ChannelStreamResolver.newStreamCall(RadioPlayerActivity.this, channelId);
            activeRefreshCall = call;
            ChannelStreamResolver.Result result = ChannelStreamResolver.executeStreamCall(channelId, call);
            if (result.canceled) return;
            runOnUiThread(() -> {
                if (isFinishing() || player == null) return;
                if (!result.success) {
                    if (result.subscriptionExpired) {
                        Channel current = PlaybackAccessEnforcer.extractChannelFromPlayer(RadioPlayerActivity.this);
                        SubscriptionGuard.showExpired(RadioPlayerActivity.this, current);
                        finish();
                    } else {
                        tvStatus.setText(result.errorMessage);
                    }
                    return;
                }
                url = result.streamUrl;
                getIntent().putExtra(Constants.EXTRA_URL, result.streamUrl);
                ChannelPlaybackMeta.putOrClearInIntent(getIntent(), result.meta);
                PresenceReporter.startPlayback(getApplicationContext(), RadioPlayerActivity.this, title, url);
                MediaSource mediaSource = VisionPlusPlayback.buildMedia3Source(
                        RadioPlayerActivity.this, Uri.parse(url), result.meta);
                player.setMediaSource(mediaSource);
                player.prepare();
                player.play();
            });
        });
    }

    private void releasePlayer() {
        mainHandler.removeCallbacks(retryRunnable);
        Call prev = activeRefreshCall;
        if (prev != null) {
            try { prev.cancel(); } catch (Exception ignored) {}
            activeRefreshCall = null;
        }
        if (player != null) {
            try {
                player.stop();
                player.clearMediaItems();
                player.release();
            } catch (Throwable ignored) {
            }
            player = null;
        }
        if (visualizer != null) {
            visualizer.setPlaying(false);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (player != null) {
                if (player.isPlaying()) {
                    player.pause();
                } else {
                    player.play();
                }
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!PlaybackAccessEnforcer.ensureAccessOrFinish(this, LoginActivity.DEST_LIVE_TV)) return;
        PresenceReporter.startPlayback(getApplicationContext(), RadioPlayerActivity.this, title, url);
        initializePlayer();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resetIdleTimer();
        if (!PlaybackAccessEnforcer.ensureAccessOrFinish(this, LoginActivity.DEST_LIVE_TV)) return;
        mainHandler.removeCallbacks(accessTick);
        mainHandler.post(accessTick);
        if (pausedByLifecycle && player != null) {
            pausedByLifecycle = false;
            if (player.isCurrentMediaItemLive()) {
                player.seekToDefaultPosition();
            }
            player.play();
        }
    }

    @Override
    protected void onPause() {
        stopIdleTimer();
        mainHandler.removeCallbacks(accessTick);
        if (player != null && player.getPlayWhenReady()) {
            pausedByLifecycle = true;
            player.pause();
        }
        super.onPause();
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
    protected void onStop() {
        super.onStop();
        mainHandler.removeCallbacks(accessTick);
        if (!isChangingConfigurations()) {
            PresenceReporter.stopPlayback(getApplicationContext(), this);
        }
        releasePlayer();
    }

    @Override
    protected void onDestroy() {
        releasePlayer();
        super.onDestroy();
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }
}
