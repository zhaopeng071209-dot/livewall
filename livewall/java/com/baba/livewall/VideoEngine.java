package com.baba.livewall;

import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.FileInputStream;

/**
 * 视频动态壁纸引擎 —— v2：改为 GL 渲染，解决"换手机不适配"。
 *
 * 变化点（相对上一版）：
 *   1. 画面不再由 MediaPlayer 直接怼到壁纸 Surface，而是
 *      MediaPlayer → SurfaceTexture → OpenGL 等比铺满 + 居中裁切。
 *      之前 9:16 的素材在 20:9 的手机上会被纵向拉长，人物变形；
 *      现在任何比例的手机都按"盖满屏幕、多余裁掉"处理，不变形。
 *   2. GL 的初始化和绘制全部放在渲染线程，避免跨线程 EGL 崩溃。
 *   3. 播放时帧间隔 33ms，其余时间 50ms 心跳。
 */
public class VideoEngine extends RenderEngine {

    private static final int MAX_RETRY = 5;

    /**
     * 无缝循环播放器（v3.8）：双 MediaPlayer + setNextMediaPlayer。
     * ★ 换掉 setLooping(true) 的原因：单实例回绕要重新 seek 灌解码器，
     *   每次片尾都会卡一下；视频越短、倍速越高越明显。
     *   详见 LoopVideoPlayer 的类注释。
     */
    private CodecVideoPlayer loop;

    /*
     * 视频服务现在也负责画 GIF/静态图（2026-11-23）。
     * 图片必须走 GL，不能在这块 Surface 上用 Canvas —— Canvas 会永久破坏 EGL。
     */
    private String loadedKind = MediaLibrary.TYPE_VIDEO;
    /** 没有 _slot_kind 的老数据：按宿主服务的老类型兜底（视频服务=video，动图服务=gif） */
    private String defaultKind = MediaLibrary.TYPE_VIDEO;

    private boolean imageLoaded = false;
    private boolean imageAnimated = false;
    private Bitmap imageFrameBitmap;
    private Canvas imageFrameCanvas;
    private AnimatedImageDrawable imageAnim;
    private String loadedImageName = "";
    private int imageW = 0;
    private int imageH = 0;
    private long lastImageFrameMs = 0;
    private boolean imageUploadedOnce = false;

    /**
     * ★ 2026-11 清理：这里原来还有 stuckCount / lastPos / lastPosCheckMs /
     *   lastPosSameMs / lastTryStartMs 五个字段，是老"自己轮询播放位置判卡死"的看门狗留下的。
     *   现在卡死判定全部由 LoopVideoPlayer（帧龄 3 秒 / 连续 start 失败）负责，
     *   这几个字段只剩赋值、没有任何判断读它们 —— 留着会让后来人误以为还有第二套看门狗。
     */
    private GlVideoView gl;
    private int retryCount = 0;
    private volatile String lastError = "";
    private boolean startAttempted = false;
    private long lastTryMs = 0;
    private boolean hintDrawn = false;
    private String hintSub = "";
    /**
     * 起播彻底失败的提示只画一次（否则每帧 lockCanvas 会卡死）。
     *
     * ★ 教训（2026-11-21，ColorOS/MT6895）：只要在这块壁纸 Surface 上用过 Canvas
     *   （哪怕只画一帧占位图），之后 eglCreateWindowSurface 就永远失败 ——
     *   gl.init fail 每秒一条、画面停在占位图上、CPU 40%，看起来"糊了+卡死"。
     *   所以加载过程中绝对不能碰 Canvas，只有确认放弃 GL（先 releaseGl）才能画提示。
     */
    private boolean errorHintPainted = false;
    private Boolean cachedReadable = null;
    /** 下次绘制必须重画一次（可见性恢复、换素材等没有新帧的场景） */
    private boolean forceNextDraw = true;
    /** 当前壁纸 Surface 实际用的分辨率档位（100/75/50），避免每帧重复 setFixedSize */
    private int surfaceQuality = 100;

    /** 宿主服务的老类型，只用于没有 _slot_kind 的老数据兜底 */
    public void setDefaultKind(String kind) {
        if (MediaLibrary.TYPE_VIDEO.equals(kind) || MediaLibrary.TYPE_GIF.equals(kind)) {
            defaultKind = kind;
        }
    }

    private void log(String s) {
        android.util.Log.w("LiveWall", "[engine] " + s);
    }


    /* ===================== 生命周期 ===================== */

    @Override
    protected void onEngineSurfaceCreated(SurfaceHolder holder, int w, int h) {
        retryCount = 0;
        lastError = "";
        startAttempted = false;
        hintDrawn = false;
        errorHintPainted = false;
        hintSub = "";
        cachedReadable = null;
        /*
         * ★ surface 重新给回来，往往意味着"锁屏点亮 / 解锁回桌面"。
         *   把 active 检查的 2 秒节流清零，这样第一帧就按当前这一面（桌面还是锁屏）
         *   去读对应槽的素材，不会先拿另一面的片子顶上两秒。
         */
        lastActiveCheckMs = 0;
        // 新 Surface 按系统默认分辨率创建，画质档位要重新套一次
        surfaceQuality = 100;
    }

