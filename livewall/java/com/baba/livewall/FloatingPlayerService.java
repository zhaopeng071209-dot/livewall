package com.baba.livewall;

import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 悬浮播放球（主进程 overlay，不是 Activity）。
 *
 * 为什么必须是 overlay：AudioHostService 用 AppUiState 判断"用户是否在设置页"，
 * 如果面板做成 Activity，一打开就会被当成"打开应用"，桌面音频立刻暂停 ——
 * 而用户要的恰恰是"看着进度条还能继续听"。
 *
 * 视频在 :wallpaper 进程、音频在 AudioHostService，两者都通过 PlaybackState 的
 * 小 JSON + 同应用广播交换进度和命令。
 */
public class FloatingPlayerService extends Service {

    private static final String TAG = "LiveWall";
    private static final int NOTIF_ID = 1002;
    private static final String CHANNEL = "floating_ball";
    private static final String KEY_X = "floating_ball_x";
    private static final String KEY_Y = "floating_ball_y";
    private static final String KEY_DOCK_SIDE = "floating_ball_dock_side";
    private static final String KEY_DOCK_Y = "floating_ball_dock_y";

    private WindowManager wm;
    private ImageView ball;
    private Drawable appIcon;
    /** 贴边细条状态：0=正常球，1=已收成边缘细条 */
    private boolean ballDocked = false;
    private int dockSide = 1;   // 0=左边缘，1=右边缘
    private boolean dockScheduled = false;
    private LinearLayout panel;
    /** 视频区整段容器：播放器模式下整段 GONE，避免残留视频进度/播放/重播控件 */
    private LinearLayout videoBlock;
    private WindowManager.LayoutParams ballLp;
    private WindowManager.LayoutParams panelLp;

    private TextView videoTitle, videoName, videoTime, videoPlay, videoLoop;
    private SeekBar videoSeek;
    private TextView audioTitle, audioSub, audioName, audioTime, audioPlay,
            audioPrev, audioNext, audioLoop;
    private SeekBar audioSeek;

    private boolean videoDragging, audioDragging;
    private long lastVideoDur, lastAudioDur;
    private boolean panelVisible;
    /** 上一次刷新时面板所处的模式（true=音乐播放器）；null=还没定过，用于检测切换瞬间做清理 */
    private Boolean lastPanelPlayer = null;
    /** 监听播放器启用/退出广播：收到后重建面板标题与按钮文案 */
    private BroadcastReceiver modeRx;
    /** 屏幕/锁屏/壁纸可见性/设置页前后台广播：BGM 层球显隐的立即刷新通路 */
    private BroadcastReceiver systemRx;

    private static final String ACTION_APP_FG = "com.baba.livewall.action.APP_FOREGROUND";
    private static final String ACTION_APP_BG = "com.baba.livewall.action.APP_BACKGROUND";
    private static final String ACTION_DESK_VIS = "com.baba.livewall.action.DESK_VISIBLE";
    private static final String EXTRA_VISIBLE = "visible";

