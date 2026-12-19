package com.baba.livewall;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;

/**
 * 无缝循环播放器（通用格式，流式，内存恒定）。
 *
 * ============================================================
 * 为什么不用 MediaPlayer.setLooping
 * ============================================================
 *   MediaPlayer 每回到开头都要重新寻帧 + 重置解码器，中间露出
 *   几十到几百毫秒的空白，听得出来"每一圈都断一下"。
 *
 *   这里把音频交给 AudioTrack（MODE_STREAM）自己喂数据：
 *   喂到末尾立刻接着喂开头，数据流本身连续，循环点没有任何缝。
 *
 * ============================================================
 * 多长的音频都不怕
 * ============================================================
 *   PCM 不再整段读进内存（那样一首 10 分钟的歌就要 100MB，肯定 OOM），
 *   而是：
 *     WAV —— 直接按偏移从源文件流式读，内存只占 8KB 缓冲
 *     其他格式 —— 先用 MediaCodec 解成一份 PCM 存到 cache 目录，
 *                之后同样流式读那个文件循环，内存还是 8KB
 *   解码产物**不再用完即删**：按内容指纹缓存复用，第二次打开同一首歌只读一下
 *   格式头就完成（几十毫秒），桌面/锁屏来回切、重进锁屏都不会再等解码。
 *   体积由 trimCache 管：保留最近 6 份 / 总量 600MB 以内 / 超过 3 天没用过的清掉。
 *
 * 暂停用 AudioTrack.pause()，播放头原地保留，恢复就是"继续播"而不是从头。
 */
final class WavLoopPlayer {

    private static final String TAG = "LiveWall";
    /** 解码产物的上限，超过就放弃（避免把手机存储写爆） */
    private static final long MAX_PCM_BYTES = 400L * 1024 * 1024;

    /** 临时写盘用的序号（只用于 ".part" 中间文件，最终缓存名是稳定的内容指纹） */
    private static final java.util.concurrent.atomic.AtomicInteger SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 解码缓存最多留几份（够常用几首同时秒开，又不至于撑爆存储） */
    private static final int CACHE_KEEP = 6;
    /** 缓存总量上限 */
    private static final long CACHE_TOTAL = 600L * 1024 * 1024;
    /** 超过这么久没用过就清掉 */
    private static final long CACHE_TTL = 3L * 24 * 60 * 60 * 1000;

    private int sampleRate = 44100;
    private int channels = 2;

    /** 真正被循环读的文件（WAV 是源文件本身，其他是解码缓存） */
    private File playFile;
    private long dataOffset;
    private long dataLength;

    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean paused = true;
    private volatile float gain = 1f;
    /** 播放速度（0.2×～2.5×，按素材存，由 AudioHostService 每次同步进来） */
    private volatile float speed = 1f;
    /** 用户选择的循环模式：true=单曲循环，false=播完停在末尾 */
    private volatile boolean looping = true;
    /** 不循环模式下已经播到结尾 */
    private volatile boolean completed = false;
    /** 已读到哪个字节（预览进度条用；循环回绕时归零） */
    private volatile long playedBytes = 0;
    /** 待执行的跳转位置（字节，-1 表示没有）；由 feed 线程真正 seek，避免跨线程动 raf */
    private volatile long pendingSeek = -1;
    /**
     * 待执行跳转的目标毫秒（-1 表示没有）。
     *
     * ★ 为什么单独存一份毫秒值：
     *   seekToMs 只是把命令塞给 feed 线程，playedBytes 要等 feed 真的读到新位置才更新。
     *   这中间（可能几十到上百毫秒）如果 UI 调 positionMs()，读到的还是旧位置 ——
     *   悬浮球/页内进度条就会先弹回原处再跳到目标，看起来就是"拖了没用 / 抖一下"。
     *   positionMs() 在有 pending 时直接返回目标值，UI 立刻稳定落在目标上。
     */
    private volatile long pendingSeekMs = -1;
    /** 跳转需要按整帧对齐；立体声 16-bit 一帧 = channels × 2 字节 */
    private int frameBytes() {
        return Math.max(1, channels * 2);
    }
    /** 非 1× 时的保音调变速器；1× 时为 null（直通） */
    private PcmSpeed stretcher;
    /** 音质档位：100 / 75 / 50；<100 时降低输出采样率并做线性重采样 */
    private volatile int quality = 100;
    private int outSampleRate = 44100;
    /** 线性重采样的连续性状态（跨 write 调用、跨文件块保持） */
    private double nextOutPos = 0;
    private long inFrameIndex = -1;
    private short[] prevFrame;
    private boolean havePrevFrame = false;

