package com.mqltv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Single-source-of-truth playlist repository with:
 * 1. In-memory cache (3-minute TTL) scoped to active account + server URL
 * 2. In-flight HTTP request coalescing (prevents duplicate concurrent downloads)
 * 3. Atomic disk persistence ({@code channels_cache.json.tmp} -> {@code channels_cache.json})
 * 4. Stale-While-Revalidate (SWR) instant cache access + background revalidation
 * 5. UI change listeners + manual force-refresh (also clears {@link StreamInfoCache})
 */
public final class PlaylistRepository {
    private static final String TAG = "PlaylistRepo";
    private static final String CACHE_FILE = "channels_cache.json";
    private static final String CACHE_TMP_FILE = "channels_cache.json.tmp";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** In-memory freshness window before background revalidation is triggered. */
    public static final long MEMORY_TTL_MS = 3L * 60L * 1000L; // 3 minutes

    public interface Listener {
        void onPlaylistUpdated(@NonNull List<Channel> channels);
    }

    public interface RefreshCallback {
        void onComplete(boolean success, @NonNull List<Channel> channels, @Nullable String errorMessage);
    }

    private static final Object DISK_LOCK = new Object();
    private static final Object IN_FLIGHT_LOCK = new Object();
    private static final ExecutorService BG_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    @Nullable private static volatile List<Channel> sMemoryChannels = null;
    private static volatile long sLastNetworkFetchMs = 0L;
    @NonNull private static volatile String sCachedScope = "";
    private static volatile int sContentSignature = 0;
    private static boolean sFetchInFlight = false;
    @Nullable private static volatile FetchOutcome sLastOutcome = null;

    private static final class FetchOutcome {
        final boolean networkSuccess;
        @NonNull final List<Channel> channels;
        @Nullable final String errorMessage;

        FetchOutcome(boolean networkSuccess, @NonNull List<Channel> channels, @Nullable String errorMessage) {
            this.networkSuccess = networkSuccess;
            this.channels = channels;
            this.errorMessage = errorMessage;
        }
    }