    /* ---- 音频进度条：本地拖动目标 + seek 保护期，避免回调把用户位置往回拉 ---- */
    /** 用户刚拖到/seek 到的本地目标毫秒；-1 = 没有未落地的本地目标 */
    private long audioSeekTarget = -1;
    /** 保护期截止时间戳：这段时间内回调位置与目标差距很大时不覆盖进度条 */
    private long audioSeekGuardUntil = 0;
    /** 拖动中的防抖发送：连续 onProgressChanged 只在停顿后发一次 */
    private final Runnable audioSeekDebounce = new Runnable() {
        @Override
        public void run() {
            if (audioSeek == null) return;
            sendAudio(PlaybackState.CMD_SEEK, audioSeek.getProgress(), audioLock());
        }
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 面板收起后，球 2 秒没被碰就贴边收成细条 */
    private static final long BALL_DOCK_IDLE_MS = 2000L;
    private final Runnable dockBallRunnable = new Runnable() {
        @Override
        public void run() {
            dockScheduled = false;
            dockBall();
        }
    };
    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            // 球显隐与面板无关，每轮都按模式/场景判一次；面板收起时不刷面板内容
            applyBallVisibility();
            if (panelVisible) updatePanel();
            handler.postDelayed(this, 220);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        createChannel();
        // 必须先 startForeground：用 startForegroundService 拉起的服务若直接 stopSelf，
        // 系统会判"没有在 5 秒内前台化"并抛 RemoteServiceException。
        goForeground();
        if (!Settings.canDrawOverlays(this)) {
            android.util.Log.w(TAG, "[ball] no overlay permission, stop");
            stopSelf();
            return;
        }
        buildBall();
        buildPanel();
        registerModeReceiver();
        registerSystemReceiver();
        handler.post(updater);
        scheduleDockBall();
        android.util.Log.i(TAG, "[ball] service created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(updater);
        handler.removeCallbacks(audioSeekDebounce);
        handler.removeCallbacks(dockBallRunnable);
        if (modeRx != null) {
            try { unregisterReceiver(modeRx); } catch (Throwable ignored) { }
            modeRx = null;
        }
        if (systemRx != null) {
            try { unregisterReceiver(systemRx); } catch (Throwable ignored) { }
            systemRx = null;
        }
        try { if (panel != null) wm.removeView(panel); } catch (Throwable ignored) { }
        try { if (ball != null) wm.removeView(ball); } catch (Throwable ignored) { }
        panel = null;
        ball = null;
        super.onDestroy();
    }

    /* ===================== 模式切换监听 ===================== */

    private void registerModeReceiver() {
        modeRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!AudioMode.ACTION_MODE_CHANGED.equals(intent.getAction())) return;
                // 开关切换：清掉上一路的本地 seek 目标/保护期，立刻按新模式重判球显隐并刷新面板
                audioSeekTarget = -1;
                audioSeekGuardUntil = 0;
                applyBallVisibility();
                updatePanel();
            }
        };
        IntentFilter f = new IntentFilter(AudioMode.ACTION_MODE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(modeRx, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(modeRx, f);
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] mode rx fail " + t);
        }
    }

    /* ===================== 球显隐（按模式分离） ===================== */

    private void registerSystemReceiver() {
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        f.addAction(ACTION_DESK_VIS);
        f.addAction(ACTION_APP_FG);
        f.addAction(ACTION_APP_BG);
        systemRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // 屏幕/锁屏/壁纸可见性/设置页前后台任一变化：立刻重判球显隐，不等 220ms 轮询
                applyBallVisibility();
                if (panelVisible) updatePanel();
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(systemRx, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(systemRx, f);
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] system rx fail " + t);
        }
    }

    /**
     * 悬浮球显隐判据：
     *   播放器层（player_enabled=true）：任何场景都可见，音乐继续播；只受手动关闭/无 overlay 权限约束。
     *   BGM 层（false）：只在桌面壁纸可见 + 亮屏 + 未锁屏 + 设置页未打开时显示；其余场景隐藏并收起面板。
     * deskVisible 以宿主写进音频 JSON 的只读字段为准；屏幕/锁屏/设置页在本服务本地实时查询。
     */
    private void applyBallVisibility() {
        if (ball == null) return;
        boolean enabled = AudioMode.isPlayerEnabled(this);
        boolean show;
        if (enabled) {
            // 音乐播放器层交给通知栏/锁屏媒体控制；悬浮球只服务壁纸层，播放器模式下隐藏
            show = false;
        } else {
            JSONObject a = PlaybackState.readAudio(this);
            // JSON 缺字段时默认可见：桌面不是本应用壁纸时壁纸进程不上报，退化为"只在打开本应用时隐藏"
            boolean deskVisible = a == null || a.optBoolean("deskVisible", true);
            boolean screenOn = screenInteractive();
            boolean locked = audioLock();
            boolean settingsOpen = AppUiState.isSettingsVisible();
            show = deskVisible && screenOn && !locked && !settingsOpen;
        }
        int vis = show ? View.VISIBLE : View.GONE;
        if (ball.getVisibility() != vis) {
            ball.setVisibility(vis);
            try { wm.updateViewLayout(ball, ballLp); } catch (Throwable ignored) { }
        }
        if (show) {
            if (!ballDocked) scheduleDockBall();
        } else {
            cancelDockBall();
        }
        // BGM 被隐藏时面板一并收起，避免回桌面时面板突然弹着；播放器层不主动收面板
        if (!show) hidePanel();
    }

    private boolean screenInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    /* ===================== 对外开关 ===================== */

    static boolean isEnabled(Context c) {
        return MediaLibrary.readSettingInt(c, "floating_ball_enabled", 0) != 0;
    }

    static void setEnabled(Context c, boolean on) {
        MediaLibrary.writeSettingInt(c, "floating_ball_enabled", on ? 1 : 0);
    }

    static void start(Context c) {
        if (!Settings.canDrawOverlays(c)) return;
        try {
            Intent i = new Intent(c, FloatingPlayerService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] start fail " + t);
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, FloatingPlayerService.class));
        } catch (Throwable ignored) {
        }
    }

    /* ===================== 小球 ===================== */

    private void buildBall() {
        int size = dp(58);
        ball = new ImageView(this);
        // 图标运行期从包管理器读：以后换启动图标，这里不用改代码。
        // getApplicationIcon 个别 ROM 拿不到时再退回 ApplicationInfo.loadIcon。
        appIcon = null;
        try {
            PackageManager pm = getPackageManager();
            appIcon = pm.getApplicationIcon(getPackageName());
            if (appIcon == null) appIcon = getApplicationInfo().loadIcon(pm);
        } catch (Throwable ignored) {
        }
        if (appIcon != null) ball.setImageDrawable(appIcon);
        else ball.setImageResource(android.R.drawable.ic_media_play);
        ball.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(12);
        ball.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xE60C1828);
        bg.setStroke(dp(2), 0x887FD3F7);
        ball.setBackground(bg);
        ball.setElevation(dp(8));

        ballLp = new WindowManager.LayoutParams(
                size, size,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        ballLp.gravity = Gravity.TOP | Gravity.START;
        ballLp.x = clamp(MediaLibrary.readSettingInt(this, KEY_X,
                screenW() - size - dp(8)), 0, screenW() - size);
        ballLp.y = clamp(MediaLibrary.readSettingInt(this, KEY_Y, screenH() / 2),
                0, screenH() - size);

        ball.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int downX, downY;
            long downAt;
            boolean moved, pulledOut;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        cancelDockBall();
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        downX = ballLp.x;
                        downY = ballLp.y;
                        downAt = System.currentTimeMillis();
                        moved = false;
                        pulledOut = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = (int) (e.getRawX() - downRawX);
                        int dy = (int) (e.getRawY() - downRawY);

                        if (ballDocked) {
                            /*
                             * 贴边细条：上下拖只沿边缘滑动；向屏幕内侧拉过阈值，
                             * 立刻恢复成完整小球并跟手继续拖。
                             */
                            int inward = dockSide == 1 ? -dx : dx;
                            if (inward > dp(18)) {
                                undockBall();
                                pulledOut = true;
                                moved = true;
                                int w = dp(58);
                                ballLp.x = clamp((int) e.getRawX() - w / 2, 0, screenW() - w);
                                ballLp.y = clamp((int) e.getRawY() - w / 2, 0, screenH() - w);
                                try { wm.updateViewLayout(ball, ballLp); } catch (Throwable ignored) { }
                                return true;
                            }
                            if (Math.abs(dy) > dp(2)) {
                                moved = true;
                                ballLp.y = clamp(downY + dy, dp(4),
                                        screenH() - ballLp.height - dp(4));
                                try { wm.updateViewLayout(ball, ballLp); } catch (Throwable ignored) { }
                            }
                            return true;
                        }

                        if (Math.abs(dx) > dp(4) || Math.abs(dy) > dp(4)) moved = true;
                        if (!moved) return true;
                        int sizePx = ball.getWidth() > 0 ? ball.getWidth() : dp(58);
                        ballLp.x = clamp(downX + dx, -dp(4), screenW() - sizePx + dp(4));
                        ballLp.y = clamp(downY + dy, -dp(4), screenH() - sizePx + dp(4));
                        try { wm.updateViewLayout(ball, ballLp); } catch (Throwable ignored) { }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (ballDocked) {
                            if (pulledOut) {
                                saveBallPos();
                                scheduleDockBall();
                            } else if (!moved && System.currentTimeMillis() - downAt < 400) {
                                // 轻点细条 = 把球拉出来；再点一次才开面板
                                undockBall();
                                scheduleDockBall();
                            } else {
                                saveDockPos();
                            }
                            return true;
                        }
                        if (!moved && System.currentTimeMillis() - downAt < 400) {
                            togglePanel();
                        } else {
                            saveBallPos();
                            scheduleDockBall();
                        }
                        return true;
                    default:
                        return true;
                }
            }
        });
        try { wm.addView(ball, ballLp); } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] add fail " + t);
        }
    }

    /* ===================== 贴边细条 ===================== */

    private void scheduleDockBall() {
        if (dockScheduled) return;
        if (ballDocked || panelVisible) return;
        if (ball != null && ball.getVisibility() == View.VISIBLE) {
            dockScheduled = true;
            handler.postDelayed(dockBallRunnable, BALL_DOCK_IDLE_MS);
        }
    }

    private void cancelDockBall() {
        dockScheduled = false;
        handler.removeCallbacks(dockBallRunnable);
    }

    /** 2 秒没人碰：球收到最近的一侧屏幕边缘，变成一条几乎不可见的细条 */
    private void dockBall() {
        if (ball == null || ballDocked || panelVisible) return;
        if (ball.getVisibility() != View.VISIBLE || screenW() <= 0 || screenH() <= 0) return;

        saveBallPos();
        int ballW = ball.getWidth() > 0 ? ball.getWidth() : dp(58);
        int ballH = ball.getHeight() > 0 ? ball.getHeight() : dp(58);
        dockSide = (ballLp.x + ballW / 2 < screenW() / 2) ? 0 : 1;

        int handleW = dp(18);
        int handleH = dp(72);
        int centerY = ballLp.y + ballH / 2;
        int newY = clamp(centerY - handleH / 2, dp(4), screenH() - handleH - dp(4));

        ballDocked = true;
        ballLp.width = handleW;
        ballLp.height = handleH;
        ballLp.x = dockSide == 0 ? 0 : screenW() - handleW;
        ballLp.y = newY;

        ball.setImageDrawable(new EdgeHandleDrawable(0x667FD3F7, dp(4)));
        ball.setBackground(null);
        ball.setPadding(0, 0, 0, 0);
        ball.setScaleType(ImageView.ScaleType.CENTER);
        ball.setElevation(0);
        ball.setAlpha(1f);
        ball.setContentDescription("上下拖动可移动，向屏幕内拉出悬浮球");
        try { wm.updateViewLayout(ball, ballLp); } catch (Throwable ignored) { }
        saveDockPos();
        android.util.Log.i(TAG, "[ball] docked side=" + dockSide + " y=" + ballLp.y);
    }

    /** 从细条恢复成完整悬浮球；位置按当前贴边的那一侧放回屏幕内 */
    private void undockBall() {
        if (ball == null || !ballDocked) return;
        int normal = dp(58);
        int centerY = ballLp.y + ballLp.height / 2;
        ballDocked = false;
        ballLp.width = normal;
        ballLp.height = normal;
        ballLp.x = dockSide == 0 ? dp(6) : screenW() - normal - dp(6);
        ballLp.y = clamp(centerY - normal / 2, 0, screenH() - normal);

        styleNormalBall();
        try { wm.updateViewLayout(ball, ballLp); } catch (Throwable ignored) { }
        saveBallPos();
        android.util.Log.i(TAG, "[ball] undocked x=" + ballLp.x + " y=" + ballLp.y);
    }

    private void styleNormalBall() {
        if (appIcon != null) ball.setImageDrawable(appIcon);
        else ball.setImageResource(android.R.drawable.ic_media_play);
        ball.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(12);
        ball.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xE60C1828);
        bg.setStroke(dp(2), 0x887FD3F7);
        ball.setBackground(bg);
        ball.setElevation(dp(8));
        ball.setAlpha(1f);
        ball.setContentDescription(null);
    }

    private void saveBallPos() {
        if (ballDocked) return;
        MediaLibrary.writeSettingInt(this, KEY_X, ballLp.x);
        MediaLibrary.writeSettingInt(this, KEY_Y, ballLp.y);
    }

    private void saveDockPos() {
        MediaLibrary.writeSettingInt(this, KEY_DOCK_SIDE, dockSide);
        MediaLibrary.writeSettingInt(this, KEY_DOCK_Y, ballLp.y);
    }

    /** 只有 5dp 宽的发光竖线，触摸区仍有 18dp 宽 */
    private static class EdgeHandleDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float barW;

        EdgeHandleDrawable(int color, float barW) {
            paint.setColor(color);
            this.barW = barW;
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect bounds = getBounds();
            RectF b = new RectF(bounds.left, bounds.top, bounds.right, bounds.bottom);
            float cx = b.centerX();
            float inset = b.height() * 0.08f;
            RectF line = new RectF(cx - barW / 2f, b.top + inset,
                    cx + barW / 2f, b.bottom - inset);
            canvas.drawRoundRect(line, barW / 2f, barW / 2f, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /* ===================== 面板 ===================== */

    private void buildPanel() {
        panel = new LinearLayout(this) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                // 点面板以外的区域收起面板；面板内触摸不再自动收起
                if (ev.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    hidePanel();
                    return true;
                }
                return super.dispatchTouchEvent(ev);
            }
        };
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFA0B1422);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), 0x557FD3F7);
        panel.setBackground(bg);
        panel.setElevation(dp(16));
        panel.setVisibility(View.GONE);

        // 标题行
        LinearLayout head = row();
        TextView title = text("播放控制", 15, 0xFFFFFFFF, true);
        head.addView(title, weight(1));
        TextView close = chip("收起", 0xFF9FB4CA, 0x331F344A);
        close.setOnClickListener(v -> hidePanel());
        head.addView(close);
        panel.addView(head, matchWrap());

        // 视频区（播放器模式整段隐藏：标题/曲名/进度条/时间/播放/重播都在这个容器里）
        videoBlock = new LinearLayout(this);
        videoBlock.setOrientation(LinearLayout.VERTICAL);
        videoBlock.addView(divider());
        videoTitle = text("桌面画面", 12, 0xFF7FD3F7, true);
        videoBlock.addView(videoTitle, top(dp(10)));
        videoName = text("", 14, 0xFFE8F2FA, false);
        videoName.setSingleLine(true);
        videoName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        videoBlock.addView(videoName, top(dp(2)));
        videoSeek = seek();
        videoBlock.addView(videoSeek, top(dp(6)));
        LinearLayout vr = row();
        videoTime = text("00:00 / 00:00", 11, 0xFF93A6BA, false);
        vr.addView(videoTime, weight(1));
        videoPlay = chip("暂停", 0xFF7FD3F7, 0x332E6E8E);
        vr.addView(videoPlay);
        TextView videoRestart = chip("重播", 0xFF9FB4CA, 0x331F344A);
        vr.addView(videoRestart, left(dp(8)));
        videoBlock.addView(vr, top(dp(6)));
        LinearLayout vl = row();
        videoLoop = chip("单壁纸循环", 0xFFC9A96A, 0x332E6E8E);
        vl.addView(videoLoop);
        videoBlock.addView(vl, top(dp(6)));
        panel.addView(videoBlock, matchWrap());

        // 音频
        panel.addView(divider());
        audioTitle = text("桌面音频", 12, 0xFF7FD3F7, true);
        panel.addView(audioTitle, top(dp(10)));
        // 歌单名 · 序号/总数；没挂歌单时这一行留空
        audioSub = text("", 12, 0xFF9FB4CA, false);
        audioSub.setSingleLine(true);
        audioSub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        panel.addView(audioSub, top(dp(2)));
        audioName = text("", 14, 0xFFE8F2FA, false);
        audioName.setSingleLine(true);
        audioName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        panel.addView(audioName, top(dp(2)));
        audioSeek = seek();
        panel.addView(audioSeek, top(dp(6)));
        LinearLayout ar = row();
        audioTime = text("00:00 / 00:00", 11, 0xFF93A6BA, false);
        ar.addView(audioTime, weight(1));
        panel.addView(ar, top(dp(6)));
        // 按钮组：上一首 / 播放暂停 / 下一首；prev/next 仅在挂了歌单时可用
        LinearLayout ab = row();
        audioPrev = chip("上一首", 0xFF9FB4CA, 0x331F344A);
        ab.addView(audioPrev);
        audioPlay = chip("暂停", 0xFF7FD3F7, 0x332E6E8E);
        ab.addView(audioPlay, left(dp(8)));
        audioNext = chip("下一首", 0xFF9FB4CA, 0x331F344A);
        ab.addView(audioNext, left(dp(8)));
        panel.addView(ab, top(dp(6)));
        LinearLayout al = row();
        audioLoop = chip("单曲循环", 0xFFC9A96A, 0x332E6E8E);
        al.addView(audioLoop);
        panel.addView(al, top(dp(6)));

        // 视频进度拖动
        videoSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser) videoTime.setText(fmt(p) + " / " + fmt(lastVideoDur));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { videoDragging = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                videoDragging = false;
                sendVideo(PlaybackState.CMD_SEEK, sb.getProgress());
            }
        });
        audioSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (!fromUser) return;
                // 进度条/时间文本先本地跟手；命令走防抖，避免一次拖动刷几十条广播
                audioSeekTarget = p;
                audioTime.setText(fmt(p) + " / " + fmt(lastAudioDur));
                handler.removeCallbacks(audioSeekDebounce);
                handler.postDelayed(audioSeekDebounce, 160);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                audioDragging = true;
                handler.removeCallbacks(audioSeekDebounce);
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                audioDragging = false;
                handler.removeCallbacks(audioSeekDebounce);
                // 松手先把本地目标落进进度条/时间，再立即发 seek（不等防抖）
                audioSeekTarget = sb.getProgress();
                audioTime.setText(fmt(audioSeekTarget) + " / " + fmt(lastAudioDur));
                audioSeekGuardUntil = System.currentTimeMillis() + 1500;
                sendAudio(PlaybackState.CMD_SEEK, audioSeekTarget, audioLock());
            }
        });

        videoPlay.setOnClickListener(v -> {
            JSONObject o = PlaybackState.readVideo(FloatingPlayerService.this);
            boolean playing = o != null && o.optBoolean("playing", false);
            sendVideo(playing ? PlaybackState.CMD_PAUSE : PlaybackState.CMD_PLAY, 0);
        });
        videoRestart.setOnClickListener(v -> sendVideo(PlaybackState.CMD_RESTART, 0));
        audioPlay.setOnClickListener(v -> {
            JSONObject a = PlaybackState.readAudio(FloatingPlayerService.this);
            JSONObject s = audioSlot(a);
            boolean playing = s != null && s.optBoolean("playing", false);
            sendAudio(playing ? PlaybackState.CMD_PAUSE : PlaybackState.CMD_PLAY, 0, audioLock());
        });
        audioPrev.setOnClickListener(v -> sendAudio(PlaybackState.CMD_PREV, 0, audioLock()));
        audioNext.setOnClickListener(v -> sendAudio(PlaybackState.CMD_NEXT, 0, audioLock()));
        audioLoop.setOnClickListener(v -> onAudioLoopClick());
        videoLoop.setOnClickListener(v -> onVideoLoopClick());

        panelLp = new WindowManager.LayoutParams(
                Math.max(dp(260), screenW() - dp(28)),
                WindowManager.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        panelLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        panelLp.y = dp(42);
        try { wm.addView(panel, panelLp); } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] panel add fail " + t);
        }
    }

    private void togglePanel() {
        if (panel == null) return;
        if (panelVisible) {
            hidePanel();
        } else {
            cancelDockBall();
            panelVisible = true;
            panel.setVisibility(View.VISIBLE);
            try { wm.updateViewLayout(panel, panelLp); } catch (Throwable ignored) { }
            updatePanel();
        }
    }

    private void hidePanel() {
        panelVisible = false;
        if (panel != null) {
            panel.setVisibility(View.GONE);
            try { wm.updateViewLayout(panel, panelLp); } catch (Throwable ignored) { }
        }
        scheduleDockBall();
    }

    /**
     * 模式切换瞬间清掉上一模式残留：拖动标记、本地 seek 目标/保护期、本地时长、
     * 旧歌单名/曲名文本、两条进度条位置与待发的防抖命令。刷新由随后的 updatePanel 填充。
     */
    private void resetForModeSwitch() {
        videoDragging = false;
        audioDragging = false;
        audioSeekTarget = -1;
        audioSeekGuardUntil = 0;
        lastAudioDur = 0;
        lastVideoDur = 0;
        handler.removeCallbacks(audioSeekDebounce);
        if (audioSub != null) audioSub.setText("");
        if (audioName != null) audioName.setText("");
        if (audioSeek != null) audioSeek.setProgress(0);
        if (videoName != null) videoName.setText("");
        if (videoSeek != null) videoSeek.setProgress(0);
    }

    /* ===================== 读进度 / 刷新 ===================== */

    private void updatePanel() {
        if (!panelVisible) return;
        Context c = this;

        // 先定模式：检测到切换瞬间清掉上一模式的进度/歌单文本/灰显与 seek 临时态
        JSONObject a0 = PlaybackState.readAudio(c);
        boolean enabled = isPlayerMode(a0);
        if (lastPanelPlayer == null || lastPanelPlayer != enabled) {
            resetForModeSwitch();
            lastPanelPlayer = enabled;
        }
        // 视频区只在 BGM 层保留；播放器层整段 GONE，随后重排面板避免留大空白
        if (videoBlock != null) {
            videoBlock.setVisibility(enabled ? View.GONE : View.VISIBLE);
            try { wm.updateViewLayout(panel, panelLp); } catch (Throwable ignored) { }
        }

        boolean keyguard = false;
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            keyguard = km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
        }

        JSONObject v = PlaybackState.readVideo(c);
        String vName = v == null ? "" : v.optString("name", "");
        boolean vLock = v != null ? v.optBoolean("lock", false) : keyguard;
        videoTitle.setText((keyguard || vLock) ? "锁屏画面" : "桌面画面");
        boolean vHasList = false;
        try {
            VideoPlaylistStore.Playlist vp = VideoPlaylistStore.slotPlaylist(this, vLock);
            vHasList = vp != null && vp.size() > 0;
        } catch (Throwable ignored) {
        }
        if (videoLoop != null) videoLoop.setText(vHasList ? "壁纸列表循环" : "单壁纸循环");
        if (vName == null || vName.isEmpty()) {
            videoName.setText("当前没有视频壁纸");
            videoSeek.setEnabled(false);
            videoSeek.setProgress(0);
            videoTime.setText("00:00 / 00:00");
            videoPlay.setText("播放");
            lastVideoDur = 0;
        } else {
            videoName.setText(v.optString("label", vName));
            long pos = v.optLong("pos", 0);
            long dur = v.optLong("dur", 0);
            lastVideoDur = dur;
            videoSeek.setEnabled(dur > 0);
            videoSeek.setMax((int) Math.max(1, dur));
            if (!videoDragging) videoSeek.setProgress((int) Math.max(0, Math.min(pos, dur)));
            videoTime.setText(fmt(pos) + " / " + fmt(dur));
            videoPlay.setText(v.optBoolean("playing", false) ? "暂停" : "播放");
        }

        JSONObject a = a0;
        boolean aLock = audioLock();

        // 这一路 BGM 被手动停止：面板显示已停止并禁用本路音频控制；
        // 重新播放 = 设置页点音频的「使用」再设一次。
        if (!enabled && (aLock ? AudioMode.isBgmStoppedLock(this) : AudioMode.isBgmStoppedDesk(this))) {
            audioTitle.setText(aLock ? "锁屏音频" : "桌面音频");
            audioName.setText("本路 BGM 已停止（重新播放：设置页点音频「使用」）");
            audioSub.setText("");
            audioSeek.setEnabled(false);
            audioSeek.setProgress(0);
            audioTime.setText("00:00 / 00:00");
            audioPlay.setText("已停止");
            audioPlay.setEnabled(false);
            audioPrev.setEnabled(false);
            audioNext.setEnabled(false);
            if (audioLoop != null) audioLoop.setEnabled(false);
            audioSeekTarget = -1;
            audioSeekGuardUntil = 0;
            lastAudioDur = 0;
            return;
        }

        // 上一轮"已停止"禁用过的控件，这里重新放开
        audioPlay.setEnabled(true);
        if (audioLoop != null) audioLoop.setEnabled(true);

        JSONObject s = audioSlot(a);
        // 场景标识：PLAYER 显示"音乐播放器"；BGM 显示当前锁定态对应的那一路（桌面/锁屏）
        audioTitle.setText(enabled ? "音乐播放器" : (aLock ? "锁屏音频" : "桌面音频"));

        boolean hasList = s != null && s.optBoolean("hasPlaylist", false);
        // 刚挂/刚取消歌单时状态文件可能还没刷到；直接读持久层，按钮文案立刻跟上
        try {
            int scene = enabled ? PlaylistStore.SCENE_PLAYER
                    : (aLock ? PlaylistStore.SCENE_LOCK : PlaylistStore.SCENE_DESK);
            PlaylistStore.Playlist p = PlaylistStore.slotPlaylist(this, scene);
            hasList = p != null && p.size() > 0;
        } catch (Throwable ignored) {
        }
        if (audioLoop != null) audioLoop.setText(hasList ? "歌单循环" : "单曲循环");
        // 上一首/下一首只在已挂载歌单队列内有效；无歌单置灰，点击后宿主侧也是 no-op
        audioPrev.setEnabled(hasList);
        audioNext.setEnabled(hasList);
        audioPrev.setAlpha(hasList ? 1f : 0.35f);
        audioNext.setAlpha(hasList ? 1f : 0.35f);

        String name = s == null ? "" : s.optString("name", "");
        if (name.isEmpty()) {
            audioSub.setText("");
            audioName.setText(enabled ? "还没有选择歌曲" : "这一路还没有指定音频");
            audioSeek.setEnabled(false);
            audioSeek.setProgress(0);
            audioTime.setText("00:00 / 00:00");
            audioPlay.setText("播放");
            audioSeekTarget = -1;
            audioSeekGuardUntil = 0;
            lastAudioDur = 0;
            return;
        }
        // 歌单名 · 序号/总数；没挂歌单时留空，曲名单独一行
        String pl = s.optString("playlist", "");
        int plCount = s.optInt("playlistCount", 0);
        int plIndex = s.optInt("playlistIndex", 0);
        audioSub.setText(plCount > 0 && !pl.isEmpty()
                ? pl + " · " + plIndex + "/" + plCount : "");
        audioName.setText(s.optString("label", name));
        long pos = s.optLong("pos", 0);
        long dur = s.optLong("dur", 0);
        lastAudioDur = dur;
        audioSeek.setEnabled(dur > 0);
        audioSeek.setMax((int) Math.max(1, dur));
        // seek 落地有几十~上百毫秒延迟：保护期内回调位置若离本地目标很远，不把进度条拉回旧位置
        boolean guarded = System.currentTimeMillis() < audioSeekGuardUntil;
        boolean farFromTarget = audioSeekTarget < 0 || Math.abs(pos - audioSeekTarget) > 1000;
        if (!audioDragging && guarded && farFromTarget) {
            audioTime.setText(fmt(audioSeekTarget) + " / " + fmt(dur));
        } else {
            if (!guarded) audioSeekTarget = -1;
            if (!audioDragging) {
                audioSeek.setProgress((int) Math.max(0, Math.min(pos, dur)));
            }
            audioTime.setText(fmt(pos) + " / " + fmt(dur));
        }
        audioPlay.setText(s.optBoolean("playing", false) ? "暂停" : "播放");
    }

    /* ===================== 循环切换（悬浮窗专用） ===================== */

    /**
     * 音频：已挂歌单 → 切回单曲并保留“当前正在播的这首”；未挂歌单 → 弹歌单列表。
     */
    private void onAudioLoopClick() {
        JSONObject root = PlaybackState.readAudio(this);
        boolean player = isPlayerMode(root);
        boolean lock = audioLock();
        int scene = player ? PlaylistStore.SCENE_PLAYER : (lock ? PlaylistStore.SCENE_LOCK : PlaylistStore.SCENE_DESK);

        PlaylistStore.Playlist mounted = PlaylistStore.slotPlaylist(this, scene);
        if (mounted != null && mounted.size() > 0) {
            // 多曲 → 单曲：先把当前曲目钉成单曲指针，再清队列，避免退回挂载前的旧曲
            PlaylistStore.Song cur = PlaylistStore.currentSong(this, scene);
            if (cur != null) {
                if (player) PlaylistStore.setPlayerSong(this, cur.name);
                else MediaLibrary.setActive(this, MediaLibrary.TYPE_AUDIO, cur.name, lock);
            }
            PlaylistStore.clearSlotPlaylist(this, scene);
            AudioHostService.ensure(this);
            sendAudio(PlaybackState.CMD_RELOAD, 0, lock);
            Toast.makeText(this, cur != null
                    ? "已切到单曲循环：当前这首继续"
                    : "已切到单曲循环", Toast.LENGTH_SHORT).show();
            updatePanel();
            return;
        }

        List<PlaylistStore.Playlist> all = PlaylistStore.list(this);
        List<PlaylistStore.Playlist> usable = new ArrayList<>();
        for (PlaylistStore.Playlist p : all) {
            if (p != null && p.size() > 0) usable.add(p);
        }
        if (usable.isEmpty()) {
            Toast.makeText(this, "还没有歌单，先到「播放歌单」里新建", Toast.LENGTH_SHORT).show();
            return;
        }

        CharSequence[] labels = new CharSequence[usable.size()];
        for (int i = 0; i < usable.size(); i++) {
            PlaylistStore.Playlist p = usable.get(i);
            labels[i] = p.name + " · " + p.size() + " 首";
        }
        AlertDialog dlg = new AlertDialog.Builder(
                new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Dialog_Alert))
                .setTitle("选择歌单")
                .setItems(labels, (d, which) -> {
                    PlaylistStore.Playlist p = usable.get(which);
                    PlaylistStore.setSlotPlaylist(this, scene, p.id);
                    AudioHostService.ensure(this);
                    sendAudio(PlaybackState.CMD_RELOAD, 0, lock);
                    sendAudio(PlaybackState.CMD_PLAY, 0, lock);
                    Toast.makeText(this, "已切到歌单循环：" + p.name, Toast.LENGTH_SHORT).show();
                    updatePanel();
                })
                .setNegativeButton("取消", null)
                .create();
        showOverlayDialog(dlg);
    }

    /**
     * 壁纸：已挂壁纸列表 → 切回单壁纸并保留当前这条；未挂列表 → 弹壁纸列表。
     */
    private void onVideoLoopClick() {
        boolean lock = audioLock();
        VideoPlaylistStore.Playlist mounted = VideoPlaylistStore.slotPlaylist(this, lock);
        if (mounted != null && mounted.size() > 0) {
            // 多壁纸 → 单壁纸：把当前正在播的这条钉成单曲指针，再清队列
            VideoPlaylistStore.Clip cur = VideoPlaylistStore.currentClip(this, lock);
            if (cur != null) MediaLibrary.setActive(this, MediaLibrary.TYPE_VIDEO, cur.name, lock);
            VideoPlaylistStore.clearSlotPlaylist(this, lock);
            Toast.makeText(this, cur != null
                    ? "已切到单壁纸循环：当前这条继续"
                    : "已切到单壁纸循环", Toast.LENGTH_SHORT).show();
            updatePanel();
            return;
        }

        List<VideoPlaylistStore.Playlist> all = VideoPlaylistStore.list(this);
        List<VideoPlaylistStore.Playlist> usable = new ArrayList<>();
        for (VideoPlaylistStore.Playlist p : all) {
            if (p != null && p.size() > 0) usable.add(p);
        }
        if (usable.isEmpty()) {
            Toast.makeText(this, "还没有壁纸列表，先到「壁纸播放列表」里新建", Toast.LENGTH_SHORT).show();
            return;
        }

        CharSequence[] labels = new CharSequence[usable.size()];
        for (int i = 0; i < usable.size(); i++) {
            VideoPlaylistStore.Playlist p = usable.get(i);
            labels[i] = p.name + " · " + p.size() + " 条";
        }
        AlertDialog dlg = new AlertDialog.Builder(
                new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Dialog_Alert))
                .setTitle("选择壁纸列表")
                .setItems(labels, (d, which) -> {
                    VideoPlaylistStore.Playlist p = usable.get(which);
                    VideoPlaylistStore.setSlotPlaylist(this, lock, p.id);
                    Toast.makeText(this, "已切到壁纸列表循环：" + p.name, Toast.LENGTH_SHORT).show();
                    updatePanel();
                })
                .setNegativeButton("取消", null)
                .create();
        showOverlayDialog(dlg);
    }

    private void showOverlayDialog(AlertDialog dlg) {
        try {
            if (dlg.getWindow() != null) dlg.getWindow().setType(overlayWindowType());
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] dialog type fail " + t);
        }
        try {
            dlg.show();
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] dialog show fail " + t);
        }
    }

    private int overlayWindowType() {
        return Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
    }


    private boolean audioLock() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable t) {
            return false;
        }
    }

    private static JSONObject slot(JSONObject root, boolean lock) {
        return root == null ? null : root.optJSONObject(lock ? "lock" : "desk");
    }

    /** 当前是否处于播放器模式：优先读宿主快照的 mode 字段；快照缺失时回退 AudioMode 开关 */
    private boolean isPlayerMode(JSONObject root) {
        if (root != null) {
            String m = root.optString("mode", "");
            if (!m.isEmpty()) return AudioMode.MODE_PLAYER.equals(m);
        }
        return AudioMode.isPlayerEnabled(this);
    }

    /** 按当前模式取面板要控的那一路快照：PLAYER 读 player 对象，BGM 读 desk/lock */
    private JSONObject audioSlot(JSONObject root) {
        if (root == null) return null;
        if (isPlayerMode(root)) return root.optJSONObject("player");
        return slot(root, audioLock());
    }

    private void sendVideo(String cmd, long ms) {
        try {
            Intent i = new Intent(PlaybackState.ACTION_VIDEO_CMD);
            i.setPackage(getPackageName());
            i.putExtra(PlaybackState.EXTRA_CMD, cmd);
            i.putExtra(PlaybackState.EXTRA_MS, ms);
            sendBroadcast(i);
        } catch (Throwable ignored) { }
    }

    private void sendAudio(String cmd, long value, boolean lock) {
        try {
            Intent i = new Intent(PlaybackState.ACTION_AUDIO_CMD);
            i.setPackage(getPackageName());
            i.putExtra(PlaybackState.EXTRA_CMD, cmd);
            i.putExtra(PlaybackState.EXTRA_MS, value);
            i.putExtra(PlaybackState.EXTRA_LOCK, lock);
            sendBroadcast(i);
        } catch (Throwable ignored) { }
    }

    /* ===================== 小工具 ===================== */

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView chip(String s, int color, int bgColor) {
        TextView t = text(s, 12, color, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), 0x407FD3F7);
        t.setBackground(bg);
        return t;
    }

    private SeekBar seek() {
        SeekBar sb = new SeekBar(this);
        sb.setProgressTintList(ColorStateList.valueOf(0xFF7FD3F7));
        sb.setThumbTintList(ColorStateList.valueOf(0xFFEAF7FF));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(0x334B6480));
        sb.setMax(1);
        return sb;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0x223F5872);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(12);
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    private LinearLayout.LayoutParams top(int px) {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = px;
        return lp;
    }

    private LinearLayout.LayoutParams left(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = px;
        return lp;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private int screenW() {
        return getResources().getDisplayMetrics().widthPixels;
    }

    private int screenH() {
        return getResources().getDisplayMetrics().heightPixels;
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static String fmt(long ms) {
        if (ms < 0) ms = 0;
        long total = ms / 1000L;
        return String.format(Locale.US, "%02d:%02d", total / 60, total % 60);
    }

    /* ===================== 前台通知 ===================== */

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    "悬浮播放球", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    private void goForeground() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL);
        else {
            b = new Notification.Builder(this);
            b.setPriority(Notification.PRIORITY_LOW);
        }
        Intent open = new Intent(this, SettingsActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= 23
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("悬浮播放球")
                .setContentText("点小球可拖动视频/音频进度")
                .setContentIntent(pi)
                .setOngoing(true);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, b.build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, b.build());
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "[ball] startForeground fail " + t);
            stopSelf();
        }
    }
}
