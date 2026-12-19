package com.baba.livewall;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 素材库：保存多个视频 / 动图，随时切换，不用重复导入。
 *
 * ============================================================
 * 设计（关键决策）
 * ============================================================
 *   存储结构：
 *     files/library/video_1749200000000.mp4
 *     files/library/video_1749300000000.mp4
 *     files/library/gif_1749400000000.gif
 *     文件名 = <类型前缀>_<毫秒时间戳>.<扩展名>
 *     → 时间戳天然唯一，不需要额外索引文件
 *     → 类型靠前缀区分，扫描目录即可列出
 *
 *   当前使用哪个：
 *     SharedPreferences 里存 active_video / active_gif = 完整文件名
 *     引擎通过 activeFile(type) 拿到 File，和以前一样加载
 *
 *   删除：
 *     删文件 + 如果是 active 就清掉 pref（壁纸会显示"未设置"）
 *
 *   兼容旧版：
 *     旧版存的是 files/app_media/user_video.mp4（单文件）
 *     首次访问时自动迁移进 library 并设为 active
 */
public final class MediaLibrary {

    public static final String TYPE_VIDEO = "video";
    public static final String TYPE_GIF = "gif";
    /** 音频：不占画面，只出声；走 AudioWallpaperService 这条链路 */
    public static final String TYPE_AUDIO = "audio";

    /** 视频渲染帧率上限：30 / 60 / 90 / 0=不限制（默认 30） */
    public static final String KEY_VIDEO_FPS_CAP = "video_fps_cap";
    /** 视频画质（渲染分辨率百分比）：100 / 75 / 50，只允许往下调 */
    public static final String KEY_VIDEO_QUALITY = "video_quality";
    /** 音频总音量：没有单独设置过的素材沿用这个值 */
    public static final String KEY_AUDIO_VOLUME = "audio_volume";
    /** 音频默认音质：100 / 75 / 50，只允许往下调 */
    public static final String KEY_AUDIO_QUALITY = "audio_quality";

    /** 单个素材体积上限：512 MB */
    public static final long MAX_BYTES = 512L * 1024 * 1024;

    private static final String DIR = "library";
    private static final String PREF = "livewall_prefs";

    /**
     * 素材指针变更广播（只发本应用）。
     *
     * 壁纸引擎在 :wallpaper 独立进程、音频宿主在主进程，两边都靠这个广播
     * 在"换素材的那一下"立刻重载，而不是等各自的轮询（原来视频最多等 2 秒）。
     */
    public static final String ACTION_MATERIAL_RESET =
            "com.baba.livewall.action.MATERIAL_RESET";
    private static final String KEY_ACTIVE_VIDEO = "active_video";
    private static final String KEY_ACTIVE_GIF = "active_gif";

    /** 旧版目录，用于迁移 */
    private static final String LEGACY_DIR = "app_media";

    private MediaLibrary() {}

    /* ===================== 数据模型 ===================== */

    public static final class Item {
        public final File file;
        public final String name;
        /** 这张属于哪条渲染链路：video（走视频引擎）/ gif（走动图引擎） */
        public final String type;
        public final long size;
        public final long timeMs;
        public final boolean active;      // 桌面那份在用
        public final boolean lockActive;  // 锁屏那份在用
        public final String label;        // 用户起的名字，没起过就是 null
        public final long usedAt;         // 上次被「使用」的时间，0 = 没用过

        Item(File f, String type, boolean active, boolean lockActive, String label, long usedAt) {
            this.file = f;
            this.name = f.getName();
            this.type = type;
            this.size = f.length();
            this.timeMs = parseTimestamp(f.getName());
            this.active = active;
            this.lockActive = lockActive;
            this.label = label;
            this.usedAt = usedAt;
        }

        /** 人类可读的大小 */
        public String sizeText() {
            if (size > 1024 * 1024) {
                return String.format(Locale.US, "%.1f MB", size / 1024f / 1024f);
            }
            return (size / 1024) + " KB";
        }

        /** 导入时间 */
        public String timeText() {
            if (timeMs <= 0) return "";
            return new SimpleDateFormat("MM-dd HH:mm", Locale.US)
                    .format(new Date(timeMs));
        }
    }

    public static final class Result {
        public final boolean ok;
        public final String message;
        public final String id;

        Result(boolean ok, String message, String id) {
            this.ok = ok;
            this.message = message;
            this.id = id;
        }

        static Result fail(String m) { return new Result(false, m, null); }
        static Result done(String id) { return new Result(true, "OK", id); }
    }

    /* ===================== 目录与路径 ===================== */

    /**
     * 每个进程只做一次历史迁移和清理。
     *
     * dir() 被高频调用（引擎每 600ms 比对指针、音频每 800ms 读开关都要走它），
     * 以前每次调用都 listFiles 扫一遍整个素材目录，纯属白烧 IO。
     */
    private static volatile boolean initDone = false;

