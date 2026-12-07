package com.mqltv;

import android.content.Intent;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;

import java.text.SimpleDateFormat;
import java.util.Locale;

/**
 * Full-screen screen shown when subscription is expired.
 * Automatically polls backend every 10 seconds while open; once Admin activates/renews
 * the subscription, automatically plays the channel the user selected (or returns to grid
 * if no channel was pending).
 */
public class ExpiredActivity extends FragmentActivity {

    private static final long STATUS_POLL_INTERVAL_MS = 10_000L;

    private final Handler clockHandler = new Handler(Looper.getMainLooper());
    private TextView clockView;
    private MediaPlayer mediaPlayer;
    private boolean statusCheckInFlight = false;
    private boolean isAutoLaunchingChannel = false;

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            if (clockView != null) {
                String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(TimeSync.getDate());
                clockView.setText(time);
            }
            clockHandler.postDelayed(this, 1000);
        }
    };

    private final Runnable statusPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isAutoLaunchingChannel || !AuthPrefs.isLoggedIn(ExpiredActivity.this)) return;
            checkRenewalNow();
            clockHandler.postDelayed(this, STATUS_POLL_INTERVAL_MS);
        }
    };

    private void checkRenewalNow() {
        if (statusCheckInFlight || isAutoLaunchingChannel || isFinishing()) return;
        if (!AuthPrefs.isLoggedIn(this)) return;
        statusCheckInFlight = true;
        android.util.Log.d("ExpiredActivity", "Checking subscription renewal status...");
        AccountStatusRefresher.refresh(this, () -> {
            statusCheckInFlight = false;
            if (isFinishing() || isAutoLaunchingChannel) return;
            if (!AuthPrefs.isLoggedIn(ExpiredActivity.this)) {
                finish();
                return;
            }
            boolean expired = SubscriptionGuard.isExpired(ExpiredActivity.this);
            android.util.Log.d("ExpiredActivity", "Status check done. still expired=" + expired);
            if (!expired) {
                isAutoLaunchingChannel = true;
                clockHandler.removeCallbacks(statusPollRunnable);
                stopBacksound();

                final android.content.Context appCtx = getApplicationContext();
                PlaylistRepository.forceRefreshAsync(appCtx, null);

                Channel resumeChannel = SubscriptionGuard.consumePendingChannel(getIntent());
                if (resumeChannel != null && resumeChannel.getId() > 0) {
                    android.util.Log.d("ExpiredActivity", "Subscription renewed! Auto-playing channel id=" + resumeChannel.getId());
                    RecentChannelsStore.record(ExpiredActivity.this, resumeChannel);
                    PlayerIntents.launchPlayer(
                            ExpiredActivity.this,
                            resumeChannel,
                            this::finish,
                            this::finish
                    );
                } else {
                    android.util.Log.d("ExpiredActivity", "Subscription renewed! No pending channel, closing ExpiredActivity.");
                    finish();
                }
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();

        if (!isAutoLaunchingChannel) {
            clockHandler.removeCallbacks(statusPollRunnable);
            clockHandler.post(statusPollRunnable);
            startBacksound();
        }

        clockHandler.removeCallbacks(clockTick);
        clockHandler.post(clockTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        clockHandler.removeCallbacks(clockTick);
        clockHandler.removeCallbacks(statusPollRunnable);
        stopBacksound();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        clockHandler.removeCallbacksAndMessages(null);
        releaseBacksound();
    }

    private void startBacksound() {
        if (mediaPlayer != null) {
            if (!mediaPlayer.isPlaying()) mediaPlayer.start();
            return;
        }
        int resId = getResources().getIdentifier("expired_bg", "raw", getPackageName());
        if (resId == 0) return;
        try {
            mediaPlayer = MediaPlayer.create(this, resId);
            if (mediaPlayer != null) {
                mediaPlayer.setLooping(true);
                mediaPlayer.setVolume(0.6f, 0.6f);
                mediaPlayer.start();
            }
        } catch (Exception ignored) {
        }
    }

    private void stopBacksound() {
        try {
            if (mediaPlayer != null && mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
            }
        } catch (Exception ignored) {}
    }

    private void releaseBacksound() {
        try {
            if (mediaPlayer != null) {
                mediaPlayer.stop();
                mediaPlayer.release();
                mediaPlayer = null;
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_expired);

        if (!AuthPrefs.isLoggedIn(this)) {
            Intent i = new Intent(this, LoginActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(i);
            finish();
            return;
        }

        clockView = findViewById(R.id.expired_clock);

        TextView marquee = findViewById(R.id.expired_marquee);
        if (marquee != null) {
            marquee.setSelected(true);
        }

        ImageView img = findViewById(R.id.expired_image);
        View content = findViewById(R.id.expired_content);

        int resId = getResources().getIdentifier("subscription_expired", "drawable", getPackageName());
        if (resId != 0 && img != null) {
            img.setImageResource(resId);
            img.setVisibility(View.VISIBLE);
            if (content != null) content.setVisibility(View.GONE);
        } else {
            if (img != null) img.setVisibility(View.GONE);
            if (content != null) content.setVisibility(View.VISIBLE);
        }

        Button btn = findViewById(R.id.expired_btn_refresh);
        if (btn != null) {
            btn.setOnClickListener(v -> {
                SubscriptionGuard.clearPendingChannel();
                AccountStatusRefresher.refresh(getApplicationContext(), null);
                finish();
            });
            btn.requestFocus();
        }
    }

    @Override
    public void onBackPressed() {
        SubscriptionGuard.clearPendingChannel();
        AccountStatusRefresher.refresh(getApplicationContext(), null);
        finish();
    }
}
