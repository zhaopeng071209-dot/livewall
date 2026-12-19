package com.baba.livewall;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 壁纸视频轮播队列。
 *
 * 数据只存视频文件名，不复制文件；每条视频的倍速 / 帧率 / 画质 / 构图仍写在
 * MediaLibrary 自己的 sidecar 上。桌面和锁屏各自挂一份队列、各自一个播放位置。
 *
 * 循环规则不再由用户选：
 *   挂了非空播放列表 → 列表循环（播完接下一个，末尾回第一个）
 *   没挂播放列表     → 当前单条视频自身循环
 */
public final class VideoPlaylistStore {

    private static final String PREF = "livewall_video_playlists";
    private static final String KEY_JSON = "playlists_json";
    private static final String KEY_DESK_LIST = "desk_video_playlist";
    private static final String KEY_LOCK_LIST = "lock_video_playlist";
    private static final String KEY_DESK_INDEX = "desk_video_index";
    private static final String KEY_LOCK_INDEX = "lock_video_index";

    public static final class Clip {
        public String name = "";
        public long added;
    }

    public static final class Playlist {
        public String id = "";
        public String name = "";
        public long updated;
        public final List<Clip> clips = new ArrayList<>();

        public int size() { return clips.size(); }

        public Clip clipAt(int index) {
            if (index < 0 || index >= clips.size()) return null;
            return clips.get(index);
        }

        public int indexOf(String fileName) {
            if (fileName == null || fileName.isEmpty()) return -1;
            for (int i = 0; i < clips.size(); i++) {
                if (fileName.equals(clips.get(i).name)) return i;
            }
            return -1;
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append(clips.size()).append(" 个");
            int shown = 0;
            for (Clip c : clips) {
                if (shown >= 3) { sb.append(" …"); break; }
                sb.append(shown == 0 ? "：" : " / ").append(c.name);
                shown++;
            }
            return sb.toString();
        }
    }

    private VideoPlaylistStore() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /* ===================== 队列 ===================== */

    public static synchronized List<Playlist> list(Context ctx) {
        List<Playlist> out = new ArrayList<>();
        String json = prefs(ctx).getString(KEY_JSON, "");
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Playlist p = new Playlist();
                p.id = o.optString("id", "");
                p.name = o.optString("name", "未命名播放列表");
                p.updated = o.optLong("updated", 0);
                JSONArray clips = o.optJSONArray("clips");
                if (clips != null) {
                    for (int k = 0; k < clips.length(); k++) {
                        Object item = clips.opt(k);
                        String n = "";
                        long added = 0;
                        if (item instanceof JSONObject) {
                            n = ((JSONObject) item).optString("name", "");
                            added = ((JSONObject) item).optLong("added", 0);
                        } else if (item instanceof String) {
                            n = (String) item;
                        }
                        if (n != null && !n.trim().isEmpty()) {
                            Clip c = new Clip();
                            c.name = n;
                            c.added = added;
                            p.clips.add(c);
                        }
                    }
                }
                if (!p.id.isEmpty()) out.add(p);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static synchronized Playlist find(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        for (Playlist p : list(ctx)) if (id.equals(p.id)) return p;
        return null;
    }

    public static synchronized Playlist create(Context ctx, String name) {
        List<Playlist> all = list(ctx);
        Playlist p = new Playlist();
        p.id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        p.name = cleanName(name, "播放列表 " + (all.size() + 1));
        p.updated = System.currentTimeMillis();
        all.add(p);
        write(ctx, all);
        return p;
    }

    public static synchronized boolean rename(Context ctx, String id, String name) {
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (!p.id.equals(id)) continue;
            String n = name == null ? "" : name.trim();
            if (n.isEmpty()) return false;
            p.name = n.length() > 24 ? n.substring(0, 24) : n;
            p.updated = System.currentTimeMillis();
            write(ctx, all);
            return true;
        }
        return false;
    }

