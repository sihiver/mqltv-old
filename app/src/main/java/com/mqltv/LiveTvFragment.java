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
    private static final int GRID_SPAN_COUNT = 6;
    private static final long DPAD_REPEAT_THROTTLE_MS = 150L;
    private static final long FOCUS_RETRY_DELAY_MS = 45L;
    private static final int MAX_FOCUS_RETRIES = 12;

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

    // Deterministic focus & edge-pinned scroll state (matching commit c7fca332)
    private int focusedGridPosition = RecyclerView.NO_POSITION;
    private int pendingGridFocusPosition = RecyclerView.NO_POSITION;
    private int gridFocusRetryCount = 0;
    @Nullable private Runnable pendingGridFocusRunnable = null;
    private long lastDirectionalNavAtMs = 0L;
    private int lastDirectionalNavKey = KeyEvent.KEYCODE_UNKNOWN;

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
        categoryList.setItemAnimator(null);
        categoryList.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                view.setOnKeyListener((cv, keyCode, event) -> {
                    if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                    int repeat = event.getRepeatCount();

                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        unlockAndFocusRefreshPill();
                        return true;
                    }

                    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        focusGridFirstItemAndLockHeader();
                        return true;
                    }

                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (shouldThrottleDirectionalNav(keyCode, repeat, event.getEventTime())) return true;
                        moveCategoryFocusByDelta(-1);
                        return true;
                    }

                    if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (shouldThrottleDirectionalNav(keyCode, repeat, event.getEventTime())) return true;
                        moveCategoryFocusByDelta(1);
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
        GridLayoutManager glm = new GridLayoutManager(v.getContext(), GRID_SPAN_COUNT);
        grid.setLayoutManager(glm);
        grid.setHasFixedSize(false);
        grid.setItemViewCacheSize(24);
        grid.setItemAnimator(null);
        grid.setClipToPadding(false);
        grid.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        grid.setFocusable(true);
        grid.setFocusableInTouchMode(true);
        grid.addItemDecoration(new GridSpacingItemDecoration(dpToPx(v), dpToPx(v), dpToPx(v)));
        grid.setPreserveFocusAfterLayout(true);
        gridAdapter = new LiveTvChannelGridAdapter();
        gridAdapter.setFocusListener(pos -> {
            focusedGridPosition = pos;
            pendingGridFocusPosition = RecyclerView.NO_POSITION;
            if (pendingGridFocusRunnable != null) {
                mainHandler.removeCallbacks(pendingGridFocusRunnable);
                pendingGridFocusRunnable = null;
            }
        });
        grid.setAdapter(gridAdapter);

        final View.OnKeyListener gridDirectionalKeyListener = (v1, keyCode, event) ->
                handleGridKeyEvent(keyCode, event);
        grid.setOnKeyListener(gridDirectionalKeyListener);

        grid.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                view.setOnKeyListener(gridDirectionalKeyListener);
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
        lockCategoryFocus();
        if (gridAdapter != null && gridAdapter.getItemCount() > 0) {
            focusGridAdapterPosition(0);
        }
    }

    private boolean shouldThrottleDirectionalNav(int key, int repeat, long eventTime) {
        if (repeat <= 0) {
            lastDirectionalNavKey = key;
            lastDirectionalNavAtMs = eventTime;
            return false;
        }
        if (key != lastDirectionalNavKey) {
            lastDirectionalNavKey = key;
            lastDirectionalNavAtMs = eventTime;
            return false;
        }
        if (eventTime - lastDirectionalNavAtMs < DPAD_REPEAT_THROTTLE_MS) {
            return true;
        }
        lastDirectionalNavAtMs = eventTime;
        return false;
    }

    private void moveCategoryFocusByDelta(int delta) {
        if (categoryList == null || categoryAdapter == null) return;
        int count = categoryAdapter.getItemCount();
        if (count <= 0) return;

        View focused = getActivity() != null ? getActivity().getCurrentFocus() : null;
        int current = RecyclerView.NO_POSITION;
        if (focused != null) {
            View itemView = categoryList.findContainingItemView(focused);
            if (itemView != null) current = categoryList.getChildAdapterPosition(itemView);
        }
        if (current == RecyclerView.NO_POSITION) current = selectedCategoryPosition;
        if (current < 0) current = 0;

        int next = current + delta;
        if (next < 0 || next >= count) return;

        int stepPx = 0;
        View refChild = (focused != null) ? categoryList.findContainingItemView(focused) : null;
        if (refChild == null && categoryList.getChildCount() > 0) {
            refChild = categoryList.getChildAt(0);
        }
        RecyclerView.LayoutManager lm = categoryList.getLayoutManager();
        if (refChild != null && lm != null) {
            stepPx = lm.getDecoratedMeasuredWidth(refChild);
        }
        if (stepPx <= 0) {
            stepPx = Math.round(120f * getResources().getDisplayMetrics().density);
        }

        RecyclerView.ViewHolder vh = categoryList.findViewHolderForAdapterPosition(next);
        if (vh == null) {
            categoryList.scrollBy(delta > 0 ? stepPx : -stepPx, 0);
            vh = categoryList.findViewHolderForAdapterPosition(next);
        }

        if (vh != null && vh.itemView != null) {
            int itemLeft = lm != null ? lm.getDecoratedLeft(vh.itemView) : vh.itemView.getLeft();
            int itemRight = lm != null ? lm.getDecoratedRight(vh.itemView) : vh.itemView.getRight();
            int minLeft = categoryList.getPaddingLeft();
            int maxRight = categoryList.getWidth() - categoryList.getPaddingRight();

            if (itemLeft < minLeft) {
                categoryList.scrollBy(itemLeft - minLeft, 0);
            } else if (itemRight > maxRight) {
                categoryList.scrollBy(itemRight - maxRight, 0);
            }

            if (vh.itemView.requestFocus()) {
                return;
            }
        }

        categoryList.scrollToPosition(next);
        final int target = next;
        categoryList.post(() -> {
            if (categoryList == null) return;
            RecyclerView.ViewHolder vh2 = categoryList.findViewHolderForAdapterPosition(target);
            if (vh2 != null && vh2.itemView != null) vh2.itemView.requestFocus();
        });
    }

    private boolean handleGridKeyEvent(int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (keyCode != KeyEvent.KEYCODE_DPAD_UP
                && keyCode != KeyEvent.KEYCODE_DPAD_DOWN
                && keyCode != KeyEvent.KEYCODE_DPAD_LEFT
                && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
            return false;
        }
        if (grid == null || gridAdapter == null) return false;

        int count = gridAdapter.getItemCount();
        if (count <= 0) return false;

        if (shouldThrottleDirectionalNav(keyCode, event.getRepeatCount(), event.getEventTime())) {
            return true;
        }

        View focused = getActivity() != null ? getActivity().getCurrentFocus() : null;
        if (focused == grid) {
            int startPos = (focusedGridPosition != RecyclerView.NO_POSITION && focusedGridPosition < count)
                    ? focusedGridPosition : 0;
            focusGridAdapterPosition(startPos);
            return true;
        }

        int current = getGridAdapterPositionForView(focused);
        if (current == RecyclerView.NO_POSITION) {
            current = focusedGridPosition;
        }
        if (current == RecyclerView.NO_POSITION || current >= count) {
            current = 0;
        }

        int spanCount = GRID_SPAN_COUNT;
        RecyclerView.LayoutManager lm = grid.getLayoutManager();
        if (lm instanceof GridLayoutManager) {
            spanCount = Math.max(1, ((GridLayoutManager) lm).getSpanCount());
        }

        int next;
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (current < spanCount) {
                // Ensure top edge is flush before moving focus up to the category pills
                grid.scrollToPosition(0);
                unlockAndFocusCategory();
                return true;
            }
            next = current - spanCount;
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            int curRow = current / spanCount;
            int lastRow = (count - 1) / spanCount;
            if (curRow >= lastRow) {
                // Already on the bottom-most row: ensure it is fully scrolled into view and stay pinned
                ensureGridItemFullyVisible(lm, current);
                return true;
            }
            next = Math.min(current + spanCount, count - 1);
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (current % spanCount == 0) {
                return true;
            }
            next = current - 1;
        } else {
            // DPAD_RIGHT
            if (current % spanCount == spanCount - 1 || current + 1 >= count) {
                return true;
            }
            next = current + 1;
        }

        moveGridFocusToTarget(lm, focused, current, next);
        return true;
    }

    private void moveGridFocusToTarget(@Nullable RecyclerView.LayoutManager lm,
                                       @Nullable View focused,
                                       int current,
                                       int next) {
        if (grid == null) return;

        int stepPx = 0;
        View refChild = (focused != null) ? grid.findContainingItemView(focused) : null;
        if (refChild == null && grid.getChildCount() > 0) {
            refChild = grid.getChildAt(0);
        }
        if (refChild != null && lm != null) {
            stepPx = lm.getDecoratedMeasuredHeight(refChild);
        } else if (refChild != null) {
            RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) refChild.getLayoutParams();
            stepPx = refChild.getHeight() + (lp != null ? lp.topMargin + lp.bottomMargin : 0);
        }
        if (stepPx <= 0) {
            stepPx = Math.round(160f * getResources().getDisplayMetrics().density);
        }

        RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(next);
        if (vh == null && next != current) {
            grid.scrollBy(0, next > current ? stepPx : -stepPx);
            vh = grid.findViewHolderForAdapterPosition(next);
        }

        if (vh != null && vh.itemView != null) {
            alignGridItemWithinViewport(lm, vh.itemView);
            if (vh.itemView.requestFocus()) {
                focusedGridPosition = next;
                pendingGridFocusPosition = RecyclerView.NO_POSITION;
                if (pendingGridFocusRunnable != null) {
                    mainHandler.removeCallbacks(pendingGridFocusRunnable);
                    pendingGridFocusRunnable = null;
                }
                return;
            }
        }

        focusGridAdapterPosition(next);
    }

    private void ensureGridItemFullyVisible(@Nullable RecyclerView.LayoutManager lm, int position) {
        if (grid == null) return;
        RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(position);
        if (vh != null && vh.itemView != null) {
            alignGridItemWithinViewport(lm, vh.itemView);
        }
    }

    private void alignGridItemWithinViewport(@Nullable RecyclerView.LayoutManager lm, @NonNull View itemView) {
        if (grid == null) return;
        int itemTop;
        int itemBottom;
        if (lm != null) {
            itemTop = lm.getDecoratedTop(itemView);
            itemBottom = lm.getDecoratedBottom(itemView);
        } else {
            RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) itemView.getLayoutParams();
            int topMargin = lp != null ? lp.topMargin : 0;
            int bottomMargin = lp != null ? lp.bottomMargin : 0;
            itemTop = itemView.getTop() - topMargin;
            itemBottom = itemView.getBottom() + bottomMargin;
        }
        int minTop = grid.getPaddingTop();
        int maxBottom = grid.getHeight() - grid.getPaddingBottom();

        if (itemTop < minTop) {
            grid.scrollBy(0, itemTop - minTop);
        } else if (itemBottom > maxBottom) {
            grid.scrollBy(0, itemBottom - maxBottom);
        }
    }

    private int getGridAdapterPositionForView(@Nullable View v) {
        if (grid == null || v == null) return RecyclerView.NO_POSITION;
        View itemView = grid.findContainingItemView(v);
        if (itemView == null) return RecyclerView.NO_POSITION;
        return grid.getChildAdapterPosition(itemView);
    }

    private void focusGridAdapterPosition(int target) {
        if (grid == null || gridAdapter == null) return;
        int count = gridAdapter.getItemCount();
        if (count <= 0) return;

        if (target < 0) target = 0;
        if (target >= count) target = count - 1;

        if (pendingGridFocusRunnable != null) {
            mainHandler.removeCallbacks(pendingGridFocusRunnable);
            pendingGridFocusRunnable = null;
        }

        pendingGridFocusPosition = target;
        focusedGridPosition = target;
        gridFocusRetryCount = 0;

        grid.scrollToPosition(target);
        final int pos = target;
        grid.post(() -> requestGridFocusForPosition(pos));
    }

    private void requestGridFocusForPosition(int pos) {
        if (grid == null || pos != pendingGridFocusPosition) return;

        RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(pos);
        if (vh != null && vh.itemView != null) {
            alignGridItemWithinViewport(grid.getLayoutManager(), vh.itemView);
            if (vh.itemView.requestFocus()) {
                gridFocusRetryCount = 0;
                pendingGridFocusPosition = RecyclerView.NO_POSITION;
                pendingGridFocusRunnable = null;
                return;
            }
        }

        if (gridFocusRetryCount < MAX_FOCUS_RETRIES) {
            gridFocusRetryCount++;
            grid.scrollToPosition(pos);
            pendingGridFocusRunnable = () -> requestGridFocusForPosition(pos);
            mainHandler.postDelayed(pendingGridFocusRunnable, FOCUS_RETRY_DELAY_MS);
        } else {
            gridFocusRetryCount = 0;
            pendingGridFocusPosition = RecyclerView.NO_POSITION;
            pendingGridFocusRunnable = null;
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
            PresenceReporter.stopExternalPlaybackIfActive(appContextRef);
            AccountStatusRefresher.refreshIfDue(appContextRef);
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
                focusGridAdapterPosition(0);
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
        int prevCategoryPos = selectedCategoryPosition;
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
        boolean categoryChanged = (position != prevCategoryPos);
        if (gridAdapter != null) gridAdapter.submit(out);
        if (categoryChanged && grid != null) {
            focusedGridPosition = 0;
            pendingGridFocusPosition = RecyclerView.NO_POSITION;
            if (pendingGridFocusRunnable != null) {
                mainHandler.removeCallbacks(pendingGridFocusRunnable);
                pendingGridFocusRunnable = null;
            }
            grid.scrollToPosition(0);
        }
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
        if (pendingGridFocusRunnable != null) {
            mainHandler.removeCallbacks(pendingGridFocusRunnable);
            pendingGridFocusRunnable = null;
        }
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