    /*
     * ---- 音频流畅度自检 ----
     * 视频那边有 [fps]/[gap]，音频这边必须有自己的硬指标，不然"音频卡不卡"
     * 只能靠耳朵猜。AudioTrack.getUnderrunCount()（API 24）是官方给的欠载计数：
     * 缓冲被播空而喂不上，听感就是爆音/断续，计数每次 +1。
     * 我们要做的：每秒读一次，增量>0 就打日志；一次涨 3 以上说明真的喂不上，
     * 清一次缓冲重新灌满（短暂静音，但比一直咔哒好）。
     */
    private int lastUnderrun = 0;
    private int underrunTotal = 0;
    private long lastHealthMs = 0;
    /** 最近一次"欠载急救 flush"的时间：同一次 seek/欠载风暴只允许一次恢复，不要每秒反复 flush */
    private long lastFlushMs = 0;
    private long lastPosLogMs = 0;
    /** 原速直通路径的写入统计（每 30 秒一条，看有没有被阻塞） */
    private long rawStat0 = System.nanoTime();
    private int rawWrites = 0;
    private long rawWriteNs = 0;
    private long loopCount = 0;
    /** 累计欠载次数（给宿主做健康判断用） */
    int underrunTotal() { return underrunTotal; }

    /** 同步准备（调用方在后台线程里调）；成功返回 true */
    boolean open(File f, File cacheDir) {
        close();
        trimCache(cacheDir);
        try {
            if (tryWav(f)) {
                android.util.Log.i(TAG, "[wav] parsed " + sampleRate + "Hz ch=" + channels
                        + " bytes=" + dataLength);
                return true;
            }
            /*
             * 先看有没有解码好的缓存：同一首歌（名字+大小+修改时间都没变）第二次打开
             * 只读一下格式头就完成，几十毫秒 —— 桌面/锁屏来回切、重新进锁屏都不再等解码。
             */
            File cached = cacheDir == null ? null : new File(cacheDir, cacheName(f));
            if (cached != null && cached.length() > 0) {
                boolean fmtOk = readCachedFormat(cacheDir, cached);
                if (!fmtOk) fmtOk = readAudioFormat(f);
                if (fmtOk) {
                    playFile = cached;
                    dataOffset = 0;
                    dataLength = cached.length();
                    // 标记"最近用过"，清理缓存时按这个时间淘汰最旧的
                    //noinspection ResultOfMethodCallIgnored
                    cached.setLastModified(System.currentTimeMillis());
                    android.util.Log.i(TAG, "[wav] cache hit " + f.getName()
                            + " " + sampleRate + "Hz ch=" + channels);
                    return true;
                }
            }
            if (tryCodec(f, cacheDir, cached)) {
                android.util.Log.i(TAG, "[wav] decoded " + sampleRate + "Hz ch=" + channels
                        + " bytes=" + dataLength);
                return true;
            }
            android.util.Log.i(TAG, "[wav] unsupported, fallback mediaplayer " + f.getName());
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[wav] open fail " + t);
        }
        return false;
    }

    /** 缓存文件名：稳定指纹（带源文件大小和修改时间，源文件换了就不会误用旧缓存） */
    private static String cacheName(File f) {
        return "pcm_" + Math.abs(f.getName().hashCode())
                + "_" + f.length() + "_" + f.lastModified() + ".raw";
    }

