package com.baba.livewall;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Process;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.concurrent.locks.LockSupport;

/**
 * 自建视频播放器：MediaExtractor + MediaCodec 硬解 → SurfaceTexture。
 *
 * 为什么换掉 MediaPlayer：
 *   这台机器（ColorOS / MT6895）上 setNextMediaPlayer 根本不接管；双实例交替时，
 *   新一路刚 start 又去 arm 第二路，会抢解码器，实测每轮固定 0.5~3.5 秒不出帧
 *   （[gap] 3500ms + rebuildAgo=320，每次都是看门狗重建救回来的）。
 *   市面上的成熟引擎（ExoPlayer / 厂商相册）走的是"单解码器 + 自己按 pts 调度"：
 *   一条解码通路从头放到尾，回绕只 flush + seek，没有两路交接，也就没有争抢。
 *
 * 帧率：完全按素材原本的 pts 走 —— 素材 24fps 就 24fps，不设任何帧率上限；
 *       倍速只是把时间轴整体压缩，帧照样逐帧渲染（真跟不上才丢）。
 * 功耗：只有一个硬解码实例，没有第二路预热/常驻，比双 MediaPlayer 低。
 *
 * 接口与 LoopVideoPlayer 保持一致，VideoEngine 只需换实现类。
 */
final class CodecVideoPlayer {

    private static final String TAG = "LiveWall";

    /** 连续拖动时，多少毫秒内的 seek 合并成一次 flush（防抖窗口） */
    private static final long SEEK_DEBOUNCE_MS = 100L;
    /** seek 首帧出来后的位置保护期：期内不允许把对外进度回写到目标之前 */
    private static final long SEEK_GUARD_MS = 400L;
    /** 输出帧 pts 比目标低多少以内视为贴近目标；更低的关键帧回退帧先丢弃 */
    private static final long SEEK_DROP_TOLERANCE_US = 50_000L;

    private final GlVideoView gl;
    private final Object timeLock = new Object();

    private Thread thread;
    private File file;
    private volatile boolean running;
    private volatile boolean paused = true;
    private volatile boolean released;
    private volatile float speed = 1f;
    /** 渲染帧率上限；0 = 不限制。只影响提交到屏幕的帧，不改解码时间轴 */
    private volatile int fpsCap = 30;
    /** 上一次真正提交绘制的墙钟时间，用来做帧率上限 */
    private long lastRenderNs = 0;

    private int vidW;
    private int vidH;
    private long lastExitMs;
    /** 已提交到屏幕的帧数（5 秒一条统计，排查"解码器起来了但没画面"用） */
    private long framesOut = 0;
    private long statMs = 0;

    /** 时间轴基准：第 basePts 帧应该在 baseWallNs 这个墙钟时刻出现 */
    private long basePts = -1;
    private long baseWallNs = 0;
    private long lastOutPts = 0;

    /** 对外进度（毫秒）：由解码线程写，悬浮球/播放器面板读 */
    private volatile long positionUs = 0;
    private volatile long durationUs = 0;
    /** 悬浮球拖进度条时投递的 seek 目标；由 feed 线程消费，只保留最后一次 */
    private volatile long pendingSeekUs = -1;
    /** 本次 pending seek 投递的墙钟时间（ms），feed 线程据此合并防抖窗口内的连续拖动 */
    private volatile long seekPostedAtMs = 0;
    /** 已下发 seek、首帧尚未真正输出：对外 positionMs() 先返回目标，避免进度条读回旧关键帧位置 */
    private volatile boolean seeking = false;
    /** seek 目标（us），seeking 期间对外进度先钉在它上面 */
    private volatile long seekTargetUs = 0;
    /** 首帧输出后的位置保护期截止墙钟（ms）；只由 feed 线程读写 */
    private long seekGuardUntilMs = 0;

    /* ---- 诊断：和视频那边同一套日志口径 ---- */
    private static volatile long sLastLoopMs;
    private static volatile long sLastArmMs;

