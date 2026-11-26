package com.mqltv;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.widget.NestedScrollView;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public class LauncherFragment extends Fragment implements LauncherCardAdapter.Listener {

    private static final String ARG_INITIAL_FOCUS_POSITION = "initial_focus_position";
    private static final String ARG_INITIAL_APPS_INDEX = "initial_apps_index";
    private static final String ARG_INITIAL_RECENT_URL = "initial_recent_url";
    private static final String ARG_INITIAL_RECENT_INDEX = "initial_recent_index";

    private static final int LIVE_TV_CARD_POSITION = 0;
    private static final int RADIO_CARD_POSITION = 1;
    private static final int SETTINGS_BUTTON_POSITION = 2;
    private static final int PROFILE_BUTTON_POSITION = 3;
    private static final int APPS_ROW_POSITION = 4;
    private static final int RECENT_ROW_POSITION = 5;
    private static final int NATIVE_SETTINGS_BUTTON_POSITION = 6;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private void executeBackground(Runnable task) {
        if (executor.isShutdown() || executor.isTerminated()) return;
        try {
            executor.execute(task);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private RecyclerView cardsList;
    private LauncherCardAdapter adapter;
    private View networkPill;
    private View settingsButton;
    private View profileButton;
    private TextView profileLetter;
    private android.widget.PopupWindow quickSettingsPopup;
    private android.widget.PopupWindow tileMenuPopup;
    private AppLibraryDialog appLibraryDialog;

    private static final int REORDER_ACCENT = 0xFFFFB400;
    private boolean reordering = false;
    @Nullable
    private String movingKey = null;
    private boolean dockEditing = false;
    private int dockEditSlot = -1;
    @Nullable
    private String dockEditAppKey = null;
    private long ignoreClickUntilMs = 0L;

    private static volatile String sCachedLiveSubtitle = "+5000 Saluran";
    @Nullable
    private static volatile List<LauncherAppEntry> sCachedAppRow = null;
    @Nullable
    private static volatile List<LauncherAppEntry> sCachedAllApps = null;

    private int lastSelectedCardPosition = APPS_ROW_POSITION;
    private int lastSelectedAppIndex = 0;
    private String latestLiveSubtitle = sCachedLiveSubtitle;
    private final Runnable restoreFocusabilityRunnable = this::restoreAllFocusability;

    private int lastSelectedRecentIndex = 0;
    @Nullable
    private String lastSelectedRecentUrl;

    private androidx.core.widget.NestedScrollView scrollContainer;
    private RecyclerView appsList;
    private View rootLayout;
    private GlassView glass;

    static LauncherFragment newInstance(int initialFocusPosition, int initialAppsIndex, @Nullable String initialRecentUrl, int initialRecentIndex) {
        LauncherFragment fragment = new LauncherFragment();
        Bundle args = new Bundle();
        args.putInt(ARG_INITIAL_FOCUS_POSITION, initialFocusPosition);
        args.putInt(ARG_INITIAL_APPS_INDEX, Math.max(0, initialAppsIndex));
        args.putString(ARG_INITIAL_RECENT_URL, initialRecentUrl);
        args.putInt(ARG_INITIAL_RECENT_INDEX, Math.max(0, initialRecentIndex));
        fragment.setArguments(args);
        return fragment;
    }

    private LauncherAppsAdapter appsAdapter;
    private List<LauncherAppEntry> allLaunchableAppsCache;

    private TextView recentTitle;
    private RecyclerView recentList;
    private ChannelCardAdapter recentAdapter;

    private TextView headerTime;
    private ImageView headerNet;
    private TextView greetingText;
    private TextView headerDate;
    private TextView headerNetLabel;

    private LauncherAmbientHelper ambientHelper;
    private TextView heroKicker;
    private View heroKickerBar;
    private TextView heroTitle;
    private TextView heroSubtitle;
    private View launcherHero;
    private View launcherHeader;
    private LauncherWallpaper.WallpaperListener wallpaperListener;
    private PlaylistRepository.Listener playlistListener;
    private int emptyCountsRetryAttempt = 0;
    @Nullable private Runnable emptyCountsRetryRunnable;

    private final Runnable headerTicker = new Runnable() {
        @Override
        public void run() {
            try {
                if (getContext() != null) {
                    Context appContext = getContext().getApplicationContext();
                    updateHeaderTime();
                    updateNetworkIcon(appContext);
                    updateProfileIcon(appContext);
                    LauncherWallpaper.checkBingUpdateInBackground(appContext);
                }
            } finally {
                mainHandler.postDelayed(this, 10_000);
            }
        }
    };

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle args = getArguments();
        if (args != null) {
            int pos = args.getInt(ARG_INITIAL_FOCUS_POSITION, APPS_ROW_POSITION);
            if (pos == LIVE_TV_CARD_POSITION || pos == RADIO_CARD_POSITION) {
                lastSelectedCardPosition = APPS_ROW_POSITION;
                lastSelectedAppIndex = 0;
            } else {
                lastSelectedCardPosition = pos;
                lastSelectedAppIndex = Math.max(0, args.getInt(ARG_INITIAL_APPS_INDEX, 0));
            }
            lastSelectedRecentUrl = args.getString(ARG_INITIAL_RECENT_URL, null);
            lastSelectedRecentIndex = Math.max(0, args.getInt(ARG_INITIAL_RECENT_INDEX, 0));
        }
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_launcher, container, false);
        Context appContext = v.getContext().getApplicationContext();
        rootLayout = v;

        glass = v.findViewById(R.id.launcher_glass);

        launcherHeader = v.findViewById(R.id.launcher_header);
        scrollContainer = v.findViewById(R.id.launcher_scroll);
        if (scrollContainer != null) {
            scrollContainer.setOnScrollChangeListener((NestedScrollView.OnScrollChangeListener) (sv, scrollX, scrollY, oldScrollX, oldScrollY) -> {
                int dy = scrollY - oldScrollY;
                if (glass != null) {
                    glass.offsetBy(0, -dy);
                }
            });
        }

        View scrollContent = v.findViewById(R.id.launcher_scroll_content);
        if (scrollContent != null) {
            int safePad = Math.round(v.getResources().getDisplayMetrics().widthPixels * 0.072f);
            if (safePad > 0 && scrollContent.getPaddingLeft() != safePad) {
                scrollContent.setPadding(safePad, scrollContent.getPaddingTop(), safePad, scrollContent.getPaddingBottom());
            }
        }

        ImageView ambientGlowView = v.findViewById(R.id.launcher_ambient_glow);
        if (ambientGlowView != null) {
            ambientHelper = new LauncherAmbientHelper(ambientGlowView);
        }

        greetingText = v.findViewById(R.id.launcher_greeting);
        headerDate = v.findViewById(R.id.launcher_header_date);
        headerNetLabel = v.findViewById(R.id.launcher_header_net_label);

        heroKicker = v.findViewById(R.id.launcher_hero_kicker);
        heroKickerBar = v.findViewById(R.id.launcher_hero_kicker_bar);
        heroTitle = v.findViewById(R.id.launcher_hero_title);
        heroSubtitle = v.findViewById(R.id.launcher_hero_subtitle);
        launcherHero = v.findViewById(R.id.launcher_hero);
        if (launcherHero != null && !DeviceQuirks.hasLegacyTopInset()) {
            ViewGroup.MarginLayoutParams heroLp = (ViewGroup.MarginLayoutParams) launcherHero.getLayoutParams();
            if (heroLp != null) {
                heroLp.topMargin += Math.round(21 * getResources().getDisplayMetrics().density);
                launcherHero.setLayoutParams(heroLp);
            }
        }

        updateHero("MQLTV · LIVE ENTERTAINMENT", "MQL TV", "+5000 Saluran TV Lokal & Internasional", 0xFF8B5CF6);

        headerTime = v.findViewById(R.id.launcher_header_time);
        headerNet = v.findViewById(R.id.launcher_header_net);
        updateHeaderTime();
        updateNetworkIcon(appContext);
        mainHandler.removeCallbacks(headerTicker);
        mainHandler.post(headerTicker);

        ImageView wallpaper = v.findViewById(R.id.launcher_wallpaper);
        if (wallpaper != null) {
            Bitmap cachedBmp = LauncherWallpaper.getCachedBitmap();
            if (cachedBmp != null) {
                try {
                    wallpaper.setImageBitmap(cachedBmp);
                    wallpaper.setAlpha(1f);
                } catch (Exception ignored) {
                }
            } else {
                try {
                    // Avoid showing a temporary fallback image immediately to prevent blackscreen.
                    // Just leave whatever was there (transparent if new, or previous image).
                } catch (Exception ignored) {
                }
            }

            executeBackground(() -> {
                Bitmap bmp = LauncherWallpaper.tryLoad(appContext);
                if (bmp != null) {
                    if (bmp != cachedBmp) {
                        mainHandler.post(() -> {
                            try {
                                wallpaper.setImageBitmap(bmp);
                                if (wallpaper.getAlpha() < 1f) {
                                    wallpaper.animate().alpha(1f).setDuration(250).start();
                                }
                            } catch (Exception ignored) {
                            }
                        });
                    }

                    // Derive card gradient colors from wallpaper.
                    LauncherCardStyle style = LauncherCardStyle.fromWallpaper(appContext, bmp);
                    if (style != null) {
                        mainHandler.post(() -> {
                            if (adapter != null) {
                                adapter.setCardStyle(style);
                            }
                        });
                    }
                }
            });

            wallpaperListener = newBmp -> {
                if (isAdded() && wallpaper != null && newBmp != null) {
                    mainHandler.post(() -> {
                        try {
                            wallpaper.setImageBitmap(newBmp);
                            wallpaper.animate().alpha(1f).setDuration(400).start();
                        } catch (Exception ignored) {
                        }
                        LauncherCardStyle style = LauncherCardStyle.fromWallpaper(appContext, newBmp);
                        if (style != null && adapter != null) {
                            adapter.setCardStyle(style);
                        }
                    });
                }
            };
            LauncherWallpaper.addListener(wallpaperListener);
        }

        networkPill = v.findViewById(R.id.launcher_network_pill);
        setupPillFocus(networkPill, () -> {
            syncHomeFocusState(NATIVE_SETTINGS_BUTTON_POSITION);
            startSystemSettingsIntent(appContext, android.provider.Settings.ACTION_WIFI_SETTINGS);
        }, () -> syncHomeFocusState(NATIVE_SETTINGS_BUTTON_POSITION));

        settingsButton = v.findViewById(R.id.launcher_settings);
        setupPillFocus(settingsButton, () -> {
            syncHomeFocusState(SETTINGS_BUTTON_POSITION);
            showQuickSettingsPopup(settingsButton, appContext);
        }, () -> syncHomeFocusState(SETTINGS_BUTTON_POSITION));

        profileButton = v.findViewById(R.id.launcher_profile);
        profileLetter = v.findViewById(R.id.launcher_profile_letter);
        updateProfileIcon(appContext);
        setupPillFocus(profileButton, () -> {
            syncHomeFocusState(PROFILE_BUTTON_POSITION);
            if (AuthPrefs.isLoggedIn(appContext)) {
                Intent i = new Intent(appContext, AccountActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(i);
            } else {
                LoginGuard.ensureLoggedIn(appContext);
            }
        }, () -> syncHomeFocusState(PROFILE_BUTTON_POSITION));



        appsList = v.findViewById(R.id.launcher_apps);
        if (appsList != null) {
            androidx.recyclerview.widget.GridLayoutManager glm = new androidx.recyclerview.widget.GridLayoutManager(v.getContext(), 4, RecyclerView.VERTICAL, false);
            glm.setSpanSizeLookup(new androidx.recyclerview.widget.GridLayoutManager.SpanSizeLookup() {
                @Override
                public int getSpanSize(int position) {
                    if (appsAdapter != null && appsAdapter.isLibraryAt(position)) {
                        return 4;
                    }
                    return 1;
                }
            });
            appsList.setLayoutManager(glm);
            appsList.setHasFixedSize(false);
            appsList.setItemViewCacheSize(24);
            appsList.setClipToPadding(false);
            appsList.setClipChildren(false);
            appsList.setNestedScrollingEnabled(false);
            appsList.setFocusable(false);
            appsList.setFocusableInTouchMode(false);
            appsList.addItemDecoration(new DockDecoration(4, getResources().getDisplayMetrics().density));
            androidx.recyclerview.widget.RecyclerView.ItemAnimator animator2 = appsList.getItemAnimator();
            if (animator2 instanceof androidx.recyclerview.widget.SimpleItemAnimator) {
                ((androidx.recyclerview.widget.SimpleItemAnimator) animator2).setSupportsChangeAnimations(false);
            }
            if (animator2 != null) {
                animator2.setMoveDuration(180);
                animator2.setRemoveDuration(160);
            }

            appsAdapter = new LauncherAppsAdapter(new LauncherAppsAdapter.Listener() {
                @Override
                public void onAppClicked(LauncherAppEntry entry) {
                    if (entry == null) return;
                    if (reordering || dockEditing || android.os.SystemClock.uptimeMillis() < ignoreClickUntilMs) {
                        return;
                    }
                    if (entry.isLiveTv) {
                        syncAppsFocusState(0);
                        if (getActivity() instanceof MainActivity) {
                            ((MainActivity) getActivity()).navigateTo(NavDestination.LIVE_TV);
                        }
                        return;
                    }
                    Intent intent = entry.buildLaunchIntent();
                    if (intent == null) return;
                    try {
                        startActivity(intent);
                    } catch (Exception e) {
                        Toast.makeText(getContext(), "Gagal buka app", Toast.LENGTH_SHORT).show();
                    }
                }

                @Override
                public void onAppLongPressed(LauncherAppEntry entry, int position, View cardView) {
                    if (entry == null || entry.component == null || entry.isLiveTv) return;
                    if (reordering || dockEditing) return;
                    showTileMenu(appContext, entry, position, cardView);
                }

                @Override
                public boolean onTileKey(int position, int keyCode, android.view.KeyEvent event) {
                    return handleTileKeyInEditMode(appContext, position, keyCode, event);
                }

                @Override
                public void onAddClicked() {
                    showAppLibrary(appContext);
                }

                @Override
                public void onLibraryClicked() {
                    showAppLibrary(appContext);
                }

                @Override
                public void onLibraryFocused(View view) {
                    if (glass != null) {
                        glass.hide();
                    }
                    if (appsAdapter != null) {
                        syncAppsFocusState(appsAdapter.getItemCount() - 1);
                    }
                }

                @Override
                public void onLibraryUp() {
                    onAppLibraryUp();
                }

                @Override
                public void onFocusLibraryRequested() {
                    focusLibrary();
                }

                @Override
                public void onAppUp(int position) {
                    restoreAllFocusability();
                    if (settingsButton != null && settingsButton.getVisibility() == View.VISIBLE) {
                        settingsButton.requestFocus();
                    } else if (networkPill != null && networkPill.getVisibility() == View.VISIBLE) {
                        networkPill.requestFocus();
                    } else if (profileButton != null && profileButton.getVisibility() == View.VISIBLE) {
                        profileButton.requestFocus();
                    }
                }

                @Override
                public void onAppFocused(LauncherAppEntry entry, int position, View cardView) {
                    syncAppsFocusState(position);
                    if (position < 4) {
                        if (scrollContainer != null) {
                            scrollContainer.smoothScrollTo(0, 0);
                            scrollContainer.post(() -> {
                                if (scrollContainer != null && scrollContainer.getScrollY() != 0) {
                                    scrollContainer.smoothScrollTo(0, 0);
                                }
                            });
                        }
                    }
                    int color = 0xFF3B82F6;
                    if (entry != null) {
                        color = LauncherAppsAdapter.colorFromEntry(entry);
                        if (position < 4) {
                            if (launcherHero != null) {
                                launcherHero.animate().alpha(1f).setDuration(160).start();
                            }
                            if (entry.isLiveTv) {
                                updateHero("MQLTV · LIVE ENTERTAINMENT", "MQL TV",
                                        latestLiveSubtitle != null ? latestLiveSubtitle + " TV Lokal & Internasional" : "+5000 Saluran TV Lokal & Internasional",
                                        color);
                            } else {
                                updateHero("APLIKASI", entry.label, "", color);
                            }
                        } else {
                            if (launcherHero != null) {
                                launcherHero.animate().alpha(0f).setDuration(160).start();
                            }
                        }
                    }
                    moveGlassToCard(cardView, reordering ? REORDER_ACCENT : color);
                }
            });
            appsList.setAdapter(appsAdapter);
            allLaunchableAppsCache = sCachedAllApps;
            if (sCachedAppRow != null && !sCachedAppRow.isEmpty()) {
                appsAdapter.submit(new ArrayList<>(sCachedAppRow));
            } else {
                List<LauncherAppEntry> placeholders = new ArrayList<>(8);
                placeholders.add(LauncherAppEntry.createLiveTvEntry(appContext, latestLiveSubtitle));
                for (int i = 1; i < 8; i++) {
                    placeholders.add(LauncherAppEntry.createLoadingPlaceholder(i));
                }
                appsAdapter.submit(placeholders);
            }
        }

        // Lock non-target focusable views immediately so header pills cannot steal focus during fragment attach
        lockFocusForRestoration(lastSelectedCardPosition);

        // Initial Hero state for Live TV
        updateHero("MQLTV · LIVE ENTERTAINMENT", "MQL TV",
                latestLiveSubtitle != null ? latestLiveSubtitle + " TV Lokal & Internasional" : "+5000 Saluran TV Lokal & Internasional",
                0xFF8B5CF6);

        playlistListener = updatedChannels -> {
            if (!isAdded() || getContext() == null) return;
            Context ctx = getContext().getApplicationContext();
            executeBackground(() -> applyChannelsToHomeUi(ctx, updatedChannels, false));
        };
        PlaylistRepository.addListener(playlistListener);

        return v;
    }

    public void updateProfileIcon(Context appContext) {
        if (profileLetter == null || appContext == null) return;
        String letter = "?";
        if (AuthPrefs.isLoggedIn(appContext)) {
            String name = AuthPrefs.getDisplayName(appContext);
            if (name == null || name.trim().isEmpty()) {
                name = AuthPrefs.getUsername(appContext);
            }
            if (name != null) {
                name = name.trim();
                if (!name.isEmpty()) {
                    letter = String.valueOf(Character.toUpperCase(name.charAt(0)));
                }
            }
        }
        profileLetter.setText(letter);
    }

    public void refreshAfterAuthChange() {
        lastSelectedCardPosition = APPS_ROW_POSITION;
        lastSelectedAppIndex = 0;
        emptyCountsRetryAttempt = 0;
        if (getContext() != null) {
            Context appContext = getContext().getApplicationContext();
            applyWallpaperDim(appContext);
            updateProfileIcon(appContext);
            syncHomePlaylistData(appContext);
            loadLauncherApps(appContext);
            lockFocusForRestoration(APPS_ROW_POSITION);
            requestFocusToApp(0);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (adapter != null) adapter.setHostActive(true);
        if (getContext() != null) {
            Context appContext = getContext().getApplicationContext();
            applyWallpaperDim(appContext);
            updateProfileIcon(appContext);
            LauncherWallpaper.checkBingUpdateInBackground(appContext);
            syncHomePlaylistData(appContext);
            loadLauncherApps(appContext);

            updateHeaderTime();
            updateNetworkIcon(appContext);
            mainHandler.removeCallbacks(headerTicker);
            mainHandler.post(headerTicker);

            if (appLibraryDialog != null && appLibraryDialog.isShowing()) {
                return;
            }

            if (getActivity() instanceof MainActivity) {
                String pendingAction = ((MainActivity) getActivity()).consumePendingHomeAction();
                if ("dock_edit".equals(pendingAction)) {
                    mainHandler.postDelayed(() -> {
                        if (isAdded()) startDockEdit(appContext);
                    }, 180);
                    return;
                } else if ("reorder".equals(pendingAction)) {
                    mainHandler.postDelayed(() -> {
                        if (isAdded()) toggleReorder(appContext);
                    }, 180);
                    return;
                }
            }

            // Restore focus based on last visited position
            if (lastSelectedCardPosition == SETTINGS_BUTTON_POSITION) {
                restoreAllFocusability();
                if (settingsButton != null) {
                    mainHandler.post(() -> {
                        restoreAllFocusability();
                        settingsButton.setFocusable(true);
                        settingsButton.setFocusableInTouchMode(true);
                        settingsButton.requestFocus();
                    });
                }
            } else if (lastSelectedCardPosition == NATIVE_SETTINGS_BUTTON_POSITION) {
                restoreAllFocusability();
                if (networkPill != null) {
                    mainHandler.post(() -> {
                        restoreAllFocusability();
                        networkPill.setFocusable(true);
                        networkPill.setFocusableInTouchMode(true);
                        networkPill.requestFocus();
                    });
                }
            } else if (lastSelectedCardPosition == PROFILE_BUTTON_POSITION) {
                restoreAllFocusability();
                if (profileButton != null) {
                    mainHandler.post(() -> {
                        restoreAllFocusability();
                        profileButton.setFocusable(true);
                        profileButton.setFocusableInTouchMode(true);
                        profileButton.requestFocus();
                    });
                }
            } else if (lastSelectedCardPosition == RECENT_ROW_POSITION) {
                lockFocusForRestoration(lastSelectedCardPosition);
                requestFocusToRecent(lastSelectedRecentUrl, lastSelectedRecentIndex);
            } else {
                lockFocusForRestoration(APPS_ROW_POSITION);
                requestFocusToApp(lastSelectedAppIndex);
            }
        }
    }

    private void requestFocusToRecent(@Nullable String url, int indexFallback) {
        if (recentList == null || recentAdapter == null) return;
        int target = -1;
        if (url != null) {
            try {
                target = recentAdapter.findPositionByUrl(url);
            } catch (Exception ignored) {
            }
        }
        if (target < 0) target = Math.max(0, indexFallback);
        final int finalTarget = target;
        recentList.post(() -> {
            if (recentList == null) return;
            recentList.scrollToPosition(finalTarget);
            requestRecentFocusWithRetry(finalTarget, 0);
        });
    }

    private void requestRecentFocusWithRetry(int index, int attempt) {
        if (recentList == null) return;
        RecyclerView.ViewHolder vh = recentList.findViewHolderForAdapterPosition(index);
        boolean focused = false;
        if (vh != null && vh.itemView != null) {
            focused = vh.itemView.requestFocus();
        }
        if (focused) {
            mainHandler.postDelayed(() -> restoreAllFocusability(), 120);
            return;
        }
        if (attempt >= 8) {
            mainHandler.postDelayed(() -> restoreAllFocusability(), 120);
            return;
        }
        recentList.postDelayed(() -> requestRecentFocusWithRetry(index, attempt + 1), 24);
    }

    private void requestFocusToApp(int index) {
        if (appsList == null) return;
        final int target = Math.max(0, index);
        appsList.post(() -> {
            if (appsList == null) return;
            appsList.scrollToPosition(target);
            requestAppFocusWithRetry(target, 0);
        });
    }

    private void requestAppFocusWithRetry(int index, int attempt) {
        if (appsList == null) return;
        RecyclerView.ViewHolder vh = appsList.findViewHolderForAdapterPosition(index);
        boolean alreadyFocused = vh != null && vh.itemView != null && vh.itemView.hasFocus();
        boolean focused = alreadyFocused;
        if (!focused && vh != null && vh.itemView != null) {
            focused = vh.itemView.requestFocus();
        }
        if (focused) {
            if (alreadyFocused && vh != null && vh.itemView != null) {
                View animTarget = vh.itemView.findViewById(R.id.launcher_app_tile);
                if (animTarget == null) animTarget = vh.itemView;
                LauncherAppEntry entry = appsAdapter != null ? appsAdapter.getEntryAt(index) : null;
                int color = reordering ? REORDER_ACCENT : (entry != null ? LauncherAppsAdapter.colorFromEntry(entry) : 0xFF3B82F6);
                moveGlassToCard(animTarget, color);
            }
            mainHandler.removeCallbacks(restoreFocusabilityRunnable);
            mainHandler.postDelayed(restoreFocusabilityRunnable, 120);
            return;
        }
        if (attempt >= 8) {
            mainHandler.removeCallbacks(restoreFocusabilityRunnable);
            mainHandler.postDelayed(restoreFocusabilityRunnable, 120);
            return;
        }
        appsList.postDelayed(() -> requestAppFocusWithRetry(index, attempt + 1), 24);
    }

    @Override
    public void onPause() {
        if (quickSettingsPopup != null && quickSettingsPopup.isShowing()) {
            try {
                quickSettingsPopup.dismiss();
            } catch (Exception ignored) {
            }
        }
        syncFocusFromCurrentView();
        super.onPause();
        if (adapter != null) adapter.setHostActive(false);
    }

    @Override
    public void onStop() {
        if (appLibraryDialog != null && appLibraryDialog.hasLaunchedExternalApp()) {
            try {
                appLibraryDialog.close();
            } catch (Exception ignored) {
            }
        }
        super.onStop();
    }

    public boolean openQuickSettings() {
        if (!isAdded() || settingsButton == null || getContext() == null) return false;
        showQuickSettingsPopup(settingsButton, getContext().getApplicationContext());
        return true;
    }

    private void startSystemSettingsIntent(Context appContext, String action) {
        try {
            Intent target = SystemSettings.intent(appContext, action);
            target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(target);
        } catch (Exception e) {
            try {
                Intent fallback = new Intent(android.provider.Settings.ACTION_SETTINGS);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(fallback);
            } catch (Exception ignored) {
                Toast.makeText(appContext, "Tidak tersedia di TV ini", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void showQuickSettingsPopup(View anchor, Context appContext) {
        if (anchor == null || getContext() == null) return;
        if (quickSettingsPopup != null && quickSettingsPopup.isShowing()) {
            quickSettingsPopup.dismiss();
            return;
        }

        if (glass != null) {
            glass.hide();
        }

        float density = getResources().getDisplayMetrics().density;
        ViewGroup root = (rootLayout instanceof ViewGroup) ? (ViewGroup) rootLayout : null;
        View panel = LayoutInflater.from(getContext()).inflate(R.layout.popup_inputs, root, false);
        android.widget.LinearLayout rows = panel.findViewById(R.id.rows);

        int minWidth = Math.round(230f * density);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                panel, minWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setAnimationStyle(0);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            popup.setElevation(12f * density);
        }
        popup.setOnDismissListener(() -> {
            if (quickSettingsPopup == popup) {
                quickSettingsPopup = null;
            }
        });
        quickSettingsPopup = popup;

        // 1. Setelan Sistem TV
        addQuickSettingRow(rows, popup, anchor, R.drawable.ic_settings, "Setelan Sistem TV", false, null,
                () -> startSystemSettingsIntent(appContext, android.provider.Settings.ACTION_SETTINGS));

        // 2. Tampilan
        addQuickSettingRow(rows, popup, anchor, R.drawable.ic_picture, "Tampilan", false, null,
                () -> startSystemSettingsIntent(appContext, android.provider.Settings.ACTION_DISPLAY_SETTINGS));

        // 3. Jaringan (dengan indikator status koneksi saat ini)
        String netLabel = headerNetLabel != null && headerNetLabel.getText() != null
                ? headerNetLabel.getText().toString() : "";
        boolean online = !"OFFLINE".equalsIgnoreCase(netLabel) && !netLabel.isEmpty();
        addQuickSettingRow(rows, popup, anchor, R.drawable.ic_mql_wifi, "Jaringan", online, netLabel,
                () -> startSystemSettingsIntent(appContext, android.provider.Settings.ACTION_WIFI_SETTINGS));

        // 4. Aplikasi
        addQuickSettingRow(rows, popup, anchor, R.drawable.ic_apps, "Aplikasi", false, "Kelola",
                () -> startSystemSettingsIntent(appContext, android.provider.Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS));

        // 5. Muat Ulang Saluran (jika sudah login)
        if (AuthPrefs.isLoggedIn(appContext)) {
            addQuickSettingRow(rows, popup, anchor, R.drawable.ic_refresh, "Muat Ulang Saluran", false, "Sinkron", () -> {
                Toast.makeText(appContext, "Memperbarui daftar saluran...", Toast.LENGTH_SHORT).show();
                AccountStatusRefresher.refresh(appContext, () -> updateProfileIcon(appContext));
                PlaylistRepository.forceRefreshAsync(appContext, (success, channels, errorMessage) -> {
                    if (success) {
                        Toast.makeText(appContext,
                                "Daftar saluran diperbarui (" + channels.size() + " saluran)",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        String msg = (errorMessage != null && !errorMessage.isEmpty())
                                ? errorMessage : "Gagal memperbarui saluran";
                        Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show();
                    }
                });
            });
        }

        // 6. Setelan Antarmuka (MQLTV)
        addQuickSettingRow(rows, popup, anchor, R.drawable.ic_home_settings, "Setelan Antarmuka", false, "MQLTV", () -> {
            if (getActivity() instanceof MainActivity) {
                ((MainActivity) getActivity()).openSettings();
            }
        });

        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int popupWidth = Math.max(minWidth, Math.min(panel.getMeasuredWidth(), Math.round(340f * density)));
        popup.setWidth(popupWidth);

        // Drop-in animation (CleanYourTV style) aligned to the right edge of the anchor pill
        int xoff = anchor.getWidth() - popupWidth;
        int yoff = Math.round(10f * density);
        panel.setAlpha(0f);
        panel.setPivotY(0f);
        panel.setScaleY(0.92f);
        panel.setTranslationY(-8f * density);
        popup.showAsDropDown(anchor, xoff, yoff);
        panel.animate()
                .alpha(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                .start();

        rows.post(() -> {
            if (rows.getChildCount() > 0) {
                rows.getChildAt(0).requestFocus();
            }
        });
    }

    private View addQuickSettingRow(
            android.widget.LinearLayout rows,
            android.widget.PopupWindow popup,
            View anchor,
            int iconRes,
            String title,
            boolean showDot,
            @Nullable String statusText,
            Runnable action) {
        View row = LayoutInflater.from(rows.getContext()).inflate(R.layout.item_input, rows, false);
        ImageView icon = row.findViewById(R.id.icon);
        TextView titleView = row.findViewById(R.id.title);
        View dot = row.findViewById(R.id.dot);
        TextView status = row.findViewById(R.id.status);

        if (icon != null) {
            icon.setImageResource(iconRes);
            icon.setColorFilter(0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
        }
        if (titleView != null) titleView.setText(title);
        if (dot != null) dot.setVisibility(showDot ? View.VISIBLE : View.GONE);
        if (status != null) {
            if (statusText != null && !statusText.trim().isEmpty()) {
                status.setText(statusText);
                status.setVisibility(View.VISIBLE);
            } else {
                status.setVisibility(View.GONE);
            }
        }

        row.setOnFocusChangeListener((v, hasFocus) -> {
            if (icon != null) {
                icon.setColorFilter(hasFocus ? 0xFF111111 : 0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
            }
        });

        row.setOnClickListener(v -> {
            popup.dismiss();
            if (action != null) action.run();
        });

        row.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
            int idx = rows.indexOfChild(v);
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP && idx == 0) {
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN && idx == rows.getChildCount() - 1) {
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) {
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_SETTINGS || keyCode == android.view.KeyEvent.KEYCODE_MENU) {
                popup.dismiss();
                if (anchor != null) anchor.requestFocus();
                return true;
            }
            return false;
        });

        rows.addView(row);
        return row;
    }

    private void setupPillFocus(View view, Runnable onClick, Runnable onFocus) {
        if (view == null) return;
        if (onClick != null) {
            view.setOnClickListener(v -> onClick.run());
        }
        view.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) {
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT && v == networkPill) {
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT && v == profileButton) {
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) {
                restoreAllFocusability();
                int count = appsAdapter != null ? appsAdapter.getAppsCount() : 0;
                if (count > 0) {
                    int target = (lastSelectedAppIndex >= 0 && lastSelectedAppIndex < Math.min(4, count))
                            ? lastSelectedAppIndex : 0;
                    syncAppsFocusState(target);
                    if (appsList != null) {
                        RecyclerView.ViewHolder vh = appsList.findViewHolderForAdapterPosition(target);
                        if (vh != null && vh.itemView != null && vh.itemView.requestFocus()) {
                            return true;
                        }
                    }
                    requestFocusToApp(target);
                    return true;
                }
                return true;
            }
            return false;
        });
        view.setOnFocusChangeListener((v, hasFocus) -> {
            float s = hasFocus ? 1.08f : 1.0f;
            float z = hasFocus ? 8f : 0f;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                v.animate().scaleX(s).scaleY(s).translationZ(z).setDuration(120).start();
            } else {
                v.animate().scaleX(s).scaleY(s).setDuration(120).start();
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View child = vg.getChildAt(i);
                    if (child instanceof ImageView) {
                        ((ImageView) child).setColorFilter(hasFocus ? 0xFF121212 : 0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
                    } else if (child instanceof TextView) {
                        ((TextView) child).setTextColor(hasFocus ? 0xFF121212 : 0xFFFFFFFF);
                    }
                }
            }
            if (hasFocus) {
                if (glass != null) {
                    glass.hide();
                }
                if (onFocus != null) {
                    onFocus.run();
                }
            }
        });
    }

    private void moveGlassToCard(View cardView, int accentColor) {
        if (cardView == null || glass == null || rootLayout == null) return;
        if (scrollContainer != null && scrollContainer.getVisibility() != View.VISIBLE) return;
        if (!cardView.isShown()) return;
        if (cardView.getWidth() == 0 || cardView.getHeight() == 0) {
            cardView.post(() -> moveGlassToCard(cardView, accentColor));
            return;
        }

        float cardW = cardView.getWidth();
        float cardH = cardView.getHeight();
        float centerX;
        float centerY;

        if (rootLayout instanceof ViewGroup) {
            try {
                android.graphics.Rect r = new android.graphics.Rect(0, 0, cardView.getWidth(), cardView.getHeight());
                ((ViewGroup) rootLayout).offsetDescendantRectToMyCoords(cardView, r);
                centerX = r.exactCenterX();
                centerY = r.exactCenterY();
            } catch (IllegalArgumentException ignored) {
                int[] rootLoc = new int[2];
                rootLayout.getLocationOnScreen(rootLoc);
                int[] cardLoc = new int[2];
                cardView.getLocationOnScreen(cardLoc);
                centerX = cardLoc[0] + (cardW * cardView.getScaleX()) / 2f - rootLoc[0];
                centerY = cardLoc[1] + (cardH * cardView.getScaleY()) / 2f - rootLoc[1];
            }
        } else {
            int[] rootLoc = new int[2];
            rootLayout.getLocationOnScreen(rootLoc);
            int[] cardLoc = new int[2];
            cardView.getLocationOnScreen(cardLoc);
            centerX = cardLoc[0] + (cardW * cardView.getScaleX()) / 2f - rootLoc[0];
            centerY = cardLoc[1] + (cardH * cardView.getScaleY()) / 2f - rootLoc[1];
        }

        float density = getResources().getDisplayMetrics().density;
        float pad = 6f * density;
        float scale = 1.10f;
        float targetW = cardW * scale + 2 * pad;
        float targetH = cardH * scale + 2 * pad;
        float targetX = centerX - targetW / 2f;
        float targetY = centerY - targetH / 2f;

        glass.moveTo(targetX, targetY, targetW, targetH, accentColor);
    }

    public void updateHero(String kicker, String title, String subtitle, int accentColor) {
        if (heroTitle != null && title != null) {
            heroTitle.setText(title);
        }
        if (heroSubtitle != null && subtitle != null) {
            heroSubtitle.setText(subtitle);
        }
        if (heroKicker != null && kicker != null) {
            heroKicker.setText(kicker);
        }
        if (heroKickerBar != null) {
            try {
                heroKickerBar.getBackground().setColorFilter(accentColor, android.graphics.PorterDuff.Mode.SRC_IN);
            } catch (Exception ignored) {
            }
        }
        if (ambientHelper != null) {
            ambientHelper.setGlowColor(accentColor);
        }
    }

    private void updateHeaderTime() {
        if (headerTime == null) return;
        try {
            Date now = TimeSync.getDate();
            boolean use24h = getContext() == null || LauncherPrefs.isClock24Hour(getContext());
            SimpleDateFormat fmt = new SimpleDateFormat(use24h ? "HH:mm" : "h:mm a", Locale.getDefault());
            String s = fmt.format(now);
            headerTime.setText(s != null ? s : "");

            if (headerDate != null) {
                SimpleDateFormat dateFmt = new SimpleDateFormat("EEEE, d MMMM", Locale.getDefault());
                String dateStr = dateFmt.format(now);
                headerDate.setText(dateStr != null ? dateStr.toUpperCase(Locale.getDefault()) : "");
            }

            if (greetingText != null) {
                java.util.Calendar cal = java.util.Calendar.getInstance();
                cal.setTime(now);
                int hour = cal.get(java.util.Calendar.HOUR_OF_DAY);
                String greeting;
                if (hour >= 4 && hour < 11) {
                    greeting = "SELAMAT PAGI";
                } else if (hour >= 11 && hour < 15) {
                    greeting = "SELAMAT SIANG";
                } else if (hour >= 15 && hour < 18) {
                    greeting = "SELAMAT SORE";
                } else {
                    greeting = "SELAMAT MALAM";
                }
                greetingText.setText(greeting);
            }
        } catch (Exception ignored) {
        }
    }

    private void updateNetworkIcon(Context appContext) {
        if (headerNet == null) return;

        ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo ni = null;
        try {
            if (cm != null) ni = cm.getActiveNetworkInfo();
        } catch (Exception ignored) {
        }

        if (ni == null || !ni.isConnected()) {
            headerNet.setVisibility(View.GONE);
            if (headerNetLabel != null) headerNetLabel.setText("OFFLINE");
            return;
        }

        int type = ni.getType();
        if (type == ConnectivityManager.TYPE_ETHERNET) {
            headerNet.setVisibility(View.VISIBLE);
            headerNet.setImageResource(R.drawable.ic_mql_ethernet);
            if (headerNetLabel != null) headerNetLabel.setText("ETHERNET");
        } else if (type == ConnectivityManager.TYPE_WIFI) {
            headerNet.setVisibility(View.VISIBLE);
            headerNet.setImageResource(R.drawable.ic_mql_wifi);
            if (headerNetLabel != null) headerNetLabel.setText("WI-FI");
        } else {
            headerNet.setVisibility(View.GONE);
            if (headerNetLabel != null) headerNetLabel.setText("CONNECTED");
        }
    }

    private void syncHomePlaylistData(Context appContext) {
        if (appContext == null) return;
        if (!AuthPrefs.isLoggedIn(appContext)) {
            if (recentTitle != null) recentTitle.setVisibility(View.GONE);
            if (recentList != null) recentList.setVisibility(View.GONE);
            return;
        }
        executeBackground(() -> {
            if (!AuthPrefs.isLoggedIn(appContext)) return;
            List<Channel> instant = PlaylistRepository.getCachedInstant(appContext);
            if (!instant.isEmpty()) {
                applyChannelsToHomeUi(appContext, instant, false);
                PlaylistRepository.revalidateIfStaleAsync(appContext);
            } else {
                List<Channel> loaded = new PlaylistRepository().loadForUser(appContext);
                applyChannelsToHomeUi(appContext, loaded, true);
            }
        });
    }

    private void applyChannelsToHomeUi(Context appContext, @Nullable List<Channel> rawChannels, boolean allowEmptyRetry) {
        List<Channel> channels = rawChannels != null ? rawChannels : new ArrayList<>();
        int liveCount = 0;
        for (Channel c : channels) {
            if (c == null) continue;
            String g = c.getGroupTitle();
            if (g == null || !g.toLowerCase(Locale.US).contains("radio")) {
                liveCount++;
            }
        }

        final int finalLiveCount = liveCount;
        if (finalLiveCount > 0) {
            latestLiveSubtitle = "+" + finalLiveCount + " Saluran";
            sCachedLiveSubtitle = latestLiveSubtitle;
        }

        final boolean showRecentPref = LauncherPrefs.isShowRecentChannels(appContext);
        final List<Channel> recent = showRecentPref
                ? RecentChannelsStore.loadSyncedWithPlaylist(appContext, channels)
                : new ArrayList<>();

        mainHandler.post(() -> {
            if (!isAdded() || getContext() == null) return;

            if (finalLiveCount > 0 && appsList != null && appsList.hasFocus() && lastSelectedAppIndex == 0) {
                updateHero("MQLTV · LIVE ENTERTAINMENT", "MQL TV", "+" + finalLiveCount + " Saluran TV Tersedia", 0xFF8B5CF6);
            }

            if (recentAdapter != null) {
                if (!showRecentPref) {
                    if (recentTitle != null) recentTitle.setVisibility(View.GONE);
                    if (recentList != null) recentList.setVisibility(View.GONE);
                } else {
                    boolean has = recent != null && !recent.isEmpty();
                    if (recentTitle != null) recentTitle.setVisibility(has ? View.VISIBLE : View.GONE);
                    if (recentList != null) recentList.setVisibility(has ? View.VISIBLE : View.GONE);
                    recentAdapter.submit(has ? recent : new ArrayList<>());
                    if (has && lastSelectedCardPosition == RECENT_ROW_POSITION) {
                        if (recentList != null && !recentList.hasFocus() && (getView() == null || getView().findFocus() == null || getView().findFocus().getParent() == recentList)) {
                            requestFocusToRecent(lastSelectedRecentUrl, lastSelectedRecentIndex);
                        }
                    }
                }
            }

            if (channels.isEmpty() && allowEmptyRetry && emptyCountsRetryAttempt < 3
                    && !PlaylistRepository.isFresh(appContext)) {
                emptyCountsRetryAttempt++;
                long delayMs = emptyCountsRetryAttempt == 1 ? 4000L : (emptyCountsRetryAttempt == 2 ? 8000L : 15000L);
                if (emptyCountsRetryRunnable != null) {
                    mainHandler.removeCallbacks(emptyCountsRetryRunnable);
                }
                emptyCountsRetryRunnable = () -> {
                    if (isAdded() && getContext() != null) {
                        syncHomePlaylistData(appContext);
                    }
                };
                mainHandler.postDelayed(emptyCountsRetryRunnable, delayMs);
            } else if (!channels.isEmpty()) {
                emptyCountsRetryAttempt = 0;
                if (emptyCountsRetryRunnable != null) {
                    mainHandler.removeCallbacks(emptyCountsRetryRunnable);
                    emptyCountsRetryRunnable = null;
                }
            }
        });
    }

    private void requestLiveTvFocus() {
        requestFocusToCard(LIVE_TV_CARD_POSITION);
    }

    private void requestFocusToCard(int position) {
        if (cardsList == null) return;

        cardsList.post(() -> {
            if (cardsList == null) return;
            if (position < 0) return;
            cardsList.scrollToPosition(position);
            requestCardFocusWithRetry(position, 0);
        });
    }

    private void requestCardFocusWithRetry(int position, int attempt) {
        if (cardsList == null) return;
        RecyclerView.ViewHolder vh = cardsList.findViewHolderForAdapterPosition(position);
        boolean focused = false;
        if (vh != null && vh.itemView != null) {
            focused = vh.itemView.requestFocus();
        }
        if (focused) {
            // Re-enable header controls after focus is stable on the selected card.
            mainHandler.postDelayed(() -> restoreAllFocusability(), 120);
            return;
        }
        if (attempt >= 6) {
            mainHandler.postDelayed(() -> restoreAllFocusability(), 120);
            return;
        }
        cardsList.postDelayed(() -> requestCardFocusWithRetry(position, attempt + 1), 24);
    }

    private void setHeaderButtonsFocusable(boolean focusable) {
        if (networkPill != null) {
            networkPill.setFocusable(focusable);
            networkPill.setFocusableInTouchMode(focusable);
        }
        if (settingsButton != null) {
            settingsButton.setFocusable(focusable);
            settingsButton.setFocusableInTouchMode(focusable);
        }
        if (profileButton != null) {
            profileButton.setFocusable(focusable);
            profileButton.setFocusableInTouchMode(focusable);
        }
    }

    private void lockFocusForRestoration(int targetRowPosition) {
        setHeaderButtonsFocusable(targetRowPosition == SETTINGS_BUTTON_POSITION || targetRowPosition == NATIVE_SETTINGS_BUTTON_POSITION || targetRowPosition == PROFILE_BUTTON_POSITION);
        if (cardsList != null) {
            cardsList.setDescendantFocusability(targetRowPosition == LIVE_TV_CARD_POSITION || targetRowPosition == RADIO_CARD_POSITION ? ViewGroup.FOCUS_AFTER_DESCENDANTS : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        if (appsList != null) {
            appsList.setDescendantFocusability(targetRowPosition == APPS_ROW_POSITION ? ViewGroup.FOCUS_AFTER_DESCENDANTS : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        if (recentList != null) {
            recentList.setDescendantFocusability(targetRowPosition == RECENT_ROW_POSITION ? ViewGroup.FOCUS_AFTER_DESCENDANTS : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
    }

    private void restoreAllFocusability() {
        setHeaderButtonsFocusable(true);
        if (cardsList != null) cardsList.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        if (appsList != null) appsList.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        if (recentList != null) recentList.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
    }

    private void syncHomeFocusState(int position) {
        lastSelectedCardPosition = position;
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setHomeFocusPosition(position);
        }
    }

    private void syncAppsFocusState(int index) {
        lastSelectedCardPosition = APPS_ROW_POSITION;
        lastSelectedAppIndex = Math.max(0, index);
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setHomeAppsFocus(lastSelectedAppIndex);
        }
    }

    private void syncRecentFocusState(@Nullable String url, int index) {
        lastSelectedCardPosition = RECENT_ROW_POSITION;
        lastSelectedRecentUrl = url;
        lastSelectedRecentIndex = Math.max(0, index);
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setHomeRecentFocus(lastSelectedRecentUrl, lastSelectedRecentIndex);
        }
    }

    private void syncFocusFromCurrentView() {
        View root = getView();
        if (root == null) return;

        View focused = root.findFocus();
        if (focused == null) return;

        if (focused == settingsButton) {
            syncHomeFocusState(SETTINGS_BUTTON_POSITION);
            return;
        }
        if (focused == networkPill) {
            syncHomeFocusState(NATIVE_SETTINGS_BUTTON_POSITION);
            return;
        }
        if (focused == profileButton) {
            syncHomeFocusState(PROFILE_BUTTON_POSITION);
            return;
        }

        if (cardsList != null) {
            RecyclerView.ViewHolder vh = cardsList.findContainingViewHolder(focused);
            if (vh != null) {
                int pos = vh.getBindingAdapterPosition();
                if (pos == LIVE_TV_CARD_POSITION || pos == RADIO_CARD_POSITION) {
                    syncHomeFocusState(pos);
                }
            }
        }

        if (appsList != null) {
            RecyclerView.ViewHolder vh = appsList.findContainingViewHolder(focused);
            if (vh != null) {
                int pos = vh.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) {
                    syncAppsFocusState(pos);
                }
            }
        }

        if (recentList != null) {
            RecyclerView.ViewHolder vh = recentList.findContainingViewHolder(focused);
            if (vh != null) {
                int pos = vh.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION && recentAdapter != null) {
                    // Prefer URL for stability when the recent list order changes.
                    // If we can't resolve URL, keep index.
                    String url = null;
                    try {
                        // We don't have direct accessors; URL will be updated by adapter callbacks in most cases.
                        url = lastSelectedRecentUrl;
                    } catch (Exception ignored) {
                    }
                    syncRecentFocusState(url, pos);
                }
            }
        }
    }

    @Override
    public void onDestroy() {
        syncFocusFromCurrentView();
        super.onDestroy();
        if (adapter != null) adapter.release();
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        mainHandler.removeCallbacksAndMessages(null);
        if (playlistListener != null) {
            PlaylistRepository.removeListener(playlistListener);
            playlistListener = null;
        }
        if (wallpaperListener != null) {
            LauncherWallpaper.removeListener(wallpaperListener);
            wallpaperListener = null;
        }
        if (adapter != null) adapter.release();
        headerTime = null;
        headerNet = null;
    }

    private void loadLauncherApps(Context appContext) {
        if (appsAdapter == null) return;

        executeBackground(() -> {
            PackageManager pm = appContext.getPackageManager();
            List<LauncherAppEntry> all = queryAllLaunchableApps(pm, appContext);
            allLaunchableAppsCache = all;
            sCachedAllApps = all;

            // Load pinned (user selected). If empty, seed with a few system apps.
            List<String> pinned = PinnedAppsStore.load(appContext);
            if (pinned.isEmpty() && !PinnedAppsStore.isInitialized(appContext)) {
                pinned = seedDefaultSystemApps(appContext, all);
            }

            List<LauncherAppEntry> row = new ArrayList<>();
            // Live TV as #1 App Tile
            row.add(LauncherAppEntry.createLiveTvEntry(appContext, latestLiveSubtitle));

            java.util.Set<String> seenPinnedPackages = new java.util.HashSet<>();
            for (String flat : pinned) {
                ComponentName cn = ComponentName.unflattenFromString(flat);
                if (cn == null) continue;
                String pkg = cn.getPackageName();
                if (pkg == null || pkg.equals(appContext.getPackageName())) continue;
                if (!seenPinnedPackages.add(pkg)) continue;
                LauncherAppEntry e = findByComponent(all, cn);
                if (e != null) row.add(e);
            }
            sCachedAppRow = new ArrayList<>(row);

            mainHandler.post(() -> {
                if (!isAdded() || getContext() == null) return;
                boolean wasEmpty = appsAdapter != null && appsAdapter.getAppsCount() == 0;
                boolean changed = appsAdapter != null && appsAdapter.submit(row);
                // Jika terakhir user berada di baris Apps, pastikan fokus dikembalikan (kecuali sedang membuka App Library)
                if (lastSelectedCardPosition == APPS_ROW_POSITION && appLibraryDialog == null) {
                    int targetIdx = lastSelectedAppIndex;
                    if (targetIdx < 0 || targetIdx >= row.size()) targetIdx = 0;
                    if (wasEmpty || changed || appsList == null || !appsList.hasFocus()) {
                        lockFocusForRestoration(APPS_ROW_POSITION);
                        requestFocusToApp(targetIdx);
                    }
                }
            });
        });
    }

    private void applyWallpaperDim(Context appContext) {
        View root = getView();
        if (root == null || appContext == null) return;
        View dimView = root.findViewById(R.id.launcher_wallpaper_dim);
        View wpView = root.findViewById(R.id.launcher_wallpaper);
        int level = LauncherPrefs.getWallpaperDimLevel(appContext);
        if (dimView != null) {
            dimView.setAlpha(level == LauncherPrefs.WALLPAPER_DIM_LIGHT ? 0.50f : 1.0f);
        }
        if (wpView != null && wpView.getAlpha() > 0f) {
            wpView.setAlpha(level == LauncherPrefs.WALLPAPER_DIM_DARK ? 0.55f : 1.0f);
        }
    }

    private void loadRecentLive(Context appContext) {
        syncHomePlaylistData(appContext);
    }

    private void showAppLibrary(Context appContext) {
        if (getActivity() == null) return;
        if (appLibraryDialog != null) {
            appLibraryDialog.close();
            appLibraryDialog = null;
        }
        if (quickSettingsPopup != null && quickSettingsPopup.isShowing()) {
            quickSettingsPopup.dismiss();
        }
        if (tileMenuPopup != null && tileMenuPopup.isShowing()) {
            tileMenuPopup.dismiss();
        }

        View header = getView() != null ? getView().findViewById(R.id.launcher_header) : null;
        View scroll = getView() != null ? getView().findViewById(R.id.launcher_scroll) : null;

        if (glass != null) {
            glass.hide();
        }
        if (header != null) header.setVisibility(View.INVISIBLE);
        if (scroll != null) scroll.setVisibility(View.INVISIBLE);

        appLibraryDialog = new AppLibraryDialog(getActivity(), () -> {
            loadLauncherApps(appContext);
        }, () -> {
            boolean launchedExternal = appLibraryDialog != null && appLibraryDialog.hasLaunchedExternalApp();
            appLibraryDialog = null;
            if (header != null) header.setVisibility(View.VISIBLE);
            if (scroll != null) scroll.setVisibility(View.VISIBLE);
            if (glass != null) {
                glass.hide();
            }
            if (!launchedExternal) {
                focusLibrary();
            }
        });
        appLibraryDialog.show();
    }

    private void focusLibrary() {
        if (appsAdapter == null || appsList == null) return;
        if (scrollContainer != null) {
            scrollContainer.smoothScrollTo(0, appsList.getBottom() + 300);
        }
        int position = appsAdapter.getItemCount() - 1;
        RecyclerView.ViewHolder holder = appsList.findViewHolderForAdapterPosition(position);
        if (holder != null && holder.itemView != null) {
            View btn = holder.itemView.findViewById(R.id.btnLibrary);
            if (btn != null) {
                btn.requestFocus();
                return;
            }
        }
        appsList.postDelayed(() -> {
            if (appsList == null || appsAdapter == null) return;
            RecyclerView.ViewHolder h = appsList.findViewHolderForAdapterPosition(appsAdapter.getItemCount() - 1);
            if (h != null && h.itemView != null) {
                View btn = h.itemView.findViewById(R.id.btnLibrary);
                if (btn != null) btn.requestFocus();
            }
        }, 120);
    }

    private void onAppLibraryUp() {
        int count = appsAdapter != null ? appsAdapter.getAppsCount() : 0;
        if (count == 0) return;
        int lastRowStart = ((count - 1) / 4) * 4;
        int target = Math.min(lastRowStart + (lastSelectedAppIndex % 4), count - 1);
        requestFocusToApp(target);
    }

    private void showAddAppDialog(Context appContext) {
        executeBackground(() -> {
            PackageManager pm = appContext.getPackageManager();
            List<LauncherAppEntry> all = allLaunchableAppsCache != null ? allLaunchableAppsCache : queryAllLaunchableApps(pm, appContext);

            List<String> pinned = PinnedAppsStore.load(appContext);

            // Only show "external" apps by default: non-system.
            List<LauncherAppEntry> candidates = new ArrayList<>();
            for (LauncherAppEntry e : all) {
                if (e == null || e.component == null) continue;
                if (appContext.getPackageName().equals(e.component.getPackageName())) continue;
                if (pinned.contains(e.component.flattenToString())) continue;

                boolean isSystem = false;
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(e.component.getPackageName(), 0);
                    isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                } catch (Exception ignored) {
                }
                if (!isSystem) {
                    candidates.add(e);
                }
            }

            // If no external apps found, fall back to any not pinned.
            if (candidates.isEmpty()) {
                for (LauncherAppEntry e : all) {
                    if (e == null || e.component == null) continue;
                    if (appContext.getPackageName().equals(e.component.getPackageName())) continue;
                    if (pinned.contains(e.component.flattenToString())) continue;
                    candidates.add(e);
                }
            }

            mainHandler.post(() -> {
                if (getActivity() == null) return;
                if (candidates.isEmpty()) {
                    Toast.makeText(getContext(), "Tidak ada app untuk ditambahkan", Toast.LENGTH_SHORT).show();
                    return;
                }

                android.app.Dialog dialog = new android.app.Dialog(getActivity(), android.R.style.Theme_Translucent_NoTitleBar);
                dialog.setContentView(R.layout.dialog_add_app);

                RecyclerView rv = dialog.findViewById(R.id.dialog_add_app_list);
                // Menambahkan 4 kolom dengan margin bawah 14dp di setiap item
                rv.setLayoutManager(new androidx.recyclerview.widget.GridLayoutManager(appContext, 4));
                rv.addItemDecoration(new RecyclerView.ItemDecoration() {
                    @Override
                    public void getItemOffsets(@NonNull android.graphics.Rect outRect, @NonNull View view, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
                        outRect.bottom = Math.round(14 * getResources().getDisplayMetrics().density);
                    }
                });

                LauncherAppsAdapter dialogAdapter = new LauncherAppsAdapter(new LauncherAppsAdapter.Listener() {
                    @Override
                    public void onAppClicked(LauncherAppEntry entry) {
                        try {
                            if (entry != null && entry.component != null) {
                                PinnedAppsStore.add(appContext, entry.component.flattenToString());
                                loadLauncherApps(appContext);
                                dialog.dismiss();
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onAppLongPressed(LauncherAppEntry entry, int position, View cardView) {
                    }

                    @Override
                    public void onAddClicked() {
                    }

                    @Override
                    public void onAppFocused(LauncherAppEntry entry, int position, View cardView) {
                    }
                });
                
                rv.setAdapter(dialogAdapter);
                dialogAdapter.submit(candidates);

                dialog.show();
            });
        });
    }

    private void showTileMenu(Context appContext, LauncherAppEntry entry, int position, View cardView) {
        if (getContext() == null || entry == null || entry.component == null || cardView == null) return;
        if (tileMenuPopup != null && tileMenuPopup.isShowing()) {
            tileMenuPopup.dismiss();
            return;
        }

        if (glass != null) {
            glass.hide();
        }

        float density = getResources().getDisplayMetrics().density;
        ViewGroup root = (rootLayout instanceof ViewGroup) ? (ViewGroup) rootLayout : null;
        View panel = LayoutInflater.from(getContext()).inflate(R.layout.popup_inputs, root, false);
        android.widget.LinearLayout rows = panel.findViewById(R.id.rows);

        final boolean[] actionExecuted = {false};

        int minWidth = Math.round(220f * density);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                panel, minWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setAnimationStyle(0);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            popup.setElevation(12f * density);
        }
        popup.setOnDismissListener(() -> {
            if (tileMenuPopup == popup) {
                tileMenuPopup = null;
            }
            if (!actionExecuted[0] && !reordering && !dockEditing) {
                focusTileAfterEdit(position);
            }
        });
        tileMenuPopup = popup;

        final String key = entry.component.flattenToString();
        final String pkg = entry.component.getPackageName();
        final boolean inDock = position < 4;

        addTileMenuRow(rows, panel, popup, actionExecuted,
                inDock ? "Ganti dengan aplikasi lain" : "Tambah ke dock",
                () -> startDockEditFor(appContext, key, inDock));
        addTileMenuRow(rows, panel, popup, actionExecuted, "Pindahkan",
                () -> startMoveFor(appContext, key));
        addTileMenuRow(rows, panel, popup, actionExecuted, "Hapus dari Beranda",
                () -> removeAppFromHome(appContext, key, position));
        addTileMenuRow(rows, panel, popup, actionExecuted, "Info aplikasi",
                () -> {
                    if (getContext() != null && pkg != null) {
                        SystemSettings.appInfo(getContext(), pkg);
                    }
                });

        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int w = Math.max(minWidth, panel.getMeasuredWidth());
        int h = panel.getMeasuredHeight();
        popup.setWidth(w);

        int[] loc = new int[2];
        cardView.getLocationOnScreen(loc);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int pad24 = Math.round(24f * density);
        int pad10 = Math.round(10f * density);

        int x = loc[0] + (cardView.getWidth() - w) / 2;
        x = Math.max(pad24, Math.min(x, screenW - w - pad24));
        int yBelow = loc[1] + cardView.getHeight() + pad10;
        int yAbove = loc[1] - h - pad10;
        boolean above = yBelow + h > screenH - pad24 && yAbove >= pad24;
        int y = above ? yAbove : yBelow;

        panel.setAlpha(0f);
        panel.setPivotY(above ? h : 0f);
        panel.setScaleY(0.92f);
        panel.setTranslationY(above ? Math.round(8f * density) : -Math.round(8f * density));
        if (rootLayout != null) {
            popup.showAtLocation(rootLayout, android.view.Gravity.NO_GRAVITY, x, y);
        } else {
            popup.showAsDropDown(cardView);
        }
        panel.animate()
                .alpha(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(200)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                .start();

        rows.post(() -> {
            if (rows.getChildCount() > 0) {
                rows.getChildAt(0).requestFocus();
            }
        });
    }

    private View addTileMenuRow(
            android.widget.LinearLayout rows,
            View panel,
            android.widget.PopupWindow popup,
            boolean[] actionExecuted,
            String title,
            Runnable action) {
        View row = LayoutInflater.from(rows.getContext()).inflate(R.layout.item_input, rows, false);
        View icon = row.findViewById(R.id.icon);
        View dot = row.findViewById(R.id.dot);
        View status = row.findViewById(R.id.status);
        if (icon != null) icon.setVisibility(View.GONE);
        if (dot != null) dot.setVisibility(View.GONE);
        if (status != null) status.setVisibility(View.GONE);

        TextView titleView = row.findViewById(R.id.title);
        if (titleView != null) titleView.setText(title);

        Runnable executeCloseAndAction = () -> {
            actionExecuted[0] = true;
            panel.animate()
                    .alpha(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(120)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator(1.4f))
                    .withEndAction(() -> {
                        try {
                            popup.dismiss();
                        } catch (Exception ignored) {}
                        if (action != null) action.run();
                    })
                    .start();
        };

        row.setOnClickListener(v -> executeCloseAndAction.run());

        final boolean[] pressed = {false};
        row.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER
                    || keyCode == android.view.KeyEvent.KEYCODE_ENTER
                    || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    pressed[0] = true;
                } else if (event.getAction() == android.view.KeyEvent.ACTION_UP && pressed[0]) {
                    pressed[0] = false;
                    executeCloseAndAction.run();
                    return true;
                }
            }
            if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
            int idx = rows.indexOfChild(v);
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP && idx == 0) return true;
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN && idx == rows.getChildCount() - 1) return true;
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) return true;
            return false;
        });

        rows.addView(row);
        return row;
    }

    private void removeAppFromHome(Context appContext, String key, int position) {
        if (appsAdapter == null) return;
        int currentPos = appsAdapter.positionOfKey(key);
        if (currentPos < 0) currentPos = position;
        int countBefore = appsAdapter.getAppsCount();
        if (currentPos < 1 || currentPos >= countBefore) return;

        // Persist to store asynchronously in background
        executeBackground(() -> {
            List<String> list = PinnedAppsStore.load(appContext);
            int idx = list.indexOf(key);
            if (idx >= 0) {
                list.remove(idx);
                PinnedAppsStore.save(appContext, list);
            }
        });

        // Determine target focus index before removing
        int countAfter = countBefore - 1;
        final int targetFocus;
        if (currentPos < countAfter) {
            targetFocus = currentPos;
        } else {
            targetFocus = Math.max(0, countAfter - 1);
        }

        // Animate item removal in adapter
        appsAdapter.removeItem(currentPos);
        sCachedAppRow = appsAdapter.getItemsSnapshot();
        lastSelectedAppIndex = targetFocus;
        syncAppsFocusState(targetFocus);

        // Smoothly transfer focus to targetFocus without any scroll jump or bounce
        if (targetFocus < 4 && currentPos < 4 && scrollContainer != null) {
            scrollContainer.smoothScrollTo(0, 0);
        }
        if (appsList != null) {
            appsList.post(() -> {
                if (appsList == null || appsAdapter == null) return;
                RecyclerView.ViewHolder vh = appsList.findViewHolderForAdapterPosition(targetFocus);
                if (vh != null && vh.itemView != null) {
                    vh.itemView.requestFocus();
                    View card = vh.itemView.findViewById(R.id.launcher_app_tile);
                    if (card == null) card = vh.itemView;
                    LauncherAppEntry entry = appsAdapter.getEntryAt(targetFocus);
                    int color = entry != null ? LauncherAppsAdapter.colorFromEntry(entry) : 0xFF3B82F6;
                    moveGlassToCard(card, color);
                } else {
                    requestFocusToApp(targetFocus);
                }
            });
        }
    }

    private void saveCurrentPinnedOrder(Context appContext) {
        if (appsAdapter == null) return;
        sCachedAppRow = appsAdapter.getItemsSnapshot();
        final List<String> pinned = appsAdapter.getPinnedKeys();
        executeBackground(() -> PinnedAppsStore.save(appContext, pinned));
    }

    private void startDockEdit(Context appContext) {
        if (appsAdapter == null) return;
        if (appsAdapter.getAppsCount() <= 4) {
            Toast.makeText(getContext(), "Tambahkan aplikasi di baris ke-2 terlebih dahulu", Toast.LENGTH_SHORT).show();
            return;
        }
        if (reordering) endReorder(appContext, false);
        dockEditing = true;
        dockEditSlot = -1;
        dockEditAppKey = null;
        appsAdapter.setEditVisualState(null, true, -1, null);
        if (scrollContainer != null) scrollContainer.smoothScrollTo(0, 0);
        focusTileAfterEdit(1);
        Toast.makeText(getContext(),
                "Pilih posisi di baris 1 yang ingin diganti lalu tekan OK. Kembali untuk keluar.",
                Toast.LENGTH_LONG).show();
    }

    private void startDockEditFor(Context appContext, String key, boolean inDock) {
        if (appsAdapter == null) return;
        int pos = appsAdapter.positionOfKey(key);
        if (pos < 1) return;
        if (inDock && appsAdapter.getAppsCount() <= 4) {
            Toast.makeText(getContext(), "Tambahkan aplikasi di baris ke-2 terlebih dahulu", Toast.LENGTH_SHORT).show();
            return;
        }
        if (reordering) endReorder(appContext, false);
        dockEditing = true;
        if (inDock) {
            dockEditSlot = pos;
            dockEditAppKey = null;
            appsAdapter.setEditVisualState(null, true, dockEditSlot, null);
            focusTileAfterEdit(4);
            Toast.makeText(getContext(),
                    "Sekarang pilih aplikasi untuk ditempatkan di sana lalu tekan OK. Kembali untuk membatalkan.",
                    Toast.LENGTH_LONG).show();
        } else {
            dockEditSlot = -1;
            dockEditAppKey = key;
            appsAdapter.setEditVisualState(null, true, -1, dockEditAppKey);
            if (scrollContainer != null) scrollContainer.smoothScrollTo(0, 0);
            focusTileAfterEdit(1);
            Toast.makeText(getContext(),
                    "Pilih posisi dock (baris 1) untuk aplikasi ini lalu tekan OK. Kembali untuk membatalkan.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void endDockEdit() {
        if (!dockEditing) return;
        dockEditing = false;
        dockEditSlot = -1;
        dockEditAppKey = null;
        if (appsAdapter != null) {
            appsAdapter.setEditVisualState(null, false, -1, null);
        }
    }

    private void swapIntoDock(Context appContext, int slot, int pos) {
        if (appsAdapter == null) return;
        if (slot < 1 || slot >= 4) return;
        if (pos < 1 || pos >= appsAdapter.getAppsCount() || pos == slot) return;
        appsAdapter.swap(slot, pos);
        saveCurrentPinnedOrder(appContext);
    }

    private void toggleReorder(Context appContext) {
        if (reordering) {
            endReorder(appContext, true);
        } else {
            if (dockEditing) endDockEdit();
            if (appsAdapter == null || appsAdapter.getAppsCount() <= 1) return;
            int target = Math.max(1, lastSelectedAppIndex);
            if (target >= appsAdapter.getAppsCount()) target = 1;
            String key = appsAdapter.keyAt(target);
            if (key != null && !"__livetv__".equals(key)) {
                startMoveFor(appContext, key);
            }
        }
    }

    private void startMoveFor(Context appContext, String key) {
        if (appsAdapter == null || key == null) return;
        if (dockEditing) endDockEdit();
        int pos = appsAdapter.positionOfKey(key);
        if (pos < 1) return;
        reordering = true;
        movingKey = key;
        appsAdapter.setEditVisualState(movingKey, false, -1, null);
        if (glass != null) {
            glass.setAccent(REORDER_ACCENT);
        }
        focusTileAfterEdit(pos);
        Toast.makeText(getContext(),
                "Gunakan arah panah untuk memindahkan aplikasi. Tekan OK untuk selesai.",
                Toast.LENGTH_LONG).show();
    }

    private void endReorder(Context appContext, boolean save) {
        if (!reordering) return;
        int currentPos = (appsAdapter != null && movingKey != null)
                ? appsAdapter.positionOfKey(movingKey) : lastSelectedAppIndex;
        reordering = false;
        movingKey = null;
        if (appsAdapter != null) {
            appsAdapter.setEditVisualState(null, false, -1, null);
        }
        if (save) {
            saveCurrentPinnedOrder(appContext);
        }
        if (currentPos >= 0) {
            focusTileAfterEdit(currentPos);
        }
    }

    private boolean moveBy(int keyCode) {
        if (appsAdapter == null || movingKey == null) return false;
        int from = appsAdapter.positionOfKey(movingKey);
        if (from < 1) return false;
        int count = appsAdapter.getAppsCount();
        int to = from;
        switch (keyCode) {
            case android.view.KeyEvent.KEYCODE_DPAD_LEFT:
                to = from - 1;
                break;
            case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:
                to = from + 1;
                break;
            case android.view.KeyEvent.KEYCODE_DPAD_UP:
                to = from - 4;
                if (from == 4 && to == 0) {
                    to = 1; // Kolom pertama baris 2 naik ke slot dock pertama setelah Live TV
                }
                break;
            case android.view.KeyEvent.KEYCODE_DPAD_DOWN:
                to = from + 4;
                if (to >= count && from < ((count - 1) / 4) * 4) {
                    to = count - 1;
                }
                break;
            default:
                return false;
        }
        if (to < 1 || to >= count || to == from) {
            return true;
        }
        appsAdapter.move(from, to);
        focusTileAfterEdit(to);
        return true;
    }

    private boolean handleTileKeyInEditMode(Context appContext, int position, int keyCode, android.view.KeyEvent event) {
        if (!reordering && !dockEditing) return false;
        boolean isOk = keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == android.view.KeyEvent.KEYCODE_ENTER
                || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER;
        boolean isBack = keyCode == android.view.KeyEvent.KEYCODE_BACK
                || keyCode == android.view.KeyEvent.KEYCODE_ESCAPE;
        boolean isDpad = keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP
                || keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN;

        if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) {
            return isOk || isBack || (reordering && isDpad);
        }

        if (dockEditing) {
            // Jangan biarkan fokus naik ke header atau turun ke Library saat mode edit dock
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP && position < 4) {
                return true;
            }
            if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT && position == 1) {
                return true;
            }
            if (dockEditAppKey != null && keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN && position < 4) {
                return true;
            }
            if (isOk) {
                ignoreClickUntilMs = android.os.SystemClock.uptimeMillis() + 350L;
                if (position == 0) {
                    Toast.makeText(getContext(), "Posisi Live TV terkunci, pilih posisi di sebelahnya", Toast.LENGTH_SHORT).show();
                    focusTileAfterEdit(1);
                    return true;
                }
                if (dockEditAppKey != null) {
                    if (position >= 1 && position < 4) {
                        int appPos = appsAdapter != null ? appsAdapter.positionOfKey(dockEditAppKey) : -1;
                        endDockEdit();
                        if (appPos >= 4) {
                            swapIntoDock(appContext, position, appPos);
                        }
                        focusTileAfterEdit(position);
                    }
                    return true;
                }
                if (dockEditSlot < 0) {
                    if (position >= 1 && position < 4) {
                        dockEditSlot = position;
                        if (appsAdapter != null) {
                            appsAdapter.setEditVisualState(null, true, dockEditSlot, null);
                        }
                        focusTileAfterEdit(4);
                        Toast.makeText(getContext(),
                                "Sekarang pilih aplikasi untuk ditempatkan di sana lalu tekan OK.",
                                Toast.LENGTH_LONG).show();
                    }
                    return true;
                } else {
                    int slot = dockEditSlot;
                    endDockEdit();
                    if (position != slot && position >= 1) {
                        swapIntoDock(appContext, slot, position);
                    }
                    focusTileAfterEdit(slot);
                    return true;
                }
            }
            if (isBack) {
                if (dockEditAppKey != null) {
                    int appPos = appsAdapter != null ? appsAdapter.positionOfKey(dockEditAppKey) : 1;
                    endDockEdit();
                    focusTileAfterEdit(appPos >= 0 ? appPos : 1);
                } else if (dockEditSlot >= 0) {
                    int slot = dockEditSlot;
                    endDockEdit();
                    focusTileAfterEdit(slot);
                } else {
                    endDockEdit();
                    focusTileAfterEdit(1);
                }
                return true;
            }
            return false;
        }

        if (reordering) {
            if (isDpad && movingKey != null) {
                return moveBy(keyCode);
            }
            if (isOk || isBack) {
                ignoreClickUntilMs = android.os.SystemClock.uptimeMillis() + 350L;
                endReorder(appContext, true);
                return true;
            }
        }
        return false;
    }

    public boolean handleBackPressed() {
        if (getContext() == null) return false;
        Context appContext = getContext().getApplicationContext();
        if (dockEditing) {
            int target = 1;
            if (dockEditAppKey != null && appsAdapter != null) {
                int p = appsAdapter.positionOfKey(dockEditAppKey);
                if (p >= 0) target = p;
            } else if (dockEditSlot >= 0) {
                target = dockEditSlot;
            }
            endDockEdit();
            focusTileAfterEdit(target);
            return true;
        }
        if (reordering) {
            endReorder(appContext, true);
            return true;
        }
        return false;
    }

    private void focusTileAfterEdit(int index) {
        if (appsList == null || appsAdapter == null) return;
        final int count = appsAdapter.getAppsCount();
        if (count <= 0) return;
        final int target = Math.max(0, Math.min(index, count - 1));
        syncAppsFocusState(target);
        if (target < 4 && scrollContainer != null) {
            scrollContainer.smoothScrollTo(0, 0);
        }
        appsList.post(() -> {
            if (appsList == null || appsAdapter == null) return;
            appsList.scrollToPosition(target);
            RecyclerView.ViewHolder vh = appsList.findViewHolderForAdapterPosition(target);
            if (vh != null && vh.itemView != null) {
                if (!vh.itemView.hasFocus()) {
                    vh.itemView.requestFocus();
                }
                View card = vh.itemView.findViewById(R.id.launcher_app_tile);
                if (card == null) card = vh.itemView;
                LauncherAppEntry entry = appsAdapter.getEntryAt(target);
                final int color = reordering ? REORDER_ACCENT
                        : (entry != null ? LauncherAppsAdapter.colorFromEntry(entry) : 0xFF3B82F6);
                moveGlassToCard(card, color);
            } else {
                requestFocusToApp(target);
            }
        });
    }

    private static List<String> seedDefaultSystemApps(Context appContext, List<LauncherAppEntry> all) {
        List<String> pinned = new ArrayList<>();
        if (all == null) return pinned;
        PackageManager pm = appContext.getPackageManager();

        // Prioritize essential streaming apps and settings first.
        String[] preferredPkgs = {
            "com.google.android.youtube.tv",
            "com.liskovsoft.videomanager",
            "com.vidio.android.tv",
            "com.tencent.qqlivei18n",
            "com.android.settings"
        };
        for (String pkg : preferredPkgs) {
            for (LauncherAppEntry e : all) {
                if (e != null && e.component != null && pkg.equals(e.component.getPackageName())) {
                    String flat = e.component.flattenToString();
                    if (!pinned.contains(flat)) {
                        pinned.add(flat);
                    }
                    break;
                }
            }
        }

        // Add remaining system apps up to 6.
        for (LauncherAppEntry e : all) {
            if (e == null || e.component == null) continue;
            if (appContext.getPackageName().equals(e.component.getPackageName())) continue;
            if (pinned.contains(e.component.flattenToString())) continue;

            boolean isSystem = false;
            try {
                ApplicationInfo ai = pm.getApplicationInfo(e.component.getPackageName(), 0);
                isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            } catch (Exception ignored) {
            }
            if (isSystem) {
                pinned.add(e.component.flattenToString());
                if (pinned.size() >= 6) break;
            }
        }

        if (!pinned.isEmpty()) {
            PinnedAppsStore.save(appContext, pinned);
        }
        return pinned;
    }

    private static LauncherAppEntry findByComponent(List<LauncherAppEntry> all, ComponentName cn) {
        if (all == null || cn == null) return null;
        for (LauncherAppEntry e : all) {
            if (e != null && cn.equals(e.component)) return e;
        }
        String pkg = cn.getPackageName();
        if (pkg != null) {
            for (LauncherAppEntry e : all) {
                if (e != null && e.component != null && pkg.equals(e.component.getPackageName())) {
                    return e;
                }
            }
        }
        return null;
    }

    @SuppressLint("QueryPermissionsNeeded")
    private static List<LauncherAppEntry> queryAllLaunchableApps(PackageManager pm, Context ctx) {
        List<LauncherAppEntry> out = new ArrayList<>();
        if (pm == null || ctx == null) return out;

        // Query LEANBACK_LAUNCHER first (so Android TV native activities & banners take priority), then LAUNCHER.
        List<ResolveInfo> resolved = new ArrayList<>();
        try {
            Intent i2 = new Intent(Intent.ACTION_MAIN);
            i2.addCategory("android.intent.category.LEANBACK_LAUNCHER");
            resolved.addAll(pm.queryIntentActivities(i2, 0));
        } catch (Exception ignored) {
        }
        try {
            Intent i1 = new Intent(Intent.ACTION_MAIN);
            i1.addCategory(Intent.CATEGORY_LAUNCHER);
            resolved.addAll(pm.queryIntentActivities(i1, 0));
        } catch (Exception ignored) {
        }

        // Dedup by package name so apps with both LAUNCHER and LEANBACK_LAUNCHER activities don't duplicate banners.
        java.util.Set<String> seenPackages = new java.util.HashSet<>();
        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || ctx.getPackageName().equals(pkg)) continue;
            if (!seenPackages.add(pkg)) continue;
            try {
                LauncherAppEntry e = LauncherAppEntry.fromResolveInfo(ri, pm);
                if (e.icon == null && e.banner == null) continue;
                out.add(e);
            } catch (Exception ignored) {
            }
        }

        // Sort by label (avoid List.sort for Android 4.x compatibility).
        java.util.Collections.sort(out, (a, b) -> {
            String la = a != null && a.label != null ? a.label : "";
            String lb = b != null && b.label != null ? b.label : "";
            return la.compareToIgnoreCase(lb);
        });

        return out;
    }

    @Override
    public void onCardClicked(LauncherCard card) {
        if (card == null) return;
        // Save which card was clicked for focus restore on resume
        if (card.getDestination() == NavDestination.LIVE_TV) {
            syncHomeFocusState(LIVE_TV_CARD_POSITION);
        } else if (card.getDestination() == NavDestination.SHOWS) {
            syncHomeFocusState(RADIO_CARD_POSITION);
        }
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).navigateTo(card.getDestination());
        }
    }

    @Override
    public void onCardFocused(LauncherCard card) {
        if (card == null) return;
        if (card.getDestination() == NavDestination.LIVE_TV) {
            syncHomeFocusState(LIVE_TV_CARD_POSITION);
            updateHero("MQLTV · LIVE ENTERTAINMENT", "MQL TV", card.getSubtitle() != null ? card.getSubtitle() : "+5000 Saluran TV Lokal & Internasional", 0xFF8B5CF6);
        } else if (card.getDestination() == NavDestination.SHOWS) {
            syncHomeFocusState(RADIO_CARD_POSITION);
            updateHero("MQLTV · DIGITAL AUDIO", "INTERNET RADIOS", card.getSubtitle() != null ? card.getSubtitle() : "Radio Streaming Saluran Lokal & Global", 0xFF06B6D4);
        }
    }
}