    /**
     * 只读格式头（采样率 / 声道），不解码。
     * 命中缓存时必须走这一步，否则 AudioTrack 会用错参数（变调 / 无声）。
     */
    private boolean readAudioFormat(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) continue;
                if (mf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    sampleRate = mf.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                }
                channels = mf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                        ? mf.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
                if (channels < 1) channels = 1;
                if (channels > 2) channels = 2;
                return sampleRate > 0;
            }
        } catch (Throwable ignored) {
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
        }
        return false;
    }

    /* ===================== WAV 快速路径 ===================== */

    private boolean tryWav(File f) throws Throwable {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        long len = raf.length();
        byte[] head = new byte[(int) Math.min(len, 131072)];
        raf.readFully(head);
        raf.close();

        if (!"RIFF".equals(str(head, 0, 4)) || !"WAVE".equals(str(head, 8, 4))) {
            return false;
        }
        int pos = 12;
        int fmt = -1, bits = 0, dataOff = -1;
        long dataLen = 0;
        while (pos + 8 <= head.length) {
            String id = str(head, pos, 4);
            int size = le32(head, pos + 4);
            if ("fmt ".equals(id)) {
                if (size < 16) return false;
                fmt = le16(head, pos + 8);
                channels = le16(head, pos + 10);
                sampleRate = le32(head, pos + 12);
                bits = le16(head, pos + 22);
                if (fmt != 1 || bits != 16 || channels < 1 || channels > 2
                        || sampleRate < 8000 || sampleRate > 192000) {
                    return false;
                }
            } else if ("data".equals(id)) {
                dataOff = pos + 8;
                dataLen = size;
                if (dataLen <= 0 || dataOff + dataLen > len) dataLen = len - dataOff;
                if (dataLen <= 0) return false;
                break;
            }
            pos += 8 + size + (size & 1);
        }
        if (fmt < 0 || dataOff <= 0 || dataLen <= 0) return false;

        playFile = f;
        dataOffset = dataOff;
        dataLength = dataLen;
        return true;
    }

    /* ===================== MediaCodec 通用路径 ===================== */

    /**
     * 解码成 PCM。
     *
     * 写进唯一的 ".part" 中间文件，解完再原子改名为稳定缓存名 —
     * 这样桌面和锁屏两个实例同时要同一首歌时，先写完的那份生效，
     * 后到的那个直接用它，谁也不会把对方正在读的文件截断或删掉。
     * 缓存文件本身**不删**（交给 trimCache 按份数/总量淘汰），
     * 下次打开同一首歌就是命中，不再重新解码。
     */
    private boolean tryCodec(File f, File cacheDir, File finalOut) throws Throwable {
        File part = finalOut == null
                ? new File(cacheDir, "pcm_tmp_" + SEQ.incrementAndGet() + ".raw")
                : new File(cacheDir, finalOut.getName() + ".part" + SEQ.incrementAndGet());
        MediaExtractor ex = new MediaExtractor();
        FileOutputStream fos = null;
        MediaCodec dec = null;
        try {
            ex.setDataSource(f.getAbsolutePath());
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
            if (track < 0 || fmt == null) return false;
            ex.selectTrack(track);

            sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            channels = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            if (channels > 2) channels = 2;
            String mime = fmt.getString(MediaFormat.KEY_MIME);

            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();

            fos = new FileOutputStream(part);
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
                            fos.write(chunk);
                            written += bi.size;
                            if (written > MAX_PCM_BYTES) {
                                android.util.Log.w(TAG, "[wav] pcm too large, abort");
                                return false;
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
                        if (channels > 2) channels = 2;
                    }
                }
            }
            fos.flush();
            fos.close();
            fos = null;

            if (written <= 0) {
                // 解码没吐出数据，删掉空文件
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                return false;
            }
            File out = part;
            boolean mine = true;
            if (finalOut != null) {
                out = finalOut;
                if (!part.renameTo(finalOut)) {
                    // 另一个实例先写好了同一份：删掉自己的中间文件，直接用它的
                    //noinspection ResultOfMethodCallIgnored
                    part.delete();
                    mine = false;
                }
            }
            if (mine) writeCachedFormat(cacheDir, out, sampleRate, channels);
            playFile = out;   // 缓存留着复用，不再"用完即删"
            dataOffset = 0;
            dataLength = out.length();
            return true;
        } catch (Throwable t) {
            try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw t;
        } finally {
            if (dec != null) {
                try { dec.stop(); } catch (Throwable ignored) { }
                try { dec.release(); } catch (Throwable ignored) { }
            }
            try { ex.release(); } catch (Throwable ignored) { }
        }
    }

    /* ===================== AudioTrack 流式循环 ===================== */

    /** 建轨并开始喂数据；open() 成功后调用。失败返回 false（调用方回退 MediaPlayer） */
    boolean prepare() {
        closeTrack();
        if (playFile == null || dataLength <= 0) return false;
        // 有效长度截到整帧：末尾半帧永远读不全，留着只会在循环点制造错位噪音
        long fb = frameBytes();
        dataLength = (dataLength / fb) * fb;
        if (dataLength <= 0) return false;
        try {
            int q = quality;
            if (q != 75 && q != 50) q = 100;
            outSampleRate = q == 100 ? sampleRate : Math.max(8000, sampleRate * q / 100);
            resetResampler();
            int minBuf = AudioTrack.getMinBufferSize(outSampleRate,
                    channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 4, 24576);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(outSampleRate)
                            .setChannelMask(channels == 1
                                    ? AudioFormat.CHANNEL_OUT_MONO
                                    : AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            applyTrackGain();
            running = true;
            paused = true;
            thread = new Thread(this::feed, "wav-loop");
            thread.setDaemon(true);
            thread.start();
            return true;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[wav] prepare fail " + t);
            closeTrack();
            return false;
        }
    }

    /**
     * 喂数据线程：读到末尾立刻 seek 回开头，缓冲里永远是连续 PCM，
     * 这就是"无缝循环"的来源；内存只占几 KB，多长的音频都一样。
     *
     * ★ 1× 原速：直通写入，零额外运算（音质与以前完全一样）。
     * ★ 非 1×：先交给 PcmSpeed 做保音调的波形拉伸再写 ——
     *   系统的 setPlaybackParams 是重采样，会变调出电音，用户明确不接受。
     */
    private void feed() {
        byte[] buf = new byte[32768];
        byte[] out = new byte[channels * 16384];
        // 变速路径一次的产物只有 15~24ms，直接写容易让 AudioTrack 欠载（咔哒/杂音）。
        // 先攒到 8KB（约 46ms）再写，写入次数少一半以上，也更好喂满缓冲。
        byte[] acc = new byte[16384];
        int accLen = 0;
        // 性能统计：变速路径每 30 秒打一条（原来 2 秒一条纯属白耗 logd）
        long st0 = System.nanoTime();
        int cPull = 0, cFeed = 0, cWrite = 0;
        long tPull = 0, tFeed = 0, tWrite = 0;
        RandomAccessFile raf = null;
        playedBytes = 0;
        try {
            raf = new RandomAccessFile(playFile, "r");
            raf.seek(dataOffset);
            resetResampler();
            while (running) {
                AudioTrack t = track;
                if (t == null) break;
                long hm = System.currentTimeMillis();
                if (hm - lastHealthMs >= 1000) {
                    lastHealthMs = hm;
                    checkHealth(t);
                }
                if (hm - lastPosLogMs >= 10000) {
                    lastPosLogMs = hm;
                    android.util.Log.i(TAG, "[wav] pos=" + playedBytes + "/" + dataLength
                            + " speed=" + speed + " loops=" + loopCount
                            + " underrun=" + underrunTotal
                            + " sr=" + sampleRate + "->" + outSampleRate + " ch=" + channels);
                }
                long ps = pendingSeek;
                if (ps >= 0) {
                    pendingSeek = -1;
                    /*
                     * ★ 跳转必须先把 AudioTrack 里排队的旧 PCM 倒掉，再做 raf.seek。
                     *   以前只 seek 不清缓冲：跨大段跳转时，旧位置的内容还压在缓冲里
                     *   （几十到几百毫秒），先播旧内容再接新内容，接缝处就是爆音/沙沙声，
                     *   严重时还会欠载静音。
                     *   正在播就 pause→flush→(seek)→play；本来就暂停的只 seek，不擅自出声。
                     */
                    boolean wasPlaying = false;
                    try {
                        wasPlaying = t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING;
                        if (wasPlaying) {
                            t.pause();
                            t.flush();
                        }
                    } catch (Throwable ignored) {
                    }
                    playedBytes = Math.min(ps, dataLength);
                    try {
                        raf.seek(dataOffset + playedBytes);
                    } catch (Throwable ignored) {
                    }
                    resetResampler();
                    if (stretcher != null) stretcher.flush();
                    // 攒了一半的输出块必须丢掉，否则会把"seek 前"的尾巴接在新位置前面
                    accLen = 0;
                    // seek 自己会制造若干次欠载，重置基线，别让健康检查把它当成"喂不上"重复 flush
                    try {
                        lastUnderrun = t.getUnderrunCount();
                    } catch (Throwable ignored) {
                    }
                    pendingSeekMs = -1;
                    if (wasPlaying) {
                        try {
                            t.play();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (paused) {
                    if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) t.pause();
                    try {
                        Thread.sleep(12);
                    } catch (InterruptedException e) {
                        break;
                    }
                    continue;
                }
                if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) t.play();

                float sp = speed;
                if (Math.abs(sp - 1f) > 0.01f) {
                    // ---- 变速路径：自己拉伸 PCM，音调不变 ----
                    if (stretcher == null) {
                        stretcher = new PcmSpeed(channels, sampleRate);
                        stretcher.setSpeed(sp);
                    } else if (Math.abs(stretcher.speed() - sp) > 0.01f) {
                        stretcher.flush();
                        stretcher.setSpeed(sp);
                    }
                    long q0 = System.nanoTime();
                    int r = stretcher.pull(out);
                    tPull += System.nanoTime() - q0;
                    cPull++;
                    if (r == PcmSpeed.NEED_INPUT) {
                        if (playedBytes >= dataLength) {
                            if (!looping) {
                                completed = true;
                                paused = true;
                                continue;
                            }
                            raf.seek(dataOffset);
            resetResampler();
                            playedBytes = 0;
                            loopCount++;
                            Log.i(TAG, "[wav] loop " + loopCount + " len=" + dataLength
                                    + " speed=" + speed);
                            /*
                             * ★ 这里不能 flush 拉伸器：flush 会把它内部的重叠/搜索窗口清空，
                             *   循环点必然出现一小段不连续（听感就是"每圈断一下"）。
                             *   素材本身是循环的，接着喂下一圈的第一字节最平滑。
                             */
                        } else {
                            int want = (int) Math.min(buf.length, dataLength - playedBytes);
                            long q1 = System.nanoTime();
                            int n = raf.read(buf, 0, want);
                            // 末尾不足一帧的字节直接丢弃：半帧喂进拉伸器/写入器会让左右声道错位（沙沙电子音）
                            n -= n % frameBytes();
                            if (n <= 0) {
                                raf.seek(dataOffset);
            resetResampler();
                                playedBytes = 0;
                                // 同上：循环回绕不清空拉伸窗口
                            } else {
                                playedBytes += n;
                                stretcher.feed(buf, n);
                            }
                            tFeed += System.nanoTime() - q1;
                            cFeed++;
                        }
                    } else if (r > 0) {
                        if (accLen + r > acc.length) {
                            writeAll(t, acc, accLen);
                            accLen = 0;
                        }
                        System.arraycopy(out, 0, acc, accLen, r);
                        accLen += r;
                        if (accLen >= 8192) {
                            long q2 = System.nanoTime();
                            writeAll(t, acc, accLen);
                            tWrite += System.nanoTime() - q2;
                            cWrite++;
                            accLen = 0;
                        }
                    }
                    // 30 秒才打一条：这条日志以前 2 秒一次，长期播放时纯属白耗 logd/IO
                    if (System.nanoTime() - st0 > 30000000000L) {
                        Log.i("LiveWall", "[perf] pull=" + cPull + "/" + (tPull / 1000000) + "ms feed="
                                + cFeed + "/" + (tFeed / 1000000) + "ms write="
                                + cWrite + "/" + (tWrite / 1000000) + "ms");
                        st0 = System.nanoTime();
                        cPull = 0; cFeed = 0; cWrite = 0;
                        tPull = 0; tFeed = 0; tWrite = 0;
                    }
                    continue;
                }

                // ---- 原速：直通 ----
                if (stretcher != null) {
                    stretcher.flush();
                    stretcher = null;
                }
                if (playedBytes >= dataLength) {
                    if (!looping) {
                        completed = true;
                        paused = true;
                        android.util.Log.i(TAG, "[wav] feed end, completed");
                        continue;
                    }
                    raf.seek(dataOffset);
            resetResampler();
                    playedBytes = 0;
                    loopCount++;
                    Log.i(TAG, "[wav] loop " + loopCount + " len=" + dataLength);
                }
                int want = (int) Math.min(buf.length, dataLength - playedBytes);
                want -= want % frameBytes();
                int n = raf.read(buf, 0, want);
                n -= n % frameBytes();
                if (n <= 0) {
                    if (!looping) {
                        completed = true;
                        paused = true;
                        android.util.Log.i(TAG, "[wav] feed end (n<=0), completed");
                        continue;
                    }
                    raf.seek(dataOffset);
            resetResampler();
                    playedBytes = 0;
                    continue;
                }
                long wq = System.nanoTime();
                writeAll(t, buf, n);
                rawWriteNs += System.nanoTime() - wq;
                rawWrites++;
                playedBytes += n;
                if (System.nanoTime() - rawStat0 > 30000000000L) {
                    Log.i(TAG, "[wav] raw writes=" + rawWrites + " block=" + (rawWriteNs / 1000000)
                            + "ms loops=" + loopCount + " underrun=" + underrunTotal);
                    rawStat0 = System.nanoTime();
                    rawWrites = 0;
                    rawWriteNs = 0;
                }
                if (playedBytes >= dataLength) {
                    if (!looping) {
                        completed = true;
                        paused = true;
                        android.util.Log.i(TAG, "[wav] feed end (write path), completed");
                    } else {
                        raf.seek(dataOffset);
            resetResampler();
                        playedBytes = 0;
                    }
                }
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[wav] feed " + t);
        } finally {
            try { if (raf != null) raf.close(); } catch (Throwable ignored) { }
        }
    }

    /** 音质档位 100/75/50：降低输出采样率；正在播时重建 AudioTrack（会从 0 开始） */
    void setQuality(int q) {
        if (q != 75 && q != 50) q = 100;
        if (q == quality) return;
        quality = q;
        if (track != null) {
            boolean wasPlaying = isPlaying();
            try {
                closeTrack();
                prepare();
                if (wasPlaying) play();
            } catch (Throwable ignored) { }
        }
    }

    int quality() {
        return quality;
    }

    private void resetResampler() {
        nextOutPos = 0;
        inFrameIndex = -1;
        prevFrame = new short[Math.max(1, channels)];
        havePrevFrame = false;
    }

    /** STREAM 模式偶尔会短写，循环写到写完为止，否则这一段 PCM 就永久丢了（听感为断续） */
    private void writeAll(AudioTrack t, byte[] data, int len) {
        int q = quality;
        if (q == 100 || outSampleRate == sampleRate) {
            writeRaw(t, data, len);
            return;
        }
        int frameBytes = channels * 2;
        int frames = len / frameBytes;
        if (frames <= 0) return;
        int maxOut = frames + 8;
        byte[] out = new byte[maxOut * frameBytes];
        int outFrames = 0;
        double ratio = sampleRate / (double) outSampleRate; // > 1：每个输出帧跨多少输入帧
        for (int i = 0; i < frames; i++) {
            short[] cur = new short[channels];
            int base = i * frameBytes;
            for (int c = 0; c < channels; c++) {
                cur[c] = (short) ((data[base + c * 2] & 0xff)
                        | ((data[base + c * 2 + 1] & 0xff) << 8));
            }
            inFrameIndex++;
            if (!havePrevFrame) {
                prevFrame = cur;
                havePrevFrame = true;
                // 起点先输出第一帧
                for (int c = 0; c < channels; c++) {
                    out[outFrames * frameBytes + c * 2] = (byte) (cur[c] & 0xff);
                    out[outFrames * frameBytes + c * 2 + 1] = (byte) ((cur[c] >> 8) & 0xff);
                }
                outFrames++;
                nextOutPos = ratio;
                continue;
            }
            while (inFrameIndex > 0 && nextOutPos <= inFrameIndex) {
                double alpha = nextOutPos - (inFrameIndex - 1);
                if (alpha < 0) alpha = 0;
                if (alpha > 1) alpha = 1;
                for (int c = 0; c < channels; c++) {
                    short s = (short) Math.round(prevFrame[c] + (cur[c] - prevFrame[c]) * alpha);
                    out[outFrames * frameBytes + c * 2] = (byte) (s & 0xff);
                    out[outFrames * frameBytes + c * 2 + 1] = (byte) ((s >> 8) & 0xff);
                }
                outFrames++;
                nextOutPos += ratio;
                if (outFrames >= maxOut) break;
            }
            prevFrame = cur;
        }
        if (outFrames > 0) {
            int bytes = outFrames * frameBytes;
            writeRaw(t, out, bytes);
        }
    }

    private static void writeRaw(AudioTrack t, byte[] data, int len) {
        int off = 0;
        while (off < len) {
            int w = t.write(data, off, len - off);
            if (w <= 0) break;
            off += w;
        }
    }

    /**
     * 每秒一次的音频健康检查（只看事实，不猜）。
     *
     * 欠载 = 播放头跑到缓冲末尾，我们还没把下一段 PCM 写进去。
     * 播放线程/解码跟不上、系统压制、SD 卡读慢，都会表现在这个计数上。
     */
    private void checkHealth(AudioTrack t) {
        try {
            int u = t.getUnderrunCount();
            if (u > lastUnderrun) {
                int inc = u - lastUnderrun;
                underrunTotal += inc;
                android.util.Log.w(TAG, "[audio] underrun +" + inc + " total=" + underrunTotal
                        + " speed=" + speed + " paused=" + paused);
                if (inc >= 3) {
                    /*
                     * 一次涨这么多说明确实喂不上：清空缓冲重新灌满，避免持续爆音。
                     * 但 seek 本身就会让 AudioTrack 欠载几次 —— 刚 flush 完又每秒再 flush，
                     * 等于永远灌不满，反而制造持续的电子噪音。所以同一波欠载/同一次 seek
                     * 只允许一次急救 flush（1.5 秒内不重复），之后靠 feed 自然补齐。
                     */
                    long now = System.currentTimeMillis();
                    if (now - lastFlushMs < 1500L) {
                        lastUnderrun = u;
                        return;
                    }
                    lastFlushMs = now;
                    try {
                        t.pause();
                        t.flush();
                        t.play();
                        // flush 自己也会让计数跳一下，重新取基线，避免下一次被误判
                        u = t.getUnderrunCount();
                    } catch (Throwable ignored) {
                    }
                    android.util.Log.w(TAG, "[audio] flushed buffer after underrun");
                }
            }
            lastUnderrun = u;
        } catch (Throwable ignored) {
            // 个别老系统/定制 ROM 不给这个计数，忽略即可，不影响出声
        }
    }

    void play() {
        if (track == null) return;
        try {
            if (completed) {
                completed = false;
                seekToMs(0);
            }
            track.play();
            paused = false;
        } catch (Throwable ignored) {
        }
    }

    void setLooping(boolean on) {
        looping = on;
        if (on) completed = false;
    }

    boolean isLooping() {
        return looping;
    }

    boolean isCompleted() {
        return completed;
    }

    /**
     * 设置播放速度（统一 0.2×～2.5×）。
     *
     * 这里只存值，真正的拉伸由喂数据线程交给 PcmSpeed 完成 ——
     * 不给 AudioTrack 设 setPlaybackParams（那是重采样，会变调出电音）。
     */
    void setSpeed(float s) {
        speed = MediaLibrary.clampSpeed(s);
    }

    /** 当前播放位置（毫秒）；有尚未执行的跳转时直接返回目标，避免 UI 进度条回弹 */
    long positionMs() {
        long pend = pendingSeekMs;
        if (pend >= 0) return pend;
        long bps = (long) sampleRate * channels * 2;
        return bps <= 0 ? 0 : playedBytes * 1000L / bps;
    }

    /** 素材总时长（毫秒） */
    long durationMs() {
        long bps = (long) sampleRate * channels * 2;
        return bps <= 0 ? 0 : dataLength * 1000L / bps;
    }

    /**
     * 跳到指定毫秒（悬浮球 / 页内进度条共用这一个入口）。
     *
     * ★ 字节偏移必须对齐到 PCM 帧边界：一帧 = channels × 2 字节。
     *   seekToMs(1000) 算出来的字节数对立体声 16-bit 很容易落在奇数字节上，
     *   raf 从那半个帧中间开始读，左右声道整体错位 —— 听感就是持续的沙沙电子噪音。
     */
    void seekToMs(long ms) {
        long bps = (long) sampleRate * channels * 2;
        if (bps <= 0) return;
        long b = ms * bps / 1000L;
        long fb = frameBytes();
        b = (b / fb) * fb;
        if (b < 0) b = 0;
        long alignedLen = (dataLength / fb) * fb;
        if (b > alignedLen) b = alignedLen;
        if (ms < 0) ms = 0;
        if (ms > durationMs()) ms = durationMs();
        completed = false;
        pendingSeekMs = ms;
        pendingSeek = b;
    }

    /** 只暂停，不 flush、不 seek：播放头原地保留，恢复即继续 */
    void pause() {
        paused = true;
        try {
            AudioTrack t = track;
            if (t != null && t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) t.pause();
        } catch (Throwable ignored) {
        }
    }

    boolean isPlaying() {
        try {
            return track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING;
        } catch (Throwable t) {
            return false;
        }
    }

    void setGain(float g) {
        // App 音量最大就是 100% × 0.75，永远 ≤1，AudioTrack 自身就能表达
        gain = Math.max(0f, Math.min(1f, g));
        applyTrackGain();
    }

    /** 把增益下发给 AudioTrack */
    private void applyTrackGain() {
        AudioTrack t = track;
        if (t == null) return;
        try {
            t.setVolume(gain);
        } catch (Throwable ignored) {
        }
    }

    /* scale16 已随"抵消系统音量"一起删除：gain 恒 ≤1，不需要逐样本乘法 */

    void closeTrack() {
        running = false;

        Thread th = thread;
        thread = null;
        if (th != null) {
            try {
                th.interrupt();
                th.join(300);
            } catch (Throwable ignored) {
            }
        }
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try { t.pause(); } catch (Throwable ignored) { }
            try { t.flush(); } catch (Throwable ignored) { }
            try { t.release(); } catch (Throwable ignored) { }
        }
    }

    void close() {
        closeTrack();
        playFile = null;
        dataOffset = 0;
        dataLength = 0;
    }

    /* ===================== 缓存清理 ===================== */

    /** 缓存旁边的格式小文件：解码器**实际输出**的 "采样率,声道"（和源文件头不一定一致） */
    private static String fmtName(File raw) {
        return raw.getName() + ".fmt";
    }

    private boolean readCachedFormat(File cacheDir, File raw) {
        File fm = new File(cacheDir, fmtName(raw));
        if (!fm.exists() || fm.length() <= 0) return false;
        FileInputStream in = null;
        try {
            byte[] b = new byte[(int) Math.min(fm.length(), 32)];
            in = new FileInputStream(fm);
            int n = in.read(b);
            if (n <= 0) return false;
            String s = new String(b, 0, n, "UTF-8").trim();
            int comma = s.indexOf(',');
            if (comma <= 0) return false;
            int sr = Integer.parseInt(s.substring(0, comma).trim());
            int ch = Integer.parseInt(s.substring(comma + 1).trim());
            if (sr < 8000 || sr > 192000 || ch < 1 || ch > 2) return false;
            sampleRate = sr;
            channels = ch;
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }

    private static void writeCachedFormat(File cacheDir, File raw, int sr, int ch) {
        if (cacheDir == null || raw == null) return;
        FileOutputStream fo = null;
        try {
            fo = new FileOutputStream(new File(cacheDir, fmtName(raw)));
            fo.write((sr + "," + ch).getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try { if (fo != null) fo.close(); } catch (Throwable ignored) { }
        }
    }

    /** 淘汰解码缓存。
     *
     * 缓存现在会留着复用（这样桌面/锁屏来回切、重进锁屏都是秒开），
     * 所以必须有人管体积：
     *   · 超过 3 天没打开过的直接删
     *   · 按"最近打开时间"保留最近 CACHE_KEEP 份，且总量不超过 CACHE_TOTAL
     * 正在播的那一份刚被 touch 过，永远排在最前，不会被淘汰。
     * 万一真删到了正在读的文件，Linux 下已打开的句柄仍可读完，不会当场断声。
     */
    private static void trimCache(File cacheDir) {
        if (cacheDir == null) return;
        try {
            File[] fs = cacheDir.listFiles((d, n) -> n != null && n.startsWith("pcm_"));
            if (fs == null || fs.length == 0) return;
            long now = System.currentTimeMillis();
            for (File x : fs) {
                String n = x.getName();
                if (n.endsWith(".raw")) {
                    if (now - x.lastModified() > CACHE_TTL) {
                        //noinspection ResultOfMethodCallIgnored
                        x.delete();
                        //noinspection ResultOfMethodCallIgnored
                        new File(cacheDir, fmtName(x)).delete();
                    }
                } else if (n.contains(".part") && now - x.lastModified() > 24L * 60 * 60 * 1000) {
                    // 上次解码中途被杀留下的半截文件
                    //noinspection ResultOfMethodCallIgnored
                    x.delete();
                }
            }
            java.util.ArrayList<File> live = new java.util.ArrayList<>();
            for (File x : fs) {
                if (x.getName().endsWith(".raw") && x.exists()) live.add(x);
            }
            if (live.isEmpty()) return;
            java.util.Collections.sort(live, (a, b) ->
                    Long.compare(a.lastModified(), b.lastModified()));
            long total = 0;
            for (File x : live) total += x.length();
            for (int i = 0; i < live.size(); i++) {
                boolean tooMany = live.size() - i > CACHE_KEEP;
                if (!tooMany && total <= CACHE_TOTAL) break;
                File x = live.get(i);
                long len = x.length();
                //noinspection ResultOfMethodCallIgnored
                if (x.delete()) {
                    total -= len;
                    //noinspection ResultOfMethodCallIgnored
                    new File(cacheDir, fmtName(x)).delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /* ===================== WAV 解析小工具 ===================== */
    private static String str(byte[] b, int off, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n && off + i < b.length; i++) sb.append((char) b[off + i]);
        return sb.toString();
    }

    private static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }
}
