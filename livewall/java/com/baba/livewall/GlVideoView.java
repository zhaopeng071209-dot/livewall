package com.baba.livewall;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 视频壁纸的 GL 渲染层（双纹理版）。
 *
 * 为什么需要它：
 *   MediaPlayer 直接把视频塞给壁纸 Surface 时，画面会被硬拉伸成 Surface 的宽高，
 *   9:16 的素材放到 20:9 的手机上，人就被拉长变形（这就是"不适配"）。
 *   MediaPlayer 没有裁切能力，所以必须：
 *     MediaPlayer → SurfaceTexture（拿到原始帧）
 *                → OpenGL 全屏贴图，按屏幕比例居中裁切（等比放大，边缘裁掉）
 *
 * ★ 为什么有两套纹理（2026-11-20）：
 *   MediaPlayer.setLooping 每次回到开头都要重置解码器，
 *   屏幕上会露出几十毫秒的黑 —— 用户看到的就是"放着放着黑一下"。
 *   现在视频引擎用两个播放器轮流播（A 播到尾、B 从 0 接上），
 *   两套纹理各自记住自己那一帧，切换只是把 active 指过去，
 *   屏幕上一直在出帧，没有黑场。
 *
 * 线程要求：所有方法（init/draw/release）都必须在同一个线程调用，
 * 也就是 RenderEngine 的渲染线程；不要在 Activity 线程碰它。
 */
class GlVideoView {

    private static final int SLOTS = 2;

    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLConfig cfg;
    private EGLSurface win = EGL14.EGL_NO_SURFACE;

    private final SurfaceTexture[] tex = new SurfaceTexture[SLOTS];
    private final Surface[] input = new Surface[SLOTS];
    private final int[] texId = new int[SLOTS];
    private final long[] lastTs = {-1L, -1L};
    private int active = 0;

    private int prog = 0;
    private int aPos, aTex, uMat, uSampler;

    /*
     * 2D 纹理路径（2026-11-23）：同一块壁纸 Surface 既能放视频，也能放
     * GIF/静态图。Canvas 和 EGL 不能混用，所以图片也走 GL：
     * 把 Bitmap 作为普通 2D 纹理贴到和视频完全相同的构图四边形上。
     */
    private int prog2d = 0;
    private int aPos2, aTex2, uMat2, uSampler2;
    private int imageTex = 0;
    private int imageW = 0, imageH = 0;
    private boolean imageMode = false;
    private boolean imageUploaded = false;
    private boolean imageDirty = false;
    private final float[] uvImage = {0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f};

    private int surfW, surfH;
    private int vidW, vidH;
    private boolean ready = false;

    /** 每个槽有没有"已到达但还没取走"的新帧（由 onFrameAvailable 置位） */
    private final boolean[] framePending = new boolean[SLOTS];

    /** 顶点坐标复用数组：以前每帧 new float[8]，60fps 下纯给 GC 添活 */
    private final float[] verts = new float[8];
    /** 最近一次真正提交到屏幕的时间（看门狗据此判断"屏幕是不是冻住了"） */
    private long lastSwapMs = 0;

    private Runnable newFrameCb;

    /*
     * 构图参数（由 MediaTransform 算好之后塞进来）：
     *   angleDeg  顺时针角度，可以是任意浮点值（12.5° 也支持）
     *   scalePx   像素 / 素材像素，已经包含"盖满屏幕所需"和用户自己的倍数
     *   dx / dy   平移，单位是屏幕宽/高；允许超出 ±1，也就是可以把画面挪出屏幕
     */
    private float angleDeg = 0f;
    private float scalePx = 1f;
    private float dx = 0f;
    private float dy = 0f;