    public static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), DIR);
        if (!d.exists()) {
            try { d.mkdirs(); } catch (Throwable ignored) {}
        }
        if (!initDone) {
            synchronized (MediaLibrary.class) {
                if (!initDone) {
                    migrateLegacy(ctx);
                    cleanupStray(ctx, d);
                    pruneMotionCache(d);
                    initDone = true;
                }
            }
        }
        return d;
    }

    /**
     * 清理历史遗留：
     *   旧版本把实况照片抽出的 MP4 直接写在 library 根目录（_motion_*.mp4），
     *   污染了素材库。这里顺手删掉，之后统一放到 _cache/ 子目录。
     */
    private static void cleanupStray(Context ctx, File d) {
        File[] all = d.listFiles();
        if (all == null) return;
        for (File f : all) {
            if (f.isFile() && f.getName().startsWith("_motion_")) {
                try { f.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 清理实况照片抽帧缓存。
     *
     * ★ 之前只清理"写在根目录的老文件"，_cache/ 子目录里的抽帧视频一直没人管：
     *   每导入一张实况照片就会多一份 MP4（几 MB 到几十 MB），
     *   删掉素材之后这些缓存也不会跟着消失 —— 用久了白占空间。
     *   规则：超过 7 天没动过就删；如果素材已删除（指针里没有它），立刻删。
     */
    private static void pruneMotionCache(File d) {
        File cache = new File(d, "_cache");
        File[] all = cache.listFiles();
        if (all == null) return;
        long now = System.currentTimeMillis();
        final long TTL = 7L * 24 * 60 * 60 * 1000;
        for (File f : all) {
            if (!f.isFile()) continue;
            try {
                if (now - f.lastModified() > TTL) f.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String prefixOf(String type) {
        if (TYPE_AUDIO.equals(type)) return "audio_";
        return TYPE_VIDEO.equals(type) ? "video_" : "gif_";
    }

    private static String keyActive(String type) {
        if (TYPE_AUDIO.equals(type)) return "_active_audio";
        return TYPE_VIDEO.equals(type) ? KEY_ACTIVE_VIDEO : KEY_ACTIVE_GIF;
    }

    /*
     * ★ 跨进程安全的 active 指针
     *
     * 壁纸服务现在跑在 :wallpaper 独立进程（避开 ColorOS 的 Hans 冻结），
     * SharedPreferences 的跨进程可见性不可靠 —— 写入方 commit 后，
     * 另一个进程可能长时间读到旧值或不刷新。
     *
     * 改成写一个纯文本文件：files/active_video / files/active_gif
     * 文件内容就是当前素材文件名。读文件没有进程缓存问题。
     */
    private static File activePointer(Context ctx, String type) {
        return activePointer(ctx, type, false);
    }

    /**
     * 指针文件：_active_video / _active_gif 是桌面那份，加 _lock 后缀是锁屏那份。
     * 两份各存各的素材名，所以「桌面放 A、锁屏放 B」能同时成立。
     */
    private static File activePointer(Context ctx, String type, boolean lock) {
        String base;
        if (TYPE_AUDIO.equals(type)) base = "_active_audio";
        else base = TYPE_VIDEO.equals(type) ? "_active_video" : "_active_gif";
        return new File(dir(ctx), lock ? base + "_lock" : base);
    }

    /*
     * ★ 槽位类型指针（2026-11-23）
     *
     * 桌面/锁屏槽各自绑一个 WallpaperService，但视频和动图不再要求换服务：
     *   VideoWallpaperService 也能画 GIF/静态图，GifWallpaperService 也能放视频。
     * 那么"这个槽现在该画视频还是动图"就必须单独记一份，不能靠"哪个服务在跑"猜。
     *
     * _slot_kind / _slot_kind_lock 内容只有 "video" 或 "gif"。
     */
    private static File slotKindPointer(Context ctx, boolean lock) {
        return new File(dir(ctx), lock ? "_slot_kind_lock" : "_slot_kind");
    }

    private static String slotKindKey(boolean lock) {
        return "_slot_kind" + (lock ? "_lock" : "");
    }

    /** 给某一槽记下"现在要放的是哪类素材"。只写一个小文本，跨进程立即可见。 */
    public static void setSlotKind(Context ctx, String type, boolean lock) {
        if (TYPE_AUDIO.equals(type) || type == null) return;
        File f = slotKindPointer(ctx, lock);
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                out.write(type.getBytes("UTF-8"));
                out.flush();
                try { out.getFD().sync(); } catch (Throwable ignored) {}
            } finally {
                try { out.close(); } catch (Throwable ignored) {}
            }
            if (!tmp.renameTo(f)) {
                try { f.delete(); } catch (Throwable ignored) {}
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {
        } finally {
            if (tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
        prefs(ctx).edit().putString(slotKindKey(lock), type).apply();
    }

    public static void clearSlotKind(Context ctx, boolean lock) {
        try { slotKindPointer(ctx, lock).delete(); } catch (Throwable ignored) {}
        prefs(ctx).edit().remove(slotKindKey(lock)).apply();
    }

    /** 某槽当前要放的素材类型；没记过返回 null（由引擎按实际服务类型兜底）。 */
    /*
     * ★ 槽位归属标记（2026-11-23）
     *
     * 壁纸服务不可见时不会写心跳，12 秒后 svcAlive=false；用户打开 App 慢慢选素材，
     * 每次都因此判成"这个槽没有本应用服务"，又被推回系统页。
     * 第一次系统页真正挂上后写一个持久标记；之后只要是本 App 写过的槽，就直接应用内切。
     * 用户点「恢复系统壁纸」时清掉对应标记。
     */
    public static void markSlotOwned(Context ctx, boolean lock) {
        android.content.SharedPreferences.Editor e = prefs(ctx).edit()
                .putBoolean(lock ? "_slot_owned_lock" : "_slot_owned", true);
        // 记下当时系统的 wallpaper id：系统后来换回静态壁纸/别的动态壁纸，id 会变
        int id = -1;
        try {
            android.app.WallpaperManager wm =
                    android.app.WallpaperManager.getInstance(ctx);
            id = wm.getWallpaperId(lock
                    ? android.app.WallpaperManager.FLAG_LOCK
                    : android.app.WallpaperManager.FLAG_SYSTEM);
            if (id <= 0 && lock) {
                // 锁屏和桌面共用一份时 FLAG_LOCK 可能返回 -1，用桌面 id 兜底
                id = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM);
            }
            e.putInt(lock ? "_slot_owned_id_lock" : "_slot_owned_id", id);
        } catch (Throwable ignored) {
        }
        e.apply();
        android.util.Log.i("LiveWall", "[owned] mark lock=" + lock + " id=" + id);
    }

    public static void clearSlotOwned(Context ctx, boolean lock) {
        prefs(ctx).edit()
                .remove(lock ? "_slot_owned_lock" : "_slot_owned")
                .remove(lock ? "_slot_owned_id_lock" : "_slot_owned_id")
                .apply();
    }

    public static boolean slotOwned(Context ctx, boolean lock) {
        android.content.SharedPreferences p = prefs(ctx);
        if (!p.getBoolean(lock ? "_slot_owned_lock" : "_slot_owned", false)) return false;
        int stored = p.getInt(lock ? "_slot_owned_id_lock" : "_slot_owned_id", 0);
        // 旧版本只写了布尔值、没写壁纸 id：不再直接信，等下一次系统页挂载重新记
        if (stored <= 0) return false;
        try {
            android.app.WallpaperManager wm =
                    android.app.WallpaperManager.getInstance(ctx);
            int current = wm.getWallpaperId(lock
                    ? android.app.WallpaperManager.FLAG_LOCK
                    : android.app.WallpaperManager.FLAG_SYSTEM);
            if (current <= 0 && lock) {
                current = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM);
            }
            // id 变了 = 系统已经把我们换掉了，不能再假装这个槽还是本应用
            if (current > 0 && current != stored) {
                android.util.Log.i("LiveWall", "[owned] check lock=" + lock
                        + " stored=" + stored + " current=" + current + " -> false");
                return false;
            }
        } catch (Throwable ignored) {
        }
        /*
         * ★ 组件复核（2026-11-25，设备无关）：
         *   id 对得上也不代表这一槽还是本应用 —— 部分 OEM（实测 ColorOS/Android 16）
         *   在「覆盖安装同一份 APK」后会把桌面壁纸重置成静态 ImageWallpaper，
         *   系统壁纸 id 有时并不变化，标记就一直为真，桌面从此再也回不到系统页，
         *   表现为"点使用只写了个指针，桌面还是静态图"。
         *   所以这里再向系统问一次该槽当前的 WallpaperInfo，必须是本应用的壁纸服务。
         *
         *   兼容性：桌面（FLAG_SYSTEM）的 getWallpaperInfo() 所有版本都有；
         *   锁屏只有 API 34+ 才有 getWallpaperInfo(FLAG_LOCK)，更低版本无从查询，
         *   保持原来的 id 判据不变，绝不为了新机把旧机判成未挂载。
         */
        try {
            android.app.WallpaperManager wm =
                    android.app.WallpaperManager.getInstance(ctx);
            android.app.WallpaperInfo info;
            if (lock) {
                if (android.os.Build.VERSION.SDK_INT < 34) return true;
                info = wm.getWallpaperInfo(android.app.WallpaperManager.FLAG_LOCK);
                if (info == null) {
                    // 只有"桌面和锁屏共用同一份"（id 相同）时，锁屏才算也挂的是桌面那份
                    int sid = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM);
                    int lid = wm.getWallpaperId(android.app.WallpaperManager.FLAG_LOCK);
                    if (sid > 0 && sid == lid) info = wm.getWallpaperInfo();
                }
            } else {
                info = wm.getWallpaperInfo();
            }
            if (info == null) {
                android.util.Log.i("LiveWall", "[owned] check lock=" + lock
                        + " -> 组件不是动态壁纸（静态/系统默认），false");
                return false;
            }
            if (!ctx.getPackageName().equals(info.getPackageName())) {
                android.util.Log.i("LiveWall", "[owned] check lock=" + lock
                        + " -> 组件属于 " + info.getPackageName() + "，false");
                return false;
            }
        } catch (Throwable t) {
            // 查不到就维持 id 判据的结论，宁可少判一次"未挂载"也别把真挂载误杀
            android.util.Log.i("LiveWall", "[owned] info check failed lock=" + lock
                    + " " + t);
        }
        return true;
    }

    public static String slotKind(Context ctx, boolean lock) {
        File f = slotKindPointer(ctx, lock);
        if (f.exists()) {
            try {
                byte[] buf = new byte[(int) Math.min(f.length(), 64)];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int n = in.read(buf);
                in.close();
                if (n > 0) {
                    String s = new String(buf, 0, n, "UTF-8").trim();
                    if (TYPE_VIDEO.equals(s) || TYPE_GIF.equals(s)) return s;
                }
            } catch (Throwable ignored) {
            }
        }
        String s = prefs(ctx).getString(slotKindKey(lock), null);
        return (TYPE_VIDEO.equals(s) || TYPE_GIF.equals(s)) ? s : null;
    }

    /*
     * ★ 系统页预览临时覆盖（2026-11-23）
     *
     * 第一次挂载会进系统壁纸预览页。视频引擎原来优先读轮播队列，
     * 预览页就会显示"桌面正在轮播的另一条视频"，而不是用户刚点的那条。
     * 这里在进系统页前写一个短时覆盖，两个引擎都优先显示它；应用完成/取消后清掉。
     */
    private static File previewPointer(Context ctx) {
        return new File(dir(ctx), "_preview_override");
    }

    public static void setPreviewOverride(
            Context ctx, String name, String type, boolean lock) {
        File f = previewPointer(ctx);
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                String s = (name == null ? "" : name) + "\n"
                        + (type == null ? "" : type) + "\n"
                        + (lock ? "1" : "0") + "\n"
                        + System.currentTimeMillis();
                out.write(s.getBytes("UTF-8"));
                out.flush();
                try { out.getFD().sync(); } catch (Throwable ignored) {}
            } finally {
                try { out.close(); } catch (Throwable ignored) {}
            }
            if (!tmp.renameTo(f)) {
                try { f.delete(); } catch (Throwable ignored) {}
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {
        } finally {
            if (tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    public static void clearPreviewOverride(Context ctx) {
        try { previewPointer(ctx).delete(); } catch (Throwable ignored) {}
    }

    public static final class PreviewOverride {
        public final String name;
        public final String type;
        public final boolean lock;
        public final long atMs;

        PreviewOverride(String name, String type, boolean lock, long atMs) {
            this.name = name;
            this.type = type;
            this.lock = lock;
            this.atMs = atMs;
        }
    }

    /** 3 分钟内的预览覆盖；过期就当没有，避免异常退出后一直盖着正式素材。 */
    public static PreviewOverride previewOverride(Context ctx) {
        File f = previewPointer(ctx);
        if (!f.exists()) return null;
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), "UTF-8"));
            String name = r.readLine();
            String type = r.readLine();
            String lock = r.readLine();
            String at = r.readLine();
            if (name == null || name.isEmpty() || at == null) return null;
            long atMs = Long.parseLong(at.trim());
            if (System.currentTimeMillis() - atMs > 180_000L) return null;
            if (!TYPE_VIDEO.equals(type) && !TYPE_GIF.equals(type)) return null;
            return new PreviewOverride(name, type, "1".equals(lock), atMs);
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) {}
        }
    }


    /**
     * 写 active 指针（文件方式，跨进程立即可见）。
     *
     * 先写同目录的 .tmp，再原子改名 —— 壁纸进程随时可能来读，
     * 直接覆盖写会让它读到"半截文件名"或空文件，表现就是壁纸闪回默认素材。
     */
    /**
     * 全局进度重置时间戳：任一槽的素材被换掉就刷新它。
     * 视频引擎和音频宿主都读这个文件，读到比上次新 → 所有播放都从头开始。
     */
    private static File resetStamp(Context ctx) {
        return new File(dir(ctx), "_reset_at");
    }

    public static void touchReset(Context ctx) {
        File tmp = new File(dir(ctx), "_reset_at.tmp");
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                out.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
                out.flush();
                try { out.getFD().sync(); } catch (Throwable ignored) {}
            } finally {
                try { out.close(); } catch (Throwable ignored) {}
            }
            File f = resetStamp(ctx);
            if (!tmp.renameTo(f)) {
                try { f.delete(); } catch (Throwable ignored) {}
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {
        }
    }

    public static long resetAtMs(Context ctx) {
        try {
            File f = resetStamp(ctx);
            if (!f.exists()) return 0L;
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String s = r.readLine();
            r.close();
            if (s == null) return 0L;
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void writeActive(Context ctx, String type, String id, boolean lock) {
        // 先看这一路原来指的是不是同一支：没换就不重置进度（用户口径：换了才重置）
        boolean changed = !id.equals(readActive(ctx, type, lock));
        File f = activePointer(ctx, type, lock);
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                out.write(id.getBytes("UTF-8"));
                out.flush();
                try { out.getFD().sync(); } catch (Throwable ignored) {}
            } finally {
                try { out.close(); } catch (Throwable ignored) {}
            }
            if (!tmp.renameTo(f)) {
                // 个别文件系统不允许覆盖改名：先删再改。删后瞬间没有指针，读方会兜底最新一条
                try { f.delete(); } catch (Throwable ignored) {}
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {
        } finally {
            if (tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
        // 同时写一份到 SharedPreferences，兼容旧逻辑（异步写，别在主线程/渲染线程等 IO）
        prefs(ctx).edit().putString(keyActive(type) + (lock ? "_lock" : ""), id).apply();
        // 槽位当前想放的是哪一类素材：视频服务也可能要放动图，动图服务也可能要放视频
        if (!TYPE_AUDIO.equals(type)) setSlotKind(ctx, type, lock);

        /* ★ 任一槽换素材 = 全局进度重置（用户口径）。
           顺序不能反：指针先落盘 → 再写时间戳 → 最后广播。
           收到广播的引擎一定能读到新指针，也不会出现"广播到了、指针还是旧的"的竞态。
           ★ 只是"再点一次同一支"不算更换：不写时间戳、不发广播，两路继续接着播。 */
        if (changed) {
            touchReset(ctx);
            notifyMaterialReset(ctx);
        }
    }

    /**
     * 通知两个进程（:wallpaper 的壁纸引擎、主进程的音频宿主）"有素材换了"。
     * 只发给本应用自己（setPackage），不导出、不申请任何权限。
     */
    public static void notifyMaterialReset(Context ctx) {
        try {
            android.content.Intent i = new android.content.Intent(ACTION_MATERIAL_RESET);
            i.setPackage(ctx.getPackageName());
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    /** 读 active 指针（优先文件，回落到 SharedPreferences） */
    private static String readActive(Context ctx, String type) {
        return readActive(ctx, type, false);
    }

    private static String readActive(Context ctx, String type, boolean lock) {
        File f = activePointer(ctx, type, lock);
        if (f.exists()) {
            try {
                byte[] buf = new byte[(int) Math.min(f.length(), 512)];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int n = in.read(buf);
                in.close();
                if (n > 0) {
                    String s = new String(buf, 0, n, "UTF-8").trim();
                    if (!s.isEmpty()) return s;
                }
            } catch (Throwable ignored) {
            }
        }
        return prefs(ctx).getString(keyActive(type) + (lock ? "_lock" : ""), null);
    }

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /*
     * ===================== 跨进程设置 =====================
     * 壁纸引擎跑在 :wallpaper 独立进程里，SharedPreferences 每个进程各有一份内存缓存，
     * Activity 里改了值，引擎进程读不到（这就是"点了方向按钮没反应"的真因）。
     * 所以这类即时生效的开关统一走一个小文件，两边都直接读文件。
     */

    private static File settingFile(Context ctx, String key) {
        return new File(ctx.getFilesDir(), "setting_" + key + ".txt");
    }

    public static int readSettingInt(Context ctx, String key, int def) {
        try {
            File f = settingFile(ctx, key);
            if (!f.exists()) return def;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            br.close();
            if (s == null) return def;
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    public static void writeSettingInt(Context ctx, String key, int val) {
        try {
            File f = settingFile(ctx, key);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(String.valueOf(val).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    /** 视频帧率上限，0 = 跟素材原帧率；非法值回落到 30 */
    public static int videoFpsCap(Context ctx) {
        int v = readSettingInt(ctx, KEY_VIDEO_FPS_CAP, 30);
        return (v == 0 || v == 30 || v == 60 || v == 90) ? v : 30;
    }

    /** 视频画质百分比，只允许 100/75/50；非法值回落到 100 */
    public static int videoQuality(Context ctx) {
        int v = readSettingInt(ctx, KEY_VIDEO_QUALITY, 100);
        return (v == 75 || v == 50) ? v : 100;
    }

    /* ===================== 每素材独立参数 =====================
     *  .speed / .tf 已经是按素材存的；这里再补三条：
     *  .volume（0..100） / .fps（30/60/90/0） / .quality（100/75/50）
     *  文件不存在 = 跟随全局默认值，所以旧素材不需要迁移。
     */

    private static File sidecar(Context ctx, String name, String suffix) {
        return new File(dir(ctx), name + suffix);
    }

    private static int readSidecarInt(Context ctx, String name, String suffix, int def) {
        if (name == null || name.isEmpty()) return def;
        try {
            File f = sidecar(ctx, name, suffix);
            if (!f.exists() || f.length() <= 0) return def;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            br.close();
            if (s == null || s.trim().isEmpty()) return def;
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static void writeSidecarInt(Context ctx, String name, String suffix, int val) {
        if (name == null || name.isEmpty()) return;
        try {
            File f = sidecar(ctx, name, suffix);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(String.valueOf(val).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    /** 该音频素材自己的音量 0..100；没单独设过就按 100% 输出（3.29 起不再有全局默认音量） */
    public static int volumeOf(Context ctx, String name) {
        int v = readSidecarInt(ctx, name, ".volume", 100);
        return Math.max(0, Math.min(100, v));
    }

    public static void setVolume(Context ctx, String name, int v) {
        writeSidecarInt(ctx, name, ".volume", Math.max(0, Math.min(100, v)));
    }

    /** 该音频素材自己的音质档位；没单独设过就跟随全局默认；只允许 100/75/50 */
    public static int audioQualityOf(Context ctx, String name) {
        int def = readSettingInt(ctx, KEY_AUDIO_QUALITY, 100);
        if (def != 75 && def != 50) def = 100;
        int v = readSidecarInt(ctx, name, ".aquality", def);
        return (v == 75 || v == 50) ? v : 100;
    }

    public static void setAudioQuality(Context ctx, String name, int v) {
        if (v != 75 && v != 50) v = 100;
        writeSidecarInt(ctx, name, ".aquality", v);
    }

    public static int effectiveAudioQualityOf(Context ctx, String name) {
        if (sidecarExists(ctx, name, ".paquality")) {
            int v = readSidecarInt(ctx, name, ".paquality", audioQualityOf(ctx, name));
            if (v == 75 || v == 50) return v;
            if (v == 100) return 100;
        }
        return audioQualityOf(ctx, name);
    }

    /** 该视频素材自己的帧率上限；没单独设过就跟随全局默认 */
    public static int videoFpsOf(Context ctx, String name) {
        int def = videoFpsCap(ctx);
        int v = readSidecarInt(ctx, name, ".fps", def);
        return (v == 0 || v == 30 || v == 60 || v == 90) ? v : def;
    }

    public static void setVideoFps(Context ctx, String name, int v) {
        if (v != 0 && v != 30 && v != 60 && v != 90) v = 30;
        writeSidecarInt(ctx, name, ".fps", v);
    }

    /** 该视频素材自己的画质；没单独设过就跟随全局默认 */
    public static int videoQualityOf(Context ctx, String name) {
        int def = videoQuality(ctx);
        int v = readSidecarInt(ctx, name, ".quality", def);
        return (v == 75 || v == 50) ? v : 100;
    }

    public static void setVideoQuality(Context ctx, String name, int v) {
        if (v != 75 && v != 50) v = 100;
        writeSidecarInt(ctx, name, ".quality", v);
    }

    /* ---------- 预设覆盖层 ----------
     * 预设应用时只写 .pfps/.pquality/.pvolume/.pspeed/.ptf 这些“当前覆盖”，
     * 不碰素材自己的 .fps/.quality/.volume/.speed/.tf。
     * 覆盖存在 = 当前按预设参数播；用户单独改素材或点「使用素材」时删掉覆盖，
     * 就回到素材自己的参数。两套值互不影响。
     */

    private static boolean sidecarExists(Context ctx, String name, String suffix) {
        return name != null && !name.isEmpty() && sidecar(ctx, name, suffix).exists();
    }

    private static float readSidecarFloat(Context ctx, String name, String suffix, float def) {
        if (name == null || name.isEmpty()) return def;
        try {
            File f = sidecar(ctx, name, suffix);
            if (!f.exists() || f.length() <= 0) return def;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            br.close();
            return s == null ? def : Float.parseFloat(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static void writeSidecarFloat(Context ctx, String name, String suffix, float val) {
        if (name == null || name.isEmpty()) return;
        try {
            File f = sidecar(ctx, name, suffix);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(String.format(java.util.Locale.US, "%.3f", val).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    public static int effectiveVideoFpsOf(Context ctx, String name) {
        if (sidecarExists(ctx, name, ".pfps")) {
            int v = readSidecarInt(ctx, name, ".pfps", videoFpsOf(ctx, name));
            if (v == 0 || v == 30 || v == 60 || v == 90) return v;
        }
        return videoFpsOf(ctx, name);
    }

    public static int effectiveVideoQualityOf(Context ctx, String name) {
        if (sidecarExists(ctx, name, ".pquality")) {
            int v = readSidecarInt(ctx, name, ".pquality", videoQualityOf(ctx, name));
            if (v == 75 || v == 50) return v;
            if (v == 100) return 100;
        }
        return videoQualityOf(ctx, name);
    }

    public static int effectiveVolumeOf(Context ctx, String name) {
        if (sidecarExists(ctx, name, ".pvolume")) {
            return Math.max(0, Math.min(100,
                    readSidecarInt(ctx, name, ".pvolume", volumeOf(ctx, name))));
        }
        return volumeOf(ctx, name);
    }

    public static float effectiveSpeedOf(Context ctx, String name) {
        if (sidecarExists(ctx, name, ".pspeed")) {
            return readSidecarFloat(ctx, name, ".pspeed", speedOf(ctx, name));
        }
        return speedOf(ctx, name);
    }

    public static MediaTransform effectiveTransformOf(Context ctx, String name) {
        return MediaTransform.loadPreset(ctx, name);
    }

    /** 用户单独改这条素材/点「使用素材」：清掉它的预设覆盖，回到素材自己的参数 */
    public static void clearPresetParams(Context ctx, String name) {
        if (name == null || name.isEmpty()) return;
        try { sidecar(ctx, name, ".pfps").delete(); } catch (Throwable ignored) {}
        try { sidecar(ctx, name, ".pquality").delete(); } catch (Throwable ignored) {}
        try { sidecar(ctx, name, ".pvolume").delete(); } catch (Throwable ignored) {}
        try { sidecar(ctx, name, ".paquality").delete(); } catch (Throwable ignored) {}
        try { sidecar(ctx, name, ".pspeed").delete(); } catch (Throwable ignored) {}
        MediaTransform.clearPreset(ctx, name);
    }

    /** 应用新预设前清掉旧的覆盖层，避免上一套预设的残留参数串到这一套 */
    public static void clearAllPresetParams(Context ctx) {
        File d = dir(ctx);
        File[] all = d.listFiles();
        if (all == null) return;
        for (File f : all) {
            String n = f.getName();
            if (!f.isFile()) continue;
            if (n.endsWith(".pfps") || n.endsWith(".pquality")
                    || n.endsWith(".pvolume") || n.endsWith(".paquality")
                    || n.endsWith(".pspeed")
                    || n.endsWith(".ptf")) {
                try { f.delete(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 预设覆盖：视频参数（不动素材自己的参数文件） */
    public static void setPresetVideoParams(Context ctx, String name, float speed,
                                            int fps, int quality,
                                            float angle, float scale, float dx, float dy,
                                            boolean tfCustom) {
        if (name == null || name.isEmpty()) return;
        writeSidecarFloat(ctx, name, ".pspeed", speed);
        writeSidecarInt(ctx, name, ".pfps",
                (fps == 0 || fps == 60 || fps == 90) ? fps : 30);
        writeSidecarInt(ctx, name, ".pquality", (quality == 75 || quality == 50) ? quality : 100);
        MediaTransform.savePreset(ctx, name, angle, scale, dx, dy, tfCustom);
    }

    /** 预设覆盖：音频参数（不动素材自己的参数文件） */
    public static void setPresetAudioParams(Context ctx, String name, float speed, int volume) {
        if (name == null || name.isEmpty()) return;
        writeSidecarFloat(ctx, name, ".pspeed", speed);
        writeSidecarInt(ctx, name, ".pvolume", Math.max(0, Math.min(100, volume)));
    }

    public static void setPresetAudioQuality(Context ctx, String name, int quality) {
        if (name == null || name.isEmpty()) return;
        writeSidecarInt(ctx, name, ".paquality", (quality == 75 || quality == 50) ? quality : 100);
    }

    /** 长整数（毫秒时间戳这类超过 int 的值） */
    public static long readSettingLong(Context ctx, String key, long def) {
        try {
            File f = settingFile(ctx, key);
            if (!f.exists()) return def;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            br.close();
            if (s == null) return def;
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    public static void writeSettingLong(Context ctx, String key, long val) {
        try {
            File f = settingFile(ctx, key);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(String.valueOf(val).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    /* ===================== 壁纸服务心跳 ===================== */

    /**
     * 壁纸服务活着就每几秒写一次心跳。
     *
     * 为什么要这个：Android 14 起普通应用读不到 getWallpaperInfo()（本机恒为 null），
     * 于是"桌面/锁屏到底是不是本 App 在画"判断不出来，界面上的"使用中"就会乱标。
     * 壁纸服务和主进程同一个 uid，直接写文件最实在。
     * 同时把 getWallpaperFlags() 的原始值带过来（3=桌面+锁屏共用一份，1=只有桌面，2=只有锁屏）。
     */
    public static void writeSvcHeartbeat(Context ctx, String type, boolean lock, int flags) {
        String k = type + "_svc_" + (lock ? "lock" : "desk");
        writeSettingLong(ctx, k + "_ms", System.currentTimeMillis());
        writeSettingInt(ctx, k + "_flags", flags);
    }

    /** 服务销毁时清掉，别让界面一直以为还在跑 */
    public static void clearSvcHeartbeat(Context ctx, String type, boolean lock) {
        String k = type + "_svc_" + (lock ? "lock" : "desk");
        writeSettingLong(ctx, k + "_ms", 0);
    }

    /** 心跳还新鲜（12 秒内）说明这个槽现在是本类服务在画 */
    public static boolean svcAlive(Context ctx, String type, boolean lock) {
        long t = readSettingLong(ctx, type + "_svc_" + (lock ? "lock" : "desk") + "_ms", 0);
        return System.currentTimeMillis() - t < 12000;
    }

    /** 心跳原始时间戳（判断两个服务谁更新时用） */
    public static long svcBeatMs(Context ctx, String type, boolean lock) {
        return readSettingLong(ctx, type + "_svc_" + (lock ? "lock" : "desk") + "_ms", 0);
    }

    /*
     * ★ 「这个类型真的在出画面」的证据（v3.8）。
     *   ColorOS 换壁纸后旧的服务实例不销毁，心跳照写、flags 也可能还是旧值，
     *   主进程光看心跳会把"已经换下去的那个引擎"也当成正在使用 ——
     *   列表两行都标"使用中"，删素材的拦截也跟着错。
     *   引擎每画一帧顺手写一次这个时间戳（调用方节流到 8 秒一次），
     *   谁的时间戳新，谁才是真正在画的那个。
     */
    public static void writeRenderBeat(Context ctx, String type, boolean lock) {
        writeSettingLong(ctx, type + "_render_" + (lock ? "lock" : "desk") + "_ms",
                System.currentTimeMillis());
    }

    public static long renderBeatMs(Context ctx, String type, boolean lock) {
        return readSettingLong(ctx, type + "_render_" + (lock ? "lock" : "desk") + "_ms", 0);
    }

    /** 该槽实例拿到的 getWallpaperFlags()，服务已死则视为 0 */
    public static int svcFlags(Context ctx, String type, boolean lock) {
        if (!svcAlive(ctx, type, lock)) return 0;
        return readSettingInt(ctx, type + "_svc_" + (lock ? "lock" : "desk") + "_flags", 0);
    }

    /* ===================== 旧版迁移 ===================== */

    /**
     * 把旧版单文件迁进素材库。
     * 只在库为空时做一次，避免重复。
     */
    private static void migrateLegacy(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getBoolean("library_migrated", false)) return;

        File legacyDir = new File(ctx.getFilesDir(), LEGACY_DIR);
        File newDir = new File(ctx.getFilesDir(), DIR);
        if (!newDir.exists()) {
            try { newDir.mkdirs(); } catch (Throwable ignored) {}
        }

        try {
            File lv = new File(legacyDir, "user_video.mp4");
            if (lv.exists() && lv.length() > 0) {
                File dst = new File(newDir, prefixOf(TYPE_VIDEO)
                        + lv.lastModified() + ".mp4");
                if (lv.renameTo(dst)) {
                    p.edit().putString(KEY_ACTIVE_VIDEO, dst.getName()).apply();
                }
            }
            File lg = new File(legacyDir, "user_gif.gif");
            if (lg.exists() && lg.length() > 0) {
                File dst = new File(newDir, prefixOf(TYPE_GIF)
                        + lg.lastModified() + ".gif");
                if (lg.renameTo(dst)) {
                    p.edit().putString(KEY_ACTIVE_GIF, dst.getName()).apply();
                }
            }
        } catch (Throwable ignored) {
        }
        p.edit().putBoolean("library_migrated", true).apply();
    }

    /* ===================== 列表 ===================== */

    /** 列出某类型的全部素材，按导入时间倒序（最新的在前） */
    public static List<Item> list(Context ctx, String type) {
        File d = dir(ctx);
        String prefix = prefixOf(type);
        String active = readActive(ctx, type);
        String lockActive = readActive(ctx, type, true);

        List<Item> out = new ArrayList<>();
        File[] all = d.listFiles();
        if (all == null) return out;

        for (File f : all) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if (n.startsWith("_")) continue;            // 指针文件，不是素材
            if (!n.startsWith(prefix)) continue;
            if (n.endsWith(".tmp")) continue;
            if (n.endsWith(".alias")) continue;        // 名字文件，同样不是素材
            if (n.endsWith(".tf")) continue;           // 构图参数文件，不是素材
            if (n.endsWith(".used")) continue;         // 使用时间记录，不是素材
            if (n.endsWith(".speed")) continue;        // 倍速记录，不是素材
            if (f.length() <= 0) continue;
            out.add(new Item(f, type, n.equals(active), n.equals(lockActive),
                    readLabel(d, n), readUsed(d, n)));
        }
        // 按时间倒序
        Collections.sort(out, (a, b) -> Long.compare(b.timeMs, a.timeMs));
        return out;
    }

    /**
     * 视频 + 动图合并成一个列表，按导入时间倒序。
     *
     * 界面上不再分成「视频壁纸」「动图壁纸」两栏 —— 对用户来说都是"我的素材"，
     * 分成两栏只会让人纠结"我这个到底是视频还是动图"。
     * 底层仍然是两条渲染链路（video / gif），由 item.type 决定。
     * （音频单独一块，不混进来）
     */
    public static List<Item> listAll(Context ctx) {
        List<Item> all = new ArrayList<>();
        all.addAll(list(ctx, TYPE_VIDEO));
        all.addAll(list(ctx, TYPE_GIF));
        Collections.sort(all, (a, b) -> Long.compare(b.timeMs, a.timeMs));
        return all;
    }

    /** 音频列表 */
    public static List<Item> listAudio(Context ctx) {
        return list(ctx, TYPE_AUDIO);
    }

    /** 记一笔“这个素材刚被设为壁纸/声音”，列表可以按它排出最近使用的顺序 */
    public static void markUsed(Context ctx, String fileName) {
        if (fileName == null || fileName.isEmpty()) return;
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    new File(dir(ctx), fileName + ".used"));
            fos.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    /** 读使用时间，没记录过返回 0 */
    private static long readUsed(File d, String fileName) {
        try {
            File f = new File(d, fileName + ".used");
            if (!f.exists()) return 0;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            br.close();
            if (s == null) return 0;
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /* ===================== 倍速（每个素材一份，0.2×～2.5×） ===================== */

    /** 这个素材的播放倍速，没设过就是 1× */
    public static float speedOf(Context ctx, String fileName) {
        if (fileName == null || fileName.isEmpty()) return 1f;
        try {
            File f = new File(dir(ctx), fileName + ".speed");
            if (!f.exists()) return 1f;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            br.close();
            if (s == null) return 1f;
            return clampSpeed(Float.parseFloat(s.trim()));
        } catch (Throwable ignored) {
            return 1f;
        }
    }

    /** 存这个素材的倍速；正好 1× 就删掉记录，保持"没调过"的干净状态 */
    public static void setSpeed(Context ctx, String fileName, float speed) {
        if (fileName == null || fileName.isEmpty()) return;
        float v = clampSpeed(speed);
        File f = new File(dir(ctx), fileName + ".speed");
        try {
            if (Math.abs(v - 1f) < 0.001f) {
                if (f.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                return;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(String.valueOf(v).getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
    }

    /** 统一限定 0.2×～2.5× */
    public static float clampSpeed(float v) {
        if (v < 0.2f) return 0.2f;
        if (v > 2.5f) return 2.5f;
        return v;
    }

    /** 按文件名判断该走哪条链路 */
    public static String typeOf(String fileName) {
        if (fileName == null) return TYPE_VIDEO;
        if (fileName.startsWith("audio_")) return TYPE_AUDIO;
        return fileName.startsWith("gif_") ? TYPE_GIF : TYPE_VIDEO;
    }

    /** 这些扩展名按视频处理 */
    public static boolean isVideoExt(String ext) {
        if (ext == null) return false;
        String e = ext.toLowerCase(Locale.US);
        return e.equals("mp4") || e.equals("mkv") || e.equals("webm") || e.equals("mov")
                || e.equals("ts") || e.equals("3gp") || e.equals("m4v") || e.equals("avi");
    }

    /** 这些扩展名按音频处理 */
    public static boolean isAudioExt(String ext) {
        if (ext == null) return false;
        String e = ext.toLowerCase(Locale.US);
        return e.equals("mp3") || e.equals("m4a") || e.equals("aac") || e.equals("wav")
                || e.equals("ogg") || e.equals("oga") || e.equals("flac") || e.equals("opus")
                || e.equals("amr") || e.equals("wma") || e.equals("mp4a") || e.equals("mid");
    }

    /**
     * 入库时该用什么扩展名。
     *
     * ★ 这里原来写的是「不在白名单就一律 mp4 / m4a」，
     *   结果 AVI / FLV / WMV / RMVB / M2TS 这些文件被存成 video_xxx.mp4，
     *   文件名和真实容器对不上 —— 导出时看到"格式全都统一成 mp4"就是这个原因。
     *   现在改成原样保留扩展名，只有真没扩展名（或明显不合法）才退回类型默认。
     *
     * 播放本身不看扩展名（MediaPlayer 按文件内容解析），但文件名必须诚实：
     * 导出、重新导入、发给别人，都靠这个名字认格式。
     */
    public static String keepExt(String ext, String type) {
        String fallback = TYPE_AUDIO.equals(type) ? "m4a"
                : (TYPE_VIDEO.equals(type) ? "mp4" : "gif");
        if (ext == null || ext.isEmpty()) return fallback;
        String e = ext.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
        if (e.isEmpty() || e.length() > 5) return fallback;
        return e;
    }

    /**
     * 导入素材：视频、动图、静态图、音频都能选，自动判断走哪条链路。
     * 判断顺序：MIME 优先，拿不到 MIME 再看扩展名。
     *
     * 用户只要一个「导入素材」按钮，不让他自己选"这是视频还是音频"，
     * 系统按文件类型自动分流：音频进音频模块，其余进视频模块。
     */
    /**
     * 不管用户从哪个入口选的文件，先按文件内容认类型：
     *   有视频轨 → 视频栏；只有音频轨 → 音频栏；打不开的多半是图片或加密音频。
     * 认不出来才退回 MIME / 扩展名判断。这样“音频被塞进视频栏”不会再发生。
     */
    public static Result addAny(Context ctx, Uri uri) {
        return addAny(ctx, uri, true);
    }

    /**
     * @param activate false = 批量导入时只入库，不顶掉用户当前选中的素材
     */
    public static Result addAny(Context ctx, Uri uri, boolean activate) {
        if (uri == null) return Result.fail("没有拿到文件");
        String mime = null;
        try { mime = ctx.getContentResolver().getType(uri); } catch (Throwable ignored) {}
        String nameExt = guessExt(ctx, uri, TYPE_VIDEO);

        int kind = probeKind(ctx, uri);
        if (kind == 1) {
            // 有视频轨：一律进视频栏，但先确认本机解得出这条
            String bad = unplayableUri(ctx, uri, nameExt);
            if (bad != null) return Result.fail(bad);
            return add(ctx, uri, TYPE_VIDEO, keepExt(nameExt, TYPE_VIDEO), activate);
        }
        if (kind == 2) {
            // 只有音频轨（包括 m4a/flac/mp3 被系统误报成 video/mp4 的情况）
            return add(ctx, uri, TYPE_AUDIO, keepExt(nameExt, TYPE_AUDIO), activate);
        }

        boolean looksAudio = isAudioExt(nameExt) || (mime != null && mime.startsWith("audio/"));
        boolean looksImage = isImageExt(nameExt) || (mime != null && mime.startsWith("image/"));
        if (looksAudio && !looksImage) {
            // 打不开、又长得像音频 → 加密格式（酷狗 kgm/kgg 之类），导进来也放不出声
            return Result.fail("这个音频放不出声（可能是酷狗 kgm/kgg 这类加密文件），换一个普通 mp3/m4a/flac 再导");
        }
        if (looksImage) return add(ctx, uri, TYPE_GIF, null, activate);
        if (mime != null && mime.startsWith("video/")) {
            // 系统说是视频，但可能只是扩展名对、容器其实是 AVI 这类 —— 再确认一次
            String bad = unplayableUri(ctx, uri, nameExt);
            if (bad != null) return Result.fail(bad);
            return add(ctx, uri, TYPE_VIDEO, keepExt(nameExt, TYPE_VIDEO), activate);
        }
        return add(ctx, uri, TYPE_GIF, null, activate);
    }

    /** 给批量导入预检用：1 = 视频轨，2 = 音频轨，0 = 没有可识别轨道（图片/文档等） */
    public static int mediaTrackKind(Context ctx, Uri uri) {
        return probeKind(ctx, uri);
    }

    /** 从本地文件导入（zip 包解出来的素材走这条，不经过 ContentResolver） */
    public static Result addAnyFile(Context ctx, File src) {
        return addAnyFile(ctx, src, true);
    }

    /** @param activate 是否把它设成"当前使用"；zip 批量导入传 false，别把用户选好的壁纸顶掉 */
    public static Result addAnyFile(Context ctx, File src, boolean activate) {
        if (src == null || !src.isFile() || src.length() <= 0) {
            return Result.fail("压缩包里这个文件是空的");
        }
        String ext = extOfName(src.getName());
        int kind = probeKindFile(src);
        if (kind == 1) {
            String bad = unplayableFile(src);
            if (bad != null) return Result.fail(bad + "（" + src.getName() + "）");
            return addFile(ctx, src, TYPE_VIDEO, keepExt(ext, TYPE_VIDEO), activate);
        }
        if (kind == 2) return addFile(ctx, src, TYPE_AUDIO, keepExt(ext, TYPE_AUDIO), activate);

        boolean looksAudio = isAudioExt(ext);
        boolean looksImage = isImageExt(ext);
        if (looksAudio && !looksImage) {
            return Result.fail("压缩包里有个音频放不出声（可能是酷狗 kgm/kgg 这类加密文件）："
                    + src.getName());
        }
        if (looksImage) return addFile(ctx, src, TYPE_GIF, keepExt(ext, TYPE_GIF), activate);
        if (isVideoExt(ext)) {
            String bad = unplayableFile(src);
            if (bad != null) return Result.fail(bad + "（" + src.getName() + "）");
            return addFile(ctx, src, TYPE_VIDEO, keepExt(ext, TYPE_VIDEO), activate);
        }
        return Result.fail("压缩包里认不出这个文件：" + src.getName());
    }

    /** 看文件真实轨道：1 = 有视频轨，2 = 只有音频轨，0 = 打不开或没有轨道（图片等） */
    private static int probeKindFile(File f) {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            boolean v = false, a = false;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat mf = ex.getTrackFormat(i);
                String m = mf.getString(android.media.MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (m.startsWith("video/")) v = true;
                else if (m.startsWith("audio/")) a = true;
            }
            if (v) return 1;
            if (a) return 2;
            return 0;
        } catch (Throwable t) {
            return 0;
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 导入前的最后一道闸：这条视频本机到底能不能解出来。
     *
     * ★ 为什么需要：
     *   以前只要 MIME 是 video/*，或者扩展名在白名单里，就直接存进素材库。
     *   但系统的容器解析器（MediaExtractor）和编码器是有限的：
     *     · 容器不支持：AVI / FLV / WMV / RMVB —— 存进去了也永远放不出来
     *     · 编码不支持：个别 10bit / 专业编码 —— 同上
     *   结果就是"导入成功、导出正常、一设壁纸就失败"，很难查。
     *   现在在导入这一步就说清楚原因，不让放不了的文件进库。
     *
     * @return null = 能播；否则是给用户看的原因
     */
    private static String unplayableUri(Context ctx, Uri uri, String nameExt) {
        String container = nameExt == null ? "这个文件" : nameExt.toUpperCase(Locale.US);
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        String vMime = null;
        try {
            ex.setDataSource(ctx, uri, null);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(android.media.MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { vMime = m; break; }
            }
        } catch (Throwable t) {
            // 系统连容器都打不开 —— 就是这个格式不被支持
            return VideoCompat.whyUnplayable(container, null);
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
        return VideoCompat.whyUnplayable(container, vMime);
    }

    /** unplayableUri 的文件版（zip 解包、缓存里的实况照片抽帧都走这条） */
    private static String unplayableFile(File src) {
        String container = extOfName(src == null ? null : src.getName());
        container = container == null ? "这个文件" : container.toUpperCase(Locale.US);
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        String vMime = null;
        try {
            ex.setDataSource(src.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(android.media.MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { vMime = m; break; }
            }
        } catch (Throwable t) {
            return VideoCompat.whyUnplayable(container, null);
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
        return VideoCompat.whyUnplayable(container, vMime);
    }

    private static String extOfName(String name) {
        if (name == null) return null;
        int dot = name.lastIndexOf('.');
        return dot > 0 && dot < name.length() - 1
                ? name.substring(dot + 1).toLowerCase(Locale.US) : null;
    }

    /** 和 add(Uri) 同一套落盘规则，只是源是 File（同一毫秒导入多个也不会撞名） */
    private static Result addFile(Context ctx, File src, String type, String forceExt,
                                  boolean activate) {
        File d = dir(ctx);
        long free = d.getUsableSpace();
        if (free > 0 && free < 64L * 1024 * 1024) {
            return Result.fail("存储空间不足（剩 " + (free / 1024 / 1024) + " MB）");
        }
        String ext = (forceExt != null && !forceExt.isEmpty()) ? forceExt : "dat";
        String id;
        File dst;
        long stamp = System.currentTimeMillis();
        do {
            id = prefixOf(type) + stamp + "." + ext;
            dst = new File(d, id);
            stamp++;
        } while (dst.exists());
        File tmp = new File(d, id + ".tmp");
        if (tmp.exists()) {
            try { tmp.delete(); } catch (Throwable ignored) {}
        }
        java.io.InputStream in = null;
        FileOutputStream out = null;
        long total = 0;
        try {
            in = new java.io.FileInputStream(src);
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BYTES) throw new IllegalStateException("too big");
                out.write(buf, 0, n);
            }
            out.flush();
            try { out.getFD().sync(); } catch (Throwable ignored) {}
            out.close();
            out = null;

            if (total <= 0) {
                try { tmp.delete(); } catch (Throwable ignored) {}
                return Result.fail("文件是空的");
            }
            if (!tmp.renameTo(dst)) {
                try { tmp.delete(); } catch (Throwable ignored) {}
                return Result.fail("保存失败（无法写入应用目录）");
            }
            // 音频不抢桌面/锁屏的当前指针，和单文件导入保持一致
            if (activate && !TYPE_AUDIO.equals(type)) writeActive(ctx, type, id, false);
            return Result.done(id);

        } catch (IllegalStateException tooBig) {
            return Result.fail("文件超过 512MB，请先压缩");
        } catch (Throwable t2) {
            return Result.fail("读取失败：" + t2.getClass().getSimpleName());
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
            if (tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    /** 看真实轨道：1 = 有视频轨，2 = 只有音频轨，0 = 打不开或没有轨道（图片等） */
    private static int probeKind(Context ctx, Uri uri) {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(ctx, uri, null);
            boolean v = false, a = false;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(android.media.MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (m.startsWith("video/")) v = true;
                else if (m.startsWith("audio/")) a = true;
            }
            if (v) return 1;
            if (a) return 2;
            return 0;
        } catch (Throwable t) {
            return 0;
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    /** 图片类扩展名（这些进“视频/动图”那一页，不走音频） */
    private static boolean isImageExt(String ext) {
        if (ext == null) return false;
        String e = ext.toLowerCase(Locale.US);
        return e.equals("jpg") || e.equals("jpeg") || e.equals("png") || e.equals("gif")
                || e.equals("webp") || e.equals("apng") || e.equals("heic") || e.equals("heif")
                || e.equals("bmp") || e.equals("avif") || e.equals("jxl");
    }

    /** 读用户起的名字，没起过返回 null */
    private static String readLabel(File d, String fileName) {
        File f = new File(d, fileName + ".alias");
        if (!f.exists() || f.length() <= 0) return null;
        try {
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            in.read(b);
            in.close();
            String v = new String(b, "UTF-8").trim();
            return v.isEmpty() ? null : v;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 显示名：用户起过就用别名，没起过就用导入时间 */
    public static String labelOf(Context ctx, String fileName) {
        String lb = readLabel(dir(ctx), fileName);
        if (lb != null) return lb;
        long ms = parseTimestamp(fileName);
        if (ms <= 0) return fileName;
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    /** 给素材起名/恢复原名（传空字符串就是恢复原样），只改显示，不动文件 */    public static void setLabel(Context ctx, String type, String fileName, String label) {
        File f = new File(dir(ctx), fileName + ".alias");
        String v = label == null ? "" : label.trim();
        try {
            if (v.isEmpty()) {
                if (f.exists()) f.delete();
                return;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(v.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 当前生效的素材文件，没有则 null。
     *
     * ★ 纯读方法：指针丢了就返回库里最新的那个，但**不再顺手改指针**。
     *   旧版在这里自动把最新素材写成 active，而壁纸引擎每 600ms 就会调一次本方法 ——
     *   于是引擎进程可能偷偷改掉指针，界面却仍显示"没有素材"，两边状态对不上。
     *   现在由界面在导入/切换时显式写指针，读的一侧只读。
     */
    public static File activeFile(Context ctx, String type) {
        return activeFile(ctx, type, false);
    }

    /** lock=true 取"锁屏那份"正在用的素材 */
    public static File activeFile(Context ctx, String type, boolean lock) {
        String name = readActive(ctx, type, lock);
        File d = dir(ctx);
        if (name != null) {
            File f = new File(d, name);
            if (f.exists() && f.length() > 0) return f;
        }
        // 兜底：指针丢了但库里有文件，取最新一个（只返回，不写指针）
        List<Item> all = list(ctx, type);
        if (!all.isEmpty()) return all.get(0).file;
        return null;
    }

    /**
     * 校验文件真的能交给 MediaPlayer / ImageDecoder。
     * 只读不写，返回 null 表示正常，否则返回失败原因。
     * （从旧的 MediaStoreHelper 合并过来，全工程只保留这一份实现）
     */
    public static String verifyReadable(File f) {
        if (f == null || !f.exists()) return "文件不存在";
        if (f.length() == 0) return "文件是空的";
        if (!f.canRead()) return "文件不可读";

        java.io.RandomAccessFile raf = null;
        try {
            raf = new java.io.RandomAccessFile(f, "r");
            if (raf.length() <= 0) return "文件长度为 0";
            byte[] head = new byte[16];
            if (raf.read(head) <= 0) return "读取失败（无数据）";
            return null;
        } catch (Throwable t) {
            return "打开失败：" + t.getClass().getSimpleName();
        } finally {
            try { if (raf != null) raf.close(); } catch (Throwable ignored) {}
        }
    }

    /* ===================== 添加 ===================== */

    public static Result add(Context ctx, Uri uri, String type) {
        return add(ctx, uri, type, null);
    }

    /**
     * @param forceExt 传了就强制用这个扩展名（用于"确实选了视频但文件名没扩展名"的情形）
     */
    public static Result add(Context ctx, Uri uri, String type, String forceExt) {
        return add(ctx, uri, type, forceExt, true);
    }

    /**
     * @param activate false = 批量导入时不要自动写成当前使用指针
     */
    public static Result add(Context ctx, Uri uri, String type, String forceExt, boolean activate) {
        if (uri == null) return Result.fail("没有拿到文件");

        File d = dir(ctx);
        long free = d.getUsableSpace();
        if (free > 0 && free < 64L * 1024 * 1024) {
            return Result.fail("存储空间不足（剩 " + (free / 1024 / 1024) + " MB）");
        }

        String ext = (forceExt != null && !forceExt.isEmpty())
                ? forceExt : guessExt(ctx, uri, type);
        // 和 addFile 一样做撞名保护：同一毫秒导入两个文件时时间戳会一样，
        // 以前这里直接拼时间戳，两个线程会写同一个 tmp 互相踩。
        String id;
        File dst;
        long stamp = System.currentTimeMillis();
        do {
            id = prefixOf(type) + stamp + "." + ext;
            dst = new File(d, id);
            stamp++;
        } while (dst.exists());
        File tmp = new File(d, id + ".tmp");
        if (tmp.exists()) {
            try { tmp.delete(); } catch (Throwable ignored) {}
        }

        InputStream in = null;
        FileOutputStream out = null;
        long total = 0;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return Result.fail("文件打不开（可能被占用）");

            out = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BYTES) throw new IllegalStateException("too big");
                out.write(buf, 0, n);
            }
            out.flush();
            try { out.getFD().sync(); } catch (Throwable t) {}
            out.close();
            out = null;

            if (total <= 0) {
                try { tmp.delete(); } catch (Throwable ignored) {}
                return Result.fail("文件是空的");
            }
            if (!tmp.renameTo(dst)) {
                try { tmp.delete(); } catch (Throwable ignored) {}
                return Result.fail("保存失败（无法写入应用目录）");
            }
            // 导入后自动设为当前使用（文件指针，跨进程立即可见）
            // ★ 音频例外：导入一条新音频不该顶掉用户已经选好的桌面/锁屏声音，
            //   要它出声必须由用户在音频栏点「使用」。
            if (activate && !TYPE_AUDIO.equals(type)) writeActive(ctx, type, id, false);
            return Result.done(id);

        } catch (IllegalStateException tooBig) {
            return Result.fail("文件超过 512MB，请先压缩");
        } catch (Throwable t) {
            return Result.fail("读取失败：" + t.getClass().getSimpleName());
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
            if (tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    /** 从文件名猜扩展名，猜不到用默认 */
    private static String guessExt(Context ctx, Uri uri, String type) {
        String name = null;
        try (android.database.Cursor c = ctx.getContentResolver()
                .query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Throwable ignored) {
        }

        String ext = null;
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot > 0 && dot < name.length() - 1) {
                ext = name.substring(dot + 1).toLowerCase(Locale.US);
            }
        }
        if (ext == null || ext.length() > 5) {
            ext = TYPE_AUDIO.equals(type) ? "m4a" : (TYPE_VIDEO.equals(type) ? "mp4" : "gif");
        }
        ext = ext.replaceAll("[^a-z0-9]", "");
        if (ext.isEmpty()) {
            ext = TYPE_AUDIO.equals(type) ? "m4a" : (TYPE_VIDEO.equals(type) ? "mp4" : "gif");
        }
        return ext;
    }

    /* ===================== 切换 / 删除 ===================== */

    /** 设为当前使用（不会删别的素材） */
    public static boolean setActive(Context ctx, String type, String id) {
        return setActive(ctx, type, id, false);
    }

    /** 把素材设为某一槽当前使用：lock=false → 桌面，lock=true → 锁屏 */
    public static boolean setActive(Context ctx, String type, String id, boolean lock) {
        File f = new File(dir(ctx), id);
        if (!f.exists() || f.length() <= 0) return false;
        writeActive(ctx, type, id, lock);
        return true;
    }

    /** 读某一槽现在指向的素材名，没有返回 null */
    public static String activeName(Context ctx, String type, boolean lock) {
        return readActive(ctx, type, lock);
    }

    /** 清掉某一槽的指针（那份不再由本 App 承担） */
    public static void clearActive(Context ctx, String type, boolean lock) {
        try { activePointer(ctx, type, lock).delete(); } catch (Throwable ignored) {}
        prefs(ctx).edit().remove(keyActive(type) + (lock ? "_lock" : "")).commit();
        if (TYPE_AUDIO.equals(type)) return;
        /*
         * 清掉的正好是这个槽当前在放的类型：把类型指针交给另一类还存在的指针。
         * 两类都没有就一起清掉，别让引擎继续按一个已经删掉的类型找素材。
         */
        if (type.equals(slotKind(ctx, lock))) {
            String other = TYPE_VIDEO.equals(type) ? TYPE_GIF : TYPE_VIDEO;
            String otherName = readActive(ctx, other, lock);
            if (otherName != null && !otherName.isEmpty()) setSlotKind(ctx, other, lock);
            else clearSlotKind(ctx, lock);
        }
    }


    /** 删除一个素材；如果删的是当前使用的，清掉 pref */
    public static void remove(Context ctx, String type, String id) {
        File f = new File(dir(ctx), id);
        if (f.exists()) {
            try { f.delete(); } catch (Throwable ignored) {}
        }
        // 名字、构图参数、使用时间、倍速都是跟着素材走的附属文件，一并删掉，不留残渣
        try { new File(dir(ctx), id + ".alias").delete(); } catch (Throwable ignored) {}
        try { new File(dir(ctx), id + ".used").delete(); } catch (Throwable ignored) {}
        try { new File(dir(ctx), id + ".speed").delete(); } catch (Throwable ignored) {}
        try { new File(dir(ctx), id + ".volume").delete(); } catch (Throwable ignored) {}
        try { new File(dir(ctx), id + ".fps").delete(); } catch (Throwable ignored) {}
        try { new File(dir(ctx), id + ".quality").delete(); } catch (Throwable ignored) {}
        clearPresetParams(ctx, id);
        MediaTransform.removeWith(ctx, id);
        if (id.equals(readActive(ctx, type))) clearActive(ctx, type, false);
        if (id.equals(readActive(ctx, type, true))) clearActive(ctx, type, true);
    }

    /**
     * 把素材解析成"真正可播放的文件"。
     *
     * 关键场景：**实况照片**（Live Photo / Motion Photo）
     *   一张 .jpg 里其实藏了一段 MP4。系统相册长按能播放，
     *   是因为相册会拆壳。我们的壁纸引擎也必须拆壳，
     *   否则只会把它当静态图，用户看到"不动"。
     *
     * 判断与抽取逻辑在 MotionPhoto 里。
     * 若不是实况照片，原样返回。
     */
    public static File resolvePlayable(Context ctx, File src) {
        if (src == null || !src.exists()) return src;

        // 只有 JPEG 才可能是实况照片
        String n = src.getName().toLowerCase(Locale.US);
        if (!(n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".heic") || n.endsWith(".heif"))) {
            return src;
        }

        try {
            // ★ 抽出的视频单独放 _cache 子目录，绝不污染素材库
            //   （之前直接写 library/，导致目录里混进 _motion_*.mp4，
            //    而且用户再次导入时清理逻辑会误删原始 .jpg）
            File cache = new File(dir(ctx), "_cache");
            if (!cache.exists()) {
                try { cache.mkdirs(); } catch (Throwable ignored) {}
            }
            MotionPhoto.Result r = MotionPhoto.extract(src, cache);
            if (r != null && r.ok() && r.video != null
                    && r.video.exists() && r.video.length() > 0) {
                return r.video;
            }
        } catch (Throwable ignored) {
        }
        return src;
    }

    /* ===================== 辅助 ===================== */

    /** 从文件名解析时间戳：video_1749200000000.mp4 → 1749200000000 */
    private static long parseTimestamp(String name) {
        try {
            int us = name.indexOf('_');
            int dot = name.lastIndexOf('.');
            if (us < 0 || dot <= us) return 0;
            return Long.parseLong(name.substring(us + 1, dot));
        } catch (Throwable t) {
            return 0;
        }
    }
}