    @Override
    protected void onEngineSurfaceChanged(SurfaceHolder holder, int w, int h) {
        if (w <= 0 || h <= 0) return;
        // 屏幕尺寸/方向变了：GL 需要按新尺寸重建
        if (gl != null && gl.isReady()) {
            /*
             * 顺序很重要：先停掉播放器，再拆 GL。
             * MediaPlayer 的输出 Surface 是 GL 这边的 SurfaceTexture，
             * 只拆 GL 不释放播放器，播放器会继续往一块已经不存在的 Surface 送帧 ——
             * 表现就是转屏/分屏之后壁纸黑住，或者画面卡在最后一帧。
             */
            releasePlayer();
            releaseGl();
            releaseImage();
            resetComposition();
        }
        startAttempted = false;
        hintDrawn = false;
        errorHintPainted = false;
        scheduleFrame();
    }

    @Override
    protected void onEngineVisibilityChanged(boolean isVisible) {
        log("visible=" + isVisible);
        if (!isVisible) lastInvisibleMs = System.currentTimeMillis();
        // 屏幕可能被系统清过，恢复可见时先强制重画一帧，避免闪黑
        forceNextDraw = true;
        if (isVisible) {
            /*
             * 亮起（含锁屏点亮）时把构图状态复位，下一帧按当前素材的参数重新应用。
             * 不复位的话，锁屏那份会沿用上次画面样式 ——
             * 表现就是「桌面调了构图，锁屏还是老样子」。
             */
            resetComposition();
            // 不可见这段时间本来就不画帧，别让看门狗把它当成"屏幕冻住"
            if (gl != null) gl.resetFrameAge();
        }
        if (loop != null && loop.isRunning()) {
            if (isVisible) loop.restartFromStart();
            else loop.pause();
            writePlaybackState(true);
            return;
        }
        if (isVisible) {
            retryCount = 0;
            startAttempted = false;
            cachedReadable = null;
            scheduleFrame();
        }
    }

    @Override
    protected void onEngineSurfaceDestroyed(SurfaceHolder holder) {
        releasePlayer();
        releaseGl();
        releaseImage();
        startAttempted = false;
    }

    /** 播放中：跟着解码帧走，不固定刷新；不可见时降到 1Hz 自愈心跳 */
    @Override
    protected long frameIntervalMs() {
        if (!visible) return 1000L;
        if (MediaLibrary.TYPE_GIF.equals(loadedKind)) {
            return (imageLoaded && !imageAnimated) ? 500L : 50L;
        }
        if (loop == null || !loop.isRunning()) return 50L;   // 还在加载/起播，保持快速重试
        /*
         * ★ 完全跟随原视频帧率（v3.8）：
         *   解码器每出一帧就回调一次，渲染线程立刻画这一帧 —— 视频 60fps 就画 60fps，
         *   24fps 就画 24fps，不做任何人为限帧。
         *   这里的 500ms 只是"万一某台机器的新帧回调失灵"的兜底心跳，正常情况下永远用不到。
         */
        return 500L;
    }

    /**
     * 构图（方向 / 缩放 / 位置）。
     *
     * ★ 每张素材各存一份参数（MediaTransform），没调过就是"自动"：
     *   横拍素材转 90° 正好铺满竖屏。用户在构图页拖过、转过之后，
     *   引擎下一次渲染就按他调的那套来 —— 想转多少度、想放大到多大、
     *   哪怕把画面拖到屏幕外面也照做。
     *
     * 400ms 读一次参数文件（很小），变了才下发到 GL，避免每帧都动。
     *
     * 注意：这段跑在渲染线程上。文件读取本身不贵，但它和"解码帧到达"是同一线程，
     * 频率太高会让每 0.4 秒出现一次几十毫秒的抖动 —— 现在放宽到 1 秒，
     * 构图调整最多晚 1 秒生效，换素材时另有 resetComposition 兜底，不影响手感。
     */
    private boolean applyComposition() {
        GlVideoView g = gl;
        if (g == null || !g.isReady()) return false;
        long now = System.currentTimeMillis();
        if (now - lastCompMs < 1000) return false;
        lastCompMs = now;

        String name = loadedActiveName;
        if (name == null || name.isEmpty()) return false;

        int mw = g.videoWidth(), mh = g.videoHeight();
        int w = g.surfaceWidth(), h = g.surfaceHeight();
        if (mw <= 0 || mh <= 0 || w <= 0 || h <= 0) return false;

        MediaTransform t = MediaLibrary.effectiveTransformOf(appContext, name);
        float angle = t.angleFor(mw, mh, w, h);
        float s = MediaTransform.coverScale(mw, mh, angle, w, h) * t.scale;

        if (angle == appliedAngle && s == appliedScale
                && t.dx == appliedDx && t.dy == appliedDy
                && mw == appliedMediaW && mh == appliedMediaH) {
            return false;
        }
        appliedAngle = angle;
        appliedScale = s;
        appliedDx = t.dx;
        appliedDy = t.dy;
        appliedMediaW = mw;
        appliedMediaH = mh;
        g.setTransform(angle, s, t.dx, t.dy);
        log("compose angle=" + angle + " scale=" + s
                + " dx=" + t.dx + " dy=" + t.dy);
        return true;
    }

