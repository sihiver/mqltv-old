package com.mqltv;

import android.app.Activity;
import android.content.Intent;

import java.util.List;

/**
 * Enforces playback access while a player activity is running.
 */
public final class PlaybackAccessEnforcer {
    private PlaybackAccessEnforcer() {}

    public static Channel extractChannelFromPlayer(Activity activity) {
        if (activity == null || activity.getIntent() == null) return null;
        Intent intent = activity.getIntent();
        int channelId = intent.getIntExtra(Constants.EXTRA_CHANNEL_ID, 0);
        if (channelId <= 0) return null;

        try {
            List<Channel> cached = PlaylistRepository.getCachedInstant(activity.getApplicationContext());
            for (Channel ch : cached) {
                if (ch != null && ch.getId() == channelId) {
                    return ch;
                }
            }
        } catch (Throwable ignored) {
        }

        String title = intent.getStringExtra(Constants.EXTRA_TITLE);
        String logo = intent.getStringExtra(Constants.EXTRA_LOGO);
        String group = (activity instanceof RadioPlayerActivity) ? "Radio" : "";
        return new Channel(
                channelId,
                title != null ? title : "",
                group,
                logo != null ? logo : "",
                true,
                0
        );
    }

    /**
     * Ensures user is logged in and not expired.
     * If not allowed, starts the appropriate screen and finishes the activity.
     */
    public static boolean ensureAccessOrFinish(Activity activity, String afterLoginDest) {
        if (activity == null) return true;

        if (!AuthPrefs.isLoggedIn(activity)) {
            LoginGuard.ensureLoggedIn(activity, afterLoginDest);
            try {
                activity.finish();
            } catch (Throwable ignored) {
            }
            return false;
        }

        Channel currentChannel = extractChannelFromPlayer(activity);
        if (!SubscriptionGuard.ensureNotExpired(activity, currentChannel)) {
            try {
                activity.finish();
            } catch (Throwable ignored) {
            }
            return false;
        }

        return true;
    }

    /**
     * Refreshes status from backend (best-effort) then enforces access.
     * Always calls {@code onDone} on the main thread.
     */
    public static void refreshThenEnforce(Activity activity, String afterLoginDest, Runnable onDone) {
        if (activity == null) {
            if (onDone != null) onDone.run();
            return;
        }

        if (!ensureAccessOrFinish(activity, afterLoginDest)) {
            if (onDone != null) onDone.run();
            return;
        }

        AccountStatusRefresher.refresh(activity, () -> {
            ensureAccessOrFinish(activity, afterLoginDest);
            if (onDone != null) onDone.run();
        });
    }
}
