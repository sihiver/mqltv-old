package com.mqltv;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class RecentChannelsStore {
    private static final String PREFS = "mqltv_recent";
    private static final String KEY = "recent_channels";
    private static final int MAX = 6;

    private RecentChannelsStore() {
    }

    public static void record(Context context, Channel channel) {
        if (context == null || channel == null) return;
        if (channel.getId() == 0 && TextUtils.isEmpty(channel.getTitle())) return;

        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        JSONArray arr;
        try {
            arr = new JSONArray(sp.getString(KEY, "[]"));
        } catch (Exception e) {
            arr = new JSONArray();
        }

        JSONArray out = new JSONArray();

        out.put(toJson(channel));

        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject o = arr.getJSONObject(i);
                if (o == null) continue;
                int id = o.optInt("id", 0);
                if (channel.getId() == id && id != 0) continue;
                if (id == 0 && channel.getTitle() != null && channel.getTitle().equals(o.optString("title", ""))) continue;
                out.put(o);
            } catch (Exception ignored) {
            }
            if (out.length() >= MAX) break;
        }

        sp.edit().putString(KEY, out.toString()).apply();
    }

    public static List<Channel> load(Context context) {
        return loadRaw(context);
    }

    /**
     * Returns recent channels that still exist in the current playlist.
     * Also removes stale entries from persistent storage.
     */
    public static List<Channel> loadSyncedWithPlaylist(Context context, @Nullable List<Channel> playlist) {
        List<Channel> recent = loadRaw(context);
        if (playlist == null || playlist.isEmpty()) {
            // Jangan hapus recent channels jika playlist gagal diambil atau kosong sementara (offline/booting)
            return recent;
        }
        List<Channel> filtered = filterByPlaylist(recent, playlist);
        if (hasChanges(recent, filtered)) {
            saveAll(context, filtered);
        }
        return filtered;
    }

    /** Drops recent entries that are no longer in the playlist and persists fresh metadata. */
    public static void pruneAgainstPlaylist(Context context, @Nullable List<Channel> playlist) {
        loadSyncedWithPlaylist(context, playlist);
    }

    public static void clear(Context context) {
        if (context == null) return;
        context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY)
                .apply();
    }

    public static List<Channel> filterByPlaylist(List<Channel> recent, List<Channel> playlist) {
        List<Channel> out = new ArrayList<>();
        if (recent == null || recent.isEmpty()) return out;
        if (playlist == null || playlist.isEmpty()) return out;

        java.util.Map<String, Channel> playlistMap = buildPlaylistMap(playlist);
        for (Channel c : recent) {
            if (c == null) continue;
            String key = channelIdentityKey(c);
            if (key != null) {
                Channel fresh = playlistMap.get(key);
                if (fresh != null) {
                    out.add(fresh);
                }
            }
        }
        return out;
    }

    private static boolean hasChanges(List<Channel> before, List<Channel> after) {
        if (before.size() != after.size()) return true;
        for (int i = 0; i < before.size(); i++) {
            Channel a = before.get(i);
            Channel b = after.get(i);
            if (a == null || b == null) return true;
            if (a.getId() != b.getId()) return true;
            if (!nullToEmpty(a.getTitle()).equals(nullToEmpty(b.getTitle()))) return true;
            if (!nullToEmpty(a.getLogoUrl()).equals(nullToEmpty(b.getLogoUrl()))) return true;
            if (!nullToEmpty(a.getGroupTitle()).equals(nullToEmpty(b.getGroupTitle()))) return true;
        }
        return false;
    }

    private static List<Channel> loadRaw(Context context) {
        List<Channel> list = new ArrayList<>();
        if (context == null) return list;

        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONArray arr;
        try {
            arr = new JSONArray(sp.getString(KEY, "[]"));
        } catch (Exception e) {
            return list;
        }

        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject o = arr.getJSONObject(i);
                Channel c = fromJson(o);
                if (c != null) list.add(c);
            } catch (Exception ignored) {
            }
        }
        return list;
    }

    private static void saveAll(Context context, List<Channel> channels) {
        if (context == null) return;
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONArray out = new JSONArray();
        if (channels != null) {
            for (Channel c : channels) {
                if (c == null) continue;
                out.put(toJson(c));
            }
        }
        sp.edit().putString(KEY, out.toString()).apply();
    }

    /** Same identity rules as {@link PlaylistRepository} dedup keys. */
    @Nullable
    private static String channelIdentityKey(Channel c) {
        if (c == null) return null;
        if (c.getId() > 0) return "id:" + c.getId();
        String title = c.getTitle();
        if (title != null && !title.trim().isEmpty()) {
            return "t:" + title.trim().toLowerCase(Locale.US);
        }
        return null;
    }

    private static java.util.Map<String, Channel> buildPlaylistMap(List<Channel> playlist) {
        java.util.Map<String, Channel> map = new java.util.HashMap<>();
        for (Channel c : playlist) {
            String key = channelIdentityKey(c);
            if (key != null && !map.containsKey(key)) {
                map.put(key, c);
            }
        }
        return map;
    }

    private static JSONObject toJson(Channel c) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", c.getId());
            o.put("title", nullToEmpty(c.getTitle()));
            o.put("logo", nullToEmpty(c.getLogoUrl()));
            o.put("group", nullToEmpty(c.getGroupTitle()));
            o.put("isLive", c.isLive());
            o.put("viewerCount", c.getViewerCount());
            o.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        return o;
    }

    private static Channel fromJson(JSONObject o) {
        if (o == null) return null;
        String title = o.optString("title", "");
        if (TextUtils.isEmpty(title)) return null;

        int id = o.optInt("id", 0);
        String url = o.optString("url", "");
        String logo = o.optString("logo", "");
        String group = o.optString("group", "");
        boolean isLive = o.optBoolean("isLive", false);
        int viewerCount = o.optInt("viewerCount", 0);

        Channel c = new Channel(id, title, group, logo, isLive, viewerCount);
        c.setUrl(url);
        return c;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
