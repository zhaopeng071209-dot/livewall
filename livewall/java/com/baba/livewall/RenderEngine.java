package com.baba.livewall;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.SurfaceHolder;

/**
 * 渲染驱动（普通类，不继承任何系统类）。
 *
 * 设计原因：android.service.wallpaper.WallpaperService.Engine 的构造器
 * 是包内可见的，应用不能从它派生抽象基类，也不能在外部 new 它。
 * 因此正确结构是：
 *
 *   WallpaperService
 *     └─ 内部类 Engine extends WallpaperService.Engine   ← 只能在服务类里写
 *          └─ 持有 RenderEngine 引用，把生命周期事件转发给它
 *
 *   RenderEngine  ← 普通类，所有绘制/线程/资源逻辑在这里
 *
 * 好处：逻辑复用，Engine 只做几行转发，符合 Android 的限制。
 */
public class RenderEngine {

    protected Context appContext;

    private HandlerThread renderThread;
    protected Handler renderHandler;

    protected volatile boolean surfaceReady = false;
    protected volatile boolean visible = false;
    protected volatile boolean destroyed = false;

    protected volatile int width = 0;
    protected volatile int height = 0;

    private boolean sizeInit = false;
    private long lastFrameNs = 0;
    private boolean frameScheduled = false;
    /** 排帧期间又来了"立刻画"的请求，画完当前帧要马上补一帧 */
    private boolean pendingImmediate = false;
    /** 当前排的是"延迟兜底帧"（可以被打断立即执行） */
    private boolean delayedPending = false;
    private final Object frameLock = new Object();
    private int frameErrors = 0;

    public void bind(Context ctx) {
        this.appContext = ctx.getApplicationContext();
    }

    /**
     * 这个引擎实例是"锁屏那一份"吗？
     *
     * ★ Android 14 起 WallpaperService.Engine#getWallpaperFlags() 会告诉实例自己属于哪个槽：
     *   FLAG_SYSTEM(1) = 桌面，FLAG_LOCK(2) = 锁屏，3 = 系统把它们当成同一份共用。
     *   设成「锁屏和桌面」时系统会各自绑定实例，于是两个实例能分别读各自的设置 ——
     *   这就是"桌面转、锁屏不转"能真正分开的依据。
     */
    private volatile boolean lockSlot = false;

    public void setLockSlot(boolean v) {
        lockSlot = v;
    }

    protected boolean isLockSlot() {
        return lockSlot;
    }

    /** 子类告诉基类自己属于哪类素材，锁屏判定要用 */
    protected String slotType() {
        return MediaLibrary.TYPE_VIDEO;
    }

    private KeyguardManager keyguard;

    /**
     * 这一刻该不该用「锁屏那份」素材。
     *
     * ★ 这台 ColorOS 只允许一份动态壁纸，系统把桌面和锁屏绑成同一个实例，
     *   getWallpaperFlags() 恒为 3，两个槽的设置只能落在同一份画面上。
     *   所以改成由引擎自己看锁屏状态：锁屏点亮时切到锁屏那份素材、用锁屏那套旋转，
     *   解锁再切回来 —— 这样桌面和锁屏终于是两张不同的图，互相顶不掉了。
     */
    protected boolean lockContent() {
        // 锁屏槽没配素材时不算锁屏：这时锁屏看到的其实是桌面那份，
        // 界面上改的锁屏预设先存着，等锁屏真有了素材才生效
        try {
            if (MediaLibrary.activeName(appContext, MediaLibrary.TYPE_VIDEO, true) == null
                    && MediaLibrary.activeName(appContext, MediaLibrary.TYPE_GIF, true) == null) {
                return false;
            }
        } catch (Throwable ignored) {}

        if (lockSlot) return true;
        try {
            if (keyguard == null) {
                keyguard = (KeyguardManager) appContext.getSystemService(Context.KEYGUARD_SERVICE);
            }
            if (keyguard == null || !keyguard.isKeyguardLocked()) return false;
            // 只要锁屏那份配了素材，锁屏就按锁屏设置渲染；
            // 素材相同也无所谓 —— 旋转/填满仍要各用各的
            return MediaLibrary.activeName(appContext, MediaLibrary.TYPE_VIDEO, true) != null
                    || MediaLibrary.activeName(appContext, MediaLibrary.TYPE_GIF, true) != null;
        } catch (Throwable t) {
            return lockSlot;
        }
    }

    /** 桌面用原键，锁屏用 _lock 后缀的键 —— 两套设置互不干扰 */
    /** 当前渲染的是不是锁屏那份（引擎切素材时刷新，避免每帧读文件） */
    protected boolean renderLock = false;