    public static synchronized void remove(Context ctx, String id) {
        List<Playlist> all = list(ctx);
        boolean hit = false;
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).id.equals(id)) {
                all.remove(i);
                hit = true;
            }
        }
        if (!hit) return;
        write(ctx, all);
        if (id.equals(slotPlaylistId(ctx, false))) clearSlotPlaylist(ctx, false);
        if (id.equals(slotPlaylistId(ctx, true))) clearSlotPlaylist(ctx, true);
    }

    public static synchronized boolean addClip(Context ctx, String id, String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) return false;
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (!p.id.equals(id)) continue;
            if (p.indexOf(fileName) >= 0) return false;
            Clip c = new Clip();
            c.name = fileName;
            c.added = System.currentTimeMillis();
            p.clips.add(c);
            p.updated = System.currentTimeMillis();
            write(ctx, all);
            return true;
        }
        return false;
    }

    public static synchronized boolean removeClip(Context ctx, String id, String fileName) {
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (!p.id.equals(id)) continue;
            int idx = p.indexOf(fileName);
            if (idx < 0) return false;
            p.clips.remove(idx);
            p.updated = System.currentTimeMillis();
            write(ctx, all);
            if (slotPlaylistId(ctx, false).equals(id) && slotIndex(ctx, false) >= p.size()) {
                setSlotIndex(ctx, false, Math.max(0, p.size() - 1));
            }
            if (slotPlaylistId(ctx, true).equals(id) && slotIndex(ctx, true) >= p.size()) {
                setSlotIndex(ctx, true, Math.max(0, p.size() - 1));
            }
            return true;
        }
        return false;
    }

    public static synchronized boolean moveClip(Context ctx, String id, String fileName, int delta) {
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (!p.id.equals(id)) continue;
            int idx = p.indexOf(fileName);
            int to = idx + delta;
            if (idx < 0 || to < 0 || to >= p.size()) return false;
            Clip c = p.clips.remove(idx);
            p.clips.add(to, c);
            p.updated = System.currentTimeMillis();
            write(ctx, all);
            return true;
        }
        return false;
    }

    /* ===================== 桌面 / 锁屏挂载 ===================== */

    private static String listKey(boolean lock) {
        return lock ? KEY_LOCK_LIST : KEY_DESK_LIST;
    }

    private static String indexKey(boolean lock) {
        return lock ? KEY_LOCK_INDEX : KEY_DESK_INDEX;
    }

    public static String slotPlaylistId(Context ctx, boolean lock) {
        return prefs(ctx).getString(listKey(lock), "");
    }

    public static Playlist slotPlaylist(Context ctx, boolean lock) {
        return find(ctx, slotPlaylistId(ctx, lock));
    }

    public static void setSlotPlaylist(Context ctx, boolean lock, String playlistId) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (playlistId == null || playlistId.isEmpty()) {
            e.remove(listKey(lock));
            e.remove(indexKey(lock));
        } else {
            e.putString(listKey(lock), playlistId);
            e.putInt(indexKey(lock), 0);
        }
        e.apply();
    }

    public static void clearSlotPlaylist(Context ctx, boolean lock) {
        setSlotPlaylist(ctx, lock, null);
    }

    public static int slotIndex(Context ctx, boolean lock) {
        return prefs(ctx).getInt(indexKey(lock), 0);
    }

    public static void setSlotIndex(Context ctx, boolean lock, int index) {
        prefs(ctx).edit().putInt(indexKey(lock), Math.max(0, index)).apply();
    }

    /** 当前该播的视频；没挂队列 / 队列为空返回 null（引擎回退到单条素材指针） */
    public static Clip currentClip(Context ctx, boolean lock) {
        Playlist p = slotPlaylist(ctx, lock);
        if (p == null || p.size() == 0) return null;
        int idx = slotIndex(ctx, lock);
        if (idx < 0 || idx >= p.size()) {
            idx = 0;
            setSlotIndex(ctx, lock, 0);
        }
        return p.clipAt(idx);
    }

    public static boolean isLast(Context ctx, boolean lock) {
        Playlist p = slotPlaylist(ctx, lock);
        if (p == null || p.size() == 0) return true;
        return slotIndex(ctx, lock) >= p.size() - 1;
    }

    /** 下一个 / 上一个；挂了播放列表就首尾回绕 */
    public static synchronized Clip step(Context ctx, boolean lock, int dir) {
        Playlist p = slotPlaylist(ctx, lock);
        if (p == null || p.size() == 0) return null;
        int n = p.size();
        int idx = slotIndex(ctx, lock);
        if (idx < 0 || idx >= n) idx = 0;
        int next = idx + (dir >= 0 ? 1 : -1);
        if (next >= n) {
            next = 0;
        } else if (next < 0) {
            next = n - 1;
        }
        setSlotIndex(ctx, lock, next);
        return p.clipAt(next);
    }

    private static String cleanName(String name, String def) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) n = def;
        return n.length() > 24 ? n.substring(0, 24) : n;
    }

    private static void write(Context ctx, List<Playlist> all) {
        try {
            JSONArray arr = new JSONArray();
            for (Playlist p : all) {
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("name", p.name);
                o.put("updated", p.updated);
                JSONArray clips = new JSONArray();
                for (Clip c : p.clips) {
                    JSONObject co = new JSONObject();
                    co.put("name", c.name);
                    co.put("added", c.added);
                    clips.put(co);
                }
                o.put("clips", clips);
                arr.put(o);
            }
            prefs(ctx).edit().putString(KEY_JSON, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }
}