    public static void addListener(@Nullable Listener listener) {
        if (listener != null && !LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
    }

    public static void removeListener(@Nullable Listener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    private static void notifyListeners(@NonNull List<Channel> snapshot) {
        if (LISTENERS.isEmpty()) return;
        final List<Channel> immutable = Collections.unmodifiableList(new ArrayList<>(snapshot));
        MAIN_HANDLER.post(() -> {
            for (Listener l : LISTENERS) {
                try {
                    l.onPlaylistUpdated(immutable);
                } catch (Throwable t) {
                    Log.w(TAG, "Listener error", t);
                }
            }
        });
    }

    @NonNull
    private static String currentScope(@Nullable Context context) {
        if (context == null || !AuthPrefs.isLoggedIn(context)) return "";
        String base = AuthPrefs.getBaseUrl(context);
        String user = AuthPrefs.getUsername(context);
        return (base != null ? base.trim().toLowerCase(Locale.US) : "")
                + "|" + (user != null ? user.trim().toLowerCase(Locale.US) : "");
    }

    public static boolean isFresh(@Nullable Context context) {
        if (context == null || !AuthPrefs.isLoggedIn(context)) return false;
        String scope = currentScope(context);
        if (scope.isEmpty() || !scope.equals(sCachedScope)) return false;
        List<Channel> mem = sMemoryChannels;
        if (mem == null) return false;
        long last = sLastNetworkFetchMs;
        return last > 0L && (SystemClock.elapsedRealtime() - last) < MEMORY_TTL_MS;
    }

    /**
     * Returns in-memory channels immediately (0ms), or loads disk cache (<20ms) without hitting
     * the network. Ideal for instant Stale-While-Revalidate UI rendering.
     */
    @NonNull
    public static List<Channel> getCachedInstant(@Nullable Context context) {
        if (context == null || !AuthPrefs.isLoggedIn(context)) {
            return Collections.emptyList();
        }
        Context appCtx = context.getApplicationContext();
        String scope = currentScope(appCtx);
        List<Channel> mem = sMemoryChannels;
        if (mem != null && scope.equals(sCachedScope)) {
            return mem;
        }
        List<Channel> disk = loadCacheStatic(appCtx);
        if (!disk.isEmpty()) {
            sMemoryChannels = Collections.unmodifiableList(new ArrayList<>(disk));
            sCachedScope = scope;
            sContentSignature = computeSignature(disk);
            // Leave sLastNetworkFetchMs = 0L so background revalidation still runs.
            sLastNetworkFetchMs = 0L;
        }
        return disk;
    }

    /**
     * Pre-warms memory/network cache asynchronously (e.g. during SplashActivity or after Login).
     */
    public static void warmUpAsync(@Nullable Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        if (!AuthPrefs.isLoggedIn(appCtx)) return;
        BG_EXECUTOR.execute(() -> {
            getCachedInstant(appCtx);
            if (!isFresh(appCtx)) {
                fetchCoalesced(appCtx, false, false);
            }
        });
    }

    /**
     * Triggers a non-blocking background revalidation if the cache TTL has expired.
     * Registered {@link Listener}s are notified on the main thread if channel data changed.
     */
    public static void revalidateIfStaleAsync(@Nullable Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        if (!AuthPrefs.isLoggedIn(appCtx) || isFresh(appCtx)) return;
        BG_EXECUTOR.execute(() -> {
            if (!isFresh(appCtx)) {
                fetchCoalesced(appCtx, false, false);
            }
        });
    }

    /**
     * Forces an immediate network reload, clears {@link StreamInfoCache} so new stream URLs / DRM
     * keys take effect immediately, syncs {@link RecentChannelsStore}, and invokes callback on UI thread.
     */
    public static void forceRefreshAsync(@Nullable Context context, @Nullable RefreshCallback callback) {
        if (context == null) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, Collections.emptyList(), "Context tidak tersedia"));
            }
            return;
        }
        final Context appCtx = context.getApplicationContext();
        if (!AuthPrefs.isLoggedIn(appCtx)) {
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(false, Collections.emptyList(), "Belum login"));
            }
            return;
        }
        StreamInfoCache.clear();
        BG_EXECUTOR.execute(() -> {
            FetchOutcome outcome = fetchCoalesced(appCtx, true, true);
            if (callback != null) {
                MAIN_HANDLER.post(() -> callback.onComplete(
                        outcome.networkSuccess, outcome.channels, outcome.errorMessage));
            }
        });
    }

    /**
     * Clears in-memory playlist cache, {@link StreamInfoCache}, and optionally local disk cache.
     */
    public static void invalidateAll(@Nullable Context context, boolean deleteDiskFile) {
        sMemoryChannels = null;
        sLastNetworkFetchMs = 0L;
        sCachedScope = "";
        sContentSignature = 0;
        StreamInfoCache.clear();
        if (deleteDiskFile && context != null) {
            deleteDiskCacheFile(context.getApplicationContext());
        }
    }

    public static long getDiskCacheSizeBytes(@Nullable Context context) {
        if (context == null) return 0L;
        synchronized (DISK_LOCK) {
            File f = new File(context.getApplicationContext().getFilesDir(), CACHE_FILE);
            return (f.exists() && f.isFile()) ? f.length() : 0L;
        }
    }

    private static void deleteDiskCacheFile(@NonNull Context appCtx) {
        synchronized (DISK_LOCK) {
            try {
                File f = new File(appCtx.getFilesDir(), CACHE_FILE);
                if (f.exists()) f.delete();
                File tmp = new File(appCtx.getFilesDir(), CACHE_TMP_FILE);
                if (tmp.exists()) tmp.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    public List<Channel> loadForUser(Context context) {
        if (context == null || !AuthPrefs.isLoggedIn(context)) {
            return Collections.emptyList();
        }
        Context appCtx = context.getApplicationContext();
        if (isFresh(appCtx)) {
            List<Channel> mem = sMemoryChannels;
            if (mem != null) return mem;
        }
        return fetchCoalesced(appCtx, false, false).channels;
    }

    public List<Channel> loadDefault(Context context) {
        return loadForUser(context);
    }

    @NonNull
    private static FetchOutcome fetchCoalesced(@NonNull Context appCtx,
                                               boolean bypassFreshCheck,
                                               boolean alwaysNotifyListeners) {
        synchronized (IN_FLIGHT_LOCK) {
            if (!bypassFreshCheck && isFresh(appCtx)) {
                List<Channel> mem = sMemoryChannels;
                if (mem != null) {
                    return new FetchOutcome(true, mem, null);
                }
            }
            if (sFetchInFlight) {
                while (sFetchInFlight) {
                    try {
                        IN_FLIGHT_LOCK.wait(20_000L);
                        break;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (!bypassFreshCheck && sLastOutcome != null) {
                    return sLastOutcome;
                }
            }
            sFetchInFlight = true;
        }

        FetchOutcome outcome;
        try {
            outcome = executeNetworkFetchWithRetry(appCtx, 0, alwaysNotifyListeners);
        } finally {
            synchronized (IN_FLIGHT_LOCK) {
                sLastOutcome = outcomeRefSafe(appCtx);
                sFetchInFlight = false;
                IN_FLIGHT_LOCK.notifyAll();
            }
        }
        synchronized (IN_FLIGHT_LOCK) {
            sLastOutcome = outcome;
        }
        return outcome;
    }

    @NonNull
    private static FetchOutcome outcomeRefSafe(@NonNull Context appCtx) {
        List<Channel> mem = sMemoryChannels;
        if (mem != null) return new FetchOutcome(true, mem, null);
        return new FetchOutcome(false, loadCacheStatic(appCtx), "Gagal memuat saluran");
    }

    @NonNull
    private static FetchOutcome executeNetworkFetchWithRetry(@NonNull Context appCtx,
                                                             int attempt,
                                                             boolean alwaysNotifyListeners) {
        if (!AuthPrefs.isLoggedIn(appCtx)) {
            return new FetchOutcome(false, Collections.emptyList(), "Sesi berakhir");
        }
        String baseUrl = AuthPrefs.getBaseUrl(appCtx);
        if (baseUrl == null || baseUrl.isEmpty()) {
            return new FetchOutcome(false, getFallbackCache(appCtx), "URL server kosong");
        }
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }

        String url = baseUrl + "/api/channels?limit=10000";
        String scope = currentScope(appCtx);

        try {
            Request request = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "MQLTV/1.0")
                    .header("Accept", "application/json")
                    .build();

            try (Response response = NetworkClient.getClient().newCall(request).execute()) {
                int code = response.code();
                ResponseBody body = response.body();
                if (!response.isSuccessful()) {
                    Log.e(TAG, "Failed to load channels: HTTP " + code + " (attempt " + (attempt + 1) + ")");
                    if ((code == 401 || code == 403) && attempt < 1) {
                        AccountStatusRefresher.refresh(appCtx, null);
                    }
                    if (attempt < 1 && (code >= 500 || code == 401 || code == 408 || code == 429)) {
                        sleepQuietly(1000L);
                        return executeNetworkFetchWithRetry(appCtx, attempt + 1, alwaysNotifyListeners);
                    }
                    return new FetchOutcome(false, getFallbackCache(appCtx),
                            "Gagal memuat daftar saluran (HTTP " + code + ")");
                }

                if (body == null) {
                    return new FetchOutcome(false, getFallbackCache(appCtx), "Respons server kosong");
                }

                String jsonStr = body.string();
                JSONObject json = new JSONObject(jsonStr);
                JSONArray data = json.optJSONArray("data");
                if (data == null) {
                    return new FetchOutcome(false, getFallbackCache(appCtx), "Format data saluran tidak valid");
                }

                // Valid HTTP 200 response from backend (even if data is empty because package has 0 channels)
                List<Channel> parsed = Collections.unmodifiableList(parseChannels(data));
                int newSig = computeSignature(parsed);
                boolean changed = (sMemoryChannels == null)
                        || !scope.equals(sCachedScope)
                        || (newSig != sContentSignature);

                sMemoryChannels = parsed;
                sCachedScope = scope;
                sContentSignature = newSig;
                sLastNetworkFetchMs = SystemClock.elapsedRealtime();

                if (parsed.isEmpty()) {
                    deleteDiskCacheFile(appCtx);
                } else {
                    saveCacheAtomic(appCtx, jsonStr);
                    RecentChannelsStore.pruneAgainstPlaylist(appCtx, parsed);
                }

                if (changed || alwaysNotifyListeners) {
                    notifyListeners(parsed);
                }
                return new FetchOutcome(true, parsed, null);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error fetching channels (attempt " + (attempt + 1) + ")", e);
            if (attempt < 1) {
                sleepQuietly(1000L);
                return executeNetworkFetchWithRetry(appCtx, attempt + 1, alwaysNotifyListeners);
            }
            return new FetchOutcome(false, getFallbackCache(appCtx), "Koneksi ke server gagal");
        }
    }

    @NonNull
    private static List<Channel> getFallbackCache(@NonNull Context appCtx) {
        String scope = currentScope(appCtx);
        List<Channel> mem = sMemoryChannels;
        if (mem != null && scope.equals(sCachedScope)) {
            return mem;
        }
        List<Channel> cached = loadCacheStatic(appCtx);
        if (!cached.isEmpty()) {
            sMemoryChannels = Collections.unmodifiableList(new ArrayList<>(cached));
            sCachedScope = scope;
            sContentSignature = computeSignature(cached);
        }
        return cached;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static int computeSignature(@NonNull List<Channel> channels) {
        int hash = channels.size();
        for (int i = 0; i < channels.size(); i++) {
            Channel c = channels.get(i);
            if (c == null) continue;
            hash = 31 * hash + c.getId();
            hash = 31 * hash + (c.getTitle() != null ? c.getTitle().hashCode() : 0);
            hash = 31 * hash + (c.getGroupTitle() != null ? c.getGroupTitle().hashCode() : 0);
            hash = 31 * hash + (c.getLogoUrl() != null ? c.getLogoUrl().hashCode() : 0);
        }
        return hash;
    }

    @NonNull
    private static List<Channel> parseChannels(@Nullable JSONArray data) {
        if (data == null) return Collections.emptyList();
        List<Channel> channels = new ArrayList<>(data.length());
        for (int i = 0; i < data.length(); i++) {
            JSONObject obj = data.optJSONObject(i);
            if (obj == null) continue;

            int id = obj.optInt("id", 0);
            String name = obj.optString("name", "Unknown");
            String category = obj.optString("category", "");
            String logoUrl = obj.optString("logo_url", "");
            boolean isLive = obj.optBoolean("is_live", false);
            int viewerCount = obj.optInt("viewer_count", 0);

            if (id > 0) {
                channels.add(new Channel(id, name, category, logoUrl, isLive, viewerCount));
            }
        }
        return channels;
    }

    private static void saveCacheAtomic(@Nullable Context context, @Nullable String jsonStr) {
        if (context == null || jsonStr == null || jsonStr.trim().isEmpty()) return;
        synchronized (DISK_LOCK) {
            File dir = context.getApplicationContext().getFilesDir();
            File target = new File(dir, CACHE_FILE);
            File tmp = new File(dir, CACHE_TMP_FILE);
            try {
                byte[] bytes = jsonStr.getBytes(UTF8);
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(bytes);
                    fos.flush();
                    try { fos.getFD().sync(); } catch (Throwable ignored) {}
                }
                if (!tmp.renameTo(target)) {
                    try (FileOutputStream fos = new FileOutputStream(target)) {
                        fos.write(bytes);
                        fos.flush();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
                Log.d(TAG, "Channels cached atomically (" + target.length() + " bytes)");
            } catch (Throwable e) {
                Log.w(TAG, "Failed to cache channels: " + e.getMessage());
            }
        }
    }

    @NonNull
    private static List<Channel> loadCacheStatic(@Nullable Context context) {
        if (context == null) return Collections.emptyList();
        synchronized (DISK_LOCK) {
            try {
                File file = new File(context.getApplicationContext().getFilesDir(), CACHE_FILE);
                if (!file.exists() || file.length() == 0) return Collections.emptyList();

                ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(file.length(), 1024 * 1024));
                byte[] chunk = new byte[8192];
                try (FileInputStream fis = new FileInputStream(file)) {
                    int n;
                    while ((n = fis.read(chunk)) > 0) {
                        bos.write(chunk, 0, n);
                    }
                }
                if (bos.size() == 0) return Collections.emptyList();

                String jsonStr = new String(bos.toByteArray(), UTF8);
                JSONObject json = new JSONObject(jsonStr);
                JSONArray data = json.optJSONArray("data");
                List<Channel> cached = parseChannels(data);
                if (!cached.isEmpty()) {
                    Log.i(TAG, "Loaded " + cached.size() + " channels from local disk cache");
                }
                return cached;
            } catch (Throwable e) {
                Log.w(TAG, "Failed to load cached channels: " + e.getMessage());
                return Collections.emptyList();
            }
        }
    }
}
