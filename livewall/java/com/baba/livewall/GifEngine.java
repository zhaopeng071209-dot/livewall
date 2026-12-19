package com.baba.livewall;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.SurfaceHolder;

import android.media.MediaPlayer;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.util.Locale;

/**
 * GIF / 动态 WebP / APNG / 静态图 动态壁纸引擎。
 *
 * ============================================================
 * 两条渲染路径（按素材真实类型自动选择）
 * ============================================================
 *   A. 真动图（GIF / 动态 WebP / APNG）
 *      → AnimatedImageDrawable，它自己用 Choreographer 驱动帧，
 *        我们每帧把它贴到 Canvas 上。
 *
 *   B. 静态图（JPEG / PNG 等）
 *      → 解码成 Bitmap，按 CENTER_CROP 画一次。
 *        虽然是静止的，但能正常显示，不会是黑屏。
 *
 * ★ 2026-11-23：不再在壁纸上画「这是静态图片」的黄字提示。
 *   用户设成壁纸是来看图的，顶部常驻一条提示很碍眼；
 *   素材是不是静态图，在设置页的素材列表里已经能看出来。
 *
 * ★ 加载由帧循环驱动，不依赖 Surface 回调（见 F-260）
 */
public class GifEngine extends RenderEngine {

    @Override
    protected String slotType() {
        return MediaLibrary.TYPE_GIF;
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect dst = new Rect();

    /** 动图（AnimatedImageDrawable 路径） */
    private Drawable animFrame;
    /** 静态图（Bitmap 路径） */
    private Bitmap staticBitmap;

    /** true = 真动图，需要每帧重绘 */
    private boolean isAnimated = false;
    /** 静态图是否已画过（避免每帧重绘） */
    private boolean staticDrawn = false;

    /** 实况照片抽出的视频（交给 MediaPlayer 播放） */
    private File motionVideo = null;
    /** 实况照片视频播放器 */
    /** 实况照片抽出的视频（无缝循环播放器，见 LoopVideoPlayer） */
    private CodecVideoPlayer videoPlayer = null;
    private boolean loadAttempted = false;
    private long lastTryMs = 0;
    private String lastError = "";

    private boolean hintDrawn = false;
    private String hintSub = "";

    /** 当前这张素材的构图参数；null = 没导入素材 / 还没读到 */
    private MediaTransform tf = null;

    /** 视频素材（实况照片 / 直接把视频当动图导入）走 GL，才能等比铺满 + 任意构图 */
    private GlVideoView glView;
    private long motionCompMs = 0;
    private float appliedAngle = -9999f;
    private float appliedScale = -1f;
    private float appliedDx = -9999f;
    private float appliedDy = -9999f;
    private int appliedW = -1;
    private int appliedH = -1;

    /** 上一次静态绘制用的构图（变了才重画） */
    private float lastDrawAngle = -9999f;
    private float lastDrawScale = -1f;
    private float lastDrawDx = -9999f;
    private float lastDrawDy = -9999f;

    /*
     * ★ 设置项缓存。
     *   旧版 drawFrame 每帧都去读设置文件，20fps 下等于每秒几十次文件 IO。
     *   现在每 400ms 同步一次，帧循环里只读内存变量。
     */
    private long lastSettingMs = 0;

    /** 400ms 同步一次构图参数（界面的构图页写了文件，这边跟着变） */
    private void syncSettings() {
        long now = System.currentTimeMillis();
        if (now - lastSettingMs < 400) return;
        lastSettingMs = now;
        String name = loadedActiveName;
        tf = (name == null || name.isEmpty())
                ? null : MediaTransform.load(appContext, name);

        /*
         * 视频素材（实况照片/当动图用的 mp4）也要跟着倍数走。
         * 交给 LoopVideoPlayer，它自己判断要不要真正下发（相同倍数不重复 setPlaybackParams）。
         */
        if (motionVideo != null && videoPlayer != null && name != null && !name.isEmpty()) {
            videoPlayer.setSpeed(MediaLibrary.speedOf(appContext, name));
        }
    }

    @Override
    protected void onEngineSurfaceCreated(SurfaceHolder holder, int w, int h) {
        loadAttempted = false;
        hintDrawn = false;
    }

    /**
     * 可见性变化（回桌面 / 点亮锁屏 / 息屏）。
     *
     * ★ 亮起时必须把"已经画过"的标记清掉，否则静态图会直接显示上次那一帧：
     *   锁屏上看到的永远是改设置之前的样子，用户就会以为"锁屏没跟着变"。
     */
    @Override
    protected void onEngineVisibilityChanged(boolean isVisible) {
        if (isVisible) {
            staticDrawn = false;
            hintDrawn = false;
            lastDrawAngle = -9999f;
            lastSettingMs = 0;
            // 不可见期间本来就不画帧，别让视频看门狗把它当成"冻住"
            if (glView != null) glView.resetFrameAge();
        }
    }

    /**
     * 尺寸变化（旋转屏幕 / 分屏 / 折叠屏展开）。
     *
     * ★ 旧版没重写这个方法：静态图已经把 staticDrawn 置为 true，
     *   Surface 换了尺寸却不再重绘，结果就是黑屏或画面按旧尺寸挤压。
     *   动态帧也需要按新尺寸重算裁切矩形和旋转，所以一并重来。
     */
    @Override
    protected long frameIntervalMs() {
        if (!visible) return 1000L;                 // 不可见：1Hz 自愈心跳
        if (motionVideo != null) return 500L;       // 视频：完全跟解码器出帧走，500ms 只是"回调失灵"的兜底
        if (isAnimated) return 50L;                 // 动图：20fps 足够
        return staticDrawn ? 500L : 50L;            // 静态图：画完就慢下来
    }

    @Override
    protected void onEngineSurfaceChanged(SurfaceHolder holder, int w, int h) {
        if (w <= 0 || h <= 0) return;
        // GL 是绑着旧 Surface 建的，尺寸变了必须重建
        if (glView != null) {
            try { glView.release(); } catch (Throwable ignored) {}
            glView = null;
            appliedAngle = -9999f;
            appliedScale = -1f;
            appliedW = -1;
            appliedH = -1;
            lastSettingMs = 0;
        }
        staticDrawn = false;
        lastDrawAngle = -9999f;
        hintDrawn = false;
        scheduleFrame();
    }

    /* ===================== 素材切换监听 ===================== */

    private String loadedActiveName = null;
    private String loadedKind = MediaLibrary.TYPE_GIF;
    private boolean loadedLockMode = false;
    private long lastActiveCheckMs = 0;
    /** 已经消费过的"全局重置"时间戳：比它新就说明刚换过素材，所有面都从头播 */
    private long consumedResetMs = 0;

    /**
     * 界面里点了「使用」换素材，壁纸要跟着换。
     *
     * ★ 原来引擎只在第一次加载时读一次 active 指针，之后界面换了素材它根本不知道，
     *   所以会出现"点了使用、界面说已设置，回到桌面还是原来那个"。
     *   active 指针是 files/active_gif 纯文本（跨进程可见），这里每 600ms 比对一次文件名。
     */
    private void checkActiveChanged(SurfaceHolder holder, int w, int h) {
        long now = System.currentTimeMillis();
        if (now - lastActiveCheckMs < (visible ? 500L : 2000L)) return;
        lastActiveCheckMs = now;

        boolean lockMode = lockContent();
        MediaLibrary.PreviewOverride pv = MediaLibrary.previewOverride(appContext);
        String kind;
        File act;
        String name;
        if (pv != null) {
            kind = pv.type;
            File f = new File(MediaLibrary.dir(appContext), pv.name);
            act = f.exists() ? f : null;
            name = pv.name;
        } else {
            kind = MediaLibrary.slotKind(appContext, lockMode);
            if (kind == null) {
                // 老数据没有类型指针：默认还是按动图服务的老行为走 gif
                kind = MediaLibrary.TYPE_GIF;
            }
            act = MediaLibrary.activeFile(appContext, kind, lockMode);
            name = (act == null) ? "" : act.getName();
        }
        if (loadedActiveName == null) {
            loadedActiveName = name;
            loadedKind = kind;
            loadedLockMode = lockMode;
            renderLock = lockMode;
            consumedResetMs = Math.max(consumedResetMs, MediaLibrary.resetAtMs(appContext));
            return;
        }
        // 锁屏点亮/熄屏、换类型、换素材，要跟着重载
        boolean sameMaterial = name.equals(loadedActiveName)
                && kind.equals(loadedKind)
                && lockMode == loadedLockMode;
        long resetAt = MediaLibrary.resetAtMs(appContext);
        boolean globalReset = resetAt > consumedResetMs;
        if (sameMaterial && !globalReset) return;
        consumedResetMs = Math.max(consumedResetMs, resetAt);
        loadedLockMode = lockMode;
        renderLock = lockMode;

        android.util.Log.i("LiveWall", "[gif] " + (sameMaterial ? "reset" : "active")
                + " -> " + name + " kind=" + kind + " lock=" + lockMode);
        loadedActiveName = name;
        loadedKind = kind;
        releaseAll();
        loadAttempted = false;
        hintDrawn = false;
        staticDrawn = false;
        lastDrawAngle = -9999f;
        lastDrawScale = -1f;
        lastDrawDx = -9999f;
        lastDrawDy = -9999f;
        appliedAngle = -9999f;
        appliedScale = -1f;
        appliedDx = -9999f;
        appliedDy = -9999f;
        lastSettingMs = 0;
        if (w > 0 && h > 0) {
            loadAttempted = true;
            tryLoad();
        }
    }

    /* ===================== 加载 ===================== */

    /** 设置页刚换了素材（广播到了）：清掉节流，下一帧立刻按新指针重载 */
    @Override
    protected void onMaterialReset() {
        lastActiveCheckMs = 0;
        android.util.Log.i("LiveWall", "[gif] material reset nudge");
    }

    private boolean tryLoad() {
        releaseAll();
        staticDrawn = false;

        // 1. 用户素材（按槽位类型指针决定读 video 还是 gif；两个服务都能放视频）
        File f = MediaLibrary.resolvePlayable(appContext,
                MediaLibrary.activeFile(appContext, loadedKind, lockContent()));
        if (f == null) {
            lastError = "还没有导入动图素材";
        } else {
            String why = MediaLibrary.verifyReadable(f);
            if (why != null) {
                lastError = "素材不可用：" + why;
            } else if (isVideoFile(f)) {
                /*
                 * ★ 实况照片情形：.jpg 外壳里抽出了 MP4。
                 * 这种素材必须走视频播放路径，绝不能当图片解码
                 * （原 JPEG 是静态的，硬解出来就是一张不动的图）。
                 */
                motionVideo = f;
                android.util.Log.i("LiveWall", "[gif] material=video " + f.getName());
                // ★ 起播交给 drawMotionVideo：那时 GL 才建好，这里直接起会必然失败
                lastError = "";
                return true;
            } else if (loadFromFile(f)) {
                lastError = "";
                return true;
            }
        }

        // 2. 内置 assets 兜底
        if (loadFromAsset("live.gif")) {
            lastError = "";
            return true;
        }

        // 3. 失败
        if (lastError.isEmpty()) lastError = "加载失败";
        return false;
    }

    private boolean loadFromFile(File f) {
        // 先试动图路径
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(f);
            Drawable d = ImageDecoder.decodeDrawable(src, (decoder, info, source) -> {
                int w = info.getSize().getWidth();
                int h = info.getSize().getHeight();
                if (w > 2048 || h > 2048) {
                    float s = Math.min(2048f / w, 2048f / h);
                    decoder.setTargetSize(Math.max(1, Math.round(w * s)),
                            Math.max(1, Math.round(h * s)));
                }
                // ★ 壁纸绘制的是软件 Canvas：必须让解码出来的帧是软件位图，
                //   否则每帧都会抛 "Software rendering doesn't support hardware bitmaps"
                try {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                } catch (Throwable ignored) {}
            });
            if (d instanceof AnimatedImageDrawable) {
                AnimatedImageDrawable a = (AnimatedImageDrawable) d;
                a.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                a.start();
                animFrame = a;
                isAnimated = true;
                return true;
            }
            // 不是动图 → 走静态位图路径（更可靠，不依赖 Drawable 的绘制）
            if (d instanceof android.graphics.drawable.BitmapDrawable) {
                Bitmap bm = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
                if (bm != null && !bm.isRecycled()) {
                    staticBitmap = bm;
                    isAnimated = false;
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }

        // 动图路径失败 → 直接按 Bitmap 解码（覆盖 JPEG/PNG/单帧 WebP）
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(f);
            Bitmap bm = ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                int w = info.getSize().getWidth();
                int h = info.getSize().getHeight();
                if (w > 2048 || h > 2048) {
                    float s = Math.min(2048f / w, 2048f / h);
                    decoder.setTargetSize(Math.max(1, Math.round(w * s)),
                            Math.max(1, Math.round(h * s)));
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            if (bm != null) {
                staticBitmap = bm;
                isAnimated = false;
                return true;
            }
        } catch (Throwable t) {
            lastError = "解码失败：" + t.getClass().getSimpleName();
        }

        /*
         * ★ 低版本兜底：Android 9 以下系统没有 ImageDecoder。
         *   上面的调用会被 catch Throwable 拦住（不会崩），但结果是"加载失败"→ 壁纸一片空白。
         *   这里至少把首帧当静态图铺上去，用户看到的是不动的画面，而不是坏掉的应用。
         */
        try {
            Bitmap bm = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
            if (bm != null && !bm.isRecycled()) {
                int w = bm.getWidth(), h = bm.getHeight();
                if (w > 2048 || h > 2048) {
                    float s = Math.min(2048f / w, 2048f / h);
                    Bitmap scaled = Bitmap.createScaledBitmap(bm,
                            Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)), true);
                    if (scaled != bm) {
                        try { bm.recycle(); } catch (Throwable ignored) { }
                    }
                    bm = scaled;
                }
                staticBitmap = bm;
                isAnimated = false;
                return true;
            }
        } catch (Throwable ignored) {
        }

        return false;
    }