    static long lastHandoffMs() { return sLastLoopMs; }
    static long lastArmMs() { return sLastArmMs; }
    static long lastRebuildMs() { return 0L; }

    /** 一次播放到文件末尾时回调（feed 线程），用于视频轮播换下一条 */
    private volatile Runnable onEndReached;

    CodecVideoPlayer(GlVideoView gl, Handler handler, String tag) {
        this.gl = gl;
    }

    void setOnEndReached(Runnable r) {
        onEndReached = r;
    }

    /* ===================== 查询 ===================== */

    boolean isRunning() { return running; }

    boolean isPlaying() { return running && !paused; }

    long positionMs() {
        // seek 未落地期间对外先报目标值：悬浮球读到的是用户拖到的位置，而不是解码器热起来前的旧位置
        if (seeking) return Math.max(0, seekTargetUs / 1000L);
        return Math.max(0, positionUs / 1000L);
    }

    /** 是否正处于"已 seek、首帧未出"状态；引擎据此在 seek 结束时补写一次真实位置 */
    boolean isSeeking() { return seeking; }

    long durationMs() { return Math.max(0, durationUs / 1000L); }

    /** 悬浮球/播放器面板拖进度：真正 seek 由解码线程执行，不在这里碰 codec */
    void seekToMs(long ms) {
        long us = Math.max(0, ms) * 1000L;
        if (durationUs > 0 && us > durationUs) us = durationUs;
        // 只覆盖最后一次目标；防抖由 feed 线程在 SEEK_DEBOUNCE_MS 窗口内合并成一次 flush
        seekTargetUs = us;
        seeking = true;
        pendingSeekUs = us;
        seekPostedAtMs = System.currentTimeMillis();
        positionUs = us;
        lastRenderNs = 0;
    }

    /** 从 0 重新播放（每次进入桌面/锁屏用，不保留上次进度） */
    void restartFromStart() {
        seekToMs(0);
        paused = false;
    }

    float speed() { return speed; }

    /** 30 / 60 / 90，0 = 不限制；设置后立即按新的上限决定下一帧画不画 */
    void setFpsCap(int cap) {
        if (cap != 0 && cap != 30 && cap != 60 && cap != 90) cap = 30;
        if (fpsCap != cap) {
            fpsCap = cap;
            lastRenderNs = 0;
        }
    }

    int videoWidth() { return vidW; }

    int videoHeight() { return vidH; }

    /* ===================== 起播 ===================== */

    boolean start(File f, float sp) {
        release();
        released = false;
        /*
         * ★ 起播即开播。
         *   原来 paused 默认 true，靠 VideoEngine 在 onVisibilityChanged(true) 里 resume；
         *   但很多 ROM 在"服务已经起播之后"根本不会再回调可见性，
         *   结果解码器一直暂停、frames=0 —— 表现就是壁纸黑屏但进程一切正常。
         *   不可见时由 VideoEngine 主动 pause()，不靠回调兜底。
         */
        paused = false;
        running = false;
        lastRenderNs = 0;
        // 新素材起播：清掉上一片留下的 seek 态/目标，避免对外进度钉在旧目标上
        seeking = false;
        seekTargetUs = 0;
        pendingSeekUs = -1;
        seekGuardUntilMs = 0;
        file = f;
        speed = sp <= 0 ? 1f : sp;
        synchronized (timeLock) {
            basePts = -1;
            baseWallNs = 0;
            lastOutPts = 0;
        }
        thread = new Thread(this::run, "codec-video");
        thread.setDaemon(true);
        thread.start();
        /*
         * ★ 绝不在调用方线程上等起播（原来等 2.5 秒）。
         *   这个方法由渲染线程调用，同步等待 = 亮屏后先黑 2.5 秒，慢机器还会更久。
         *   线程已经起来了就立刻返回；真起不来由 VideoEngine 的 1.5 秒重试兜底。
         */
        try {
            Thread.sleep(60);
        } catch (InterruptedException ignored) {
        }
        if (released) return false;
        /*
         * 60ms 内线程就退出了 = 立刻失败的硬错误（详见 [codec] fail 的堆栈）。
         * 这时返回 false，VideoEngine 会退回内置素材，至少不是黑屏。
         */
        Thread th = thread;
        if (th != null && !th.isAlive()) {
            android.util.Log.w(TAG, "[codec] start aborted in 60ms");
            return false;
        }
        return true;
    }
    /* ===================== 主循环 ===================== */

