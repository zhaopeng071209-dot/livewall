package com.baba.livewall;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 素材预设：把「桌面视频 / 锁屏视频 / 桌面音频 / 锁屏音频」四个槽位，
 * 连同每条素材自己的音量、画质、帧率、倍速、构图存成一套。
 *
 * 存储：只在设置页（主进程）读写，用 SharedPreferences 最稳；
 * 真正应用时会把参数写到每条素材的附属文件，壁纸/音频进程照样能读到。
 */
public final class PresetStore {

    private static final String PREF = "livewall_presets";
    private static final String KEY_JSON = "presets_json";
    private static final String LEGACY_FILE = "presets.json";

    /** 一条素材在预设里的参数快照 */
    public static final class Profile {
        public String type;          // video / audio
        public float speed = 1f;
        public int volume = 100;
        public int aquality = 100;
        public int fps = 30;
        public int quality = 100;
        public boolean tfCustom;
        public float angle, scale = 1f, dx, dy;
    }

    /** 一套预设 */
    public static final class Preset {
        public String id;
        public String name;
        public long updated;
        public String deskVideo = "";
        public String lockVideo = "";
        public String deskAudio = "";
        public String lockAudio = "";
        public Map<String, Profile> profiles = new LinkedHashMap<>();

        /** 给列表用的一句话摘要 */
        public String summary() {
            int v = 0, a = 0;
            if (!deskVideo.isEmpty()) v++;
            if (!lockVideo.isEmpty()) v++;
            if (!deskAudio.isEmpty()) a++;
            if (!lockAudio.isEmpty()) a++;
            return "桌面/锁屏 " + v + " 条视频 · " + a + " 条音频 · "
                    + profiles.size() + " 条参数";
        }
    }

