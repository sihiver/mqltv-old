package com.mqltv;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Centralized resolver for {@code GET /api/channels/{id}/stream} used across
 * {@link PlayerIntents}, {@link PlayerActivity}, {@link VlcPlayerActivity},
 * {@link NativePlayerActivity}, and {@link RadioPlayerActivity}.
 */
public final class ChannelStreamResolver {

    private ChannelStreamResolver() {}

    public static final class Result {
        public final boolean success;
        @NonNull public final String streamUrl;
        @Nullable public final ChannelPlaybackMeta meta;
        public final int httpCode;
        @NonNull public final String errorMessage;
        public final boolean subscriptionExpired;
        public final boolean canceled;

        private Result(boolean success,
                       @NonNull String streamUrl,
                       @Nullable ChannelPlaybackMeta meta,
                       int httpCode,
                       @NonNull String errorMessage,
                       boolean subscriptionExpired,
                       boolean canceled) {
            this.success = success;
            this.streamUrl = streamUrl;
            this.meta = meta;
            this.httpCode = httpCode;
            this.errorMessage = errorMessage;
            this.subscriptionExpired = subscriptionExpired;
            this.canceled = canceled;
        }

        @NonNull
        static Result ok(@NonNull String streamUrl, @Nullable ChannelPlaybackMeta meta) {
            return new Result(true, streamUrl, meta, 200, "", false, false);
        }

        @NonNull
        static Result error(int httpCode, @NonNull String errorMessage, boolean subscriptionExpired) {
            return new Result(false, "", null, httpCode, errorMessage, subscriptionExpired, false);
        }

        @NonNull
        static Result canceled() {
            return new Result(false, "", null, 0, "", false, true);
        }
    }

    @NonNull
    public static Call newStreamCall(@NonNull Context context, int channelId) {
        Context appCtx = context.getApplicationContext();
        String baseUrl = AuthPrefs.getBaseUrl(appCtx);
        String token = AuthPrefs.getAccessToken(appCtx);
        String url = baseUrl + "/api/channels/" + channelId + "/stream";
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", "MQLTV/1.0")
                .header("Authorization", "Bearer " + token)
                .build();
        return NetworkClient.getClient().newCall(req);
    }

    @NonNull
    public static Result executeStreamCall(int channelId, @NonNull Call call) {
        try (Response resp = call.execute()) {
            ResponseBody body = resp.body();
            if (!resp.isSuccessful()) {
                int code = resp.code();
                String errorMsg = "Gagal memuat stream (HTTP " + code + ")";
                if (body != null) {
                    try {
                        JSONObject errObj = new JSONObject(body.string());
                        String parsedErr = errObj.optString("error", "").trim();
                        if (!parsedErr.isEmpty()) {
                            errorMsg = parsedErr;
                        }
                    } catch (Exception ignored) {
                    }
                }
                boolean subExpired = (code == 401 || code == 403)
                        && errorMsg.toLowerCase(java.util.Locale.US).contains("subscription tidak aktif");
                return Result.error(code, errorMsg, subExpired);
            }

            if (body == null) {
                return Result.error(resp.code(), "Stream tidak tersedia", false);
            }

            JSONObject json = new JSONObject(body.string());
            String streamUrl = ChannelPlaybackMeta.optCleanString(json, "streamUrl", "stream_url", "url");
            if (streamUrl.isEmpty()) {
                return Result.error(resp.code(), "Stream tidak tersedia", false);
            }

            ChannelPlaybackMeta meta = ChannelPlaybackMeta.fromApiStreamResponse(json);
            StreamInfoCache.put(channelId, streamUrl, meta);
            return Result.ok(streamUrl, meta);
        } catch (Exception e) {
            if (call.isCanceled()) {
                return Result.canceled();
            }
            String msg = e.getMessage();
            return Result.error(0, "Error: " + (msg != null ? msg : e.getClass().getSimpleName()), false);
        }
    }
}