    protected String keyFor(String base) {
        return renderLock ? base + "_lock" : base;
    }

    /* ===================== 子类实现点 ===================== */

    protected void onEngineSurfaceCreated(SurfaceHolder holder, int w, int h) {}

    protected void onEngineSurfaceChanged(SurfaceHolder holder, int w, int h) {}

    protected void onEngineSurfaceDestroyed(SurfaceHolder holder) {}

    protected void onEngineVisibilityChanged(boolean isVisible) {}

    /** 画一帧。在渲染线程调用，dtMs = 距上一帧毫秒数 */
    protected void drawFrame(SurfaceHolder holder, int w, int h, long dtMs) {}

    /* ===================== 线程切换工具 ===================== */

    /**
     * 把一段"要碰 MediaPlayer / EGL"的活丢到渲染线程上跑。
     *
     * ★ 这是本版最重要的一处修正：
     *   SurfaceHolder.Callback 和 onVisibilityChanged 都是**系统主线程**回调的，
     *   而 player / GL 全是渲染线程建、渲染线程用。以前两边的操作直接撞在一起：
     *   主线程 `player.start()/pause()/release()` 会阻塞主线程几十毫秒，
     *   更糟的是和渲染线程的 maybeSwitch 同时改播放器状态，画面会突然停一拍。
     *   现在统一串到渲染线程，谁也别抢。
     */
    private void postRender(Runnable r) {
        Handler rh = renderHandler;
        if (rh != null) {
            rh.post(r);
        } else {
            try { r.run(); } catch (Throwable ignored) { }
        }
    }

    /* ===================== 生命周期（由 Engine 转发） ===================== */

    public void handleCreate(final SurfaceHolder holder) {
        renderThread = new HandlerThread("LiveWall-Render");
        renderThread.start();
        renderHandler = new Handler(renderThread.getLooper());
        /*
         * ★ 渲染线程提到 DISPLAY 优先级（v3.8）。
         *   壁纸线程默认是普通优先级，桌面滑动/其他应用抢 CPU 时它第一个被压，
         *   解码器已经出帧但我们来不及提交 —— 表现就是"时不时掉一下帧"。
         *   提到显示优先级只影响调度顺序，不额外耗电（该睡还是睡）。
         */
        renderHandler.post(() -> {
            try {
                android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_DISPLAY);
            } catch (Throwable ignored) {
            }
        });

        this.currentHolder = holder;

