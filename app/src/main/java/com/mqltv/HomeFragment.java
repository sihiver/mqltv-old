package com.mqltv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class HomeFragment extends Fragment {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private HomeSectionAdapter adapter;
    private ProgressBar progress;
    private TextView errorText;

    private volatile List<Channel> lastChannels;
    private int emptyRetryCount = 0;
    private final PlaylistRepository.Listener playlistListener = updated -> {
        if (!isAdded() || getContext() == null) return;
        final Context appContext = getContext().getApplicationContext();
        executor.execute(() -> {
            lastChannels = updated;
            final List<HomeSection> sections = buildSections(appContext, updated);
            mainHandler.post(() -> {
                if (adapter == null) return;
                setLoading(false);
                if (!sections.isEmpty() && errorText != null) {
                    errorText.setVisibility(View.GONE);
                }
                adapter.submit(sections);
            });
        });
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_home, container, false);
        final Context appContext = v.getContext().getApplicationContext();

        progress = v.findViewById(R.id.home_progress);
        errorText = v.findViewById(R.id.home_error);

        RecyclerView list = v.findViewById(R.id.home_sections);
        list.setLayoutManager(new LinearLayoutManager(v.getContext(), RecyclerView.VERTICAL, false));
        adapter = new HomeSectionAdapter();
        list.setAdapter(adapter);

        PlaylistRepository.addListener(playlistListener);
        load(appContext);
        return v;
    }

    @SuppressLint("SetTextI18n")
    private void load(Context appContext) {
        setLoading(true);
        executor.execute(() -> {
            List<Channel> channels = PlaylistRepository.getCachedInstant(appContext);
            if (!channels.isEmpty()) {
                PlaylistRepository.revalidateIfStaleAsync(appContext);
            } else {
                channels = new PlaylistRepository().loadForUser(appContext);
            }
            RecentChannelsStore.pruneAgainstPlaylist(appContext, channels);

            lastChannels = channels;
            List<HomeSection> sections = buildSections(appContext, channels);

            mainHandler.post(() -> {
                if (adapter == null) return;
                setLoading(false);
                if (sections.isEmpty()) {
                    if (emptyRetryCount < 3 && !PlaylistRepository.isFresh(appContext)) {
                        emptyRetryCount++;
                        if (errorText != null) {
                            errorText.setText("Playlist kosong — memuat ulang otomatis...");
                            errorText.setVisibility(View.VISIBLE);
                        }
                        mainHandler.postDelayed(() -> {
                            if (isAdded() && (lastChannels == null || lastChannels.isEmpty())) {
                                load(appContext);
                            }
                        }, emptyRetryCount * 4000L);
                    } else if (errorText != null) {
                        errorText.setText("Tidak ada saluran tersedia.");
                        errorText.setVisibility(View.VISIBLE);
                    }
                } else {
                    emptyRetryCount = 0;
                    if (errorText != null) errorText.setVisibility(View.GONE);
                }
                adapter.submit(sections);
            });
        });
    }

    private void setLoading(boolean loading) {
        if (progress != null) progress.setVisibility(loading ? View.VISIBLE : View.GONE);
        if (errorText != null && loading) errorText.setVisibility(View.GONE);
    }

    private static List<HomeSection> buildSections(Context appContext, List<Channel> channels) {
        List<HomeSection> result = new ArrayList<>();
        if (channels == null || channels.isEmpty()) return result;

        List<Channel> recent = RecentChannelsStore.filterByPlaylist(
                RecentChannelsStore.load(appContext), channels);
        if (recent != null && !recent.isEmpty()) {
            result.add(new HomeSection("Recent", recent));
        } else {
            int recentCount = Math.min(5, channels.size());
            result.add(new HomeSection("Recent", new ArrayList<>(channels.subList(0, recentCount))));
        }

        Map<String, List<Channel>> byGroup = new LinkedHashMap<>();
        for (Channel c : channels) {
            String group = c.getGroupTitle();
            if (group == null || group.trim().isEmpty()) group = "Other";
            List<Channel> list = byGroup.get(group);
            if (list == null) {
                list = new ArrayList<>();
                byGroup.put(group, list);
            }
            list.add(c);
        }

        for (Map.Entry<String, List<Channel>> e : byGroup.entrySet()) {
            if (!"Other".equals(e.getKey())) {
                result.add(new HomeSection(e.getKey(), e.getValue()));
            }
        }
        if (byGroup.containsKey("Other")) {
            result.add(new HomeSection("Other", byGroup.get("Other")));
        }
        return result;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        PlaylistRepository.removeListener(playlistListener);
        mainHandler.removeCallbacksAndMessages(null);
        adapter = null;
        progress = null;
        errorText = null;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (adapter == null) return;
        Context appContext = requireContext().getApplicationContext();
        PlaylistRepository.revalidateIfStaleAsync(appContext);
        List<Channel> snapshot = lastChannels;
        if (snapshot == null || snapshot.isEmpty()) return;
        adapter.submit(buildSections(appContext, snapshot));
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }
}