    private boolean loadFromAsset(String name) {
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(appContext.getAssets(), name);
            Drawable d = ImageDecoder.decodeDrawable(src);
            if (d instanceof AnimatedImageDrawable) {
                AnimatedImageDrawable a = (AnimatedImageDrawable) d;
                a.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                a.start();
                animFrame = a;
                isAnimated = true;
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /* ===================== 每帧 ===================== */

    /** 上一次写"我在出帧"的时间戳（8 秒节流，别每帧写文件） */
    private long lastRenderBeatMs = 0;

    /** 告诉主进程"这个类型的引擎真的在画"，界面据此标"使用中"、据此决定删不删 */
    private void markRenderBeat() {
        if (!visible) return;
        long now = System.currentTimeMillis();
        if (now - lastRenderBeatMs < 8000) return;
        lastRenderBeatMs = now;
        MediaLibrary.writeRenderBeat(appContext, loadedKind, renderLock);
    }

    @Override
    protected void drawFrame(SurfaceHolder holder, int w, int h, long dtMs) {
        syncSettings();
        checkActiveChanged(holder, w, h);
        markRenderBeat();

        if (!loadAttempted && w > 0 && h > 0) {
            loadAttempted = true;
            tryLoad();
        } else if (!hasContent() && System.currentTimeMillis() - lastTryMs > 1500) {
            lastTryMs = System.currentTimeMillis();
            tryLoad();
        }

        if (!hasContent()) {
            String sub = lastError.isEmpty() ? "还没有导入素材" : lastError;
            if (!hintDrawn || !sub.equals(hintSub)) {
                hintDrawn = true;
                hintSub = sub;
                EmptyHint.draw(holder, w, h, "动图壁纸", sub,
                        "打开「流影」App 导入");
            }
            return;
        }

        /*
         * 实况照片 / 把视频当动图导入：必须走 GL。
         * 原来交给 MediaPlayer 直推 Surface，没有缩放能力，横屏会被硬拉伸变形，
         * 也没法旋转 —— 这就是"动图点了方向没反应、还被拉长挤扁"的原因。
         */
        if (motionVideo != null) {
            drawMotionVideo(holder, w, h);
            return;
        }

        /*
         * 构图：每张素材自己的参数（MediaTransform）。
         * 没调过就是自动 —— 横屏素材在竖屏手机上自动转 90°，基本不裁。
         * 用户调过之后，角度/缩放/位置完全按他调的来，可以转任意角度、把画面拖出屏幕。
         * 构图变了要强制重画一次静态图。
         */
        int iw, ih;
        if (isAnimated && animFrame != null) {
            iw = animFrame.getIntrinsicWidth();
            ih = animFrame.getIntrinsicHeight();
        } else if (staticBitmap != null) {
            iw = staticBitmap.getWidth();
            ih = staticBitmap.getHeight();
        } else {
            return;
        }
        if (iw <= 0 || ih <= 0) { iw = w; ih = h; }

        float angle = (tf != null)
                ? tf.angleFor(iw, ih, w, h)
                : MediaTransform.autoAngle(iw, ih, w, h);
        float userScale = (tf != null) ? tf.scale : 1f;
        float dxN = (tf != null) ? tf.dx : 0f;
        float dyN = (tf != null) ? tf.dy : 0f;

        if (angle != lastDrawAngle || userScale != lastDrawScale
                || dxN != lastDrawDx || dyN != lastDrawDy) {
            android.util.Log.i("LiveWall", "[gif] compose angle=" + angle
                    + " scale=" + userScale + " dx=" + dxN + " dy=" + dyN);
            lastDrawAngle = angle;
            lastDrawScale = userScale;
            lastDrawDx = dxN;
            lastDrawDy = dyN;
            staticDrawn = false;
        }

        // 静态图且已画过 → 不再重绘
        if (!isAnimated && staticDrawn) return;

        Canvas c = null;
        try {
            c = holder.lockCanvas();
            if (c == null) return;
            c.drawColor(Color.BLACK);

            if (isAnimated && animFrame != null) {
                drawDrawable(c, w, h);
            } else if (staticBitmap != null) {
                drawBitmap(c, w, h);
            }

            if (!isAnimated) staticDrawn = true;
        } finally {
            if (c != null) {
                try { holder.unlockCanvasAndPost(c); } catch (Throwable ignored) {}
            }
        }
    }

    /** 判断是不是视频容器（实况照片抽出的、或误放进来的视频） */
    private boolean isVideoFile(File f) {
        if (f == null) return false;
        String n = f.getName().toLowerCase(Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm")
                || n.endsWith(".mov") || n.endsWith(".ts") || n.endsWith(".3gp")
                || n.endsWith(".m4v") || n.endsWith(".avi");
    }

    private boolean hasContent() {
        return motionVideo != null
                || (videoPlayer != null && videoPlayer.isRunning())
                || (isAnimated && animFrame != null)
                || (!isAnimated && staticBitmap != null);
    }

    /** 动图路径：整张图交给矩阵变换（任意角度/缩放/位置） */
    private void drawDrawable(Canvas c, int w, int h) {
        int iw = animFrame.getIntrinsicWidth();
        int ih = animFrame.getIntrinsicHeight();
        if (iw <= 0 || ih <= 0) { iw = w; ih = h; }
        animFrame.setBounds(0, 0, iw, ih);
        android.graphics.Matrix m = matrixFor(iw, ih, w, h);
        c.save();
        c.concat(m);
        animFrame.draw(c);
        c.restore();
    }

    /** 静态图路径：同一套矩阵，画 Bitmap */
    private void drawBitmap(Canvas c, int w, int h) {
        int iw = staticBitmap.getWidth();
        int ih = staticBitmap.getHeight();
        if (iw <= 0 || ih <= 0) return;
        c.drawBitmap(staticBitmap, matrixFor(iw, ih, w, h), paint);
    }

    /**
     * 构图矩阵：以屏幕中心（叠加平移量）为轴心，
     * 先把素材中心移到原点 → 旋转（顺时针）→ 缩放 → 移回屏心。
     * 缩放包含"盖满屏幕所需的基准"乘上用户自己的倍数。
     */
    private android.graphics.Matrix matrixFor(int iw, int ih, int w, int h) {
        float s = MediaTransform.coverScale(iw, ih, lastDrawAngle, w, h) * lastDrawScale;
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postTranslate(-iw / 2f, -ih / 2f);
        m.postRotate(lastDrawAngle);
        m.postScale(s, s);
        m.postTranslate(w / 2f + lastDrawDx * w, h / 2f + lastDrawDy * h);
        return m;
    }

    /* ===================== 实况照片视频路径（GL 渲染） ===================== */

    /** 视频素材每帧：GL 等比铺满 + 旋转 */
    private void drawMotionVideo(SurfaceHolder holder, int w, int h) {
        Surface s;
        try {
            s = holder.getSurface();
        } catch (Throwable t) {
            return;
        }
        if (s == null || !s.isValid() || w <= 0 || h <= 0) return;

        if (glView == null) {
            glView = new GlVideoView();
            // 解码器出帧 → 立刻排一帧绘制（事件驱动，替代固定 33ms 空转轮询）
            glView.setOnNewFrame(this::scheduleFrame);
        }
        if (!glView.isReady() && !glView.init(s, w, h)) {
            drawHintOnce(holder, w, h, "正在准备画面…");
            return;
        }

        if (videoPlayer == null) {
            if (!startMotionVideo(motionVideo)) {
                drawHintOnce(holder, w, h,
                        lastError.isEmpty() ? "正在加载视频…" : lastError);
                return;
            }
        }

        if (visible) motionWatchdog();

        long now = System.currentTimeMillis();
        if (now - motionCompMs >= 400) {
            motionCompMs = now;
            int mw = glView.videoWidth();
            int mh = glView.videoHeight();
            int sw = glView.surfaceWidth();
            int sh = glView.surfaceHeight();
            if (mw > 0 && mh > 0 && sw > 0 && sh > 0) {
                float angle = (tf != null)
                        ? tf.angleFor(mw, mh, sw, sh)
                        : MediaTransform.autoAngle(mw, mh, sw, sh);
                float userScale = (tf != null) ? tf.scale : 1f;
                float dxN = (tf != null) ? tf.dx : 0f;
                float dyN = (tf != null) ? tf.dy : 0f;
                float scalePx = MediaTransform.coverScale(mw, mh, angle, sw, sh) * userScale;
                if (angle != appliedAngle || scalePx != appliedScale
                        || dxN != appliedDx || dyN != appliedDy
                        || mw != appliedW || mh != appliedH) {
                    appliedAngle = angle;
                    appliedScale = scalePx;
                    appliedDx = dxN;
                    appliedDy = dyN;
                    appliedW = mw;
                    appliedH = mh;
                    glView.setTransform(angle, scalePx, dxN, dyN);
                    android.util.Log.i("LiveWall",
                            "[gif] video compose angle=" + angle + " scale=" + scalePx);
                }
            }
        }
        if (visible) glView.draw();
    }

    /** 只在 GL 还没接管 Surface 时画提示，避免和 EGL 抢同一个 Surface */
    private void drawHintOnce(SurfaceHolder holder, int w, int h, String sub) {
        if (glView != null && glView.isReady()) return;
        if (hintDrawn && sub.equals(hintSub)) return;
        hintDrawn = true;
        hintSub = sub;
        EmptyHint.draw(holder, w, h, "动图壁纸", sub, "打开「流影」App 导入");
    }

    /**
     * 视频看门狗（每 150ms 一次）。
     *
     * ★ 为什么必须有：动图引擎以前只管"起播一次"，播放器一旦被系统/解码器停住，
     *   没有任何人把它拉起来 —— 屏幕就永远冻在最后一帧。用户反馈的"卡住"就是它。
     *   三重判定：
     *     1. 屏幕 3 秒没有新帧（GL 侧时间戳，最硬）→ 重建
     *     2. 位置 3 秒不动                        → 重建
     *     3. isPlaying 为 false / start 失败 3 次 → 重建
     *   重建 = 释放播放器，下一帧 drawMotionVideo 会重新起播；GL/Surface 保留，
     *   屏幕上保持最后一帧，不会黑屏。最坏情况冻 3 秒，之后必定自己恢复。
     */
    /** 视频看门狗交给播放器自己（屏幕冻住 / 停播 / 拉不起来都会自愈） */
    private void motionWatchdog() {
        CodecVideoPlayer p = videoPlayer;
        if (p == null) return;
        p.tick(true);
    }

    /**
     * 无缝循环播放：交给 CodecVideoPlayer（MediaCodec 单解码器 + 按 pts 调度），
     * 动图引擎里的实况照片视频也走这一套 —— 和视频壁纸同一个引擎，片尾不再有停顿。
     */
    private boolean startMotionVideo(File f) {
        releaseVideo();
        if (glView == null || !glView.isReady()) return false;
        Surface surface = glView.inputSurface();
        if (surface == null || !surface.isValid()) return false;

        CodecVideoPlayer lp = new CodecVideoPlayer(glView, renderHandler, "gif");
        float sp = MediaLibrary.speedOf(appContext, f.getName());
        if (!lp.start(f, sp)) {
            lastError = "视频起不来";
            lp.release();
            return false;
        }
        videoPlayer = lp;
        return true;
    }

    private void releaseVideo() {
        CodecVideoPlayer p = videoPlayer;
        videoPlayer = null;
        if (p != null) p.release();
    }

    /* ===================== 释放 ===================== */

    private void releaseAll() {
        releaseVideo();
        motionVideo = null;
        if (glView != null) {
            try { glView.release(); } catch (Throwable ignored) {}
            glView = null;
        }
        appliedAngle = -9999f;
        appliedScale = -1f;
        appliedDx = -9999f;
        appliedDy = -9999f;
        appliedW = -1;
        appliedH = -1;
        motionCompMs = 0;
        hintDrawn = false;
        hintSub = "";
        if (animFrame instanceof AnimatedImageDrawable) {
            try { ((AnimatedImageDrawable) animFrame).stop(); } catch (Throwable ignored) {}
        }
        animFrame = null;
        if (staticBitmap != null && !staticBitmap.isRecycled()) {
            try { staticBitmap.recycle(); } catch (Throwable ignored) {}
        }
        staticBitmap = null;
        isAnimated = false;
    }

    @Override
    protected void onEngineSurfaceDestroyed(SurfaceHolder holder) {
        releaseAll();
        loadAttempted = false;
        hintDrawn = false;
        staticDrawn = false;
    }

    /**
     * 引擎彻底销毁：连 MediaPlayer / GL 一起收干净。
     * 旧版只靠系统先发 surfaceDestroyed，某些 ROM 直接 onDestroy 不发回调，
     * 资源就漏到进程结束。
     */
    @Override
    protected void onEngineDestroyed() {
        releaseAll();
    }
}