    private PresetStore() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static synchronized List<Preset> list(Context ctx) {
        List<Preset> out = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY_JSON, "");
        if (raw == null || raw.isEmpty()) raw = readLegacyFile(ctx);
        android.util.Log.i("LiveWall", "[preset] list raw="
                + (raw == null ? 0 : raw.length()) + " prefs=" + prefs(ctx).contains(KEY_JSON));
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONObject root = new JSONObject(raw);
            JSONArray arr = root.optJSONArray("presets");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Preset p = new Preset();
                p.id = o.optString("id", "");
                p.name = o.optString("name", "未命名");
                p.updated = o.optLong("updated", 0);
                p.deskVideo = o.optString("deskVideo", "");
                p.lockVideo = o.optString("lockVideo", "");
                p.deskAudio = o.optString("deskAudio", "");
                p.lockAudio = o.optString("lockAudio", "");
                JSONObject profs = o.optJSONObject("profiles");
                if (profs != null) {
                    java.util.Iterator<String> it = profs.keys();
                    while (it.hasNext()) {
                        String key = it.next();
                        JSONObject po = profs.optJSONObject(key);
                        if (po == null) continue;
                        Profile pr = new Profile();
                        pr.type = po.optString("type", "");
                        pr.speed = (float) po.optDouble("speed", 1.0);
                        pr.volume = po.optInt("volume", 100);
                        pr.aquality = po.optInt("aquality", 100);
                        pr.fps = po.optInt("fps", 30);
                        pr.quality = po.optInt("quality", 100);
                        JSONObject tf = po.optJSONObject("tf");
                        if (tf != null) {
                            pr.tfCustom = tf.optBoolean("custom", false);
                            pr.angle = (float) tf.optDouble("a", 0);
                            pr.scale = (float) tf.optDouble("s", 1);
                            pr.dx = (float) tf.optDouble("x", 0);
                            pr.dy = (float) tf.optDouble("y", 0);
                        }
                        p.profiles.put(key, pr);
                    }
                }
                if (!p.id.isEmpty()) out.add(p);
            }
            android.util.Log.i("LiveWall", "[preset] parsed=" + out.size());
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "[preset] parse fail " + t.getClass().getSimpleName());
        }
        return out;
    }

    /** 老版本如果写过 files/library/presets.json，第一次读到就迁进 SharedPreferences */
    private static String readLegacyFile(Context ctx) {
        File f = new File(MediaLibrary.dir(ctx), LEGACY_FILE);
        if (!f.exists() || f.length() <= 0) return "";
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            String raw = sb.toString();
            if (!raw.isEmpty()) prefs(ctx).edit().putString(KEY_JSON, raw).commit();
            return raw;
        } catch (Throwable t) {
            return "";
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignored) { }
        }
    }

    /** 把当前四个槽位和这些素材各自的参数存成一套新预设 */
    public static synchronized Preset saveCurrent(Context ctx, String name) {
        Preset p = new Preset();
        p.id = "p" + System.currentTimeMillis();
        p.name = name == null || name.trim().isEmpty() ? "未命名" : name.trim();
        p.updated = System.currentTimeMillis();
        p.deskVideo = safe(MediaLibrary.activeName(ctx, MediaLibrary.TYPE_VIDEO, false));
        p.lockVideo = safe(MediaLibrary.activeName(ctx, MediaLibrary.TYPE_VIDEO, true));
        p.deskAudio = safe(MediaLibrary.activeName(ctx, MediaLibrary.TYPE_AUDIO, false));
        p.lockAudio = safe(MediaLibrary.activeName(ctx, MediaLibrary.TYPE_AUDIO, true));

        addVideoProfile(ctx, p, p.deskVideo);
        addVideoProfile(ctx, p, p.lockVideo);
        addAudioProfile(ctx, p, p.deskAudio);
        addAudioProfile(ctx, p, p.lockAudio);

        List<Preset> all = list(ctx);
        all.add(0, p); // 最新的排前面
        write(ctx, all);
        android.util.Log.i("LiveWall", "[preset] save " + p.name + " id=" + p.id
                + " total=" + all.size() + " profiles=" + p.profiles.size());
        return p;
    }

    private static void addVideoProfile(Context ctx, Preset p, String name) {
        if (name == null || name.isEmpty() || p.profiles.containsKey(name)) return;
        Profile pr = new Profile();
        pr.type = MediaLibrary.TYPE_VIDEO;
        pr.speed = MediaLibrary.effectiveSpeedOf(ctx, name);
        pr.fps = MediaLibrary.effectiveVideoFpsOf(ctx, name);
        pr.quality = MediaLibrary.effectiveVideoQualityOf(ctx, name);
        MediaTransform tf = MediaLibrary.effectiveTransformOf(ctx, name);
        pr.tfCustom = tf.custom;
        pr.angle = tf.angle;
        pr.scale = tf.scale;
        pr.dx = tf.dx;
        pr.dy = tf.dy;
        p.profiles.put(name, pr);
    }

    private static void addAudioProfile(Context ctx, Preset p, String name) {
        if (name == null || name.isEmpty() || p.profiles.containsKey(name)) return;
        Profile pr = new Profile();
        pr.type = MediaLibrary.TYPE_AUDIO;
        pr.speed = MediaLibrary.effectiveSpeedOf(ctx, name);
        pr.volume = MediaLibrary.effectiveVolumeOf(ctx, name);
        pr.aquality = MediaLibrary.effectiveAudioQualityOf(ctx, name);
        p.profiles.put(name, pr);
    }

    /**
     * 应用一套预设：先恢复每条素材的参数，再换四个槽位的指针，最后归零播放进度。
     *
     * @return 缺失的素材条数（文件已经被删/改名），0 表示完整应用
     */
    public static synchronized int apply(Context ctx, Preset p) {
        if (p == null) return 0;

        // 1. 应用预设的“覆盖层”：素材自己的参数文件一个字都不动。
        //    这样点「使用素材」时仍然是素材自己的参数，和预设互不影响。
        MediaLibrary.clearAllPresetParams(ctx);
        for (Map.Entry<String, Profile> e : p.profiles.entrySet()) {
            String name = e.getKey();
            Profile pr = e.getValue();
            if (name == null || name.isEmpty()) continue;
            File media = new File(MediaLibrary.dir(ctx), name);
            if (!media.exists() || media.length() <= 0) continue;
            if (MediaLibrary.TYPE_VIDEO.equals(pr.type)) {
                MediaLibrary.setPresetVideoParams(ctx, name, pr.speed, pr.fps, pr.quality,
                        pr.angle, pr.scale, pr.dx, pr.dy, pr.tfCustom);
            } else if (MediaLibrary.TYPE_AUDIO.equals(pr.type)) {
                MediaLibrary.setPresetAudioParams(ctx, name, pr.speed, pr.volume);
                MediaLibrary.setPresetAudioQuality(ctx, name, pr.aquality);
            }
        }

        // 2. 四个槽位
        int missing = 0;
        missing += setSlot(ctx, MediaLibrary.TYPE_VIDEO, p.deskVideo, false);
        missing += setSlot(ctx, MediaLibrary.TYPE_VIDEO, p.lockVideo, true);
        missing += setSlot(ctx, MediaLibrary.TYPE_AUDIO, p.deskAudio, false);
        missing += setSlot(ctx, MediaLibrary.TYPE_AUDIO, p.lockAudio, true);

        // 3. 所有面从头播（和手动换素材同一条路径）
        MediaLibrary.touchReset(ctx);
        return missing;
    }

    private static int setSlot(Context ctx, String type, String name, boolean lock) {
        if (name == null || name.isEmpty()) {
            MediaLibrary.clearActive(ctx, type, lock);
            return 0;
        }
        if (MediaLibrary.setActive(ctx, type, name, lock)) return 0;
        MediaLibrary.clearActive(ctx, type, lock);
        return 1;
    }

    public static synchronized void remove(Context ctx, String id) {
        List<Preset> all = list(ctx);
        List<Preset> keep = new ArrayList<>();
        for (Preset p : all) {
            if (!p.id.equals(id)) keep.add(p);
        }
        write(ctx, keep);
    }

    /** 只改名字，素材槽位和参数快照全部保留 */
    public static synchronized void rename(Context ctx, String id, String name) {
        List<Preset> all = list(ctx);
        for (Preset p : all) {
            if (p.id.equals(id)) {
                String n = name == null ? "" : name.trim();
                p.name = n.isEmpty() ? "未命名" : n;
                p.updated = System.currentTimeMillis();
            }
        }
        write(ctx, all);
    }

    private static void write(Context ctx, List<Preset> all) {
        JSONObject root = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            for (Preset p : all) {
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("name", p.name);
                o.put("updated", p.updated);
                o.put("deskVideo", p.deskVideo);
                o.put("lockVideo", p.lockVideo);
                o.put("deskAudio", p.deskAudio);
                o.put("lockAudio", p.lockAudio);
                JSONObject profs = new JSONObject();
                for (Map.Entry<String, Profile> e : p.profiles.entrySet()) {
                    Profile pr = e.getValue();
                    JSONObject po = new JSONObject();
                    po.put("type", pr.type);
                    po.put("speed", pr.speed);
                    po.put("volume", pr.volume);
                    po.put("aquality", pr.aquality);
                    po.put("fps", pr.fps);
                    po.put("quality", pr.quality);
                    if (pr.tfCustom) {
                        JSONObject tf = new JSONObject();
                        tf.put("custom", true);
                        tf.put("a", pr.angle);
                        tf.put("s", pr.scale);
                        tf.put("x", pr.dx);
                        tf.put("y", pr.dy);
                        po.put("tf", tf);
                    }
                    profs.put(e.getKey(), po);
                }
                o.put("profiles", profs);
                arr.put(o);
            }
            root.put("presets", arr);
            // 设置页主进程专用，commit 同步落盘，避免 apply 后立刻被杀导致预设丢失
            boolean ok = prefs(ctx).edit().putString(KEY_JSON, root.toString()).commit();
            android.util.Log.i("LiveWall", "[preset] write ok=" + ok
                    + " bytes=" + root.toString().length() + " total=" + all.size());
            // 顺手清掉老的 presets.json，避免下次又从旧文件迁回旧数据
            try { new File(MediaLibrary.dir(ctx), LEGACY_FILE).delete(); } catch (Throwable ignored) { }
        } catch (Throwable ignored) {
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