    /** 换了素材 / 换了槽 / 尺寸变了：参数必须重新下发 */
    private void resetComposition() {
        appliedAngle = -9999f;
        appliedScale = -1f;
        appliedDx = -9999f;
        appliedDy = -9999f;
        appliedMediaW = -1;
        appliedMediaH = -1;
        lastCompMs = 0;
    }

    private float appliedAngle = -9999f;
    private float appliedScale = -1f;
    private float appliedDx = -9999f;
    private float appliedDy = -9999f;
    private int appliedMediaW = -1;
    private int appliedMediaH = -1;
    private long lastCompMs = 0;

    private String loadedActiveName = null;
    private boolean loadedLockMode = false;
    private long lastActiveCheckMs = 0;
    /** 已经消费过的"全局重置"时间戳：比它新就说明刚换过素材，所有面都要从头播 */
    private long consumedResetMs = 0;
    /** 当前视频放完，请求渲染线程切下一条轮播 */
    private volatile boolean videoEndRequested = false;
    /** 已经套到解码器上的倍速（-1 = 还没套过） */
    private float appliedSpeed = -1f;

    /**
     * 界面里点了「使用」换素材，壁纸得跟着换。
     * active 指针是 files/active_video 纯文本（跨进程可见），这里每 2 秒比对一次。
     * （这段在渲染线程上，1 次读文件 + 1 次 lockContent 不贵，但没必要 600ms 一回，
     *   换素材晚 2 秒生效用户也感知不到，省下的是画面抖动。）
     */
    private boolean checkActiveChanged() {
        long now = System.currentTimeMillis();
        // 可见时 0.5 秒对一次指针（文件只有几十字节），不可见时放宽到 2 秒省电
        if (now - lastActiveCheckMs < (visible ? 500L : 2000L)) return false;
        lastActiveCheckMs = now;

        boolean lockMode = lockContent();
        boolean advance = videoEndRequested;
        videoEndRequested = false;

        /*
         * 系统壁纸预览页只该看到"用户刚点的那一条"。
         * 预览覆盖期间不读轮播队列，否则会显示成桌面正在轮播的另一条视频。
         */
        MediaLibrary.PreviewOverride pv = MediaLibrary.previewOverride(appContext);
        String kind;
        File act = null;
        String name = "";
        if (pv != null) {
            kind = pv.type;
            File f = new File(MediaLibrary.dir(appContext), pv.name);
            if (f.exists() && f.length() > 0) {
                act = f;
                name = pv.name;
            }
            advance = false;
        } else {
            kind = MediaLibrary.slotKind(appContext, lockMode);
            if (kind == null) {
                // 老数据没有类型指针：按宿主服务原来的类型兜底，别把桌面上的 GIF 误读成视频指针
                kind = defaultKind;
            }

            if (MediaLibrary.TYPE_VIDEO.equals(kind)) {
                if (advance) {
                    // 先推进队列，再由下面读 currentClip 拿到下一条
                    VideoPlaylistStore.Clip next = VideoPlaylistStore.step(appContext, lockMode, 1);
                    if (next == null) advance = false;
                }
                // 挂了视频轮播队列：队列优先于单条 active 指针。
                VideoPlaylistStore.Clip clip = VideoPlaylistStore.currentClip(appContext, lockMode);
                if (clip != null && clip.name != null && !clip.name.isEmpty()) {
                    File f = new File(MediaLibrary.dir(appContext), clip.name);
                    if (f.exists()) {
                        act = f;
                        name = clip.name;
                    }
                }
                if (act == null) {
                    // 没挂队列 / 队列空了 / 文件缺失：回退到普通单条素材
                    act = MediaLibrary.activeFile(appContext, MediaLibrary.TYPE_VIDEO, lockMode);
                    name = (act == null) ? "" : act.getName();
                }
            } else {
                act = MediaLibrary.activeFile(appContext, MediaLibrary.TYPE_GIF, lockMode);
                name = (act == null) ? "" : act.getName();
                advance = false;
            }
        }

        if (loadedActiveName == null) {
            loadedActiveName = name;
            loadedLockMode = lockMode;
            loadedKind = kind;
            renderLock = lockMode;
            return false;
        }
        // 锁屏点亮/熄屏、换类型、换素材，这里都要跟着重载
        boolean same = name.equals(loadedActiveName)
                && lockMode == loadedLockMode
                && kind.equals(loadedKind);
        if (!advance && same) {
            /*
             * 素材没换，但"任一槽刚换过素材" —— 用户要求所有播放进度一起归零，
             * 当前这一面也要从头播（读 _reset_at 时间戳，比上次消费的新就重载）。
             */
            long resetAt = MediaLibrary.resetAtMs(appContext);
            if (resetAt > consumedResetMs) {
                consumedResetMs = resetAt;
                if (MediaLibrary.TYPE_VIDEO.equals(kind)) syncSpeed(name);
                log("reset -> " + name + " lock=" + lockMode + " kind=" + kind);
                return true;
            }
            // 没换片，但界面里刚调了这个素材的倍速 → 就地改，不重载不黑屏
            if (MediaLibrary.TYPE_VIDEO.equals(kind)) syncSpeed(name);
            return false;
        }
        consumedResetMs = Math.max(consumedResetMs, MediaLibrary.resetAtMs(appContext));
        loadedLockMode = lockMode;
        loadedKind = kind;
        renderLock = lockMode;

        log((advance ? "carousel -> " : "active -> ") + name
                + " kind=" + kind + " lock=" + lockMode);
        loadedActiveName = name;
        appliedSpeed = -1f;
        return true;
    }

