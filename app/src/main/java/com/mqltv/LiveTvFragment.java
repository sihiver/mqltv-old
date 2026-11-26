package com.mqltv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PorterDuff;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LiveTvFragment extends Fragment {

    private static final String CAT_ALL = "__ALL__";
    private static final int MAX_EMPTY_RETRIES = 3;

    /** SharedPreferences used to sync the active tab label to PlayerChannelOverlayController. */
    static final String PREFS_LIVETV_SYNC  = "mqltv_livetv_sync";
    static final String KEY_LAST_TAB_LABEL = "last_tab_label";
    private static final String ARG_IS_RADIO_MODE = "is_radio_mode";

    public static LiveTvFragment newInstance(boolean isRadioMode) {
        LiveTvFragment fragment = new LiveTvFragment();
        Bundle args = new Bundle();
        args.putBoolean(ARG_IS_RADIO_MODE, isRadioMode);
        fragment.setArguments(args);
        return fragment;
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView title;
    private TextView countText;
    private TextView time;
    private ImageView wallpaperBg;
    private View refreshBtn;
    private ImageView refreshIcon;
    private TextView refreshLabel;
    private View emptyContainer;
    private ProgressBar loadingSpinner;
    private TextView emptyText;

    private LiveTvCategoryAdapter categoryAdapter;
    private LiveTvChannelGridAdapter gridAdapter;
    private RecyclerView categoryList;
    private RecyclerView grid;

    private int selectedCategoryPosition = 0;
    private boolean categoryUnlocked = false;
    private boolean manualRefreshInFlight = false;
    private int emptyRetryCount = 0;
    private boolean initialFocusRequested = false;

    private final List<String> categoryKeys = new ArrayList<>();
    private final List<String> categoryLabels = new ArrayList<>();

    private volatile List<Channel> allChannels;
    private Context appContextRef;

    private final Runnable emptyRetryRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isAdded() || appContextRef == null) return;
            if (allChannels == null || allChannels.isEmpty()) {
                android.util.Log.w("LiveTvFragment", "Channel list empty, retry " + emptyRetryCount + "/" + MAX_EMPTY_RETRIES);
                loadInitialAndRevalidate(appContextRef, true);
            }
        }
    };

    private final PlaylistRepository.Listener playlistListener = updatedAll -> {
        if (!isAdded() || appContextRef == null) return;
        executor.execute(() -> applyPlaylistToUi(appContextRef, updatedAll, false));
    };

    private final Runnable timeTicker = new Runnable() {
        @Override
        public void run() {
            if (time != null) {
                try {
                    SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
                    time.setText(fmt.format(TimeSync.getDate()));
                } catch (Exception ignored) {
                }
            }
            mainHandler.postDelayed(this, 30_000);
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_live_tv, container, false);

        final Context appContext = v.getContext().getApplicationContext();
        this.appContextRef = appContext;
        this.initialFocusRequested = false;
        this.emptyRetryCount = 0;

        title = v.findViewById(R.id.live_tv_title);
        countText = v.findViewById(R.id.live_tv_count);
        time = v.findViewById(R.id.live_tv_time);
        wallpaperBg = v.findViewById(R.id.live_tv_wallpaper);
        refreshBtn = v.findViewById(R.id.live_tv_refresh);
        refreshIcon = v.findViewById(R.id.live_tv_refresh_icon);
        refreshLabel = v.findViewById(R.id.live_tv_refresh_label);
        emptyContainer = v.findViewById(R.id.live_tv_empty_container);
        loadingSpinner = v.findViewById(R.id.live_tv_loading);
        emptyText = v.findViewById(R.id.live_tv_empty_text);

        if (wallpaperBg != null) {
            Bitmap cached = LauncherWallpaper.getCachedBitmap();
            if (cached != null) {
                try {
                    wallpaperBg.setImageBitmap(cached);
                } catch (Exception ignored) {
                }
            } else {
                executor.execute(() -> {
                    final Bitmap bmp = LauncherWallpaper.tryLoad(appContext);
                    if (bmp != null) {
                        mainHandler.post(() -> {
                            if (wallpaperBg != null) {
                                try {
                                    wallpaperBg.setImageBitmap(bmp);
                                } catch (Exception ignored) {
                                }
                            }
                        });
                    }
                });
            }
        }
        mainHandler.removeCallbacks(timeTicker);
        mainHandler.post(timeTicker);

        setupRefreshButton();

        categoryList = v.findViewById(R.id.live_tv_categories);
        categoryList.setLayoutManager(new LinearLayoutManager(v.getContext(), LinearLayoutManager.HORIZONTAL, false));
        categoryList.setHasFixedSize(false);
        categoryList.setItemViewCacheSize(12);
        // Block category focus by default; only open when explicitly navigated via DPAD_UP from grid row 1.
        categoryList.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        categoryAdapter = new LiveTvCategoryAdapter(position -> applyCategory(appContext, position));
        categoryList.setAdapter(categoryAdapter);

        // Key handling on each category tab item.
        categoryList.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                view.setOnKeyListener((cv, keyCode, event) -> {
                    if (event.getAction() != KeyEvent.ACTION_DOWN) return false;

                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        // Unlock and move focus up to the Header "Muat Ulang" pill button.
                        unlockAndFocusRefreshPill();
                        return true;
                    }

                    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        focusGridFirstItemAndLockHeader();
                        return true;
                    }

                    return false;
                });
            }
            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {
                view.setOnKeyListener(null);
            }
        });

        grid = v.findViewById(R.id.live_tv_grid);
        GridLayoutManager glm = new GridLayoutManager(v.getContext(), 6);
        grid.setLayoutManager(glm);
        grid.setHasFixedSize(false);
        grid.setItemViewCacheSize(24);
        grid.setClipToPadding(false);
        grid.addItemDecoration(new GridSpacingItemDecoration(dpToPx(v), dpToPx(v), dpToPx(v)));
        grid.setPreserveFocusAfterLayout(true);
        gridAdapter = new LiveTvChannelGridAdapter();
        grid.setAdapter(gridAdapter);

        grid.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                view.setOnKeyListener((v1, keyCode, event) -> {
                    if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        if (grid == null) return false;

                        RecyclerView.LayoutManager lm = grid.getLayoutManager();
                        int spanCount = 1;
                        if (lm instanceof GridLayoutManager) {
                            spanCount = Math.max(1, ((GridLayoutManager) lm).getSpanCount());
                        }

                        int pos = grid.getChildAdapterPosition(v1);
                        if (pos != RecyclerView.NO_POSITION && pos < spanCount) {
                            unlockAndFocusCategory();
                            return true;
                        }
                        return false;
                    }
                    return false;
                });
            }

            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {
                view.setOnKeyListener(null);
            }
        });

        PlaylistRepository.addListener(playlistListener);
        loadInitialAndRevalidate(appContext, false);

        return v;
    }

    private void setupRefreshButton() {
        if (refreshBtn == null) return;
        refreshBtn.setOnClickListener(v -> triggerManualRefresh());
        refreshBtn.setOnFocusChangeListener((v, hasFocus) -> {
            float s = hasFocus ? 1.06f : 1.0f;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                v.animate().scaleX(s).scaleY(s).translationZ(hasFocus ? 6f : 0f).setDuration(120).start();
            } else {
                v.animate().scaleX(s).scaleY(s).setDuration(120).start();
            }
            int fg = hasFocus ? 0xFF121212 : 0xEEFFFFFF;
            if (refreshIcon != null) {
                refreshIcon.setColorFilter(fg, PorterDuff.Mode.SRC_IN);
            }
            if (refreshLabel != null) {
                refreshLabel.setTextColor(fg);
            }
        });
        refreshBtn.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP
                    || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                    || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                lockRefreshPill();
                if (!categoryLabels.isEmpty()) {
                    categoryUnlocked = false;
                    unlockAndFocusCategory();
                } else {
                    focusGridFirstItemAndLockHeader();
                }
                return true;
            }
            return false;
        });
    }

    private void unlockAndFocusRefreshPill() {
        if (refreshBtn == null) return;
        refreshBtn.setFocusable(true);
        refreshBtn.setFocusableInTouchMode(true);
        refreshBtn.requestFocus();
    }

    private void lockRefreshPill() {
        if (refreshBtn == null) return;
        refreshBtn.setFocusable(false);
        refreshBtn.setFocusableInTouchMode(false);
    }

    private void focusGridFirstItemAndLockHeader() {
        lockRefreshPill();
        if (grid != null && grid.getLayoutManager() != null) {
            grid.getLayoutManager().scrollToPosition(0);
        }
        if (grid != null) {
            grid.post(() -> {
                if (grid == null) return;
                View first = grid.getChildAt(0);
                if (first != null) {
                    first.requestFocus();
                }
                lockCategoryFocus();
            });
        } else {
            lockCategoryFocus();
        }
    }

    public void triggerManualRefresh() {
        if (!isAdded() || appContextRef == null) return;
        if (manualRefreshInFlight) return;
        manualRefreshInFlight = true;
        emptyRetryCount = 0;
        mainHandler.removeCallbacks(emptyRetryRunnable);

        if (refreshLabel != null) {
            refreshLabel.setText("Memuat...");
        }
        if (refreshIcon != null) {
            refreshIcon.animate().rotationBy(360f).setDuration(650).start();
        }
        if (allChannels == null || allChannels.isEmpty()) {
            showEmptyOrLoading(true, "Memuat ulang daftar saluran...");
        } else {
            Toast.makeText(getContext(), "Memperbarui daftar saluran...", Toast.LENGTH_SHORT).show();
        }

        AccountStatusRefresher.refresh(appContextRef, null);
        PlaylistRepository.forceRefreshAsync(appContextRef, (success, channels, errorMessage) -> {
            manualRefreshInFlight = false;
            if (!isAdded()) return;
            if (refreshLabel != null) {
                refreshLabel.setText("Muat Ulang");
            }
            executor.execute(() -> applyPlaylistToUi(appContextRef, channels, false));
            if (success) {
                boolean isRadioMode = isRadioMode();
                int count = countMatchingChannels(channels, isRadioMode);
                Toast.makeText(getContext(),
                        "Daftar saluran diperbarui (" + count + " saluran)",
                        Toast.LENGTH_SHORT).show();
            } else {
                String msg = (errorMessage != null && !errorMessage.isEmpty())
                        ? errorMessage : "Gagal memperbarui daftar saluran";
                Toast.makeText(getContext(), msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        if (appContextRef != null) {
            PlaylistRepository.revalidateIfStaleAsync(appContextRef);
        }
    }

    private boolean isRadioMode() {
        return getArguments() != null && getArguments().getBoolean(ARG_IS_RADIO_MODE, false);
    }

    private static int countMatchingChannels(@Nullable List<Channel> source, boolean isRadioMode) {
        if (source == null) return 0;
        int n = 0;
        for (Channel c : source) {
            if (c == null) continue;
            String g = c.getGroupTitle();
            boolean isRadio = g != null && g.toLowerCase(Locale.US).contains("radio");
            if (isRadioMode == isRadio) n++;
        }
        return n;
    }

    private void loadInitialAndRevalidate(Context context, boolean forceNetworkIfEmpty) {
        executor.execute(() -> {
            // 1. Instant Stale-While-Revalidate: render RAM/disk cache immediately (<20ms)
            List<Channel> instant = PlaylistRepository.getCachedInstant(context);
            if (!instant.isEmpty() && !forceNetworkIfEmpty) {
                applyPlaylistToUi(context, instant, false);
                PlaylistRepository.revalidateIfStaleAsync(context);
                return;
            }

            mainHandler.post(() -> {
                if (allChannels == null || allChannels.isEmpty()) {
                    showEmptyOrLoading(true, "Memuat daftar saluran...");
                }
            });

            List<Channel> fetched = new PlaylistRepository().loadForUser(context);
            applyPlaylistToUi(context, fetched, true);
        });
    }

    private void applyPlaylistToUi(Context context, @Nullable List<Channel> rawAll, boolean allowAutoRetry) {
        final boolean isRadioMode = isRadioMode();
        final List<Channel> safeAll = rawAll != null ? rawAll : new ArrayList<>();
        final List<Channel> filtered = new ArrayList<>();
        for (Channel c : safeAll) {
            if (c == null) continue;
            String g = c.getGroupTitle();
            boolean isRadio = g != null && g.toLowerCase(Locale.US).contains("radio");
            if (isRadioMode == isRadio) {
                filtered.add(c);
            }
        }

        if (!safeAll.isEmpty()) {
            RecentChannelsStore.pruneAgainstPlaylist(context, safeAll);
        }
        allChannels = filtered;

        final CategoryData cats = buildCategories(filtered);
        mainHandler.post(() -> {
            if (!isAdded()) return;

            // Preserve the currently selected category label when background refresh completes
            String previousLabel = (selectedCategoryPosition >= 0 && selectedCategoryPosition < categoryLabels.size())
                    ? categoryLabels.get(selectedCategoryPosition) : null;

            categoryKeys.clear();
            categoryKeys.addAll(cats.keys);
            categoryLabels.clear();
            categoryLabels.addAll(cats.labels);

            int restoredCatPos = 0;
            if (previousLabel != null) {
                for (int i = 0; i < categoryLabels.size(); i++) {
                    if (previousLabel.equalsIgnoreCase(categoryLabels.get(i))) {
                        restoredCatPos = i;
                        break;
                    }
                }
            }

            if (categoryAdapter != null) {
                categoryAdapter.submit(categoryLabels);
                categoryAdapter.setSelected(restoredCatPos);
            }
            applyCategory(context, restoredCatPos);

            if (filtered.isEmpty()) {
                // Only auto-retry if the ENTIRE playlist failed to load (safeAll.isEmpty())
                // and we haven't exceeded MAX_EMPTY_RETRIES (prevents infinite 4s loop on 0 Radio channels!).
                if (safeAll.isEmpty() && allowAutoRetry && emptyRetryCount < MAX_EMPTY_RETRIES
                        && !PlaylistRepository.isFresh(context)) {
                    emptyRetryCount++;
                    long delayMs = emptyRetryCount == 1 ? 4000L : (emptyRetryCount == 2 ? 8000L : 15000L);
                    showEmptyOrLoading(true, "Menghubungkan ke server... (" + emptyRetryCount + "/" + MAX_EMPTY_RETRIES + ")");
                    mainHandler.removeCallbacks(emptyRetryRunnable);
                    mainHandler.postDelayed(emptyRetryRunnable, delayMs);
                } else {
                    String emptyMsg = isRadioMode
                            ? "Belum ada saluran radio tersedia.\nTekan Menu atau Muat Ulang untuk menyegarkan."
                            : "Tidak ada saluran tersedia.\nTekan Menu atau Muat Ulang untuk menyegarkan.";
                    showEmptyOrLoading(false, emptyMsg);
                    if (!initialFocusRequested && refreshBtn != null) {
                        initialFocusRequested = true;
                        unlockAndFocusRefreshPill();
                    }
                }
                return;
            }

            emptyRetryCount = 0;
            mainHandler.removeCallbacks(emptyRetryRunnable);
            hideEmptyOrLoading();

            // Request initial focus into the grid only once when first populated
            if (!initialFocusRequested && grid != null) {
                initialFocusRequested = true;
                grid.post(() -> {
                    if (grid != null && grid.getChildCount() > 0 && !grid.hasFocus()
                            && (categoryList == null || !categoryList.hasFocus())
                            && (refreshBtn == null || !refreshBtn.hasFocus())) {
                        View first = grid.getChildAt(0);
                        if (first != null) first.requestFocus();
                    }
                });
            }
        });
    }

    private void showEmptyOrLoading(boolean showSpinner, String message) {
        if (emptyContainer != null) emptyContainer.setVisibility(View.VISIBLE);
        if (loadingSpinner != null) loadingSpinner.setVisibility(showSpinner ? View.VISIBLE : View.GONE);
        if (emptyText != null && message != null) emptyText.setText(message);
    }

    private void hideEmptyOrLoading() {
        if (emptyContainer != null) emptyContainer.setVisibility(View.GONE);
    }

    @SuppressLint("SetTextI18n")
    private void applyCategory(Context context, int position) {
        if (position < 0 || position >= categoryKeys.size()) return;
        if (categoryAdapter != null) categoryAdapter.setSelected(position);
        selectedCategoryPosition = position;

        String key = categoryKeys.get(position);

        // Sync active tab label so overlay can open on the same category.
        if (position < categoryLabels.size()) {
            String syncLabel = categoryLabels.get(position);
            if (syncLabel != null) {
                context.getSharedPreferences(PREFS_LIVETV_SYNC, Context.MODE_PRIVATE)
                       .edit().putString(KEY_LAST_TAB_LABEL, syncLabel).apply();
            }
        }

        if (title != null && position < categoryLabels.size()) {
            String label = categoryLabels.get(position);
            if (label != null) {
                if ("ALL CHANNELS".equalsIgnoreCase(label)) {
                    title.setText(isRadioMode() ? "Semua Radio" : "Semua Saluran");
                } else {
                    title.setText(label);
                }
            }
        }

        List<Channel> base = allChannels;
        List<Channel> out = new ArrayList<>();

        if (CAT_ALL.equals(key)) {
            if (base != null) {
                // Local channels first, then Sports, then the rest.
                List<Channel> local = new ArrayList<>();
                List<Channel> sports = new ArrayList<>();
                List<Channel> rest  = new ArrayList<>();
                for (Channel c : base) {
                    if (c == null) continue;
                    if (isLocalGroup(c.getGroupTitle())) local.add(c);
                    else if (isSportsGroup(c.getGroupTitle())) sports.add(c);
                    else rest.add(c);
                }
                out.addAll(local);
                out.addAll(sports);
                out.addAll(rest);
            }
        } else {
            if (base != null) {
                for (Channel c : base) {
                    if (c == null) continue;
                    String g = c.getGroupTitle();
                    if (g == null) continue;
                    if (g.equals(key) || g.equalsIgnoreCase(key)) {
                        out.add(c);
                    }
                }
            }
        }

        if (countText != null) {
            countText.setText("· " + out.size() + " Saluran");
        }
        if (gridAdapter != null) gridAdapter.submit(out);
    }

    private void lockCategoryFocus() {
        categoryUnlocked = false;
        if (categoryList != null) {
            categoryList.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
    }

    private void unlockAndFocusCategory() {
        if (categoryList == null) return;
        lockRefreshPill();
        categoryList.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);

        if (categoryUnlocked) return;
        categoryUnlocked = true;

        final int pos = selectedCategoryPosition;
        if (pos < 0) return;

        categoryList.scrollToPosition(pos);
        categoryList.post(() -> {
            if (categoryList == null) return;
            RecyclerView.ViewHolder vh = categoryList.findViewHolderForAdapterPosition(pos);
            if (vh != null && vh.itemView != null) {
                vh.itemView.requestFocus();
            } else {
                categoryList.postDelayed(() -> {
                    if (categoryList == null) return;
                    RecyclerView.ViewHolder vh2 = categoryList.findViewHolderForAdapterPosition(pos);
                    if (vh2 != null && vh2.itemView != null) {
                        vh2.itemView.requestFocus();
                    }
                }, 40);
            }
        });
    }

    private static final class CategoryData {
        final List<String> keys;
        final List<String> labels;

        CategoryData(List<String> keys, List<String> labels) {
            this.keys = keys;
            this.labels = labels;
        }
    }

    private static boolean isLocalGroup(String groupTitle) {
        if (groupTitle == null) return false;
        String u = groupTitle.trim().toUpperCase(Locale.US);
        return u.equals("LOCAL") || u.startsWith("LOCAL ") || u.startsWith("LOCAL|")
                || u.contains("|LOCAL") || u.contains("LOCAL|");
    }

    private static boolean isSportsGroup(String groupTitle) {
        if (groupTitle == null) return false;
        String u = groupTitle.trim().toUpperCase(Locale.US);
        return u.contains("SPORT") || u.contains("OLAHRAGA");
    }

    private static CategoryData buildCategories(List<Channel> channels) {
        List<String> keys = new ArrayList<>();
        List<String> labels = new ArrayList<>();

        keys.add(CAT_ALL);
        labels.add("ALL CHANNELS");

        Map<String, String> seen = new LinkedHashMap<>();
        Map<String, String> localSeen = new LinkedHashMap<>();
        Map<String, String> sportsSeen = new LinkedHashMap<>();

        if (channels != null) {
            for (Channel c : channels) {
                if (c == null) continue;
                String g = c.getGroupTitle();
                if (g == null) continue;
                g = g.trim();
                if (g.isEmpty()) continue;
                String label = g.toUpperCase(Locale.US);
                if (isLocalGroup(g)) {
                    if (!localSeen.containsKey(label)) localSeen.put(label, g);
                } else if (isSportsGroup(g)) {
                    if (!sportsSeen.containsKey(label)) sportsSeen.put(label, g);
                } else {
                    if (!seen.containsKey(label)) seen.put(label, g);
                }
            }
        }

        for (Map.Entry<String, String> e : localSeen.entrySet()) {
            keys.add(e.getValue());
            labels.add(e.getKey());
        }
        for (Map.Entry<String, String> e : sportsSeen.entrySet()) {
            keys.add(e.getValue());
            labels.add(e.getKey());
        }
        for (Map.Entry<String, String> e : seen.entrySet()) {
            keys.add(e.getValue());
            labels.add(e.getKey());
        }
        return new CategoryData(keys, labels);
    }

    private static int dpToPx(View v) {
        float d = v.getResources().getDisplayMetrics().density;
        return Math.round(14 * d);
    }

    private static final class GridSpacingItemDecoration extends RecyclerView.ItemDecoration {
        private final int spacingX;
        private final int spacingY;
        private final int edge;

        GridSpacingItemDecoration(int spacingX, int spacingY, int edge) {
            this.spacingX = spacingX;
            this.spacingY = spacingY;
            this.edge = edge;
        }

        @Override
        public void getItemOffsets(@NonNull android.graphics.Rect outRect, @NonNull View view, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
            int pos = parent.getChildAdapterPosition(view);
            if (pos == RecyclerView.NO_POSITION) return;
            outRect.left = spacingX / 2;
            outRect.right = spacingX / 2;
            outRect.top = spacingY / 2;
            outRect.bottom = spacingY / 2;

            if (pos < 6) {
                outRect.top = edge;
            }
            if (pos % 6 == 0) {
                outRect.left = edge;
            }
        }
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        PlaylistRepository.removeListener(playlistListener);
        mainHandler.removeCallbacks(timeTicker);
        mainHandler.removeCallbacks(emptyRetryRunnable);
        title = null;
        countText = null;
        time = null;
        wallpaperBg = null;
        refreshBtn = null;
        refreshIcon = null;
        refreshLabel = null;
        emptyContainer = null;
        loadingSpinner = null;
        emptyText = null;
        categoryAdapter = null;
        gridAdapter = null;
        categoryList = null;
        grid = null;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        PlaylistRepository.removeListener(playlistListener);
        executor.shutdownNow();
    }
}
