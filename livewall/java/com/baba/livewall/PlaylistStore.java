package com.baba.livewall;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 歌单仓库：多条音频按自定义顺序排成一份歌单，可以建多份、改名、删除。
 *
 * 数据只存"素材文件名"的集合，不复制音频文件 —— 素材本身仍在 MediaLibrary 目录里，
 * 单条音频的音量/音质/倍速/构图等参数照旧写在那条素材自己的 sidecar 上，
 * 歌单只负责"播哪一首、按什么顺序播"，不接管参数。
 *
 * 循环规则不再由用户选：
 *   挂了非空歌单 → 歌单循环（按顺序播下一首，到末尾回第一首）
 *   没挂歌单     → 单曲循环
 * 旧的循环档键保留但不再读取，避免升级后旧配置把行为带回“播完即停”。
 */
public final class PlaylistStore {

    public static final int LOOP_ONE = 1;
    public static final int LOOP_LIST = 2;

    /**
     * 三个"场景"共用一套歌单队列：
     *   SCENE_DESK   = 桌面 BGM 槽
     *   SCENE_LOCK   = 锁屏 BGM 槽
     *   SCENE_PLAYER = 纯音乐播放器（3.29 新增，不绑定壁纸可见性）
     * 老的两参数 boolean 方法仍在，内部转成 DESK / LOCK。
     */
    public static final int SCENE_DESK = 0;
    public static final int SCENE_LOCK = 1;
    public static final int SCENE_PLAYER = 2;

    private static final String PREF = "livewall_playlists";
    private static final String KEY_JSON = "playlists_json";
    private static final String KEY_DESK_LIST = "desk_playlist";
    private static final String KEY_LOCK_LIST = "lock_playlist";
    private static final String KEY_PLAYER_LIST = "player_playlist";
    private static final String KEY_DESK_INDEX = "desk_index";
    private static final String KEY_LOCK_INDEX = "lock_index";
    private static final String KEY_PLAYER_INDEX = "player_index";
    /** 纯音乐模式下没有选歌单时，单独记一首"当前播放" */
    private static final String KEY_PLAYER_SONG = "player_song";

    /** 歌单里的一条音频 */
    public static final class Song {
        public String name = "";
        public long added;
    }

    /** 一份歌单 */
    public static final class Playlist {
        public String id = "";
        public String name = "";
        public long updated;
        public final List<Song> songs = new ArrayList<>();

        public int size() {
            return songs.size();
        }

        public Song songAt(int index) {
            if (index < 0 || index >= songs.size()) return null;
            return songs.get(index);
        }

        public int indexOf(String fileName) {
            if (fileName == null || fileName.isEmpty()) return -1;
            for (int i = 0; i < songs.size(); i++) {
                if (fileName.equals(songs.get(i).name)) return i;
            }
            return -1;
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append(songs.size()).append(" 首");
            int shown = 0;
            for (Song s : songs) {
                if (shown >= 3) {
                    sb.append(" …");
                    break;
                }
                sb.append(shown == 0 ? "：" : " / ");
                sb.append(s.name);
                shown++;
            }
            return sb.toString();
        }
    }