    /** 读当前素材的倍速，跟已套上的不同就顺手改掉 */
    private void syncSpeed(String name) {
        if (name == null || name.isEmpty()) return;
        float want = MediaLibrary.effectiveSpeedOf(appContext, name);
        if (Math.abs(want - appliedSpeed) <= 0.01f) return;
        appliedSpeed = want;
        if (loop != null) loop.setSpeed(want);
        // 帧率上限改动不需要重载，直接换下一个间隔
        if (loop != null) loop.setFpsCap(MediaLibrary.effectiveVideoFpsOf(appContext, name));
        log("speed -> " + want + "x " + name);
    }

    /* ===================== 每帧 ===================== */

    /** 上一次写"我在出帧"的时间戳（8 秒节流） */
    private long lastRenderBeatMs = 0;

    /** 告诉主进程"视频引擎真的在画"，界面据此标"使用中"、据此决定删不删 */
    private void markRenderBeat() {
        if (!visible) return;
        long now = System.currentTimeMillis();
        if (now - lastRenderBeatMs < 8000) return;
        lastRenderBeatMs = now;
        MediaLibrary.writeRenderBeat(appContext, loadedKind, lockContent());
    }

    /* ===================== 悬浮球控制 / 进度上报 ===================== */

    private long lastPlaybackWriteMs = 0;

    /** 连续 seek 强制写状态的节流窗口：拖动期间不每命令都刷旧位置 */
    private volatile long lastSeekStateWriteMs = 0;
    /** 上一次上报时是否处于 seek 未落地状态，用于检测 seek 刚结束、补写一次真实位置 */
    private volatile boolean lastWriteSeeking = false;

    /**
     * 悬浮球发来的视频命令（跨进程广播）。
     * 只碰 CodecVideoPlayer 的线程安全入口，不在这里碰 codec。
     */
    void controlVideo(String cmd, long ms) {
        CodecVideoPlayer lp = loop;
        if (lp == null) return;
        if ("pause".equals(cmd)) {
            lp.pause();
            writePlaybackState(true);
        } else if ("play".equals(cmd)) {
            lp.resume();
            writePlaybackState(true);
        } else if ("seek".equals(cmd)) {
            lp.seekToMs(ms);
            /*
             * 连续拖动时不每条命令都 force 写状态：播放器对外位置已钉在最新目标，
             * 这里 100ms 最多强制上报一次目标位置；首帧出来后的真实位置由
             * writePlaybackState 在 seeking 结束的那次自动补写，避免悬浮球读到旧关键帧位置回弹。
             */
            long now = System.currentTimeMillis();
            if (now - lastSeekStateWriteMs >= 100) {
                lastSeekStateWriteMs = now;
                writePlaybackState(true);
            }
        } else if ("restart".equals(cmd)) {
            lp.restartFromStart();
            writePlaybackState(true);
        }
        log("control " + cmd + " " + ms + "ms");
    }

