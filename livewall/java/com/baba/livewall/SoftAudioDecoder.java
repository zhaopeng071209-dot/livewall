package com.baba.livewall;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;

/**
 * 软解兜底解码器。
 *
 * 背景：个别素材（如部分 flac）系统 MediaPlayer 解不了（onError -38），
 * 而 WavLoopPlayer 的通用解码路径只在单曲循环档才会被走到。这里在
 * "MediaPlayer 第二次失败"时再兜底一次：MediaExtractor + MediaCodec 把整首
 * 音频解成 PCM 16bit，写成标准 RIFF/WAVE 文件交给 WavLoopPlayer 流式播放。
 *
 * 缓存：解码产物留在 cache/decoded 目录复用，下次同一首直接命中，不重复解码；
 * 文件名带源文件大小与修改时间，素材被换内容后不会误用旧缓存。
 * 解码必须在后台线程调用（本类不自己开线程，由宿主调度）。
 */
final class SoftAudioDecoder {

    private static final String TAG = "LiveWall";
    /** 解码产物上限，超过就放弃，避免写爆存储 */
    private static final long MAX_PCM_BYTES = 400L * 1024 * 1024;
    private static final String SUBDIR = "decoded";

    private SoftAudioDecoder() {
    }

    /**
     * 解码 src 为 16bit WAV，返回产物文件；失败返回 null。
     *
     * @param ctx        宿主上下文（取 cacheDir）
     * @param materialName 素材文件名（用于缓存命名与日志）
     * @param src        源素材文件
     * @return 解码好的 wav 文件；已存在且大小合理则直接复用
     */
    static File decode(Context ctx, String materialName, File src) {
        if (ctx == null || src == null || !src.exists() || src.length() <= 0) return null;
        try {
            File dir = new File(ctx.getCacheDir(), SUBDIR);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File out = new File(dir, cacheName(materialName, src));
            // 缓存复用：已存在且大小合理（大于 44 字节 WAV 头）就直接用
            if (out.exists() && out.length() > 44) {
                //noinspection ResultOfMethodCallIgnored
                out.setLastModified(System.currentTimeMillis());
                Log.i(TAG, "[softdec] cache hit " + out.getName());
                return out;
            }
            return decodeToWav(src, out);
        } catch (Throwable t) {
            Log.w(TAG, "[softdec] fail " + materialName + " " + t);
            return null;
        }
    }

    /** 稳定指纹：素材名 + 源大小 + 修改时间；源文件换了内容就不会命中旧缓存 */
    private static String cacheName(String name, File src) {
        String base = name == null ? "audio" : name;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        return "soft_" + Math.abs(base.hashCode()) + "_" + src.length()
                + "_" + src.lastModified() + ".wav";
    }

    private static File decodeToWav(File src, File out) throws Throwable {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        RandomAccessFile raf = null;
        File part = new File(out.getParentFile(), out.getName() + ".part");
        try {
            ex.setDataSource(src.getAbsolutePath());
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    fmt = mf;
                    break;
                }
            }
            if (track < 0 || fmt == null) {
                Log.w(TAG, "[softdec] fail " + src.getName() + " no audio track");
                return null;
            }
            ex.selectTrack(track);

            int sampleRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            if (channels < 1) channels = 1;
            if (channels > 2) channels = 2;
            String mime = fmt.getString(MediaFormat.KEY_MIME);

            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();

            // 先写占位头，PCM 追加到 44 字节之后，解完再回填头里的长度字段
            raf = new RandomAccessFile(part, "rw");
            raf.setLength(0);
            writeWavHeader(raf, sampleRate, channels, 0);

            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long written = 0;
            boolean inputDone = false, outputDone = false;
            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = dec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer in = dec.getInputBuffer(inIdx);
                        int sz = in == null ? -1 : ex.readSampleData(in, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = dec.dequeueOutputBuffer(bi, 10000);
                if (outIdx >= 0) {
                    if (bi.size > 0) {
                        ByteBuffer ob = dec.getOutputBuffer(outIdx);
                        if (ob != null) {
                            ob.position(bi.offset);
                            ob.limit(bi.offset + bi.size);
                            byte[] chunk = new byte[bi.size];
                            ob.get(chunk);
                            raf.write(chunk);
                            written += bi.size;
                            if (written > MAX_PCM_BYTES) {
                                Log.w(TAG, "[softdec] pcm too large, abort " + src.getName());
                                return null;
                            }
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        if (channels < 1) channels = 1;
                        if (channels > 2) channels = 2;
                    }
                }
            }

            if (written <= 0) {
                Log.w(TAG, "[softdec] fail " + src.getName() + " empty pcm");
                return null;
            }
            // 回填 WAV 头里的采样率/声道/长度（头在解码前按初值写过一次）
            raf.seek(0);
            writeWavHeader(raf, sampleRate, channels, written);
            raf.close();
            raf = null;

            if (part.renameTo(out)) {
                Log.i(TAG, "[softdec] ok " + src.getName() + " -> " + out.getName()
                        + " " + sampleRate + "Hz ch=" + channels + " pcm=" + written);
                return out;
            }
            // 另一个实例先写好了同一份：直接用已存在的那份
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            return out.exists() && out.length() > 44 ? out : null;
        } catch (Throwable t) {
            Log.w(TAG, "[softdec] fail " + src.getName() + " " + t);
            return null;
        } finally {
            if (raf != null) {
                try { raf.close(); } catch (Throwable ignored) { }
            }
            if (dec != null) {
                try { dec.stop(); } catch (Throwable ignored) { }
                try { dec.release(); } catch (Throwable ignored) { }
            }
            try { ex.release(); } catch (Throwable ignored) { }
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
    }

    /** 写 44 字节标准 PCM 16bit WAV 头；dataBytes=0 时为占位，解完回填 */
    private static void writeWavHeader(RandomAccessFile raf, int sampleRate, int channels,
                                       long dataBytes) throws Throwable {
        int blockAlign = channels * 2;
        long byteRate = (long) sampleRate * blockAlign;
        raf.writeBytes("RIFF");
        writeLe32(raf, (int) (36 + dataBytes));
        raf.writeBytes("WAVE");
        raf.writeBytes("fmt ");
        writeLe32(raf, 16);
        writeLe16(raf, 1);              // PCM
        writeLe16(raf, channels);
        writeLe32(raf, sampleRate);
        writeLe32(raf, (int) byteRate);
        writeLe16(raf, blockAlign);
        writeLe16(raf, 16);             // bits per sample
        raf.writeBytes("data");
        writeLe32(raf, (int) dataBytes);
    }

    // RandomAccessFile 没有 writeLe16/Le32，这里补两个小工具
    private static void writeLe16(RandomAccessFile raf, int v) throws Throwable {
        raf.write(v & 0xFF);
        raf.write((v >> 8) & 0xFF);
    }

    private static void writeLe32(RandomAccessFile raf, int v) throws Throwable {
        raf.write(v & 0xFF);
        raf.write((v >> 8) & 0xFF);
        raf.write((v >> 16) & 0xFF);
        raf.write((v >> 24) & 0xFF);
    }
}