        holder.addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder h) {
                // 量"系统把 surface 还回来"到底花了多久：亮屏黑屏的第一段就在这
                android.util.Log.w("LiveWall", "[surface] created");
                surfaceReady = true;
                scheduleFrame();
            }

            @Override
            public void surfaceChanged(final SurfaceHolder h, int format, final int w, final int hgt) {
                width = w;
                height = hgt;
                // 建 GL / 起播都要碰渲染线程的资源，必须挪过去（见 postRender 注释）
                postRender(() -> {
                    if (!sizeInit) {
                        sizeInit = true;
                        onEngineSurfaceCreated(h, w, hgt);
                    } else {
                        onEngineSurfaceChanged(h, w, hgt);
                    }
                    scheduleFrame();
                });
            }

            @Override
            public void surfaceDestroyed(final SurfaceHolder h) {
                android.util.Log.w("LiveWall", "[surface] destroyed");
                surfaceReady = false;
                // release 播放器/EGL 只能在渲染线程，主线程直接放会崩
                postRender(() -> {
                    try {
                        onEngineSurfaceDestroyed(h);
                    } catch (Throwable ignored) {
                    }
                });
            }
        });

        /*
         * ★ 关键修复：addCallback 只对"之后"的事件生效，不会重放已经发生的。
         *
         * 壁纸服务绑定时，Surface 常常在 handleCreate 之前就已经创建好并完成尺寸分配，
         * 于是 surfaceCreated / surfaceChanged 永远不会再触发，
         * 导致引擎永远停在"正在加载"，player 始终为 null。
         *
         * 解决：注册 callback 之后，主动检查一次当前 Surface 状态，
         * 若可用就手动补一次初始化，保证两条路径都能走到。
         */
        final android.view.Surface s = holder.getSurface();
        if (s != null && s.isValid()) {
            surfaceReady = true;
            final int w = holder.getSurfaceFrame().width();
            final int h = holder.getSurfaceFrame().height();
            if (w > 0 && h > 0) {
                width = w;
                height = h;
                postRender(() -> {
                    if (!sizeInit) {
                        sizeInit = true;
                        onEngineSurfaceCreated(holder, w, h);
                    } else {
                        onEngineSurfaceChanged(holder, w, h);
                    }
                    scheduleFrame();
                });
                return;
            }
            scheduleFrame();
        }
    }

    public void handleVisibility(final boolean isVisible) {
        visible = isVisible;
        // 播/停播放器是渲染线程的活，丢过去；帧循环本身不受影响
        postRender(() -> {
            onEngineVisibilityChanged(isVisible);
            /*
             * ★ 壁纸的"可见"和普通 App 不同：
             *
             * 壁纸在桌面/锁屏时是"可见"，被 App 盖住或息屏时"不可见"。
             * 但**不能因为不可见就停止帧循环** —— 一旦停了，
             * 系统再切回可见时（回调可能又来不了）就永远黑屏。
             *
             * 所以：无论可见与否都保持帧循环，只是不可见时降低频率省电。
             */
            lastFrameNs = 0;
            scheduleFrame();
        });
    }

    /**
     * 系统亮屏快速通道（不依赖 onVisibilityChanged）。
     *
     * 实测 ColorOS/MT6895：按下电源键亮屏后，壁纸引擎要 **9.6 秒**才收到
     * onVisibilityChanged(true)，这 9.6 秒里我们一帧都不画，用户看到的就是长黑屏。
     * 而 ACTION_SCREEN_ON 广播是同步到达的，这里立刻恢复解码器并强制画一帧。
     */
    public void screenOnNudge() {
        postRender(() -> {
            onScreenOn();
            lastFrameNs = 0;
            scheduleFrame();
        });
    }

    /** 屏幕点亮 hook：子类在这里恢复播放器（默认什么都不做） */
    protected void onScreenOn() {
    }

    /**
     * 素材指针刚被换掉（设置页写完指针后发的广播）。
     *
     * 丢到渲染线程执行：清掉节流、立刻排一帧，引擎这一帧就能读到新指针并重载，
     * 不用再等 2 秒轮询 —— 用户口径是"换了素材就立刻从头播"。
     */
    public void materialResetNudge() {
        postRender(() -> {
            onMaterialReset();
            lastFrameNs = 0;
            scheduleFrame();
        });
    }

    /** 素材变更 hook：子类把"下次检查不许再节流"置上（默认什么都不做） */
    protected void onMaterialReset() {
    }

    /** 判断代码里需要：屏幕是否处于可交互状态 */
    protected boolean screenInteractive() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    appContext.getSystemService(android.content.Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable t) {
            return false;
        }
    }

    public void handleDestroy() {
        destroyed = true;
        visible = false;
        surfaceReady = false;
        final HandlerThread t = renderThread;
        final Handler rh = renderHandler;
        renderThread = null;
        renderHandler = null;
        if (rh != null && t != null) {
            /*
             * ★ 释放必须在渲染线程做。
             *   MediaPlayer / EGL 上下文都是渲染线程创建的，在系统主线程直接 release
             *   会出现跨线程销毁 EGL 上下文、以及"player 在别的线程被 release"的怪问题。
             *   所以把 onEngineDestroyed() 丢回渲染线程执行，执行完再安全退出。
             */
            rh.post(() -> {
                try {
                    onEngineDestroyed();
                } catch (Throwable ignored) {
                }
                try {
                    t.quitSafely();
                } catch (Throwable ignored) {
                }
            });
        } else if (t != null) {
            try { t.quitSafely(); } catch (Throwable ignored) { }
        }
    }

    /** 子类在这里释放 MediaPlayer / GL 等资源（在渲染线程调用，恰好一次） */
    protected void onEngineDestroyed() {}

    /* ===================== 帧循环 ===================== */

    protected SurfaceHolder currentHolder;

    public void setSurfaceHolder(SurfaceHolder h) {
        this.currentHolder = h;
    }

    /** 子类拿当前 SurfaceHolder 用（起播/重试时要用） */
    public SurfaceHolder currentHolder() {
        return currentHolder;
    }

    /**
     * 帧间隔。
     *
     * 为什么必须限速：
     *   之前 scheduleFrame 是无间隔的 post 自循环，渲染线程 100% 占满 CPU，
     *   MediaPlayer.prepare() 抢不到 CPU 时间片，表现就是"加载特别慢"。
     *   视频播放本身由解码器驱动，不需要我们画帧，
     *   所以空闲态只要维持一个低频心跳（20fps）就够了。
     */
    private static final long FRAME_INTERVAL_MS = 50L;

    /**
     * 不可见时的心跳间隔。
     *
     * 旧版是 50ms（每秒唤醒 20 次），壁纸被 App 盖住或息屏一晚上，
     * 这个空转循环就是白耗电。改成 1Hz：既保住"回调丢了也能自愈"的作用，
     * 又把唤醒次数压到原来的 1/20。真正可见时会立刻 scheduleFrame 恢复。
     */
    private static final long IDLE_INTERVAL_MS = 1000L;

    /** 子类可覆盖：播放态需要更高帧率 */
    protected long frameIntervalMs() {
        return visible ? FRAME_INTERVAL_MS : IDLE_INTERVAL_MS;
    }

    private final Runnable frameTask = new Runnable() {
        @Override
        public void run() {
            synchronized (frameLock) {
                frameScheduled = false;
                delayedPending = false;
            }
            if (destroyed) return;


            /*
             * 帧循环以 Surface 本身是否有效作为绘制条件：
             * 壁纸绑定时 surfaceCreated 回调不一定重放，若依赖该回调置位，
             * 帧循环会在启动时直接退出而不绘制任何一帧。
             * surfaceReady 仅作为回调是否执行过的参考，不作为绘制前提。
             */
            SurfaceHolder h = currentHolder;
            boolean surfaceUsable = h != null
                    && h.getSurface() != null
                    && h.getSurface().isValid();

            if (!surfaceUsable) {
                // 还没 Surface：保持循环，每帧重试（不退出，否则再也起不来）
                scheduleNextFrame();
                return;
            }

            // 自愈：Surface 明明有效但标志还是 false，补上
            if (!surfaceReady) {
                surfaceReady = true;
            }
            // 尺寸也自愈
            if (width <= 0 || height <= 0) {
                int fw = h.getSurfaceFrame().width();
                int fh = h.getSurfaceFrame().height();
                if (fw > 0 && fh > 0) {
                    width = fw;
                    height = fh;
                }
            }

            long now = System.nanoTime();
            long dtMs = lastFrameNs == 0 ? FRAME_INTERVAL_MS : (now - lastFrameNs) / 1_000_000L;
            lastFrameNs = now;
            if (dtMs > 200) dtMs = 200;

            try {
                drawFrame(h, width, height, dtMs);
            } catch (Throwable t) {
                // 每 100 帧最多记一次，避免坏帧刷爆 logcat
                if ((frameErrors++ % 100) == 0) {
                    android.util.Log.w("LiveWall",
                            "drawFrame error #" + frameErrors + ": " + t, t);
                }
            }

            if (!destroyed) {
                boolean again;
                synchronized (frameLock) {
                    again = pendingImmediate;
                    pendingImmediate = false;
                }
                if (again) {
                    // 有新帧还没画：立刻补一帧，别等兜底间隔
                    schedule(true);
                } else {
                    scheduleNextFrame();
                }
            } else {
                lastFrameNs = 0;
            }
        }
    };

    /**
     * 排下一帧（限速，把 CPU 让给解码器）。
     *
     * immediate=true 时立刻排（用于"换了素材""可见性变了"这种要立刻响应的场景）；
     * 否则延迟一个 frameInterval，避免渲染线程 100% 占满。
     *
     * 排帧逻辑统一由本方法实现，包含去重与延迟控制。
     */
    private void schedule(boolean immediate) {
        Handler rh = renderHandler;
        if (rh == null || destroyed) return;
        synchronized (frameLock) {
            if (frameScheduled) {
                /*
                 * 已经在排帧：
                 *   - 排的是"延迟兜底帧"（delayedPending），而这次是解码器出新帧要立刻画：
                 *     直接撤掉那个延迟任务、抢到现在执行 —— 这样绘制节奏完全跟着原视频帧率走，
                 *     不会被任何固定间隔压成低帧率。
                 *   - 正在执行中：记下来，这一帧画完马上补一帧，一帧都不丢。
                 */
                if (immediate) {
                    if (delayedPending) {
                        rh.removeCallbacks(frameTask);
                        delayedPending = false;
                        rh.post(frameTask);
                    } else {
                        pendingImmediate = true;
                    }
                }
                return;
            }
            frameScheduled = true;
        }
        if (immediate) {
            delayedPending = false;
            rh.post(frameTask);
        } else {
            delayedPending = true;
            rh.postDelayed(frameTask, frameIntervalMs());
        }
    }

    /** 立刻画下一帧（素材切换、可见性变化时用） */
    protected void scheduleFrame() {
        schedule(true);
    }

    private void scheduleNextFrame() {
        schedule(false);
    }
}