    /** 把视频进度写成 JSON，供主进程悬浮球读取（壁纸进程/主进程隔离，只能走文件） */
    void writePlaybackState(boolean force) {
        long now = System.currentTimeMillis();
        CodecVideoPlayer lp = loop;
        boolean seeking = lp != null && lp.isSeeking();
        // seek 刚落地（首帧已出）：绕过 500ms 节流，立刻把真实位置刷给悬浮球
        if (lastWriteSeeking && !seeking) force = true;
        lastWriteSeeking = seeking;
        if (!force && now - lastPlaybackWriteMs < 500) return;
        lastPlaybackWriteMs = now;
        try {
            long pos = lp == null ? 0 : lp.positionMs();
            long dur = lp == null ? 0 : lp.durationMs();
            boolean playing = lp != null && lp.isPlaying();
            boolean has = lp != null && lp.isRunning() && loadedActiveName != null
                    && !loadedActiveName.isEmpty();
            PlaybackState.writeVideo(appContext, has ? loadedActiveName : "",
                    renderLock, pos, dur, playing);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 画质只允许往下调：把壁纸 Surface 的真实分辨率降到 75%/50%，
     * 系统再把它放大铺满屏幕。这样省的是整条合成链路，不是只省解码器。
     * 代价是切档瞬间会重建一次 Surface/GL（黑一下），所以只在档位真的变化时做。
     */
    private boolean applyQualityIfNeeded(SurfaceHolder holder, int w, int h) {
        String name = loadedActiveName;
        if (name == null || name.isEmpty()) {
            File act = MediaLibrary.activeFile(appContext, MediaLibrary.TYPE_VIDEO, lockContent());
            name = act == null ? "" : act.getName();
        }
        int q = name.isEmpty() ? 100 : MediaLibrary.effectiveVideoQualityOf(appContext, name);
        if (q == surfaceQuality) return false;
        try {
            android.util.DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
            int bw = dm.widthPixels;
            int bh = dm.heightPixels;
            // 壁纸 Surface 的实际朝向可能和 DisplayMetrics 不一致（横竖屏切换）
            if ((w > h) != (bw > bh)) {
                int tmp = bw;
                bw = bh;
                bh = tmp;
            }
            if (bw <= 0 || bh <= 0) return false;
            int sw = q == 100 ? bw : Math.max(1, bw * q / 100);
            int sh = q == 100 ? bh : Math.max(1, bh * q / 100);
            holder.setFixedSize(sw, sh);
            surfaceQuality = q;
            log("quality -> " + q + "% " + sw + "x" + sh);
            releasePlayer();
            releaseGl();
            resetComposition();
            startAttempted = false;
            retryCount = 0;
            cachedReadable = null;
            return true;
        } catch (Throwable t) {
            log("quality fail:" + t.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    protected void drawFrame(SurfaceHolder holder, int w, int h, long dtMs) {
        if (w <= 0 || h <= 0) return;
        markRenderBeat();

        // 0. 界面里点了「使用」换了素材 → 必须换片重放
        if (checkActiveChanged()) {
            releasePlayer();
            releaseGl();
            releaseImage();
            // 换了片子 / 进了锁屏都是新建 GL，旧的已应用值必须清掉，
            // 否则构图参数以为"已经设过"，新画面就不套用了
            resetComposition();
            startAttempted = false;
            retryCount = 0;
            // ★ 新素材的可读性要重新判断，不能沿用上一部片子的结论
            cachedReadable = null;
        }

        // 0.5 画质档位只对视频有意义；图片按原分辨率走
        if (MediaLibrary.TYPE_VIDEO.equals(loadedKind) && applyQualityIfNeeded(holder, w, h)) {
            return;
        }

        // 0.6 这一槽当前要画的是动图/静态图：走 GL 2D 纹理，不碰 Canvas
        if (MediaLibrary.TYPE_GIF.equals(loadedKind)) {
            drawImageFrame(holder, w, h);
            return;
        }

        // 1. 播放中：GL 贴图
        if (loop != null && loop.isRunning() && gl != null && gl.isReady()) {
            /*
             * 看门狗：屏幕冻住/播放器停了自动重建（不再手动切两路）。
             * ★ 不在外面再判 visible：某些 ROM 不会老老实实回调 onVisibilityChanged(true)，
             *   一旦 visible 卡在 false，这里就永远不进看门狗，画面冻住没人救。
             *   判"该不该检查"交给 LoopVideoPlayer.tick —— 它看的是"播放器是否真在播"这个事实。
             */
            loop.tick(visible);
            boolean composed = applyComposition();
            /*
             * 只在"确实有新帧 / 构图变了 / 刚可见"时才提交绘制。
             * 没新帧时 GlVideoView.draw 自己会跳过，这里把 force 传进去是为了
             * 让构图调整、锁屏切换这些没有新帧的场景也能立刻看到效果。
             */
            boolean woken = false;
            if (!visible) {
                woken = wakeFallback();
            }
            if (visible || woken) {
                /*
                 * ★ 走兜底恢复时一定要 force：这时往往没有"新帧回调"，
                 *   不强制刷新 GlVideoView 会认为没东西可画，直接跳过 —— 屏幕就一直黑着。
                 */
                boolean force = composed || forceNextDraw || woken;
                forceNextDraw = false;
                gl.draw(force);
            }
            writePlaybackState(false);
            return;
        }

        // 2. 还没起播：先把 GL 建起来（必须在渲染线程建 EGL）
        Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid()) return;
        if (gl == null) gl = new GlVideoView();
        if (!gl.isReady()) {
            /*
             * ★ 这里绝对不许画 Canvas（lockCanvas 会永久破坏这块 Surface 的 EGL 能力）。
             *   实测 ColorOS/MT6895：Canvas 画过一帧后，gl.init 每秒失败一次，
             *   画面停在占位图、CPU 40%、永远起不来。
             *   加载期间就让屏幕保持系统原生状态（宁可短暂黑），GL 建起来立刻出画面。
             */
            if (!gl.init(surface, w, h)) {
                log("gl.init fail " + w + "x" + h);
                return;
            }
            /*
             * 解码器吐新帧 → 立刻排一帧绘制（事件驱动，替代固定 33ms 空画）。
             * 回调可能来自任意线程，scheduleFrame 内部会 post 回渲染线程。
             */
            gl.setOnNewFrame(this::scheduleFrame);
            forceNextDraw = true;
            startAttempted = false;
        }

        // 3. 起播（同步，渲染线程）
        if (!startAttempted) {
            startAttempted = true;
            tryStartNow();
        } else if ((loop == null || !loop.isRunning())
                && System.currentTimeMillis() - lastTryMs > 1500) {
            tryStartNow();
        }
        if (loop != null && loop.isRunning()) return;

        // 4. 反复失败 → 先拆掉 GL，才能用 Canvas 画错误提示
        if (retryCount >= MAX_RETRY && !errorHintPainted) {
            errorHintPainted = true;
            releaseGl();
            drawHint(holder, w, h,
                    "视频打不开，请换一个 H.264/MP4 素材\n" + lastError);
            writePlaybackState(true);
            return;
        }

        // 加载中：什么都不画（Canvas 会毁掉 Surface 的 EGL 能力），等下一帧重试 init
    }

    /**
     * 亮屏兜底。
     *
     * 有些 ROM（各家定制/省电策略不同）息屏、亮屏之后**不回调** onVisibilityChanged(true)，
     * 壁纸就一直"自认不可见"，帧循环照跑但一帧都不提交 —— 用户看到的就是"亮屏后黑很久"。
     * 这里不等系统回调，只看事实：桌面槽 + 屏幕真的处于交互态 + 已经不可见超过 2 秒，
     * 就主动放一帧出来（每 2 秒最多一次，被别的 App 盖住时也不会白耗）。
     */
    private long lastInvisibleMs = 0;
    private long lastWakeDrawMs = 0;

    /**
     * 系统亮屏时立刻恢复（不等 onVisibilityChanged(true)，实测那一条会迟到 9.6 秒）。
     * 恢复播放器 + 允许马上画一帧；Surface 若被系统收走，下一帧会自动重建 GL。
     */
    @Override
    protected void onScreenOn() {
        log("wake nudge");
        lastInvisibleMs = 0;
        lastWakeDrawMs = 0;
        // ★ 亮屏可能伴随"锁屏↔桌面"换槽：把 active 检查的 2 秒节流清零，
        //   否则要在黑屏/旧素材上先放最多 2 秒才切到该放的那支。
        lastActiveCheckMs = 0;
        forceNextDraw = true;
        if (visible && loop != null && loop.isRunning()) loop.restartFromStart();
        writePlaybackState(true);
    }

    /**
     * 设置页刚换了素材（广播到了）。
     *
     * 清掉"2 秒才查一次"的节流，下一帧就按新指针重载；哪怕这一面用的不是新素材，
     * 也会因为 _reset_at 变新而从头播 —— 用户要求"任一素材更换，所有进度重置"。
     */
    @Override
    protected void onMaterialReset() {
        lastActiveCheckMs = 0;
        forceNextDraw = true;
        log("material reset nudge");
    }

    private boolean wakeFallback() {        if (lockContent()) return false;   // 锁屏槽不走这条兜底
        if (!screenInteractive()) return false;
        long now = System.currentTimeMillis();
        // 800ms 就允许画：亮屏前 9 秒系统不放行可见性回调，全靠这条顶着
        if (now - lastInvisibleMs < 800) return false;
        if (now - lastWakeDrawMs < 800) return false;
        lastWakeDrawMs = now;
        return true;
    }

    /* ===================== 图片 / 动图（GL 2D 路径） ===================== */

    /**
     * 视频服务当前这一槽要画 GIF/静态图时的每帧入口。
     *
     * ★ 为什么不用 Canvas：这块 Surface 可能已经建过 EGL，
     *   只要 lockCanvas 画过一帧，之后 eglCreateWindowSurface 就永久失败。
     *   所以图片也走 GL：解码成 Bitmap，作为 2D 纹理贴到和视频相同的构图四边形上。
     */
    private void drawImageFrame(SurfaceHolder holder, int w, int h) {
        Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid()) return;
        if (gl == null) gl = new GlVideoView();
        if (!gl.isReady()) {
            if (!gl.init(surface, w, h)) {
                log("image gl.init fail " + w + "x" + h);
                return;
            }
            resetComposition();
            forceNextDraw = true;
        }

        if (!imageLoaded || !loadedActiveName.equals(loadedImageName)) {
            releaseImage();
            if (!loadImage()) {
                // 加载失败：保持黑屏，1.5 秒后重试；不要在 GL 上画 Canvas 提示
                if (System.currentTimeMillis() - lastTryMs > 1500) {
                    lastTryMs = System.currentTimeMillis();
                    log("image load fail: " + lastError);
                }
                return;
            }
            loadedImageName = loadedActiveName;
            imageLoaded = true;
            resetComposition();
            forceNextDraw = true;
        }

        boolean uploaded = false;
        if (imageAnimated && imageAnim != null && imageFrameBitmap != null) {
            long now = System.currentTimeMillis();
            if (now - lastImageFrameMs >= 40) {
                lastImageFrameMs = now;
                try {
                    imageFrameCanvas.drawColor(Color.BLACK);
                    imageAnim.setBounds(0, 0, imageW, imageH);
                    imageAnim.draw(imageFrameCanvas);
                    uploaded = gl.uploadBitmap(imageFrameBitmap);
                } catch (Throwable t) {
                    log("gif frame fail: " + t.getClass().getSimpleName());
                }
            }
        } else if (imageFrameBitmap != null && !imageUploadedOnce) {
            uploaded = gl.uploadBitmap(imageFrameBitmap);
            if (uploaded) imageUploadedOnce = true;
        }

        if (!uploaded && !imageUploadedOnce && !imageAnimated) return;

        boolean composed = applyComposition();
        boolean force = forceNextDraw || composed;
        forceNextDraw = false;
        gl.drawImage(force);
        writePlaybackState(false);
    }

    private boolean loadImage() {
        File raw = new File(MediaLibrary.dir(appContext), loadedActiveName);
        if (!raw.exists() || raw.length() <= 0) {
            lastError = "素材文件不存在";
            return false;
        }
        File f = MediaLibrary.resolvePlayable(appContext, raw);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.Source src = ImageDecoder.createSource(f);
                Drawable d = ImageDecoder.decodeDrawable(src, (decoder, info, source) -> {
                    int w = info.getSize().getWidth();
                    int h = info.getSize().getHeight();
                    if (w > 1440 || h > 1440) {
                        float s = Math.min(1440f / w, 1440f / h);
                        decoder.setTargetSize(Math.max(1, Math.round(w * s)),
                                Math.max(1, Math.round(h * s)));
                    }
                    try { decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE); }
                    catch (Throwable ignored) {}
                });
                if (d instanceof AnimatedImageDrawable) {
                    AnimatedImageDrawable a = (AnimatedImageDrawable) d;
                    a.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                    a.start();
                    imageAnim = a;
                    imageAnimated = true;
                    imageW = Math.max(1, a.getIntrinsicWidth());
                    imageH = Math.max(1, a.getIntrinsicHeight());
                    imageFrameBitmap = Bitmap.createBitmap(imageW, imageH, Bitmap.Config.ARGB_8888);
                    imageFrameCanvas = new Canvas(imageFrameBitmap);
                    return true;
                }
                if (d instanceof BitmapDrawable) {
                    Bitmap bm = ((BitmapDrawable) d).getBitmap();
                    if (bm != null && !bm.isRecycled()) {
                        imageFrameBitmap = bm;
                        imageW = bm.getWidth();
                        imageH = bm.getHeight();
                        imageAnimated = false;
                        return true;
                    }
                }
            }
            Bitmap bm = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.Source src = ImageDecoder.createSource(f);
                bm = ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                    int w = info.getSize().getWidth();
                    int h = info.getSize().getHeight();
                    if (w > 1440 || h > 1440) {
                        float s = Math.min(1440f / w, 1440f / h);
                        decoder.setTargetSize(Math.max(1, Math.round(w * s)),
                                Math.max(1, Math.round(h * s)));
                    }
                    try { decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE); }
                    catch (Throwable ignored) {}
                });
            } else {
                bm = BitmapFactory.decodeFile(f.getAbsolutePath());
            }
            if (bm == null) {
                lastError = "图片解码失败";
                return false;
            }
            imageFrameBitmap = bm;
            imageW = bm.getWidth();
            imageH = bm.getHeight();
            imageAnimated = false;
            return true;
        } catch (Throwable t) {
            lastError = "图片解码失败:" + t.getClass().getSimpleName();
            log(lastError);
            return false;
        }
    }

    private void releaseImage() {
        imageLoaded = false;
        imageUploadedOnce = false;
        imageAnimated = false;
        loadedImageName = "";
        imageW = 0;
        imageH = 0;
        lastImageFrameMs = 0;
        if (imageAnim != null) {
            try { imageAnim.stop(); } catch (Throwable ignored) {}
        }
        imageAnim = null;
        imageFrameCanvas = null;
        if (imageFrameBitmap != null && !imageFrameBitmap.isRecycled()) {
            try { imageFrameBitmap.recycle(); } catch (Throwable ignored) {}
        }
        imageFrameBitmap = null;
    }

    /** 提示页只在内容变化时画一次（必须在 GL 已经拆掉之后才调用） */
    private void drawHint(SurfaceHolder holder, int w, int h, String sub) {
        if (gl != null && gl.isReady()) return; // Surface 已被 EGL 占用，不能再 lockCanvas
        if (hintDrawn && sub.equals(hintSub)) return;
        hintDrawn = true;
        hintSub = sub;
        EmptyHint.draw(holder, w, h, "视频壁纸", sub, "请稍候", null);
    }

    /* ===================== 起播 ===================== */

    private void tryStartNow() {
        if (loop != null && loop.isRunning()) return;
        lastTryMs = System.currentTimeMillis();

        if (gl == null || !gl.isReady()) return;
        Surface target = gl.inputSurface();
        if (target == null || !target.isValid()) {
            lastError = "gl surface invalid";
            return;
        }

        // 1. 用户素材
        File userVideo = MediaLibrary.resolvePlayable(appContext,
                MediaLibrary.activeFile(appContext, MediaLibrary.TYPE_VIDEO, lockContent()));
        if (cachedReadable == null) {
            cachedReadable = (userVideo != null
                    && MediaLibrary.verifyReadable(userVideo) == null);
        }
        if (cachedReadable && startWithFile(userVideo, target)) {
            lastError = "";
            retryCount = 0;
            return;
        } else if (!cachedReadable) {
            lastError = "素材不可用";
        }

        // 2. 内置兜底素材
        if (startWithAsset("live.mp4", target)) {
            lastError = "";
            return;
        }

        retryCount++;
        log("all sources failed try=" + retryCount);
    }

    /**
     * 用户素材起播：交给 LoopVideoPlayer（无缝循环 + 看门狗 + 倍速）。
     */
    private boolean startWithFile(File f, Surface target) {
        if (f == null) {
            lastError = "素材为空";
            return false;
        }
        try {
            // 每片素材一份倍速（.speed 文件），构图页里调过的速度这里直接接上
            float sp = MediaLibrary.effectiveSpeedOf(appContext, f.getName());
            appliedSpeed = sp;
            if (loop == null) {
                loop = new CodecVideoPlayer(gl, renderHandler, "video");
            }
            if (gl != null) gl.useExternal();
            final boolean carouselLock = lockContent();
            loop.setOnEndReached(() -> onClipFinished(carouselLock));
            // 这一条素材自己的帧率上限；没单独设过就跟随全局默认
            loop.setFpsCap(MediaLibrary.effectiveVideoFpsOf(appContext, f.getName()));
            /*
             * ★ 单解码器直通（v3.14）：MediaExtractor + MediaCodec 硬解 → SurfaceTexture，
             *   帧率完全跟原素材 pts 走，回绕只 flush+seek，没有两路交接、没有解码器争抢。
             *   原来 MediaPlayer 双实例在这台机器上一轮固定 0.5~3.5 秒不出帧。
             */
            if (!loop.start(f, sp)) {
                lastError = "file:start";
                return false;
            }
            log("bind:prepare OK " + loop.videoWidth() + "x" + loop.videoHeight()
                    + " seamless loop");
            writePlaybackState(true);
            return true;
        } catch (Throwable t) {
            log("bind FAIL:" + t.getClass().getSimpleName());
            lastError = "file:" + t.getClass().getSimpleName();
            return false;
        }
    }

    /**
     * 一条视频播到末尾：挂了播放列表就切下一条（末尾回第一条）；
     * 没挂列表时 CodecVideoPlayer 自己回绕当前视频，这里不做任何事。
     * 只置标志，不在这里碰 GL 或解码器；真正换片交给渲染线程的 checkActiveChanged。
     */
    private void onClipFinished(boolean lock) {
        VideoPlaylistStore.Playlist p = VideoPlaylistStore.slotPlaylist(appContext, lock);
        if (p == null || p.size() == 0) return;
        videoEndRequested = true;
    }

    /** 内置兜底素材：先复制到 cache 变成普通文件，再走同一套无缝循环 */
    private boolean startWithAsset(String name, Surface target) {
        File cache = new File(appContext.getCacheDir(), name);
        if (!cache.exists() || cache.length() <= 0) {
            java.io.InputStream in = null;
            java.io.FileOutputStream out = null;
            try {
                in = appContext.getAssets().open(name);
                out = new java.io.FileOutputStream(cache);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } catch (Throwable t) {
                lastError = "asset:" + t.getClass().getSimpleName();
                try { if (cache.exists()) cache.delete(); } catch (Throwable ignored) { }
                return false;
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignored) { }
                try { if (out != null) out.close(); } catch (Throwable ignored) { }
            }
        }
        return startWithFile(cache, target);
    }

    /* ===================== 释放 ===================== */

    private void releasePlayer() {
        CodecVideoPlayer lp = loop;
        loop = null;
        if (lp != null) lp.release();
    }

    private void releaseGl() {
        GlVideoView g = gl;
        gl = null;
        if (g != null) {
            try { g.release(); } catch (Throwable ignored) { }
        }
    }

    /** 引擎彻底销毁：漏掉这个，ROM 不回调 surfaceDestroyed 时会泄漏 player/EGL */
    @Override
    protected void onEngineDestroyed() {
        releasePlayer();
        releaseGl();
        releaseImage();
        // 视频引擎没了（换成动图/静态图/别的壁纸）：清掉进度，别让悬浮球显示一条已经不存在的视频
        try { PlaybackState.writeVideo(appContext, "", false, 0, 0, false); } catch (Throwable ignored) { }
    }

}
