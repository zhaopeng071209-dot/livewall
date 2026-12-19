package com.baba.livewall;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * 把一条带音轨的视频拆成两份：只剩画面的 mp4 + 只剩声音的 m4a。
 *
 * 为什么不用"原视频 + 抽出来的 WAV"：
 *   那样是白占两份空间 —— 原视频里音轨还在（只是不播），再存一份未压缩 PCM，
 *   一条 3 分钟的视频能多出几十 MB。用户直接就说"额外增加了内存"。
 *   这里用 MediaExtractor + MediaMuxer 原样搬样本（不转码、不重新编码）：
 *     视频 → 只含视频轨的 mp4，音轨从文件里真正消失
 *     音频 → 只含音频轨的 m4a，还是原来的压缩格式
 *   两份加起来≈原文件大小，没有额外占用，画质一点没掉。
 *
 * 拆不出来（比如容器塞不下这条音频编码）时返回 false，调用方保留原视频不动。
 */
public final class MediaSplit {

    private MediaSplit() {}

    /** 这条视频里有没有音轨（能不能拆） */
    public static boolean hasAudio(File f) {
        return indexOf(f, true) >= 0;
    }

    /** 找到第一条 video/ 或 audio/ 轨的下标，没有返回 -1 */
    private static int indexOf(File f, boolean audio) {
        if (f == null || !f.exists()) return -1;
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat m = ex.getTrackFormat(i);
                String mime = m.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (audio && mime.startsWith("audio/")) return i;
                if (!audio && mime.startsWith("video/")) return i;
            }
        } catch (Throwable ignored) {
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
        return -1;
    }

    /**
     * 拆。<br>
     * 成功：outVideo = 只有视频轨的 mp4，outAudio = 只有音频轨的 m4a，两份都是新文件。
     * 失败：返回 false，两个产物会被删掉，原文件不碰。
     */
    public static boolean split(File src, File outVideo, File outAudio) {
        if (src == null || !src.exists() || src.length() <= 0) return false;
        MediaExtractor exV = new MediaExtractor();
        MediaExtractor exA = new MediaExtractor();
        MediaMuxer mV = null;
        MediaMuxer mA = null;
        try {
            exV.setDataSource(src.getAbsolutePath());
            exA.setDataSource(src.getAbsolutePath());

            int vi = -1, ai = -1;
            MediaFormat vf = null, af = null;
            int n = exV.getTrackCount();
            for (int i = 0; i < n; i++) {
                MediaFormat m = exV.getTrackFormat(i);
                String mime = m.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (vi < 0 && mime.startsWith("video/")) { vi = i; vf = m; }
                if (ai < 0 && mime.startsWith("audio/")) { ai = i; af = m; }
            }
            if (vi < 0 || ai < 0 || vf == null || af == null) return false;

            // 1) 视频：只搬视频轨
            exV.selectTrack(vi);
            mV = new MediaMuxer(outVideo.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int vOut = mV.addTrack(vf);
            mV.start();
            copyTrack(exV, mV, vOut);
            try { mV.stop(); } catch (Throwable ignored) {}
            mV.release();
            mV = null;

            // 2) 音频：只搬音频轨，保持原编码
            exA.selectTrack(ai);
            mA = new MediaMuxer(outAudio.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int aOut = mA.addTrack(af);
            mA.start();
            copyTrack(exA, mA, aOut);
            try { mA.stop(); } catch (Throwable ignored) {}
            mA.release();
            mA = null;

            if (outVideo.length() <= 0 || outAudio.length() <= 0) {
                delete(outVideo);
                delete(outAudio);
                return false;
            }
            // 校验日志：帧数/时长对比，证明只丢了容器元数据，媒体样本一个没少
            android.util.Log.i("LiveWall", "[import] 拆分校验 视频帧 原=" + sampleCount(src, false)
                    + " 新=" + sampleCount(outVideo, false)
                    + " 音频帧 原=" + sampleCount(src, true)
                    + " 新=" + sampleCount(outAudio, true)
                    + " 时长 原=" + durationMs(src) + "ms 新=" + durationMs(outVideo) + "ms");
            return true;

        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "[import] split fail " + t);
            delete(outVideo);
            delete(outAudio);
            return false;
        } finally {
            try { if (mV != null) mV.release(); } catch (Throwable ignored) {}
            try { if (mA != null) mA.release(); } catch (Throwable ignored) {}
            try { exV.release(); } catch (Throwable ignored) {}
            try { exA.release(); } catch (Throwable ignored) {}
        }
    }

    /** 把一个 track 的样本原样搬进 muxer（不转码） */
    private static void copyTrack(MediaExtractor ex, MediaMuxer mux, int outTrack) {
        ByteBuffer buf = ByteBuffer.allocateDirect(4 << 20);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int size = ex.readSampleData(buf, 0);
            if (size < 0) break;
            long ptsUs = ex.getSampleTime();
            int sampleFlags = ex.getSampleFlags();
            info.set(0, size, ptsUs,
                    (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            buf.position(0);
            buf.limit(size);
            mux.writeSampleData(outTrack, buf, info);
            ex.advance();
        }
    }

    private static void delete(File f) {
        try { if (f != null && f.exists()) f.delete(); } catch (Throwable ignored) {}
    }

    /** 数一条轨里有多少个样本（帧），用来核对拆分有没有漏 */
    private static int sampleCount(File f, boolean audio) {
        if (f == null || !f.exists()) return -1;
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            int idx = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat m = ex.getTrackFormat(i);
                String mime = m.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (audio && mime.startsWith("audio/")) { idx = i; break; }
                if (!audio && mime.startsWith("video/")) { idx = i; break; }
            }
            if (idx < 0) return -1;
            ex.selectTrack(idx);
            int c = 0;
            while (true) {
                if (ex.getSampleTime() < 0) break;
                c++;
                if (!ex.advance()) break;
            }
            return c;
        } catch (Throwable t) {
            return -1;
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    /** 读时长（毫秒），读不到返回 -1 */
    private static long durationMs(File f) {
        if (f == null || !f.exists()) return -1;
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String v = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return v == null ? -1 : Long.parseLong(v);
        } catch (Throwable t) {
            return -1;
        } finally {
            try { r.release(); } catch (Throwable ignored) {}
        }
    }
}
