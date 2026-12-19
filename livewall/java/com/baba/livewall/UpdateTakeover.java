package com.baba.livewall;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 版本接管：覆盖安装后第一次启动时把旧版留下的素材收进来、把旧残留清掉。
 *
 * 说明：
 * - 同包名 + 同签名 + versionCode 递增时，系统本身就把旧版替换掉，
 *   /data/data/<包名>/files/library 原样保留，不会丢素材；这里只做补漏。
 * - 旧版本如果曾把素材放在 app_media、library_old、外部 files 目录，
 *   这里扫一遍、导入到当前素材库、再删掉旧副本。
 * - 顺带清掉导入中断留下的 .tmp 和找不到源文件的 .used/.speed/.alias 附属文件。
 */
public final class UpdateTakeover {

    private static final String TAG = "LiveWall";
    private static final String KEY_VERSION = "takeover_version_code";
    private static final String[] MEDIA_EXT = {
            "mp4", "mkv", "webm", "mov", "m4v", "3gp",
            "gif", "webp", "apng", "png", "jpg", "jpeg",
            "mp3", "m4a", "flac", "wav", "aac", "ogg", "opus"
    };

    private UpdateTakeover() {
    }

    public static void run(Context ctx) {
        if (ctx == null) return;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            int code = pi.versionCode;
            SharedPreferences p = MediaLibrary.prefs(ctx);
            int last = p.getInt(KEY_VERSION, 0);
            if (last == code) return;

            File lib = MediaLibrary.dir(ctx);
            List<File> roots = new ArrayList<>();
            roots.add(new File(ctx.getFilesDir(), "app_media"));
            roots.add(new File(ctx.getFilesDir(), "library_old"));
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                roots.add(new File(ext, "app_media"));
                roots.add(new File(ext, "library_old"));
            }

            int imported = 0;
            for (File r : roots) imported += scan(ctx, r, lib, 0);

            int cleaned = clean(lib);
            deleteTree(new File(ctx.getFilesDir(), "update"));

            p.edit().putInt(KEY_VERSION, code).apply();
            Log.i(TAG, "[takeover] v" + code + " last=" + last
                    + " imported=" + imported + " cleaned=" + cleaned);
        } catch (Throwable t) {
            Log.w(TAG, "[takeover] failed: " + t);
        }
    }

    /** 递归扫旧目录，导入后删源；返回导入成功的条数 */
    private static int scan(Context ctx, File dir, File lib, int depth) {
        if (dir == null || !dir.exists() || depth > 3) return 0;
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (f.isDirectory()) {
                if (samePath(f, lib)) continue;
                n += scan(ctx, f, lib, depth + 1);
                continue;
            }
            if (!isMedia(f.getName())) continue;
            if (samePath(f.getParentFile(), lib)) continue;
            if (duplicate(lib, f)) {
                deleteQuiet(f);
                continue;
            }
            MediaLibrary.Result r = MediaLibrary.addAnyFile(ctx, f, false);
            if (r != null && r.ok) {
                n++;
                deleteQuiet(f);
            }
        }
        return n;
    }

    /** 素材库里已经有同大小的同类文件，就不重复导入 */
    private static boolean duplicate(File lib, File src) {
        File[] fs = lib.listFiles();
        if (fs == null) return false;
        long len = src.length();
        for (File f : fs) {
            if (!f.isFile()) continue;
            if (!isMedia(f.getName())) continue;
            if (f.length() == len) return true;
        }
        return false;
    }

    /** 清掉中断导入的 .tmp，和源文件已经不存在的 .used/.speed/.alias */
    private static int clean(File lib) {
        File[] fs = lib.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            String name = f.getName();
            if (!f.isFile()) continue;
            if (name.endsWith(".tmp")) {
                if (deleteQuiet(f)) n++;
                continue;
            }
            String side = null;
            if (name.endsWith(".used")) side = name.substring(0, name.length() - 5);
            else if (name.endsWith(".speed")) side = name.substring(0, name.length() - 6);
            else if (name.endsWith(".alias")) side = name.substring(0, name.length() - 6);
            if (side != null && !new File(lib, side).exists()) {
                if (deleteQuiet(f)) n++;
            }
        }
        return n;
    }

    private static boolean isMedia(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot >= name.length() - 1) return false;
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        for (String e : MEDIA_EXT) if (e.equals(ext)) return true;
        return false;
    }

    private static boolean samePath(File a, File b) {
        if (a == null || b == null) return false;
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (Throwable t) {
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    private static boolean deleteQuiet(File f) {
        try {
            return f.delete();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        deleteQuiet(f);
    }
}
