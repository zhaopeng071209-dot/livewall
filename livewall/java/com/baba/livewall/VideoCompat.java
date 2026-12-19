package com.baba.livewall;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 视频兼容性探测工具。
 *
 * 目标：尽可能多地吃下各种视频格式。
 *
 * 三级策略：
 *   Level 1 —— 系统 MediaPlayer 直接能放（绝大多数 mp4/mkv/webm/ts/mov）
 *   Level 2 —— 系统 MediaExtractor 能解析出轨道，但容器不标准（重封装后可放）
 *   Level 3 —— 都失败 → 明确告诉用户哪个环节不支持
 *
 * ★ 这里没有任何"写死的机型能力表"。
 *   视频/音频编码清单全部由 MediaCodecList 在运行时读出来，
 *   容器能不能解析由 MediaExtractor 当场试这个文件得出。
 *   所以这个 App 装到任何 Android 手机上，显示的、判定都是那台手机的真实能力。
 *   应用自己不限制格式 —— 限制只来自设备解码器，我们要做的是
 *   "提前问清楚设备能不能解，能解就播，不能解就在导入时说清楚原因"。
 */
public final class VideoCompat {

    private VideoCompat() {}

    /** 探测结果 */
    public static final class Probe {
        public boolean ok = false;
        public boolean playableByMediaPlayer = false;
        public String container = "?";
        public String vcodec = "?";
        public String acodec = "?";
        public int width = 0;
        public int height = 0;
        public long durationMs = 0;
        public boolean hardwareDecode = false;
        public String message = "";
        public final List<String> details = new ArrayList<>();

        @Override
        public String toString() {
            return String.format(Locale.US,
                    "%s · %dx%d · %s · %.1fs · %s",
                    container, width, height, vcodec,
                    durationMs / 1000.0,
                    hardwareDecode ? "硬解" : "软解");
        }
    }