    private final float[] mtx = new float[16];
    private FloatBuffer posBuf;
    private FloatBuffer texBuf;
    /** 整张纹理的 UV（左下、右下、左上、右上），与顶点顺序一一对应 */
    private static final float[] UV_FULL = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};

    private final String VS =
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "uniform mat4 uMat;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPosition;\n" +
            "  vTex = (uMat * vec4(aTexCoord.xy, 0.0, 1.0)).xy;\n" +
            "}\n";

    private final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";

    private final String FS2D =
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";

    boolean isReady() {
        return ready;
    }

    /** 指定槽位的输入 Surface（MediaPlayer 渲染到这里） */
    Surface inputSurface(int slot) {
        if (slot < 0 || slot >= SLOTS) slot = 0;
        return input[slot];
    }

    /** 默认第一路（单播放器场景，比如动图引擎里的视频） */
    Surface inputSurface() {
        return inputSurface(0);
    }

    /** 当前显示哪一路（切换即无缝换片） */
    void setActive(int slot) {
        if (slot >= 0 && slot < SLOTS && slot != active) {
            active = slot;
        }
    }

    int activeSlot() {
        return active;
    }

    /** 设置视频原始尺寸（决定裁切比例），两路一起设 */
    void setVideoSize(int w, int h) {
        this.vidW = w;
        this.vidH = h;
        for (int i = 0; i < SLOTS; i++) {
            if (tex[i] != null && w > 0 && h > 0) {
                tex[i].setDefaultBufferSize(w, h);
            }
        }
    }

    /** 切回视频外部纹理模式（换素材时调用）。 */
    void useExternal() {
        imageMode = false;
        imageUploaded = false;
        imageDirty = false;
    }

    /**
     * 上传一张 Bitmap 到普通 2D 纹理。必须在渲染线程调用。
     * 静态图只传一次；动图每帧传一次，尺寸不变时走 texSubImage2D。
     */
    boolean uploadBitmap(Bitmap bm) {
        if (!ready || bm == null || bm.isRecycled() || prog2d == 0) return false;
        try {
            if (!EGL14.eglMakeCurrent(dpy, win, win, ctx)) return false;
            int w = bm.getWidth(), h = bm.getHeight();
            if (w <= 0 || h <= 0) return false;
            if (imageTex == 0) {
                int[] ids = new int[1];
                GLES20.glGenTextures(1, ids, 0);
                imageTex = ids[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, imageTex);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            } else {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, imageTex);
            }
            if (!imageUploaded || w != imageW || h != imageH) {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bm, 0);
            } else {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bm);
            }
            imageW = w;
            imageH = h;
            vidW = w;
            vidH = h;
            imageMode = true;
            imageUploaded = true;
            imageDirty = true;
            return true;
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "GlVideoView.uploadBitmap fail: " + t);
            return false;
        }
    }

    /** 画一帧 2D 纹理；force=true 时即使没有新 bitmap 也重画（构图变化）。 */
    void drawImage(boolean force) {
        if (!ready || !imageMode || !imageUploaded || imageTex == 0 || prog2d == 0) return;
        if (!force && !imageDirty) return;
        try {
            if (!EGL14.eglMakeCurrent(dpy, win, win, ctx)) return;
            GLES20.glViewport(0, 0, surfW, surfH);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(prog2d);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, imageTex);
            GLES20.glUniform1i(uSampler2, 0);
            // 图片没有 SurfaceTexture 的变换矩阵，用单位矩阵
            android.opengl.Matrix.setIdentityM(mtx, 0);
            GLES20.glUniformMatrix4fv(uMat2, 1, false, mtx, 0);

            GLES20.glEnableVertexAttribArray(aPos2);
            GLES20.glVertexAttribPointer(aPos2, 2, GLES20.GL_FLOAT, false, 0,
                    refill(posBuf, vertices(verts)));
            GLES20.glEnableVertexAttribArray(aTex2);
            GLES20.glVertexAttribPointer(aTex2, 2, GLES20.GL_FLOAT, false, 0,
                    refill(texBuf, uvImage));

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPos2);
            GLES20.glDisableVertexAttribArray(aTex2);
            EGL14.eglSwapBuffers(dpy, win);
            lastSwapMs = System.currentTimeMillis();
            imageDirty = false;
            statSwap();
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "GlVideoView.drawImage fail: " + t);
        }
    }

    /**
     * 绑定到壁纸 Surface 并建好 EGL。
     * 屏幕尺寸变化（横竖屏 / 分屏）时用新的 w,h 重新调用即可。
     */
    boolean init(Surface surface, int w, int h) {
        if (surface == null || !surface.isValid() || w <= 0 || h <= 0) return false;
        if (ready && w == surfW && h == surfH) return true;

        release();

        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) {
                dpy = EGL14.EGL_NO_DISPLAY;
                android.util.Log.w("LiveWall", "[gl] eglInitialize fail err=" + EGL14.eglGetError());
                return false;
            }

            int[] cfgAttr = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, num, 0) || num[0] <= 0) {
                android.util.Log.w("LiveWall", "[gl] eglChooseConfig fail err=" + EGL14.eglGetError());
                release();
                return false;
            }
            cfg = cfgs[0];

            int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT) {
                android.util.Log.w("LiveWall", "[gl] eglCreateContext fail err=" + EGL14.eglGetError());
                release();
                return false;
            }

            int[] winAttr = {EGL14.EGL_NONE};
            win = EGL14.eglCreateWindowSurface(dpy, cfg, surface, winAttr, 0);
            if (win == EGL14.EGL_NO_SURFACE) {
                android.util.Log.w("LiveWall", "[gl] eglCreateWindowSurface fail err="
                        + EGL14.eglGetError() + " valid=" + surface.isValid());
                release();
                return false;
            }
            if (!EGL14.eglMakeCurrent(dpy, win, win, ctx)) {
                android.util.Log.w("LiveWall", "[gl] eglMakeCurrent fail err=" + EGL14.eglGetError());
                release();
                return false;
            }

            prog = build();
            if (prog == 0) {
                android.util.Log.w("LiveWall", "[gl] build fail err=" + GLES20.glGetError());
                release();
                return false;
            }
            prog2d = build2d();
            if (prog2d == 0) {
                android.util.Log.w("LiveWall", "[gl] build2d fail err=" + GLES20.glGetError());
                release();
                return false;
            }
            aPos = GLES20.glGetAttribLocation(prog, "aPosition");
            aTex = GLES20.glGetAttribLocation(prog, "aTexCoord");
            uMat = GLES20.glGetUniformLocation(prog, "uMat");
            uSampler = GLES20.glGetUniformLocation(prog, "sTex");
            aPos2 = GLES20.glGetAttribLocation(prog2d, "aPosition");
            aTex2 = GLES20.glGetAttribLocation(prog2d, "aTexCoord");
            uMat2 = GLES20.glGetUniformLocation(prog2d, "uMat");
            uSampler2 = GLES20.glGetUniformLocation(prog2d, "sTex");

            posBuf = buf(new float[]{
                    -1f, -1f,
                    1f, -1f,
                    -1f, 1f,
                    1f, 1f
            });

            int[] ids = new int[SLOTS];
            GLES20.glGenTextures(SLOTS, ids, 0);
            for (int i = 0; i < SLOTS; i++) {
                texId[i] = ids[i];
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[i]);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

                tex[i] = new SurfaceTexture(ids[i]);
                if (vidW > 0 && vidH > 0) tex[i].setDefaultBufferSize(vidW, vidH);
                final int slot = i;
                tex[i].setOnFrameAvailableListener(st -> {
                    /*
                     * ★ 关键：只在这里置位，真正 updateTexImage 放到绘制线程做一次。
                     *   以前是每帧无条件 updateTexImage，队列空的时候白跑一次，
                     *   队列满的时候又把解码器顶住 —— 两边都不讨好。
                     */
                    framePending[slot] = true;
                    Runnable cb = newFrameCb;
                    if (cb != null) cb.run();
                });
                input[i] = new Surface(tex[i]);
            }
            active = 0;
            lastTs[0] = -1L;
            lastTs[1] = -1L;

            surfW = w;
            surfH = h;
            ready = true;
            return true;
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "GlVideoView.init fail: " + t, t);
            release();
            return false;
        }
    }

    /** 有新解码帧时回调（用于把绘制从定时轮询改成事件驱动） */
    void setOnNewFrame(Runnable cb) {
        newFrameCb = cb;
    }

    /** 每帧调用：取新帧 + 贴满屏 */
    void draw() {
        draw(false);
    }

    /**
     * @param force true = 构图变了/刚起播/刚换槽，必须重画一次（哪怕没有新帧）
     */
    void draw(boolean force) {
        if (!ready) return;
        SurfaceTexture t = tex[active];
        if (t == null) return;
        try {
            boolean hasNew = framePending[active];
            if (!force && !hasNew) return;

            if (!EGL14.eglMakeCurrent(dpy, win, win, ctx)) return;
            if (hasNew) {
                t.updateTexImage();
                framePending[active] = false;
            }

            // 没有新帧又没有强制重画 → 屏幕内容原样保留，省掉一次 GPU 全屏绘制
            long ts = t.getTimestamp();
            if (!force && ts == lastTs[active]) return;
            lastTs[active] = ts;

            t.getTransformMatrix(mtx);

            GLES20.glViewport(0, 0, surfW, surfH);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(prog);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId[active]);
            GLES20.glUniform1i(uSampler, 0);
            GLES20.glUniformMatrix4fv(uMat, 1, false, mtx, 0);

            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0,
                    refill(posBuf, vertices(verts)));

            GLES20.glEnableVertexAttribArray(aTex);
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0,
                    refill(texBuf, UV_FULL));

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPos);
            GLES20.glDisableVertexAttribArray(aTex);
            EGL14.eglSwapBuffers(dpy, win);
            lastSwapMs = System.currentTimeMillis();
            statSwap();
        } catch (Throwable t2) {
            android.util.Log.w("LiveWall", "GlVideoView.draw fail: " + t2);
        }
    }

    /**
     * 画面在屏幕上的四边形（NDC 坐标，顺序：左下、右下、左上、右上）。
     * out 由调用方复用，避免每帧分配。
     */
    private final float[] pxTmp = new float[4];
    private final float[] pyTmp = new float[4];

    private float[] vertices(float[] out) {
        if (surfW <= 0 || surfH <= 0) {
            out[0] = -1f; out[1] = -1f;
            out[2] = 1f; out[3] = -1f;
            out[4] = -1f; out[5] = 1f;
            out[6] = 1f; out[7] = 1f;
            return out;
        }
        float mw = (vidW > 0) ? vidW : surfW;
        float mh = (vidH > 0) ? vidH : surfH;
        float s = (scalePx > 0f) ? scalePx : 1f;

        float hw = mw * s / 2f;
        float hh = mh * s / 2f;
        float cx = surfW / 2f + dx * surfW;
        float cy = surfH / 2f + dy * surfH;

        double rad = Math.toRadians(angleDeg);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);

        // 复用数组：这两行以前每帧各 new 一个 float[4]，60fps 下纯给 GC 添活
        float[] px = pxTmp;
        float[] py = pyTmp;
        px[0] = -hw; px[1] = hw; px[2] = -hw; px[3] = hw;
        py[0] = hh; py[1] = hh; py[2] = -hh; py[3] = -hh;

        for (int i = 0; i < 4; i++) {
            float rx = px[i] * cos - py[i] * sin;
            float ry = px[i] * sin + py[i] * cos;
            out[i * 2] = 2f * (cx + rx) / surfW - 1f;
            out[i * 2 + 1] = 1f - 2f * (cy + ry) / surfH;
        }
        return out;
    }

    void setTransform(float angleDeg, float scalePx, float dx, float dy) {
        this.angleDeg = angleDeg;
        this.scalePx = (scalePx > 0f) ? scalePx : 1f;
        this.dx = dx;
        this.dy = dy;
    }

    int videoWidth() {
        return vidW;
    }

    int videoHeight() {
        return vidH;
    }

    int surfaceWidth() {
        return surfW;
    }

    /** 距离上一次真正提交到屏幕过去了多久（0 = 还没画过） */
    long frameAgeMs() {
        return lastSwapMs == 0 ? 0 : System.currentTimeMillis() - lastSwapMs;
    }

    /* ---- 实际帧率统计（每 5 秒一行 logcat，用来验证"跟原视频帧率"和有没有长停顿） ---- */
    private long statStartMs = 0;
    private long statLastSwap = 0;
    private long statMaxGap = 0;
    private int statFrames = 0;

    private void statSwap() {
        long now = lastSwapMs;
        statFrames++;
        if (statLastSwap != 0) {
            long g = now - statLastSwap;
            if (g > statMaxGap) statMaxGap = g;
            /*
             * 单次超过 300ms 就地打一条，并带上"离上一次交接/准备下一路/重建多久"。
             * 这样卡顿一发生就知道该查哪一步，不用等 5 秒汇总再靠猜。
             */
            if (g > 300) {
                android.util.Log.i("LiveWall", "[gap] " + g + "ms"
                        + " handoffAgo=" + ago(now, CodecVideoPlayer.lastHandoffMs())
                        + " armAgo=" + ago(now, CodecVideoPlayer.lastArmMs())
                        + " rebuildAgo=" + ago(now, CodecVideoPlayer.lastRebuildMs()));
            }
        }
        statLastSwap = now;
        if (statStartMs == 0) {
            statStartMs = now;
            return;
        }
        long span = now - statStartMs;
        if (span >= 5000) {
            double fps = statFrames * 1000.0 / span;
            android.util.Log.i("LiveWall", String.format(java.util.Locale.US,
                    "[fps] %.1f fps  maxGap=%dms", fps, statMaxGap));
            statStartMs = now;
            statFrames = 0;
            statMaxGap = 0;
        }
    }

    /** 距今多久；0 表示"从没发生过" */
    private static String ago(long now, long then) {
        if (then <= 0) return "-";
        return (now - then) + "";
    }

    /** 重建播放器之后重新计时，避免同一次卡顿被反复判定 */
    void resetFrameAge() {
        lastSwapMs = System.currentTimeMillis();
    }

    int surfaceHeight() {
        return surfH;
    }

    void release() {
        if (dpy != null && dpy != EGL14.EGL_NO_DISPLAY
                && win != null && win != EGL14.EGL_NO_SURFACE
                && ctx != null && ctx != EGL14.EGL_NO_CONTEXT) {
            try {
                EGL14.eglMakeCurrent(dpy, win, win, ctx);
            } catch (Throwable ignored) { }
        }

        if (prog != 0) {
            try { GLES20.glDeleteProgram(prog); } catch (Throwable ignored) { }
        }
        prog = 0;
        if (prog2d != 0) {
            try { GLES20.glDeleteProgram(prog2d); } catch (Throwable ignored) { }
        }
        prog2d = 0;
        if (imageTex != 0) {
            try { GLES20.glDeleteTextures(1, new int[]{imageTex}, 0); } catch (Throwable ignored) { }
        }
        imageTex = 0;
        imageMode = false;
        imageUploaded = false;
        imageDirty = false;
        imageW = 0;
        imageH = 0;
        for (int i = 0; i < SLOTS; i++) {
            if (texId[i] != 0) {
                try { GLES20.glDeleteTextures(1, new int[]{texId[i]}, 0); } catch (Throwable ignored) { }
            }
            texId[i] = 0;
        }

        if (dpy != null && dpy != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
            } catch (Throwable ignored) { }
            if (win != null && win != EGL14.EGL_NO_SURFACE) {
                try { EGL14.eglDestroySurface(dpy, win); } catch (Throwable ignored) { }
            }
            if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) {
                try { EGL14.eglDestroyContext(dpy, ctx); } catch (Throwable ignored) { }
            }
            try { EGL14.eglTerminate(dpy); } catch (Throwable ignored) { }
        }

        for (int i = 0; i < SLOTS; i++) {
            try { if (input[i] != null) input[i].release(); } catch (Throwable ignored) { }
            input[i] = null;
            try { if (tex[i] != null) tex[i].release(); } catch (Throwable ignored) { }
            tex[i] = null;
        }

        win = EGL14.EGL_NO_SURFACE;
        ctx = EGL14.EGL_NO_CONTEXT;
        dpy = EGL14.EGL_NO_DISPLAY;
        posBuf = null;
        texBuf = null;
        ready = false;
        surfW = 0;
        surfH = 0;
        active = 0;
    }

    /* ===================== 工具 ===================== */

    private static FloatBuffer buf(float[] data) {
        ByteBuffer bb = ByteBuffer.allocateDirect(data.length * 4);
        bb.order(ByteOrder.nativeOrder());
        FloatBuffer fb = bb.asFloatBuffer();
        fb.put(data);
        fb.position(0);
        return fb;
    }

    private static FloatBuffer refill(FloatBuffer fb, float[] data) {
        if (fb == null || fb.capacity() < data.length) return buf(data);
        fb.clear();
        fb.put(data);
        fb.position(0);
        return fb;
    }

    private int build() {
        int v = compile(GLES20.GL_VERTEX_SHADER, VS);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, FS);
        if (v == 0 || f == 0) return 0;
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] st = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0);
        if (st[0] != GLES20.GL_TRUE) {
            android.util.Log.w("LiveWall", "link fail: " + GLES20.glGetProgramInfoLog(p));
            GLES20.glDeleteProgram(p);
            return 0;
        }
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }

    /** 2D 纹理程序：顶点着色器复用 VS，只换采样器类型 */
    private int build2d() {
        int v = compile(GLES20.GL_VERTEX_SHADER, VS);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, FS2D);
        if (v == 0 || f == 0) return 0;
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] st = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0);
        if (st[0] != GLES20.GL_TRUE) {
            android.util.Log.w("LiveWall", "link2d fail: " + GLES20.glGetProgramInfoLog(p));
            GLES20.glDeleteProgram(p);
            return 0;
        }
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }

    private int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            android.util.Log.w("LiveWall", "shader fail: " + GLES20.glGetShaderInfoLog(s));
            GLES20.glDeleteShader(s);
            return 0;
        }
        return s;
    }
}