    private void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(file.getAbsolutePath());
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    track = i;
                    fmt = mf;
                    break;
                }
            }
            if (track < 0 || fmt == null) {
                android.util.Log.w(TAG, "[codec] no video track: " + file.getName());
                return;
            }

            vidW = fmt.getInteger(MediaFormat.KEY_WIDTH);
            vidH = fmt.getInteger(MediaFormat.KEY_HEIGHT);
            try {
                durationUs = fmt.containsKey(MediaFormat.KEY_DURATION)
                        ? fmt.getLong(MediaFormat.KEY_DURATION) : 0;
            } catch (Throwable ignored) {
                durationUs = 0;
            }
            if (durationUs <= 0) {
                MediaMetadataRetriever mmr = null;
                try {
                    mmr = new MediaMetadataRetriever();
                    mmr.setDataSource(file.getAbsolutePath());
                    String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) durationUs = Long.parseLong(d) * 1000L;
                } catch (Throwable ignored) {
                } finally {
                    try { if (mmr != null) mmr.release(); } catch (Throwable ignored) { }
                }
            }
            try {
                if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                    // 竖拍素材常见：容器宽高是横的，靠旋转标记竖过来。渲染尺寸按转后算
                    int rot = fmt.getInteger(MediaFormat.KEY_ROTATION);
                    if (rot == 90 || rot == 270) {
                        int t = vidW;
                        vidW = vidH;
                        vidH = t;
                    }
                }
            } catch (Throwable ignored) {
            }
            gl.setVideoSize(vidW, vidH);

            String mime = fmt.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            Surface surface = gl.inputSurface(0);
            if (surface == null || !surface.isValid()) {
                android.util.Log.w(TAG, "[codec] input surface invalid, abort");
                return;
            }
            codec.configure(fmt, surface, null, 0);
            codec.start();
            ex.selectTrack(track);

            running = true;
            android.util.Log.i(TAG, "[codec] ready " + vidW + "x" + vidH + " " + mime
                    + " " + file.getName());
            feed(ex, codec, track);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[codec] fail", t);
        } finally {
            running = false;
            lastExitMs = System.currentTimeMillis();
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) { }
                try { codec.release(); } catch (Throwable ignored) { }
            }
            try { ex.release(); } catch (Throwable ignored) { }
        }
    }

    private void feed(MediaExtractor ex, MediaCodec codec, int track) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean eosQueued = false;

        while (!released) {
            long statNow = System.currentTimeMillis();
            if (statNow - statMs >= 5000) {
                statMs = statNow;
                android.util.Log.i(TAG, "[codec] frames=" + framesOut
                        + " paused=" + paused + " speed=" + speed
                        + " pts=" + lastOutPts);
            }
            long seekUs = pendingSeekUs;
            if (seekUs >= 0) {
                /*
                 * 防抖合并：投递后 SEEK_DEBOUNCE_MS 窗口内若又来了新目标，
                 * 继续等窗口结束、只对最后一次目标做一次 flush —— 连续拖动不再每滑一格热一次解码器。
                 * 等待走切片睡眠，新 seek 投递会立刻把切片打断（见 sleepNanos）。
                 */
                long waitMs = SEEK_DEBOUNCE_MS - (System.currentTimeMillis() - seekPostedAtMs);
                while (waitMs > 0 && pendingSeekUs >= 0 && !released) {
                    sleepNanos(waitMs * 1_000_000L);
                    waitMs = SEEK_DEBOUNCE_MS - (System.currentTimeMillis() - seekPostedAtMs);
                }
                seekUs = pendingSeekUs;
                pendingSeekUs = -1;
                seekPostedAtMs = 0;
                if (seekUs >= 0) {
                    doSeek(codec, ex, track, seekUs);
                    eosQueued = false;
                }
            }
            if (paused) {
                /*
                 * 暂停期间：不再喂输入（不白耗电），但要把已经解出来的输出丢掉 ——
                 * 输出池只有几个 buffer，攒满了解码器就停住，恢复时要重新热身。
                 */
                int out = codec.dequeueOutputBuffer(info, 0);
                if (out >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    try { codec.releaseOutputBuffer(out, false); } catch (Throwable ignored) { }
                    if (eos) rewind(codec, ex, track);
                } else {
                    LockSupport.parkNanos(8_000_000L);
                }
                continue;
            }

            // ---- 喂输入 ----
            if (!eosQueued) {
                int in = codec.dequeueInputBuffer(0);
                if (in >= 0) {
                    ByteBuffer ib = codec.getInputBuffer(in);
                    int n = ib == null ? -1 : ex.readSampleData(ib, 0);
                    if (n < 0) {
                        /*
                         * ★ 到末尾：直接退回开头继续喂，不发 EOS、不 flush。
                         *   flush 会把解码器打回 Flushed 子状态，重新热一次要 400ms 上下；
                         *   不留 EOS，解码器就一路跑到底，回绕只剩"解一个关键帧"的时间。
                         *
                         *   轮播队列在这里拿到"这一条放完了"的时机：回调只置一个标志，
                         *   真正的换片由 VideoEngine 在渲染线程做，避免 feed 线程碰 GL。
                         */
                        Runnable cb = onEndReached;
                        if (cb != null) {
                            try { cb.run(); } catch (Throwable ignored) { }
                        }
                        try {
                            ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                            ex.selectTrack(track);
                        } catch (Throwable ignored) {
                        }
                        n = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (n >= 0) sLastLoopMs = System.currentTimeMillis();
                    }
                    if (n < 0) {
                        // 真读不到（文件损坏等）：退回 EOS，由 VideoEngine 兜底
                        codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosQueued = true;
                    } else {
                        long pts = ex.getSampleTime();
                        codec.queueInputBuffer(in, 0, n, pts, 0);
                        ex.advance();
                    }
                }
            }

            // ---- 取输出并按 pts 调度 ----
            int out = codec.dequeueOutputBuffer(info, 4000);
            if (out >= 0) {
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (info.size > 0) {
                    long pts = info.presentationTimeUs;
                    /*
                     * seek 落到前一个关键帧时，前几帧 pts 会明显早于目标。
                     * 这些帧直接丢弃不渲染、不计进度；贴近目标（50ms 内）的帧才放出。
                     * 之前把 lastOutPts 伪造成目标值，首帧一回来就被当成"时间轴回退"，进度条往回跳。
                     */
                    boolean stale = seeking && pts + SEEK_DROP_TOLERANCE_US < seekTargetUs;
                    if (stale) {
                        try { codec.releaseOutputBuffer(out, false); } catch (Throwable ignored) { }
                    } else {
                        long prev;
                        synchronized (timeLock) {
                            prev = lastOutPts;
                        }
                        /*
                         * pts 明显回退 = 解码器已经进到新一轮的开头。
                         * 这里把时间轴重置，新的一轮从"现在"重新对齐（不 flush 的代价就是这一下判断）。
                         */
                        if (prev > 0 && pts + 50_000L < prev) {
                            synchronized (timeLock) {
                                basePts = -1;
                                baseWallNs = 0;
                            }
                        }
                        long due = dueNs(pts);
                        long wait = due - System.nanoTime();
                        // 落后超过 100ms 说明这台机器追不上，直接渲，不补睡（补睡只会越拖越远）
                        if (wait > 0 && wait < 100_000_000L) sleepNanos(wait);
                        /*
                         * 帧率上限：按墙钟间隔决定这一帧提不提交。
                         * 解码器仍然逐帧解（同步 MediaCodec 没有安全的"跳过解码"办法），
                         * 但少提交 = 少一次 SurfaceTexture 更新 + 少一次合成，
                         * GPU/SurfaceFlinger 的功耗会实打实降下来。
                         */
                        boolean render = true;
                        if (fpsCap > 0) {
                            long nowNs = System.nanoTime();
                            long minGap = 1_000_000_000L / fpsCap;
                            if (lastRenderNs != 0 && nowNs - lastRenderNs < minGap) {
                                render = false;
                            } else {
                                lastRenderNs = nowNs;
                            }
                        }
                        try {
                            codec.releaseOutputBuffer(out, render);
                        } catch (Throwable ignored) {
                        }
                        if (render) framesOut++;
                        synchronized (timeLock) {
                            lastOutPts = pts;
                            positionUs = guardPosition(pts);
                        }
                        // 首帧真正输出：清 seek 态，此后位置只按实际输出 pts 前进
                        seeking = false;
                    }
                } else {
                    try { codec.releaseOutputBuffer(out, false); } catch (Throwable ignored) { }
                }
                if (eos) {
                    sLastLoopMs = System.currentTimeMillis();
                    rewind(codec, ex, track);
                    eosQueued = false;
                }
            }
        }
    }

    /**
     * 拖进度：flush 解码器 + extractor 跳到目标附近关键帧，时间轴从现在重新对齐。
     *
     * 注意：
     *   - 不把 lastOutPts 伪造成目标值——它必须是"已显示帧的真实 pts"，
     *     伪造会让回退判断误触发、首帧把进度拉回关键帧位置。
     *   - 对外位置先由 seeking/seekTargetUs 钉在目标，首帧输出后再交给真实 pts。
     */
    private void doSeek(MediaCodec codec, MediaExtractor ex, int track, long targetUs) {
        try { codec.flush(); } catch (Throwable ignored) { }
        try { codec.start(); } catch (Throwable ignored) { }
        try {
            // CLOSEST_SYNC：取目标前后最近的关键帧，避免 PREVIOUS_SYNC 一定落在更早关键帧上造成回跳
            ex.seekTo(targetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            ex.selectTrack(track);
        } catch (Throwable ignored) { }
        synchronized (timeLock) {
            basePts = -1;
            baseWallNs = 0;
            lastOutPts = -1;
            positionUs = targetUs;
        }
        seeking = true;
        seekTargetUs = targetUs;
        seekGuardUntilMs = System.currentTimeMillis() + SEEK_GUARD_MS;
        android.util.Log.i(TAG, "[codec] seek -> " + targetUs / 1000 + "ms");
    }

    /**
     * seek 首帧后的位置保护：保护期内、帧 pts 还没越过目标时，对外仍钉在目标；
     * 越过目标或保护期结束后，才按实际输出 pts 上报。
     */
    private long guardPosition(long ptsUs) {
        long target = seekTargetUs;
        if (ptsUs >= target) return ptsUs;
        if (System.currentTimeMillis() < seekGuardUntilMs) return target;
        return ptsUs;
    }

    /** 回绕：丢掉缓冲、退回开头，重新从关键帧解起（一个解码器，没有交接） */
    private void rewind(MediaCodec codec, MediaExtractor ex, int track) {
        try {
            codec.flush();
        } catch (Throwable ignored) {
        }
        /*
         * ★ flush() 之后 codec 停在 Flushed 子状态，不调 start() 就再也不收输入、
         *   不出帧 —— 实测正是这个让回绕卡了 4~5 秒（[gap] 4133/5252ms）。
         */
        try {
            codec.start();
        } catch (Throwable ignored) {
            // 多数 ROM 的 flush 之后仍是 Running，不报错；报错的实现才需要这句
        }
        try {
            ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            ex.selectTrack(track);
        } catch (Throwable ignored) {
        }
        synchronized (timeLock) {
            basePts = -1;
            baseWallNs = 0;
        }
        // 回绕到开头后不再受上次 seek 的目标/保护期约束，否则开头的帧会被当成陈旧帧一直丢弃
        seeking = false;
        seekTargetUs = 0;
        seekGuardUntilMs = 0;
    }

    /* ===================== 时间轴 ===================== */

    private long dueNs(long ptsUs) {
        float s = speed;
        if (s < 0.05f) s = 1f;
        long b;
        long wall;
        synchronized (timeLock) {
            if (basePts < 0) {
                basePts = ptsUs;
                // 20ms 起播余量：让第一帧解出来时刚好到点，不会先黑一下
                baseWallNs = System.nanoTime() + 20_000_000L;
            }
            b = basePts;
            wall = baseWallNs;
        }
        long rel = ptsUs - b;
        if (rel < 0) rel = 0;
        return wall + (long) (rel / (double) s * 1000.0);
    }

    private void sleepNanos(long ns) {
        long end = System.nanoTime() + ns;
        while (!released) {
            long left = end - System.nanoTime();
            if (left <= 0) return;
            // 切片睡眠，最长一片 8ms；醒来先看有没有新的 seek 投递，
            // 有就提前返回 —— 连续拖动时不用把整段帧间隔睡满才响应新目标。
            long slice = Math.min(left, 8_000_000L);
            LockSupport.parkNanos(slice);
            if (pendingSeekUs >= 0) return;
        }
    }

    /** 把"当前进度对应到现在"钉住，改速/恢复时才不会突进或倒退 */
    private void rebaseToNow() {
        synchronized (timeLock) {
            if (basePts >= 0 && lastOutPts >= basePts) {
                float s = speed;
                if (s < 0.05f) s = 1f;
                long elapsedUs = (long) ((lastOutPts - basePts) / (double) s);
                baseWallNs = System.nanoTime() - elapsedUs * 1000L;
            }
        }
    }

    /* ===================== 控制 ===================== */

    void setSpeed(float sp) {
        if (sp <= 0) return;
        synchronized (timeLock) {
            if (Math.abs(sp - speed) < 0.01f) return;
            float s = speed;
            if (s < 0.05f) s = 1f;
            if (basePts >= 0 && lastOutPts >= basePts) {
                long elapsedUs = (long) ((lastOutPts - basePts) / (double) s);
                baseWallNs = System.nanoTime() - elapsedUs * 1000L;
            }
            speed = sp;
        }
    }

    void pause() {
        paused = true;
        rebaseToNow();
    }

    void resume() {
        rebaseToNow();
        paused = false;
    }

    /** 线程意外退出时由 VideoEngine 的既有重试逻辑接管，这里只做兜底日志 */
    void tick(boolean visible) {
        if (released || running) return;
        long now = System.currentTimeMillis();
        if (now - lastExitMs > 2000 && lastExitMs > 0) {
            lastExitMs = 0;
            android.util.Log.w(TAG, "[codec] decoder stopped, waiting for engine retry");
        }
    }

    void release() {
        released = true;
        running = false;
        paused = false;
        Thread th = thread;
        thread = null;
        if (th != null) {
            /*
             * 这里必须给足时间：旧线程可能正卡在 configure/解码，
             * 不等它退出就释放 SurfaceTexture，下一次 configure 就会抛
             * IllegalArgumentException（无 message），画面直接起不来。
             */
            try {
                th.join(600);
            } catch (InterruptedException ignored) {
            }
        }
    }
}