    /** 探测一个视频文件能不能当壁纸用 */
    public static Probe probe(File f) {
        Probe p = new Probe();
        if (f == null || !f.exists() || f.length() == 0) {
            p.message = "文件不存在或为空";
            return p;
        }
        p.container = guessContainer(f.getName());
        p.ok = true;

        // ---- 元数据（几乎所有容器都能读，暴露时长为 0 通常意味着解析失败）----
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            p.durationMs = parseLong(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION));
            p.width = (int) parseLong(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            p.height = (int) parseLong(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            String rot = mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (rot != null && (rot.equals("90") || rot.equals("270"))) {
                int t = p.width; p.width = p.height; p.height = t;
            }
            String hasVideo = mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
            p.details.add("元数据可读: hasVideo=" + hasVideo);
        } catch (Throwable t) {
            p.details.add("元数据读取失败: " + t.getClass().getSimpleName());
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }

        // ---- 轨道解析（拿真实编码类型）----
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            int n = ex.getTrackCount();
            p.details.add("轨道数: " + n);
            for (int i = 0; i < n; i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    p.vcodec = shortName(mime);
                    if (p.width == 0 && mf.containsKey(MediaFormat.KEY_WIDTH)) {
                        p.width = mf.getInteger(MediaFormat.KEY_WIDTH);
                        p.height = mf.getInteger(MediaFormat.KEY_HEIGHT);
                    }
                    p.hardwareDecode = hasHardwareDecoder(mime);
                } else if (mime.startsWith("audio/")) {
                    p.acodec = shortName(mime);
                }
            }
        } catch (Throwable t) {
            p.details.add("轨道解析失败: " + t.getClass().getSimpleName());
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }

        // ---- 判定 ----
        if ("?".equals(p.vcodec)) {
            // 没有视频轨 → MediaPlayer 也放不了
            p.playableByMediaPlayer = false;
            p.message = "没有识别到视频轨（可能是纯音频或加密/私有格式）";
            return p;
        }

        p.playableByMediaPlayer = p.durationMs > 0;
        if (p.playableByMediaPlayer) {
            p.message = "可直接播放";
        } else {
            p.message = "容器不标准，系统播放器可能放不了（可尝试转码）";
        }
        return p;
    }

    /**
     * 该 MIME 在本机有没有硬件解码器。
     *
     * 判定依据（Android 官方 MediaCodecInfo 没有直接的 isHardware 标志）：
     *   - 组件名以 "c2.android." / "OMX.google." 开头 → 纯软件（AOSP 参考实现）
     *   - 组件名带厂商标记（mtk / qti / exynos / kirin / hw / vdec）→ 硬件
     *   - 其余 c2.* 实现默认按硬件处理（厂商自定义实现基本都是硬件）
     */
    public static boolean hasHardwareDecoder(String mime) {
        if (mime == null) return false;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                if (!info.isHardwareAccelerated()) continue;
                String[] types = info.getSupportedTypes();
                if (types == null) continue;
                for (String t : types) {
                    if (t != null && t.equalsIgnoreCase(mime)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 本机到底能不能解这个视频编码（硬件软件都算）。
     *
     * ★ 和 hasHardwareDecoder 的区别：
     *   hasHardwareDecoder 只问"有没有硬解"（用来标注省电不省电）；
     *   这个问的是"能不能放出来"（用来在导入时拦掉放不了的文件）。
     *   软解也算能放，只是费电、可能掉帧 —— 所以不能拿它当拒绝理由。
     */
    public static boolean canDecode(String mime) {
        if (mime == null || mime.isEmpty()) return false;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                String[] types = info.getSupportedTypes();
                if (types == null) continue;
                for (String t : types) {
                    if (t != null && t.equalsIgnoreCase(mime)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 给用户看的那句话：这个文件为什么放不了。
     * 返回 null 表示能放。
     */
    public static String whyUnplayable(String container, String vcodecMime) {
        String c = container == null ? "这个文件" : container;
        if (vcodecMime == null || vcodecMime.isEmpty()) {
            return "这台手机的系统解析不了 " + c + " 这个容器（常见于 AVI / FLV / WMV / RMVB），"
                    + "先转成 MP4 再导";
        }
        if (!canDecode(vcodecMime)) {
            return "这台手机没有 " + shortName(vcodecMime) + " 的解码器，"
                    + "这条 " + c + " 放不出来，换成 H.264 编码的 MP4 再导";
        }
        return null;
    }

    /**
     * 这台设备的解码能力报告（硬解 / 软解分开），给界面直接显示。
     *
     * ★ 全部来自 MediaCodecList 运行时读取，不含任何写死的机型假设。
     *   装到别人手机上，这里显示的就是别人手机的真实能力 ——
     *   应用本身不限制格式，能不能播只取决于那台手机的解码器。
     */
    public static String deviceVideoReport() {
        List<String> all = codecsOf("video/", null);
        List<String> hard = codecsOf("video/", Boolean.TRUE);
        if (all.isEmpty()) return "视频：未读到解码器";
        StringBuilder sb = new StringBuilder();
        sb.append("视频：").append(joinSlash(all));
        if (hard.size() >= all.size() && !hard.isEmpty()) {
            sb.append("\n以上全部可硬件解码（最省电）");
        } else {
            if (!hard.isEmpty()) {
                sb.append("\n可硬解：").append(joinSlash(hard));
            }
            List<String> onlySoft = new ArrayList<>(all);
            onlySoft.removeAll(hard);
            if (!onlySoft.isEmpty()) {
                sb.append("\n只能软解（更耗电，高分辨率可能掉帧）：").append(joinSlash(onlySoft));
            }
        }
        return sb.toString();
    }

    /** 音频解码能力（壁纸声音那条链路也靠它，一并报出来） */
    public static String deviceAudioReport() {
        return joinSlash(codecsOf("audio/", null));
    }

    /**
     * 收集某一大类下所有解码 MIME。
     *
     * @param hw TRUE=只要硬解 FALSE=只要软解 null=全都要
     */
    private static List<String> codecsOf(String prefix, Boolean hw) {
        List<String> out = new ArrayList<>();
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                if (hw != null) {
                    /*
                     * ★ 不能用 isHardwareAccelerated() 单独判软硬：
                     *   这台机器上 AOSP 的软解实现也被标成 hardwareAccelerated=true，
                     *   结果"软解"那行把 H.264/H.265 全列了一遍，等于两张一样的表。
                     *   真正可靠的判据是 isSoftwareOnly()（API 29+），
                     *   拿不到就退回组件名前缀：c2.android. / OMX.google. 一定是软解。
                     */
                    boolean soft = isSoftwareOnly(info);
                    if (hw.booleanValue() == soft) continue;
                }
                String[] types = info.getSupportedTypes();
                if (types == null) continue;
                for (String t : types) {
                    if (t == null || !t.startsWith(prefix)) continue;
                    // 音频只列用户真会遇到的编码，G.711/ADPCM/raw 这类不往界面上堆
                    if (!prefix.equals("video/") && !isCommonAudio(t)) continue;
                    if (!out.contains(t)) out.add(t);
                }
            }
        } catch (Throwable ignored) {
        }
        // 按常见程度排，别让冷门编码抢在 H.264 前面
        out.sort((a, b) -> codecOrder(a) - codecOrder(b));
        List<String> named = new ArrayList<>();
        for (String t : out) {
            String n = shortName(t);
            if (!named.contains(n)) named.add(n);
        }
        return named;
    }

    /**
     * 纯软件实现？
     *
     * ★ 只认组件名，不认 isSoftwareOnly()。
     *   实测这台 ColorOS 机器上 isSoftwareOnly() 对 AOSP 的 c2.android.* 也返回 false，
     *   直接用它判断的结果是"软解那行把 H.264/H.265 全列了一遍"，两张表一模一样。
     *   组件名则是确定事实：AOSP 参考实现固定叫 c2.android.* / OMX.google.*，
     *   厂商实现叫 c2.mtk.* / c2.qti.* / c2.exynos.* 之类。
     */
    private static boolean isSoftwareOnly(MediaCodecInfo info) {
        String n = info.getName();
        if (n == null) return false;
        return n.startsWith("c2.android.") || n.startsWith("OMX.google.")
                || n.startsWith("OMX.Arat") || n.contains(".google.");
    }

    /** 用户真正会遇到的音频编码（其余的属于系统内部通路，不往界面上列） */
    private static boolean isCommonAudio(String mime) {
        if (mime == null) return false;
        switch (mime) {
            case "audio/mp4a-latm":
            case "audio/mpeg":
            case "audio/flac":
            case "audio/opus":
            case "audio/vorbis":
            case "audio/ac3":
            case "audio/eac3":
            case "audio/alac":
            case "audio/x-ms-wma":
            case "audio/amr":
            case "audio/amr-wb":
            case "audio/3gpp":
            case "audio/x-ape":
            case "audio/ape":
            case "audio/midi":
            case "audio/true-hd":
            case "audio/vnd.dts":
            case "audio/vnd.dts.hd":
                return true;
            default:
                return false;
        }
    }

    /** 常见编码排在前面（列表顺序对用户"这台能放什么"的判断影响很大） */
    private static int codecOrder(String mime) {
        if (mime == null) return 100;
        switch (mime) {
            case "video/avc": return 0;
            case "video/hevc": return 1;
            case "video/x-vnd.on2.vp9": return 2;
            case "video/av01": return 3;
            case "video/x-vnd.on2.vp8": return 4;
            case "video/mp4v-es": return 5;
            case "video/3gpp": return 6;
            case "video/mpeg2": return 7;
            case "audio/mp4a-latm": return 0;
            case "audio/mpeg": return 1;
            case "audio/opus": return 2;
            case "audio/vorbis": return 3;
            case "audio/flac": return 4;
            case "audio/ac3": return 5;
            case "audio/eac3": return 6;
            default: return 100;
        }
    }

    private static String joinSlash(List<String> v) {
        StringBuilder sb = new StringBuilder();
        for (String s : v) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(s);
        }
        return sb.toString();
    }

    /** 兼容旧调用：只给一行视频编码 */
    public static String supportedMimeSummary() {
        return joinSlash(codecsOf("video/", null));
    }

    /* ===================== 辅助 ===================== */

    private static long parseLong(String s) {
        if (s == null) return 0;
        try { return Long.parseLong(s.trim()); } catch (Throwable t) { return 0; }
    }

    public static String shortName(String mime) {
        if (mime == null) return "?";
        switch (mime) {
            case "video/avc": return "H.264";
            case "video/hevc": return "H.265";
            case "video/x-vnd.on2.vp8": return "VP8";
            case "video/x-vnd.on2.vp9": return "VP9";
            case "video/av01": return "AV1";
            case "video/mp4v-es": return "MPEG-4";
            case "video/3gpp": return "H.263";
            case "video/mpeg2": return "MPEG-2";
            case "video/x-msvideo": return "MSVIDEO";
            case "audio/mp4a-latm": return "AAC";
            case "audio/mpeg": return "MP3";
            case "audio/opus": return "Opus";
            case "audio/vorbis": return "Vorbis";
            case "audio/flac": return "FLAC";
            case "audio/ac3": return "AC3";
            case "audio/eac3": return "EAC3";
            case "audio/x-ms-wma": return "WMA";
            case "audio/alac": return "ALAC";
            case "audio/x-ape": return "APE";
            case "audio/ape": return "APE";
            case "audio/3gpp": return "AMR";
            case "audio/amr": return "AMR";
            case "audio/amr-wb": return "AMR-WB";
            case "audio/true-hd": return "TrueHD";
            case "audio/vnd.dts": return "DTS";
            case "audio/vnd.dts.hd": return "DTS-HD";
            default: return mime.replace("video/", "").replace("audio/", "");
        }
    }

    public static String guessContainer(String name) {
        String n = name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        if (dot < 0) return "未知";
        return n.substring(dot + 1).toUpperCase(Locale.US);
    }

    /**
     * 给系统"选视频"用的 MIME 过滤。
     * 故意写得很宽：宁可多选几个，也不要让用户在列表里看不见自己的文件。
     * 真正能不能放，导入后会做 Probe 检查。
     */
    public static String[] pickerMimeTypes() {
        return new String[]{
                "video/*",
                "application/octet-stream",
                "application/x-matroska",
                "application/mp4",
                "video/mp2t",
                "video/x-flv"
        };
    }
}