    private PlaylistStore() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /* ===================== 歌单本身 ===================== */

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
                p.name = o.optString("name", "未命名歌单");
                p.updated = o.optLong("updated", 0);
                JSONArray songs = o.optJSONArray("songs");
                if (songs != null) {
                    for (int k = 0; k < songs.length(); k++) {
                        Object item = songs.opt(k);
                        String n = "";
                        long added = 0;
                        if (item instanceof JSONObject) {
                            n = ((JSONObject) item).optString("name", "");
                            added = ((JSONObject) item).optLong("added", 0);
                        } else if (item instanceof String) {
                            n = (String) item;
                        }
                        if (n != null && !n.trim().isEmpty()) {
                            Song s = new Song();
                            s.name = n;
                            s.added = added;
                            p.songs.add(s);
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
        for (Playlist p : list(ctx)) {
            if (id.equals(p.id)) return p;
        }
        return null;
    }

    public static synchronized Playlist create(Context ctx, String name) {
        List<Playlist> all = list(ctx);
        Playlist p = new Playlist();
        p.id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        p.name = cleanName(name, "歌单 " + (all.size() + 1));
        p.updated = System.currentTimeMillis();
        all.add(p);
        write(ctx, all);
        return p;
    }

    public static synchronized boolean rename(Context ctx, String id, String name) {
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (p.id.equals(id)) {
                String n = name == null ? "" : name.trim();
                if (n.isEmpty()) return false;
                p.name = n.length() > 24 ? n.substring(0, 24) : n;
                p.updated = System.currentTimeMillis();
                write(ctx, all);
                return true;
            }
        }
        return false;
    }

    /** 删歌单；音频文件本身不删。正在被桌面/锁屏引用的槽位一并清掉。 */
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

    /* ===================== 歌单内的歌 ===================== */

    /** 往歌单尾部追加一首；已在歌单里就不重复加，返回 false */
    public static synchronized boolean addSong(Context ctx, String id, String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) return false;
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (!p.id.equals(id)) continue;
            if (p.indexOf(fileName) >= 0) return false;
            Song s = new Song();
            s.name = fileName;
            s.added = System.currentTimeMillis();
            p.songs.add(s);
            p.updated = System.currentTimeMillis();
            write(ctx, all);
            return true;
        }
        return false;
    }

    public static synchronized boolean removeSong(Context ctx, String id, String fileName) {
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (!p.id.equals(id)) continue;
            int idx = p.indexOf(fileName);
            if (idx < 0) return false;
            p.songs.remove(idx);
            p.updated = System.currentTimeMillis();
            write(ctx, all);
            // 当前位置往后缩一格，避免越界指到别的歌
            int pos = slotIndex(ctx, false);
            if (slotPlaylistId(ctx, false).equals(id) && pos >= p.size()) {
                setSlotIndex(ctx, false, Math.max(0, p.size() - 1));
            }
            int lpos = slotIndex(ctx, true);
            if (slotPlaylistId(ctx, true).equals(id) && lpos >= p.size()) {
                setSlotIndex(ctx, true, Math.max(0, p.size() - 1));
            }
            int ppos = slotIndex(ctx, SCENE_PLAYER);
            if (slotPlaylistId(ctx, SCENE_PLAYER).equals(id) && ppos >= p.size()) {
                setSlotIndex(ctx, SCENE_PLAYER, Math.max(0, p.size() - 1));
            }
            return true;
        }
        return false;
    }

    /**
     * 素材库删除一条音频时，把它从所有歌单里一并移除。
     * 否则歌单会留下一个指向已删除文件的名字，通知栏点“下一首”时
     * 会 load 失败、player.name 变空，界面显示“待命”。
     */
    public static synchronized boolean removeSongEverywhere(Context ctx, String fileName) {
        if (fileName == null || fileName.isEmpty()) return false;
        List<Playlist> all = list(ctx);
        boolean changed = false;
        for (Playlist p : all) {
            for (int i = p.songs.size() - 1; i >= 0; i--) {
                if (fileName.equals(p.songs.get(i).name)) {
                    p.songs.remove(i);
                    changed = true;
                }
            }
            if (changed) p.updated = System.currentTimeMillis();
        }
        if (!changed) return false;
        write(ctx, all);
        for (int scene = 0; scene <= SCENE_PLAYER; scene++) {
            Playlist now = slotPlaylist(ctx, scene);
            if (now == null) continue;
            int pos = slotIndex(ctx, scene);
            if (pos >= now.size()) {
                setSlotIndex(ctx, scene, Math.max(0, now.size() - 1));
            }
        }
        return true;
    }

    /** 上移 / 下移一首，调整歌单内顺序 */
    public static synchronized boolean moveSong(Context ctx, String id, String fileName, int delta) {
        List<Playlist> all = list(ctx);
        for (Playlist p : all) {
            if (!p.id.equals(id)) continue;
            int idx = p.indexOf(fileName);
            int to = idx + delta;
            if (idx < 0 || to < 0 || to >= p.size()) return false;
            Song s = p.songs.remove(idx);
            p.songs.add(to, s);
            p.updated = System.currentTimeMillis();
            write(ctx, all);
            return true;
        }
        return false;
    }

    /* ===================== 自动循环规则 ===================== */

    public static int loopMode(Context ctx, boolean lock) {
        return loopMode(ctx, lock ? SCENE_LOCK : SCENE_DESK);
    }

    /**
     * 不再读用户设置：挂了非空歌单就是歌单循环，否则单曲循环。
     * 这样“播完即停”和手动三态循环都不再存在。
     */
    public static int loopMode(Context ctx, int scene) {
        Playlist p = slotPlaylist(ctx, scene);
        return p != null && p.size() > 0 ? LOOP_LIST : LOOP_ONE;
    }

    /* ===================== 三个场景各自挂哪份歌单 ===================== */

    private static String listKey(int scene) {
        return scene == SCENE_LOCK ? KEY_LOCK_LIST
                : (scene == SCENE_PLAYER ? KEY_PLAYER_LIST : KEY_DESK_LIST);
    }

    private static String indexKey(int scene) {
        return scene == SCENE_LOCK ? KEY_LOCK_INDEX
                : (scene == SCENE_PLAYER ? KEY_PLAYER_INDEX : KEY_DESK_INDEX);
    }

    public static String slotPlaylistId(Context ctx, boolean lock) {
        return slotPlaylistId(ctx, lock ? SCENE_LOCK : SCENE_DESK);
    }

    public static String slotPlaylistId(Context ctx, int scene) {
        return prefs(ctx).getString(listKey(scene), "");
    }

    public static void clearSlotPlaylist(Context ctx, boolean lock) {
        clearSlotPlaylist(ctx, lock ? SCENE_LOCK : SCENE_DESK);
    }

    public static void clearSlotPlaylist(Context ctx, int scene) {
        SharedPreferences.Editor e = prefs(ctx).edit()
                .remove(listKey(scene))
                .remove(indexKey(scene));
        e.apply();
    }

    /** 挂歌单；传 null / 空串 = 取消挂载，回到单条素材 / 单首选择 */
    public static void setSlotPlaylist(Context ctx, boolean lock, String playlistId) {
        setSlotPlaylist(ctx, lock ? SCENE_LOCK : SCENE_DESK, playlistId);
    }

    public static void setSlotPlaylist(Context ctx, int scene, String playlistId) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (playlistId == null || playlistId.isEmpty()) {
            e.remove(listKey(scene));
            e.remove(indexKey(scene));
        } else {
            e.putString(listKey(scene), playlistId);
            e.putInt(indexKey(scene), 0);
            // 纯音乐模式挂了歌单，就从歌单播，单首选择作废
            if (scene == SCENE_PLAYER) e.remove(KEY_PLAYER_SONG);
        }
        e.apply();
    }

    public static Playlist slotPlaylist(Context ctx, boolean lock) {
        return slotPlaylist(ctx, lock ? SCENE_LOCK : SCENE_DESK);
    }

    public static Playlist slotPlaylist(Context ctx, int scene) {
        return find(ctx, slotPlaylistId(ctx, scene));
    }

    public static int slotIndex(Context ctx, boolean lock) {
        return slotIndex(ctx, lock ? SCENE_LOCK : SCENE_DESK);
    }

    public static int slotIndex(Context ctx, int scene) {
        return prefs(ctx).getInt(indexKey(scene), 0);
    }

    public static void setSlotIndex(Context ctx, boolean lock, int index) {
        setSlotIndex(ctx, lock ? SCENE_LOCK : SCENE_DESK, index);
    }

    public static void setSlotIndex(Context ctx, int scene, int index) {
        prefs(ctx).edit().putInt(indexKey(scene), Math.max(0, index)).apply();
    }

    /** 纯音乐模式没挂歌单时，用户直接选中的那一首 */
    public static String playerSong(Context ctx) {
        return prefs(ctx).getString(KEY_PLAYER_SONG, "");
    }

    public static void setPlayerSong(Context ctx, String fileName) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (fileName == null || fileName.isEmpty()) {
            e.remove(KEY_PLAYER_SONG);
        } else {
            e.putString(KEY_PLAYER_SONG, fileName);
            e.remove(KEY_PLAYER_LIST);
            e.remove(KEY_PLAYER_INDEX);
        }
        e.apply();
    }

    /** 该场景当前该播的那一首；没有挂歌单 / 歌单为空返回 null（PLAYER 模式回退单首选择） */
    public static Song currentSong(Context ctx, boolean lock) {
        return currentSong(ctx, lock ? SCENE_LOCK : SCENE_DESK);
    }

    public static Song currentSong(Context ctx, int scene) {
        Playlist p = slotPlaylist(ctx, scene);
        if (p == null || p.size() == 0) {
            if (scene == SCENE_PLAYER) {
                String single = playerSong(ctx);
                if (single != null && !single.isEmpty()) {
                    Song s = new Song();
                    s.name = single;
                    return s;
                }
            }
            return null;
        }
        int idx = slotIndex(ctx, scene);
        if (idx < 0 || idx >= p.size()) {
            idx = 0;
            setSlotIndex(ctx, scene, 0);
        }
        return p.songAt(idx);
    }

    /** 当前歌单名 + 序号，给面板显示 */
    public static String slotTitle(Context ctx, boolean lock) {
        return slotTitle(ctx, lock ? SCENE_LOCK : SCENE_DESK);
    }

    public static String slotTitle(Context ctx, int scene) {
        Playlist p = slotPlaylist(ctx, scene);
        if (p == null) return "";
        int idx = slotIndex(ctx, scene);
        if (idx < 0 || idx >= p.size()) idx = 0;
        return p.name + " · " + (idx + 1) + "/" + p.size();
    }

    /**
     * 上一首 / 下一首：dir=-1 往前，dir=+1 往后。
     * 越界就回绕（末尾下一首 = 第一首，第一首上一首 = 最后一首），
     * 写入新的 index 并把那一首返回给调用方去 load。
     * 只在歌单队列内有效；没挂歌单返回 null（不遍历整个素材库）。
     */
    public static synchronized Song step(Context ctx, boolean lock, int dir) {
        return step(ctx, lock ? SCENE_LOCK : SCENE_DESK, dir);
    }

    public static synchronized Song step(Context ctx, int scene, int dir) {
        Playlist p = slotPlaylist(ctx, scene);
        if (p == null || p.size() == 0) return null;
        int idx = slotIndex(ctx, scene);
        if (idx < 0 || idx >= p.size()) idx = 0;
        int n = p.size();
        idx = ((idx + (dir >= 0 ? 1 : -1)) % n + n) % n;
        setSlotIndex(ctx, scene, idx);
        return p.songAt(idx);
    }

    /* ===================== 存取 ===================== */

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
                JSONArray songs = new JSONArray();
                for (Song s : p.songs) {
                    JSONObject so = new JSONObject();
                    so.put("name", s.name);
                    so.put("added", s.added);
                    songs.put(so);
                }
                o.put("songs", songs);
                arr.put(o);
            }
            prefs(ctx).edit().putString(KEY_JSON, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }
}
