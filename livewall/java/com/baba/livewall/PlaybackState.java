package com.baba.livewall;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 播放进度快照（跨进程只读小文件）。
 *
 * 视频壁纸跑在 :wallpaper 进程，音频宿主和悬浮球跑在主进程，
 * 三方不能直接 share 对象；这里沿用工程既有的"文件当总线"做法：
 *   _playback_video.json  壁纸进程每 0.5 秒写一次
 *   _playback_audio.json  音频宿主每 0.8 秒写一次
 * 悬浮球 0.5 秒读一次，拖动进度条时发广播命令。
 *
 * 写入用 tmp + rename，避免悬浮球读到写了一半的 JSON。
 */
final class PlaybackState {

    static final String ACTION_VIDEO_CMD = "com.baba.livewall.action.VIDEO_CMD";
    static final String ACTION_AUDIO_CMD = "com.baba.livewall.action.AUDIO_CMD";
    static final String EXTRA_CMD = "cmd";
    static final String EXTRA_MS = "ms";
    static final String EXTRA_LOCK = "lock";

    static final String CMD_PLAY = "play";
    static final String CMD_PAUSE = "pause";
    static final String CMD_SEEK = "seek";
    static final String CMD_RESTART = "restart";
    /** 歌单内上一首 / 下一首（未挂歌单时宿主侧安全 no-op） */
    static final String CMD_PREV = "prev";
    static final String CMD_NEXT = "next";
    /** 播放来源变了（单曲 ↔ 歌单）：让宿主按当前指针重建这一路播放器 */
    static final String CMD_RELOAD = "reload";

    private static final String VIDEO_FILE = "_playback_video.json";
    private static final String AUDIO_FILE = "_playback_audio.json";

    private PlaybackState() {
    }

    static void writeVideo(Context c, String name, boolean lock, long pos, long dur,
                           boolean playing) {
        try {
            JSONObject o = new JSONObject();
            o.put("name", name == null ? "" : name);
            o.put("label", label(c, name));
            o.put("lock", lock);
            o.put("pos", Math.max(0, pos));
            o.put("dur", Math.max(0, dur));
            o.put("playing", playing);
            o.put("ts", System.currentTimeMillis());
            write(c, VIDEO_FILE, o);
        } catch (Throwable ignored) {
        }
    }

    static JSONObject readVideo(Context c) {
        return read(c, VIDEO_FILE);
    }

    static void writeAudio(Context c, JSONObject audio) {
        try {
            if (audio == null) return;
            audio.put("ts", System.currentTimeMillis());
            write(c, AUDIO_FILE, audio);
        } catch (Throwable ignored) {
        }
    }

    static JSONObject readAudio(Context c) {
        return read(c, AUDIO_FILE);
    }

    static String label(Context c, String name) {
        if (name == null || name.isEmpty()) return "";
        try {
            String s = MediaLibrary.labelOf(c, name);
            return s == null || s.isEmpty() ? stripExt(name) : s;
        } catch (Throwable t) {
            return stripExt(name);
        }
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static void write(Context c, String fileName, JSONObject o) {
        FileOutputStream out = null;
        try {
            File dir = MediaLibrary.dir(c);
            File f = new File(dir, fileName);
            File tmp = new File(dir, fileName + ".tmp");
            out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();
            out = null;
            if (!tmp.renameTo(f)) {
                // 个别 ROM rename 会失败，退回直接覆盖
                try { f.delete(); } catch (Throwable ignored) { }
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
        }
    }

    private static JSONObject read(Context c, String fileName) {
        FileInputStream in = null;
        try {
            File f = new File(MediaLibrary.dir(c), fileName);
            if (!f.exists() || f.length() <= 0) return null;
            in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(8192, f.length())];
            int n = in.read(buf);
            if (n <= 0) return null;
            String s = new String(buf, 0, n, StandardCharsets.UTF_8);
            return new JSONObject(s);
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }
}
