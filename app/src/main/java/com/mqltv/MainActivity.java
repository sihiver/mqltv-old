package com.mqltv;


import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;

import androidx.fragment.app.FragmentActivity;

public class MainActivity extends FragmentActivity {
    private static final String PREFS_HOME_STATE = "home_state";
    private static final String KEY_FOCUS_POS = "focus_pos";
    private static final String KEY_APPS_INDEX = "apps_index";
    private static final String KEY_RECENT_URL = "recent_url";
    private static final String KEY_RECENT_INDEX = "recent_index";
    
    public static final int REQUEST_CODE_INSTALL_PERMISSION = 1001;

    private NavDestination currentDestination;
    private int homeFocusPosition = 0;
    private int homeAppsIndex = 0;
    private String homeRecentUrl;
    private int homeRecentIndex = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        normalizeTvDensity();
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            restoreHomeState();
        } else {
            homeFocusPosition = 4;
            homeAppsIndex = 0;
            persistHomeState();
        }

        setContentView(R.layout.activity_main);

        if (savedInstanceState == null) {
            showDestination(NavDestination.HOME);

            // If launched after login with a target destination, navigate there.
            String dest = getIntent() != null ? getIntent().getStringExtra(LoginActivity.EXTRA_AFTER_LOGIN_DEST) : null;
            if (LoginActivity.DEST_LIVE_TV.equals(dest)) {
                getIntent().removeExtra(LoginActivity.EXTRA_AFTER_LOGIN_DEST);
                showDestination(NavDestination.LIVE_TV);
            }
        }
        
        // Cek update saat aplikasi pertama kali berjalan
        AppUpdater.checkForUpdates(this);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);

        String dest = intent != null ? intent.getStringExtra(LoginActivity.EXTRA_AFTER_LOGIN_DEST) : null;
        if (LoginActivity.DEST_LIVE_TV.equals(dest)) {
            intent.removeExtra(LoginActivity.EXTRA_AFTER_LOGIN_DEST);
            homeFocusPosition = 4;
            homeAppsIndex = 0;
            persistHomeState();
            showDestination(NavDestination.LIVE_TV);
            return;
        }

        boolean authChanged = intent != null && intent.getBooleanExtra(LoginActivity.EXTRA_AUTH_CHANGED, false);
        if (authChanged) {
            intent.removeExtra(LoginActivity.EXTRA_AUTH_CHANGED);
            homeFocusPosition = 4;
            homeAppsIndex = 0;
            persistHomeState();
            androidx.fragment.app.Fragment f = getSupportFragmentManager().findFragmentById(R.id.content_container);
            if (f instanceof LauncherFragment) {
                currentDestination = NavDestination.HOME;
                ((LauncherFragment) f).refreshAfterAuthChange();
            } else {
                currentDestination = null;
                showDestination(NavDestination.HOME);
            }
            return;
        }

        // Normal return to Home (e.g., pressing Home button from YouTube): preserve last focus position.
        androidx.fragment.app.Fragment f = getSupportFragmentManager().findFragmentById(R.id.content_container);
        if (!(f instanceof LauncherFragment)) {
            currentDestination = null;
            showDestination(NavDestination.HOME);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        PresenceReporter.stopExternalPlaybackIfActive(getApplicationContext());
        AccountStatusRefresher.refreshIfDue(this, () -> {
            androidx.fragment.app.Fragment f = getSupportFragmentManager().findFragmentById(R.id.content_container);
            if (f instanceof LauncherFragment && getApplicationContext() != null) {
                ((LauncherFragment) f).updateProfileIcon(getApplicationContext());
            }
        });
        // Cek update (dibatasi 1x setiap 6 jam di dalam fungsi ini)
        AppUpdater.checkForUpdates(this);
    }

    @Override
    protected void onPause() {
        persistHomeState();
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE_INSTALL_PERMISSION) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                if (getPackageManager().canRequestPackageInstalls()) {
                    // Izin berhasil diaktifkan — lanjut instalasi APK
                    AppUpdater.installApk(this);
                }
                // Jika masih belum diizinkan, biarkan user kembali ke dialog update & tekan "Update" lagi
            }
        }
    }

    public void navigateTo(NavDestination destination) {
        if (destination == null) return;
        if (destination == NavDestination.LIVE_TV || destination == NavDestination.SHOWS) {
            if (!LoginGuard.ensureLoggedIn(this, LoginActivity.DEST_LIVE_TV)) {
                return;
            }
        }
        if (destination == NavDestination.LIVE_TV) {
            homeFocusPosition = 4;
            homeAppsIndex = 0;
        } else if (destination == NavDestination.SHOWS) {
            homeFocusPosition = 1;
        }
        persistHomeState();
        showDestination(destination);
    }

    public void openSettings() {
        homeFocusPosition = 2;
        persistHomeState();
        showSettings();
    }

    private String pendingHomeAction = null;

    public void triggerHomeAction(String action) {
        pendingHomeAction = action;
        navigateTo(NavDestination.HOME);
    }

    public String consumePendingHomeAction() {
        String a = pendingHomeAction;
        pendingHomeAction = null;
        return a;
    }

    public void setHomeFocusPosition(int position) {
        homeFocusPosition = position;
        persistHomeState();
    }

    public void setHomeAppsFocus(int index) {
        homeFocusPosition = 4;
        homeAppsIndex = Math.max(0, index);
        persistHomeState();
    }

    public void setHomeRecentFocus(String url, int index) {
        homeFocusPosition = 5;
        homeRecentUrl = url;
        homeRecentIndex = Math.max(0, index);
        persistHomeState();
    }

    private void showPlaceholder(String title) {
        getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.content_container, PlaceholderFragment.newInstance(title))
                .commit();
    }

    private void showSettings() {
        currentDestination = null;
        getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.content_container, new SettingsFragment())
                .runOnCommit(() -> {
                    View root = getWindow().getDecorView();
                    root.post(() -> {
                        View menuHome = root.findViewById(R.id.menu_home);
                        if (menuHome != null) {
                            menuHome.requestFocus();
                        }
                    });
                })
                .commit();
    }

    private void showDestination(NavDestination destination) {
        androidx.fragment.app.Fragment currentFragment = getSupportFragmentManager().findFragmentById(R.id.content_container);
        if (destination == currentDestination) {
            if (destination == NavDestination.HOME && currentFragment instanceof LauncherFragment) return;
            if ((destination == NavDestination.LIVE_TV || destination == NavDestination.SHOWS)
                    && currentFragment instanceof LiveTvFragment) return;
        }

        switch (destination) {
            case HOME:
                currentDestination = destination;
                getSupportFragmentManager().beginTransaction()
                        .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
                        .replace(R.id.content_container, LauncherFragment.newInstance(homeFocusPosition, homeAppsIndex, homeRecentUrl, homeRecentIndex))
                        .commitAllowingStateLoss();
                break;
            case LIVE_TV:
                if (!LoginGuard.ensureLoggedIn(this, LoginActivity.DEST_LIVE_TV)) {
                    return;
                }
                currentDestination = destination;
                // Tidak cek expired saat masuk grid — pengecekan dilakukan saat klik channel.
                getSupportFragmentManager().beginTransaction()
                        .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
                        .replace(R.id.content_container, LiveTvFragment.newInstance(false))
                        .commitAllowingStateLoss();
                break;
            case MOVIES:
                currentDestination = destination;
                showPlaceholder("Movies");
                break;
            case SHOWS:
                if (!LoginGuard.ensureLoggedIn(this, LoginActivity.DEST_LIVE_TV)) {
                    return;
                }
                currentDestination = destination;
                // Tidak cek expired saat masuk grid — pengecekan dilakukan saat klik channel.
                getSupportFragmentManager().beginTransaction()
                        .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
                        .replace(R.id.content_container, LiveTvFragment.newInstance(true))
                        .commitAllowingStateLoss();
                break;
            case LIBRARY:
                currentDestination = destination;
                showPlaceholder("Library");
                break;
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if ((keyCode == android.view.KeyEvent.KEYCODE_SETTINGS || keyCode == android.view.KeyEvent.KEYCODE_MENU)
                && currentDestination == NavDestination.HOME) {
            androidx.fragment.app.Fragment f = getSupportFragmentManager().findFragmentById(R.id.content_container);
            if (f instanceof LauncherFragment && ((LauncherFragment) f).openQuickSettings()) {
                return true;
            }
        }
        if ((keyCode == android.view.KeyEvent.KEYCODE_MENU || keyCode == android.view.KeyEvent.KEYCODE_PROG_GREEN)
                && (currentDestination == NavDestination.LIVE_TV || currentDestination == NavDestination.SHOWS)) {
            androidx.fragment.app.Fragment f = getSupportFragmentManager().findFragmentById(R.id.content_container);
            if (f instanceof LiveTvFragment) {
                ((LiveTvFragment) f).triggerManualRefresh();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        if (currentDestination == NavDestination.HOME) {
            androidx.fragment.app.Fragment f = getSupportFragmentManager().findFragmentById(R.id.content_container);
            if (f instanceof LauncherFragment && ((LauncherFragment) f).handleBackPressed()) {
                return;
            }
        }
        // Launcher-style behavior: don't finish the Home activity.
        if (currentDestination != NavDestination.HOME) {
            showDestination(NavDestination.HOME);
        }
        // At root: ignore back to avoid exiting the Home app.
    }

    private void persistHomeState() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS_HOME_STATE, MODE_PRIVATE);
            sp.edit()
                    .putInt(KEY_FOCUS_POS, homeFocusPosition)
                    .putInt(KEY_APPS_INDEX, homeAppsIndex)
                    .putString(KEY_RECENT_URL, homeRecentUrl)
                    .putInt(KEY_RECENT_INDEX, homeRecentIndex)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private void normalizeTvDensity() {
        try {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int sh = Math.min(dm.widthPixels, dm.heightPixels);
            if (sh > 0) {
                float targetDensity = sh / 540f;
                if (Math.abs(dm.density - targetDensity) > 0.05f) {
                    float scaleFactor = dm.scaledDensity / dm.density;
                    dm.density = targetDensity;
                    dm.scaledDensity = targetDensity * (scaleFactor > 0 ? scaleFactor : 1f);
                    dm.densityDpi = Math.round(targetDensity * 160f);

                    android.util.DisplayMetrics appDm = getApplicationContext().getResources().getDisplayMetrics();
                    appDm.density = dm.density;
                    appDm.scaledDensity = dm.scaledDensity;
                    appDm.densityDpi = dm.densityDpi;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void restoreHomeState() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS_HOME_STATE, MODE_PRIVATE);
            homeFocusPosition = sp.getInt(KEY_FOCUS_POS, 0);
            homeAppsIndex = Math.max(0, sp.getInt(KEY_APPS_INDEX, 0));
            homeRecentUrl = sp.getString(KEY_RECENT_URL, null);
            homeRecentIndex = Math.max(0, sp.getInt(KEY_RECENT_INDEX, 0));
        } catch (Exception ignored) {
            homeFocusPosition = 0;
            homeAppsIndex = 0;
            homeRecentUrl = null;
            homeRecentIndex = 0;
        }
    }
}
