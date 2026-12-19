package com.baba.livewall;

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
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.app.ActivityManager;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 音频宿主：桌面音频和锁屏音频各自一份播放器。
 *
 * ============================================================
 * 出声规则（2026-11-20 按用户口述逐条落实）
 * ============================================================
 *   桌面音频：桌面声音开关开 + 屏幕亮 + 没锁屏 + 桌面壁纸可见
 *             + 没打开本应用 + 没在试听
 *   锁屏音频：锁屏声音开关开 + 屏幕亮 + 正在锁屏
 *
 *   也就是：桌面那份不上锁屏，锁屏那份一解锁立刻停；
 *   打开本应用、息屏，两份都停。
 *
 * "桌面壁纸可见"从壁纸进程上报（Engine.onVisibilityChanged）：
 *   本 App 壁纸铺在桌面时，任何全屏应用（含别的 App）盖上去都会让壁纸不可见，
 *   这一条就等价于"用户真的在桌面"。桌面壁纸不是本 App 时没人上报，
 *   就默认可见（退化成"亮屏不锁屏就播"），这是不引入特殊权限的代价。
 */
public class AudioHostService extends Service {

    private static final String TAG = "LiveWall";
    private static final long CHECK_MS = 800;
    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL = "audio_host";
    private static final String ACTION_MEDIA_CMD = "com.baba.livewall.action.MEDIA_NOTIFICATION_CMD";
    private static final String EXTRA_MEDIA_CMD = "media_cmd";
    private static final String MEDIA_CMD_TOGGLE = "toggle";
    private static final String MEDIA_CMD_SEEK = "seek";
    private static final String MEDIA_CMD_PREV = "prev";
    private static final String MEDIA_CMD_NEXT = "next";
    /** 设置页正在试听时写这个文件，宿主读到就让位，避免两个播放器叠音 */
    private static final String PREVIEW_MUTE = "_audio_preview_mute";
    /** 设置页在前台 = 立刻暂停；回到桌面再恢复 */
    private static final String ACTION_APP_FG = "com.baba.livewall.action.APP_FOREGROUND";
    private static final String ACTION_APP_BG = "com.baba.livewall.action.APP_BACKGROUND";
    /** 壁纸进程上报桌面壁纸是否可见 */
    private static final String ACTION_DESK_VIS = "com.baba.livewall.action.DESK_VISIBLE";
    private static final String EXTRA_VISIBLE = "visible";
    /** 设置页是否在前台的兜底标记（广播丢了也靠它纠正） */
    private static final String KEY_APP_FG = "audio_app_foreground";

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Slot desk = new Slot(PlaylistStore.SCENE_DESK);
    private final Slot lock = new Slot(PlaylistStore.SCENE_LOCK);
    /** 纯音乐播放器独立槽：不复用 desk/lock 的任何状态，队列/循环档都走 SCENE_PLAYER */
    private final Slot player = new Slot(PlaylistStore.SCENE_PLAYER);

    private boolean screenOn = true;
    private boolean keyguardLocked;
    private boolean destroyed;
    /** 本 App 的设置页在前台：这时必须立刻闭嘴（用户明确要求"打开应用就停"） */
    private boolean appForeground;
    /**
     * 桌面壁纸可见。默认 true：桌面不是本 App 壁纸时没有壁纸进程上报，
     * 退化成"亮屏不锁屏就播"；桌面是本 App 壁纸时会被真实上报覆盖。
     */
    private boolean deskVisible = false;

    /**
     * 本进程里宿主是否已经在跑（v3.40.4）。
     * 壁纸服务、设置页、开机广播都会调 ensure()，重复 startForegroundService
     * 在 ColorOS 上会被判"5 秒内没前台化"而杀进程，所以已在跑就直接返回。
     */
    private static volatile boolean running = false;

    private BroadcastReceiver screenRx;
    /** 同应用控制通道（设置页前后台 / 壁纸可见性） */
    private BroadcastReceiver ctrlRx;

    private String lastState = "";
    /** 音乐播放器媒体会话：通知栏/锁屏/蓝牙耳机的播放控制都走这里 */
    private MediaSession mediaSession;
    /** 通知重建去重键：只有曲目/播放态/歌单变化才 notify，避免每 800ms 刷一次 */
    private String lastNotifKey = "";

    /**
     * 一路音频（桌面或锁屏），各自常驻一个播放器，只 pause 不 release。
     *
     * 优先 WavLoopPlayer（AudioTrack 流式喂 PCM，循环点无接缝，和壁纸里的那套一致），
     * 解不了 PCM 的格式回退 MediaPlayer（循环点有极小间隙）。
     */
    private static class Slot {
        /** 场景：SCENE_DESK / SCENE_LOCK / SCENE_PLAYER */
        final int scene;
        /** BGM 锁屏槽标记（仅 SCENE_LOCK 为 true），保留给旧的 BGM 门控路径用 */
        final boolean lock;
        WavLoopPlayer wav;
        MediaPlayer player;
        String name;
        boolean prepared;
        int vol = -1;
        /** 已经下发的倍速（-1 = 还没下发过） */
        float speed = -1f;
        /** 上一 tick 的原始上下文条件（桌面/锁屏进入判定，和用户手动暂停无关） */
        boolean wasShould;
        /** 用户用悬浮球/播放器手动暂停：保持到下一次离开再进入桌面/锁屏 */
        boolean manualPaused;
        /** 用户在素材还没加载完时已经按了播放：加载完成必须清掉 pause，不能被 keepPause 覆盖 */
        boolean playRequested;
        /** 不循环模式下已经播到结尾 */
        boolean completed;
        /** 上一次在该槽发起 load 的时间戳（限流：3 秒内最多重试 1 次） */
        long lastLoadAtMs;
        /** 该槽是否正在后台软解兜底；进行中不再重复发起 load/软解 */
        boolean softPending;
        /** 释放代际：每次 release 自增，后台软解/解码回来时代际不符就丢弃结果 */
        int gen;

        Slot(int scene) {
            this.scene = scene;
            this.lock = scene == PlaylistStore.SCENE_LOCK;
        }
    }

    /** 已经消费过的"全局重置"时间戳（任一槽换素材时 MediaLibrary 会刷新它） */
    private long lastResetMs = 0;
    /** 上一 tick 生效的"播放器是否启用"；变化时先停掉全部旧播放器再按新状态重建 */
    private boolean lastEnabled = false;

    /** 永久判定为坏文件的素材文件名：不再建播放器，直接跳过 */
    private final Set<String> badFiles = new HashSet<>();
    /** 每个素材文件名的失败次数；同一文件第 2 次失败才进 badFiles（允许重试 1 次） */
    private final Map<String, Integer> failCount = new HashMap<>();
    /** 单槽重试限流窗口：3 秒内最多发起 1 次 load */
    private static final long RETRY_COOLDOWN_MS = 3000;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            // 每 10 秒强制重打一次状态行：出"没声音"问题时看日志就能定位是哪一项卡住
            long now = System.currentTimeMillis();
            if (now - lastDiagMs >= 10000) {
                lastDiagMs = now;
                lastState = null;
            }
            sync();
            healthCheck();
            handler.postDelayed(this, CHECK_MS);
        }
    };

    private long lastDiagMs = 0;

    /**
     * 音频侧的看门狗：视频有 [fps]/[gap] 自检，音频同样要有。
     *
     * 判据只看事实：这一槽"此刻应该出声"，但播放器不在播 ——
     * 就是断了，重拉一次。常见原因：AudioTrack 被系统打断（来电/其他 App 抢焦点）、
     * MediaPlayer 兜底路径播完停在末尾、服务被冻结后线程卡死。
     */
    private void healthCheck() {
        if (destroyed) return;
        if (AudioMode.isPlayerEnabled(this)) {
            scanCompleted(player);
            checkSlotHealth(player);
            return;
        }
        // 先扫完成态再跑看门狗：wav 播完只置 wav.completed，Slot.completed 要等
        // scanCompleted 同步。顺序反了看门狗会把"播完停住"误判成掉线重启，
        // 歌单循环就永远切不了下一首。
        scanCompleted(desk);
        scanCompleted(lock);
        checkSlotHealth(desk);
        checkSlotHealth(lock);
    }

    private void checkSlotHealth(Slot s) {
        if (s == null || !s.prepared) return;
        if (!shouldPlayNow(s)) return;
        if (s.manualPaused) return;
        // 播完即停要停在末尾；歌单循环这一首播完要等切下一首 —— 两种情况看门狗都不能当掉线重启
        if (s.completed) return;
        // 双保险：wav 层已完成但 Slot 层还没同步的这一拍同样不能重启
        if (s.wav != null && s.wav.isCompleted()) return;
        try {
            if (s.wav != null) {
                if (!s.wav.isPlaying()) {
                    Log.w(TAG, "[audio] wav stopped, restart lock=" + s.lock);
                    start(s);
                }
                return;
            }
            if (s.player != null && !s.player.isPlaying()) {
                int pos = -1, dur = -1;
                try {
                    pos = s.player.getCurrentPosition();
                    dur = s.player.getDuration();
                } catch (Throwable ignored) {
                }
                // 只有单曲循环档才允许"停在末尾 → 从头再来"；播完即停/歌单循环交给完成逻辑处理
                if (loopMode(s) == PlaylistStore.LOOP_ONE && dur > 0 && pos >= dur - 300) {
                    try { s.player.seekTo(0); } catch (Throwable ignored) { }
                }
                s.player.start();
                Log.w(TAG, "[audio] mediaplayer stopped, restart pos=" + pos
                        + "/" + dur + " lock=" + s.lock);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 完成态兜底扫描：MediaPlayer 走完成回调，WavLoopPlayer 没有回调接口，
     * 这里每 tick 轮询一次 isCompleted()。歌单循环档下播完自动 step(+1) 进下一首；
     * 其余档位保持停住，不重启。
     */
    private void scanCompleted(Slot s) {
        if (s == null || !s.prepared) return;
        boolean wc = s.wav != null && s.wav.isCompleted();
        if (wc && !s.completed) {
            Log.i(TAG, "[audiohost] wav completed sync scene=" + s.scene);
        }
        if (wc) s.completed = true;
        if (!s.completed) return;
        int m = PlaylistStore.loopMode(this, s.scene);
        Log.i(TAG, "[audiohost] completed scan scene=" + s.scene + " mode=" + m);
        if (m != PlaylistStore.LOOP_LIST) return;
        advanceInList(s, +1);
    }

    /* ===================== 外部入口 ===================== */

    /** 确保宿主在跑（重复调用无害）；BGM 被用户手动停止时不拉起，避免壁纸/开机把声音带回来 */
    public static void ensure(Context c) {
        if (AudioMode.isBgmStopped(c) && !AudioMode.isPlayerEnabled(c)) return;
        // 已经在跑就别再发一次 startForegroundService：重复请求在 ColorOS 上会触发
        // "5 秒内没 startForeground"的判定，直接把进程杀掉
        if (running) return;
        /*
         * ★ 只在 App 在前台时主动拉起（v3.40.4）。
         *   后台 startForegroundService 在 ColorOS 上会因为进程冷启动超过 5 秒
         *   被判 ForegroundServiceDidNotStartInTime，系统直接把整个进程杀掉
         *   （用户看到的就是无缘无故闪退）。壁纸服务、悬浮球、开机广播都会踩到。
         *   服务一旦起来就是前台服务，被回收后由 START_STICKY 自己重建。
         */
        if (!AppUiState.isSettingsVisible()) return;
        try {
            c.startService(new Intent(c, AudioHostService.class));
        } catch (Throwable t) {
            Log.w(TAG, "[audiohost] ensure fail " + t);
        }
    }

    public static void stop(Context c) {
        try {
            c.stopService(new Intent(c, AudioHostService.class));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 告诉宿主"设置页在前台了/退到后台了"。
     *
     * 两条通路一起走：先落一个标记文件（宿主每 800ms 兜底读一次），
     * 再发同应用广播（宿主立刻收到，这就是"打开应用零延迟闭嘴"）。
     * 不走 startForegroundService 的原因：App 退到后台后再起前台服务会被
     * Android 12+ 挡掉（ForegroundServiceStartNotAllowedException），
     * 广播没有这个限制，同应用内也不会丢。
     */
    public static void setAppForeground(Context c, boolean fg) {
        try {
            MediaLibrary.writeSettingInt(c, KEY_APP_FG, fg ? 1 : 0);
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(fg ? ACTION_APP_FG : ACTION_APP_BG);
            i.setPackage(c.getPackageName());
            c.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 壁纸进程上报"桌面壁纸现在可不可见"。
     * 只有桌面那一路壁纸引擎会报，锁屏引擎（FLAG_LOCK）不上报。
     */
    public static void setDeskVisible(Context c, boolean visible) {
        try {
            Intent i = new Intent(ACTION_DESK_VIS);
            i.setPackage(c.getPackageName());
            i.putExtra(EXTRA_VISIBLE, visible);
            c.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    /* ===================== 生命周期 ===================== */

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;
        running = true;
        /*
         * ★ 前台化必须最先做完（v3.40.4）。
         *   startForegroundService 拉起后 5 秒内没有 startForeground，
         *   系统会直接把整个进程杀掉（ForegroundServiceDidNotStartInTimeException）。
         *   ColorOS 上冷启动偶尔会超过 5 秒，所以通知渠道和前台化放在最前面，
         *   MediaSession 等初始化全部后移。
         */
        createChannel();
        goForeground();
        initMediaSession();
        registerReceivers();
        sync();
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, CHECK_MS);
        Log.i(TAG, "[audiohost] service created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_MEDIA_CMD.equals(intent.getAction())) {
            if (!AudioMode.isPlayerEnabled(this) && AudioMode.isBgmStopped(this)) return START_STICKY;
            String cmd = intent.getStringExtra(EXTRA_MEDIA_CMD);
            if (MEDIA_CMD_TOGGLE.equals(cmd)) {
                boolean playing = isPlayingNow(player) && !player.manualPaused;
                controlAudio(false, playing ? PlaybackState.CMD_PAUSE : PlaybackState.CMD_PLAY, 0);
            } else if (MEDIA_CMD_PREV.equals(cmd)) {
                controlAudio(false, PlaybackState.CMD_PREV, 0);
            } else if (MEDIA_CMD_NEXT.equals(cmd)) {
                controlAudio(false, PlaybackState.CMD_NEXT, 0);
            } else if (MEDIA_CMD_SEEK.equals(cmd)) {
                controlAudio(false, PlaybackState.CMD_SEEK, intent.getLongExtra("ms", 0));
            }
        } else if (intent != null && PlaybackState.ACTION_AUDIO_CMD.equals(intent.getAction())) {
            // 该路 BGM 被手动停止期间，悬浮球/界面发来的播放命令一律忽略，别把声音拉回来
            boolean cmdLock = intent.getBooleanExtra(PlaybackState.EXTRA_LOCK, false);
            if (!AudioMode.isPlayerEnabled(this)
                    && (cmdLock ? AudioMode.isBgmStoppedLock(this) : AudioMode.isBgmStoppedDesk(this))) {
                return START_STICKY;
            }
            // 界面按钮也走 startService：服务还没注册广播接收器时，命令不会再丢
            controlAudio(cmdLock,
                    intent.getStringExtra(PlaybackState.EXTRA_CMD),
                    intent.getLongExtra(PlaybackState.EXTRA_MS, 0));
        }
        // 只有 ensure() 的空 intent 会走到这里。
        // 前后台 / 壁纸可见性 / 屏幕状态全部走广播（见 registerReceivers），不靠再起服务传参。
        // START_STICKY：被系统回收后能自己回来；开关全关或没有指针时 sync() 会 stopSelf。
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        handler.removeCallbacks(tick);
        unregisterReceivers();
        release(desk);
        release(lock);
        release(player);
        badFiles.clear();
        failCount.clear();
        if (mediaSession != null) {
            try { mediaSession.setActive(false); } catch (Throwable ignored) { }
            try { mediaSession.release(); } catch (Throwable ignored) { }
            mediaSession = null;
        }
        writeAudioState();
        Log.i(TAG, "[audiohost] service destroyed");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /* ===================== 核心：该不该出声 ===================== */

    private void sync() {
        if (destroyed) return;

        // 兜底：广播万一丢了，标记文件仍然能说明设置页在不在前台
        appForeground = MediaLibrary.readSettingInt(this, KEY_APP_FG, 0) != 0;

        // 开关路由：player_enabled=true 时播放器接管，BGM 两路彻底停住；false 时 BGM 常驻。
        // 开关一变先把三个槽全部停掉释放，再按新状态重建，避免两套播放器同时出声。
        boolean enabled = AudioMode.isPlayerEnabled(this);
        if (enabled != lastEnabled) {
            Log.i(TAG, "[audiohost] player enabled switch " + lastEnabled + " -> " + enabled);
            teardownAll();
            lastEnabled = enabled;
        }

        // BGM 手动停止：两路播放器彻底释放（不是音量 0），前台通知撤掉，服务自己退出省电。
        // 恢复按钮把开关写回 false 后重新 ensure 启动，按原桌面/锁屏配置继续。
        if (!enabled && AudioMode.isBgmStopped(this)) {
            release(desk);
            release(lock);
            release(player);
            writeAudioState();
            updateMediaSession(false);
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTIF_ID);
            } catch (Throwable ignored) {
            }
            lastNotifKey = "";
            Log.i(TAG, "[audiohost] bgm stopped by user, release all and stop self");
            stopSelf();
            return;
        }

        readScreen();
        readKeyguard();
        boolean mute = previewMuted();

        if (enabled) {
            // 播放器启用：BGM 两路 release 停输出（不是音量 0），且整个启用期间不再恢复；
            // player 槽绕过全部场景门控，出声与否只由 manualPaused 控制（默认暂停，用户按播放才开）。
            release(desk);
            release(lock);
            String playerWant = activeWant(PlaylistStore.SCENE_PLAYER);
            if (player.name == null && !player.prepared) player.manualPaused = true;
            playIf(player, playerWant, playerWant != null);
            writeAudioState();
            updateMediaSession(true);
            updateNotification(true);
            return;
        }

        // BGM 底座：释放 player 槽，回到桌面/锁屏双槽现有流程
        release(player);

        boolean deskOn = AudioTrack.isOn(this, false);
        boolean lockOn = AudioTrack.isOn(this, true);
        if (!deskOn && !lockOn) {
            // 两个开关都关了：这份宿主没有存在的理由
            Log.i(TAG, "[audiohost] audio off, stop self");
            stopSelf();
            return;
        }

        // 单路手动停止：这一路的播放器彻底释放（不是音量 0），另一路照常；
        // 两路都停在上面的 isBgmStopped 分支已经处理（整个服务退出）。
        boolean deskStopped = AudioMode.isBgmStoppedDesk(this);
        boolean lockStopped = AudioMode.isBgmStoppedLock(this);
        if (deskStopped) release(desk);
        if (lockStopped) release(lock);

        String deskWant = (deskOn && !deskStopped) ? activeWant(PlaylistStore.SCENE_DESK) : null;
        String lockWant = (lockOn && !lockStopped) ? activeWant(PlaylistStore.SCENE_LOCK) : null;
        /*
         * ★ 锁屏这一路没有单独设素材时，跟随桌面（2026-11-25，设备无关）。
         *
         * 用户经常只点过一次「设置桌面」，锁屏槽一直是空的：锁屏 want 为 null，
         * lockShould 永远不成立，表现就是"桌面有 BGM，锁屏一点声音都没有"。
         * 只要没有被明确「停止锁屏声音」，锁屏就沿用桌面那首歌；
         * 用户单独设过锁屏素材（或给锁屏挂了歌单）时，仍以锁屏自己的为准。
         */
        if (lockWant == null && lockOn && !lockStopped) lockWant = deskWant;
        // 指针指向的文件被删掉时，两个槽都会指向一个不存在的文件 —— 那样只会静音。
        // 这里只做"文件还在不在"的兜底：不存在的槽换成本槽最近改动的另一个音频，并把指针写回去。
        // 歌单队列来源的曲目不走这个兜底：它的曲目清单由 PlaylistStore 管，不能反过来改写单条素材指针。
        if (!playlistSourced(PlaylistStore.SCENE_DESK)) deskWant = healMissingPointer(deskWant, false);
        if (!playlistSourced(PlaylistStore.SCENE_LOCK)) lockWant = healMissingPointer(lockWant, true);

        /*
         * ★ 任一槽刚换过素材（_reset_at 变新）：桌面和锁屏的音频都回到开头，
         *   并且和视频那一路同时起播。把两槽的 name 置空，下一次 playIf 必然重建播放器。
         */
        long resetAt = MediaLibrary.resetAtMs(this);
        if (resetAt > lastResetMs) {
            lastResetMs = resetAt;
            Log.i(TAG, "[audiohost] global reset, reload both slots from 0");
            // 必须真的把旧轨停掉，只把 prepared 置 false 会让旧 AudioTrack 继续出声
            release(desk);
            release(lock);
        }
        if (deskWant == null && lockWant == null) {
            // 两槽都没有指定素材：没有声音可放，别白占一个前台服务
            Log.i(TAG, "[audiohost] no audio pointer, stop self");
            stopSelf();
            return;
        }

        // 壁纸进程不再出声，音频全部由这里负责，不存在"两份声音"要躲
        // 只认 SettingsActivity 的 onResume/onPause；悬浮球 overlay 不算"打开应用"
        boolean appVisible = AppUiState.isSettingsVisible();
        /*
         * BGM 是壁纸的底座：本 App 的壁纸必须真的在出帧，音频才允许响。
         * 只看 deskVisible 不够 —— 壁纸被系统换回静态图后没有引擎再上报，
         * 旧值会一直是 true，切进任何应用都还能听到 BGM。
         */
        boolean deskWallDraws = oursWallpaperDrawing(false);
        boolean lockWallDraws = oursWallpaperDrawing(true) || deskWallDraws;
        /*
         * ★ 桌面和锁屏共用同一份壁纸（which=3）时的兜底（2026-11-25，设备无关）。
         *   这时引擎实例的 flags 是 3，心跳只会写在桌面那个槽；
         *   锁屏期间桌面表面被遮挡，渲染心跳可能停更，
         *   于是两槽都被判成"壁纸没在画"，锁屏 BGM 就被误判成没有底座而永远不响。
         *   只要那一份壁纸服务心跳还新鲜，就说明引擎活着、正在给锁屏供画面。
         */
        if (!lockWallDraws) lockWallDraws = wallpaperSharedRunning();
        boolean deskShould = deskWant != null && screenOn && !keyguardLocked
                && deskWallDraws && !appVisible && !mute;
        boolean lockShould = lockWant != null && screenOn && keyguardLocked
                && lockWallDraws && !mute;

        playIf(desk, deskWant, deskShould);
        playIf(lock, lockWant, lockShould);

        writeAudioState();
        updateMediaSession(false);
        updateNotification(false);
        Log.i(TAG, "[audiohost] gates deskWant=" + deskWant + " lockWant=" + lockWant
                + " deskDraws=" + deskWallDraws + " lockDraws=" + lockWallDraws
                + " shared=" + wallpaperSharedRunning() + " mute=" + mute);
        logState(deskOn, lockOn, deskWant, lockWant, mute, deskShould, lockShould);
        debugSync(deskOn, lockOn, deskWant, lockWant, mute, deskShould, lockShould);
    }

    /**
     * 诊断接口：不向外部存储写入任何日志文件，方法体为空。
     * 运行状态通过系统工具（dumpsys audio、dumpsys wallpaper、
     * dumpsys activity services）查看。
     */
    private void debugSync(boolean deskOn, boolean lockOn, String deskWant, String lockWant,
                           boolean mute, boolean deskShould, boolean lockShould) {
    }

    /** 同上：接口保留，不再落盘 */
    private void dbg(String s) {
    }

    /** 停掉并释放全部三个槽的播放器（开关切换 / 销毁前调用） */
    private void teardownAll() {
        release(desk);
        release(lock);
        release(player);
    }

    /**
     * 指针里的文件不见了（被删 / 被清理）时，换成本槽另一个真实存在的音频，并把指针写回。
     * 只处理"文件不存在"这一种情况；指针本来就有文件的一律不碰。
     */
    private String healMissingPointer(String want, boolean lock) {
        if (want == null || want.isEmpty()) return want;
        try {
            File f = new File(MediaLibrary.dir(this), want);
            if (f.exists()) return want;
            List<MediaLibrary.Item> items = MediaLibrary.list(this, MediaLibrary.TYPE_AUDIO);
            if (items == null || items.isEmpty()) {
                Log.i(TAG, "[audiohost] pointer missing and no audio left: " + want);
                return null;
            }
            // 取最近改动的那个（用户最近导入/最近用过的），避免指到一个更早的老文件
            MediaLibrary.Item best = items.get(0);
            for (MediaLibrary.Item it : items) {
                File g = new File(MediaLibrary.dir(this), it.name);
                if (!g.exists()) continue;
                if (!new File(MediaLibrary.dir(this), best.name).exists()
                        || g.lastModified() > new File(MediaLibrary.dir(this), best.name).lastModified()) {
                    best = it;
                }
            }
            Log.i(TAG, "[audiohost] pointer missing " + want + " -> " + best.name
                    + " lock=" + lock);
            MediaLibrary.setActive(this, MediaLibrary.TYPE_AUDIO, best.name, lock);
            return best.name;
        } catch (Throwable t) {
            return want;
        }
    }

    /**
     * 该场景此刻该播的素材文件名。
     *
     * PLAYER：队列 = 歌单当前曲目；没挂歌单回退 playerSong 单首选择。
     * BGM：只有挂了歌单且循环档 = 歌单循环(LOOP_LIST) 才用歌单当前曲目，
     * 其余档位沿用单条素材指针 activeName；单曲循环 / 播完即停不会被歌单抢走。
     */
    private String activeWant(int scene) {
        if (scene == PlaylistStore.SCENE_PLAYER) {
            PlaylistStore.Song song = PlaylistStore.currentSong(this, scene);
            return song == null ? null : song.name;
        }
        if (PlaylistStore.loopMode(this, scene) == PlaylistStore.LOOP_LIST) {
            PlaylistStore.Song song = PlaylistStore.currentSong(this, scene);
            if (song != null && song.name != null && !song.name.isEmpty()) return song.name;
        }
        return MediaLibrary.activeName(this, MediaLibrary.TYPE_AUDIO, scene == PlaylistStore.SCENE_LOCK);
    }

    /** 当前场景的曲目是否来自歌单队列（决定走不走素材指针丢失兜底） */
    private boolean playlistSourced(int scene) {
        return PlaylistStore.slotPlaylist(this, scene) != null;
    }

    /** 用户此刻能不能看到本应用的界面（设置页/预览页在栈顶） */
    private boolean appIsVisible() {        try {
            ActivityManager.RunningAppProcessInfo ri = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(ri);
            /*
             * ★ 只认 FOREGROUND(100)。
             *   前台服务自己的进程常年是 VISIBLE/PERCEPTIBLE(200+)，按 200 判会把
             *   "服务在跑"误判成"用户正看着界面"，桌面音频就永远不出声。
             */
            return ri.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
        } catch (Throwable t) {
            return appForeground; // 拿不到实时值时才退回标记文件
        }
    }

    private void playIf(Slot s, String want, boolean should) {
        // 先把这个素材的倍速同步进来（每 tick 读一次 .speed，改了就地生效，不重载）
        applySpeedIfChanged(s);
        if (want == null || !want.equals(s.name)) {
            // 换素材 = 用户主动换歌，手动暂停作废
            if (want == null) {
                if (s.prepared) pause(s);
                s.wasShould = false;
                return;
            }
            // 永久坏文件：不重建播放器、不清 completed，保持停住，避免每 tick 重复兜底刷日志
            if (badFiles.contains(want)) {
                if (s.prepared) pause(s);
                s.completed = true;
                s.wasShould = should;
                return;
            }
            if (!audioFileExists(want)) {
                // 歌单里的文件被删了/没导过来：直接推进到下一首，不要留下空 name 显示“待命”
                badFiles.add(want);
                Log.w(TAG, "[audiohost] missing file " + want + " scene=" + s.scene);
                if (PlaylistStore.slotPlaylist(this, s.scene) != null) {
                    advanceInList(s, +1);
                    return;
                }
            }
            // PLAYER 槽换歌保留用户的暂停/播放状态；BGM 槽换素材回到未手动暂停。
            // load() 内部 release 会把 manualPaused 清掉，这里先记下、load 后给 player 恢复。
            boolean keepPause = s.manualPaused;
            boolean wantsPlay = s.playRequested;
            if (s.scene != PlaylistStore.SCENE_PLAYER) s.manualPaused = false;
            s.completed = false;
            s.wasShould = should;
            load(s, want);
            if (s.scene == PlaylistStore.SCENE_PLAYER) {
                s.manualPaused = keepPause && !wantsPlay;
                s.playRequested = false;
            }
            return;
        }

        /*
         * ★ "每次进入桌面/锁屏从头播放"（2026-11-22 用户要求）。
         *   以前 playIf 对同素材只 start(s)，播放头留在原地，息屏再亮屏就是续播。
         *   这里检测"上一 tick 不该响、这一 tick 该响"的跳变，强制回到 0；
         *   持续待在同一界面时不重复 seek，不打断正常播放。
         */
        boolean entered = should && !s.wasShould;
        if (entered && s.scene != PlaylistStore.SCENE_PLAYER) {
            if (s.completed) Log.i(TAG, "[audiohost] entered clears completed scene=" + s.scene);
            s.manualPaused = false;
            s.completed = false;
        }
        s.wasShould = should;

        if (!should) {
            pause(s);
            return;
        }
        if (s.manualPaused) return;
        if (!s.prepared) return; // 解码完成后回调里会按 shouldPlayNow 起播
        // Slot 层或 wav 层任一完成都算完成：feed 播完会 pause 轨，isPlayingNow 变 false，
        // 只看 Slot 层会把"播完停住"当掉线，start() 又从头重播，scanCompleted 永远抢不到。
        if (s.completed || (s.wav != null && s.wav.isCompleted())) {
            // 歌单循环档播完由 scanCompleted/完成回调切下一首，不在这里重播当前曲
            if (entered && loopMode(s) != PlaylistStore.LOOP_LIST) {
                Log.i(TAG, "[audiohost] completed restart scene=" + s.scene + " mode=" + loopMode(s));
                restartAtZero(s);
            }
            return;
        }
        if (!isPlayingNow(s)) {
            // 刚进入这一面：从 0 开始，不沿用上次播放头；运行中掉线只原位恢复
            if (entered) restartAtZero(s);
            else start(s);
        }
    }

    private void readScreen() {
        try {
            screenOn = ((PowerManager) getSystemService(Context.POWER_SERVICE)).isInteractive();
        } catch (Throwable ignored) {
        }
    }

    private void readKeyguard() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km == null) return;
            /*
             * ★ 两个判据取并集（2026-11-25，设备无关）。
             *   各 OEM/各 Android 版本上 isKeyguardLocked() 与 isDeviceLocked() 谁准不一定：
             *   实测 ColorOS/Android 16 锁屏亮屏时系统侧 isKeyguardShowing=true，
             *   但三方应用只拿到其中一个 API 的结果。任一个为真就按"锁屏显示中"处理，
             *   否则锁屏那一路会永远判成"不在锁屏"而一点声音都不出。
             */
            keyguardLocked = km.isKeyguardLocked() || km.isDeviceLocked();
        } catch (Throwable ignored) {
        }
    }

    /** 设置页正在试听（它自己起了播放器），这里让开，别叠成两份声音 */
    private boolean previewMuted() {
        try {
            File f = new File(MediaLibrary.dir(this), PREVIEW_MUTE);
            if (!f.exists()) return false;
            /*
             * 陈旧标记兜底：设置页被系统直接杀掉时来不及删这个文件，
             * 之后桌面会一直"以为在试听"而永远不响。超过 5 分钟一律作废。
             */
            return System.currentTimeMillis() - f.lastModified() < 5L * 60 * 1000;
        } catch (Throwable t) {
            return false;
        }
    }

    private void logState(boolean deskOn, boolean lockOn, String deskWant, String lockWant,
                          boolean mute, boolean deskShould, boolean lockShould) {
        String s = "deskOn=" + deskOn + " lockOn=" + lockOn
                + " deskName=" + deskWant + " lockName=" + lockWant
                + " screen=" + screenOn + " keyguard=" + keyguardLocked
                + " deskVisible=" + deskVisible + " previewMute=" + mute
                + " appFg=" + appForeground
                + " deskPlay=" + deskShould + " lockPlay=" + lockShould;
        if (!s.equals(lastState)) {
            lastState = s;
            Log.i(TAG, "[audiohost] " + s);
        }
    }

    /* ===================== 播放器 ===================== */

    /**
     * 换素材：开新播放器，解码放后台线程。
     *
     * 优先 WavLoopPlayer（AudioTrack 流式喂 PCM，循环无接缝，和壁纸那套同一实现）；
     * 解不了 PCM 的格式回退 MediaPlayer。解码期间条件可能变，装好时按当时条件决定要不要响。
     */
    private void load(Slot s, String name) {
        if (name == null || name.isEmpty()) {
            release(s);
            return;
        }
        // 软解兜底进行中：本轮不再重复发起 load，等后台结果回来
        if (s.softPending) return;
        // 已永久判定为坏文件：不建 MediaPlayer/WavLoopPlayer，直接走兜底
        if (badFiles.contains(name)) {
            handleBadFile(s, name);
            return;
        }
        // 单槽限流：冷却窗口内不再发起新的 load，防止未知错误重新打成重试风暴
        long now = System.currentTimeMillis();
        if (now - s.lastLoadAtMs < RETRY_COOLDOWN_MS) {
            dbg("load skip cooldown scene=" + s.scene + " name=" + name + " dt=" + (now - s.lastLoadAtMs));
            return;
        }
        s.lastLoadAtMs = now;

        release(s);
        s.name = name;
        s.completed = false;
        File f = new File(MediaLibrary.dir(this), name);
        if (!f.exists() || f.length() <= 0) {
            dbg("load file missing scene=" + s.scene + " name=" + name);
            s.name = null;
            return;
        }
        final File ff = f;
        final Slot slot = s;
        final int mode = loopMode(s);
        dbg("load start scene=" + s.scene + " name=" + name + " mode=" + mode + " size=" + f.length());
        // 统一走 WavLoopPlayer：MediaPlayer 在部分平台播不了 PCM WAV（-38），
        // 歌单循环此前依赖它的播完回调，一旦报错整条链都断。
        // 循环开关由 mode 决定：单曲循环无缝回绕；歌单循环只播一遍置 completed，
        // 交给 scanCompleted 切下一首。解不了 PCM 才回退 MediaPlayer。
        new Thread(() -> {
            WavLoopPlayer w = new WavLoopPlayer();
            boolean ok = false;
            Throwable err = null;
            try {
                ok = w.open(ff, getCacheDir());
                if (ok) {
                    w.setQuality(MediaLibrary.effectiveAudioQualityOf(this, name));
                    ok = w.prepare();
                }
            } catch (Throwable t) {
                err = t;
                Log.w(TAG, "[audiohost] decode fail " + t);
            }
            final boolean done = ok;
            final String errMsg = err == null ? "" : (err.getClass().getSimpleName() + ":" + err.getMessage());
            dbg("decode scene=" + s.scene + " name=" + name + " done=" + done + " err=" + errMsg);
            handler.post(() -> {
                if (destroyed || !ff.getName().equals(slot.name)) {
                    w.close();
                    return;
                }
                if (done) {
                    slot.wav = w;
                    slot.prepared = true;
                    slot.vol = -1;
                    slot.speed = -1f;
                    // 循环档按当前场景：仅单曲循环让 wav 内部回绕；歌单循环播完交完成逻辑切歌
                    w.setLooping(mode == PlaylistStore.LOOP_ONE);
                    applyVolumeIfChanged(slot); // 新播放器内部 gain 是满值，必须强制套一次
                    applySpeedIfChanged(slot);  // 同理，新轨默认 1×，要把素材速度套上
                    if (shouldPlayNow(slot) && !slot.manualPaused) {
                        try { w.play(); } catch (Throwable ignored) { }
                        slot.wasShould = true;
                    } else {
                        slot.wasShould = false;
                    }
                    Log.i(TAG, "[audiohost] pcm-loop load " + ff.getName()
                            + " lock=" + slot.lock + " mode=" + mode);
                    dbg("wav attached scene=" + slot.scene + " name=" + ff.getName()
                            + " shouldNow=" + shouldPlayNow(slot) + " manualPaused=" + slot.manualPaused);
                } else {
                    w.close();
                    dbg("wav fail -> MediaPlayer scene=" + slot.scene + " name=" + ff.getName());
                    loadMediaPlayer(slot, ff);
                }
            });
        }, "audiohost-decode").start();
    }

    /** 此刻的条件，这一路该不该出声 */
    private boolean shouldPlayNow(Slot s) {
        if (s.name == null) return false;
        // PLAYER 纯音乐槽：绕过 screenOn/keyguard/AudioTrack.isOn/设置页可见/桌面可见等全部场景门控，
        // 出声与否只由 manualPaused 控制。
        if (s.scene == PlaylistStore.SCENE_PLAYER) return true;
        if (previewMuted()) return false;
        readScreen();
        readKeyguard();
        if (!screenOn) return false;
        if (s.lock) {
            /*
             * ★ 锁屏 BGM 绑锁屏（v3.40.4，用户确认：桌面绑桌面、锁屏绑锁屏）。
             *   必须本 App 壁纸真的在出帧才出声：锁屏槽在画，或桌面槽在画
             *   （ColorOS 上桌面/锁屏共用一份壁纸，只有桌面槽有心跳），
             *   否则壁纸已被换回系统图，就不该还有 BGM。
             */
            return keyguardLocked && AudioTrack.isOn(this, true)
                    && (oursWallpaperDrawing(true) || oursWallpaperDrawing(false)
                        || wallpaperSharedRunning());
        }
        // 锁屏只放锁屏那一路：桌面音频在这里必须闭嘴，否则会和锁屏音轨叠在一起
        if (keyguardLocked) return false;
        /*
         * ★ 桌面 BGM 绑桌面（v3.40.4）。以 renderBeat 为准，不看 deskVisible ——
         *   ColorOS 上壁纸服务根本不上报这个标记，恒为 false，
         *   照它判定会让桌面 BGM 永远不出声。
         *   壁纸停画（被别的应用挡住 / 被换回系统图）心跳就不再更新，
         *   15 秒内自然停声，不会在别的 App 里继续放。
         */
        if (!AudioTrack.isOn(this, false)) return false;
        if (AppUiState.isSettingsVisible()) return false;
        return oursWallpaperDrawing(false);
    }

    /**
     * 本 App 的视频/动图壁纸是否真的在对应槽出帧。
     * 15 秒和设置页 slotService() 的 renderBeat 判据一致：
     * 没有引擎、引擎被换下、或壁纸不可见停止绘制，都会在 15 秒内变成 false。
     */
    private boolean oursWallpaperDrawing(boolean lock) {
        long now = System.currentTimeMillis();
        /*
         * 统一 VideoEngine 之后，实际承载 GIF 的仍然是 VideoWallpaperService：
         * 服务心跳写在 video_svc，画面心跳却按 loadedKind 写在 gif_render。
         * 旧代码要求"同一类型的服务心跳 + 画面心跳"成对成立，视频服务画 GIF 时
         * 两边永远对不上，BGM 就被判成"壁纸没在画"而一直不出声。
         * 这里只看这一槽有没有任一壁纸服务活着，以及任一引擎最近是否真的出过帧。
         */
        boolean serviceAlive = MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, lock)
                || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, lock);
        long lastRender = Math.max(
                MediaLibrary.renderBeatMs(this, MediaLibrary.TYPE_VIDEO, lock),
                MediaLibrary.renderBeatMs(this, MediaLibrary.TYPE_GIF, lock));
        return serviceAlive && now - lastRender < 15000;
    }

    /**
     * 桌面和锁屏是不是共用同一份「本应用的动态壁纸」（which=3），且这份壁纸的服务还活着。
     *
     * 共用一份时系统只起一个引擎实例（getWallpaperFlags() == 3），
     * 它的心跳只写在桌面槽，锁屏那一路在本进程里看不到任何心跳 ——
     * 不能因此认定"锁屏没有壁纸底座"。
     */
    private boolean wallpaperSharedRunning() {
        try {
            android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(this);
            int sid = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM);
            int lid = wm.getWallpaperId(android.app.WallpaperManager.FLAG_LOCK);
            /*
             * id 不同 = 桌面和锁屏各是一份，不能互相顶替。
             * lid <= 0：系统根本不维护独立锁屏壁纸（ColorOS 就是这样，FLAG_LOCK 恒 -1），
             * 桌面上那份壁纸就是锁屏看到的同一份，属于"共用"。
             */
            if (sid <= 0) return false;
            if (lid > 0 && sid != lid) return false;
            android.app.WallpaperInfo info = wm.getWallpaperInfo();
            /*
             * ColorOS 上 getWallpaperInfo() 会返回 null（拿不到当前壁纸组件），
             * 不能因此否掉"共用"判断 —— 下面用本类服务心跳做证据，
             * 壁纸被换回系统图时心跳 12 秒内就会过期，同样安全。
             */
            if (info != null && !getPackageName().equals(info.getPackageName())) return false;
            return MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, false)
                    || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, false)
                    || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, true)
                    || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, true);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 兜底：解不了 PCM 的格式仍用 MediaPlayer（循环点有极小间隙） */
    private void loadMediaPlayer(Slot s, File f) {
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            // 单曲循环才让 MediaPlayer 内部回绕；播完即停 / 歌单循环都播一遍就交回完成逻辑
            mp.setLooping(loopMode(s) == PlaylistStore.LOOP_ONE);
            mp.setDataSource(f.getAbsolutePath());
            final Slot slot = s;
            mp.setOnPreparedListener(m -> {
                boolean wantsPlay = slot.playRequested;
                slot.playRequested = false;
                if (wantsPlay) slot.manualPaused = false;
                slot.prepared = true;
                slot.completed = false;
                slot.vol = -1;
                slot.speed = -1f;
                applyVolumeIfChanged(slot);
                applySpeedIfChanged(slot);
                int dur = -1;
                try { dur = m.getDuration(); } catch (Throwable ignored) { }
                dbg("mp prepared scene=" + slot.scene + " name=" + slot.name
                        + " dur=" + dur + " shouldNow=" + shouldPlayNow(slot)
                        + " manualPaused=" + slot.manualPaused);
                if (shouldPlayNow(slot) && !slot.manualPaused) {
                    try {
                        m.start();
                        dbg("mp started scene=" + slot.scene + " name=" + slot.name);
                    } catch (Throwable ignored) { }
                    slot.wasShould = true;
                } else {
                    slot.wasShould = false;
                }
            });
            mp.setOnCompletionListener(m -> onTrackCompleted(slot));
            mp.setOnErrorListener((m, what, extra) -> {
                String nm = slot.name;
                Log.w(TAG, "[audiohost] player error " + what + "/" + extra
                        + " scene=" + slot.scene);
                dbg("mp error scene=" + slot.scene + " name=" + nm + " what=" + what + " extra=" + extra);
                recordFailure(nm);
                release(slot);
                handleDecodeFailure(slot, nm);
                return true;
            });
            mp.prepareAsync();
            s.player = mp;
            Log.i(TAG, "[audiohost] load " + f.getName() + " lock=" + s.lock);
        } catch (Throwable t) {
            Log.w(TAG, "[audiohost] load fail " + t);
            dbg("mp load fail scene=" + s.scene + " name=" + f.getName() + " err="
                    + t.getClass().getSimpleName() + ":" + t.getMessage());
            recordFailure(s.name);
            release(s);
            handleDecodeFailure(s, s.name);
        }
    }

    /** 当前槽的循环规则由歌单是否挂载决定：挂了歌单=歌单循环，否则=单曲循环 */
    private int loopMode(Slot s) {
        return PlaylistStore.loopMode(this, s.scene);
    }

    /**
     * 一首播完：歌单循环档推进到下一首（末尾自动回第一首）；播完即停档保持停住；
     * 单曲循环档内部回绕，正常不会走到这里。完成态先落标记，看门狗不会把它当掉线重启。
     */
    private void onTrackCompleted(Slot slot) {
        slot.completed = true;
        Log.i(TAG, "[audiohost] track completed scene=" + slot.scene
                + " mode=" + PlaylistStore.loopMode(this, slot.scene));
        if (PlaylistStore.loopMode(this, slot.scene) == PlaylistStore.LOOP_LIST) {
            advanceInList(slot, +1);
        }
        writeAudioState();
    }

    /** 记录一次解码失败：计数到第 2 次失败会先走软解兜底，软解也失败才永久进坏文件表 */
    private void recordFailure(String name) {
        if (name == null || name.isEmpty()) return;
        int n = failCount.getOrDefault(name, 0) + 1;
        failCount.put(name, n);
    }

    /**
     * 解码失败后的兜底链：
     *   首次失败 → 冷却限流后允许再试一次；
     *   第二次 MediaPlayer 失败 → 后台软解一次（SoftAudioDecoder）；
     *   软解也失败 → 才进坏文件表停住。
     */
    private void handleDecodeFailure(Slot s, String name) {
        if (name == null || name.isEmpty()) return;
        if (badFiles.contains(name)) {
            handleBadFile(s, name);
            return;
        }
        int n = failCount.getOrDefault(name, 0);
        if (n < 2) return;
        attemptSoftDecode(s, name);
    }

    /** 后台软解兜底：成功用 WavLoopPlayer 加载解码 wav；失败才判坏文件 */
    private void attemptSoftDecode(Slot s, String name) {
        if (s.softPending) return;
        s.softPending = true;
        final Slot slot = s;
        final String nm = name;
        final int myGen = s.gen;
        new Thread(() -> {
            File wav = null;
            try {
                File src = new File(MediaLibrary.dir(AudioHostService.this), nm);
                wav = SoftAudioDecoder.decode(AudioHostService.this, nm, src);
            } catch (Throwable t) {
                Log.w(TAG, "[softdec] fail " + nm + " " + t);
                wav = null;
            }
            final File decoded = wav;
            handler.post(() -> {
                slot.softPending = false;
                // 销毁 / 槽位已被释放换走（gen 变化）：丢弃这次软解结果
                if (destroyed || slot.gen != myGen) return;
                if (slot.name != null && !nm.equals(slot.name)) return;
                if (decoded != null) {
                    Log.i(TAG, "[audiohost] softdec ok " + nm + " -> " + decoded.getName());
                    loadSoftWav(slot, decoded, nm);
                } else {
                    badFiles.add(nm);
                    handleBadFile(slot, nm);
                }
            });
        }, "audiohost-softdec").start();
    }

    /**
     * 加载软解出来的 wav 到 WavLoopPlayer（复用现有音量/倍速/循环/seek 路径）。
     * slot.name 仍保留原始素材名，音量/倍速/标签都按原始素材查；实际播放文件是 decoded。
     */
    private void loadSoftWav(Slot slot, File decoded, String originalName) {
        boolean keepPause = slot.manualPaused;
        release(slot);
        slot.name = originalName;
        slot.completed = false;
        final File ff = decoded;
        final Slot s = slot;
        new Thread(() -> {
            WavLoopPlayer w = new WavLoopPlayer();
            boolean ok = false;
            try {
                ok = w.open(ff, getCacheDir());
                if (ok) {
                    w.setQuality(MediaLibrary.effectiveAudioQualityOf(AudioHostService.this, originalName));
                    ok = w.prepare();
                }
            } catch (Throwable t) {
                Log.w(TAG, "[audiohost] softdec wav load fail " + t);
            }
            final boolean done = ok;
            handler.post(() -> {
                if (destroyed || !originalName.equals(s.name)) {
                    w.close();
                    return;
                }
                if (done) {
                    boolean wantsPlay = s.playRequested;
                    s.playRequested = false;
                    s.manualPaused = keepPause && !wantsPlay;
                    s.wav = w;
                    s.prepared = true;
                    s.vol = -1;
                    s.speed = -1f;
                    // 循环档按当前场景：仅单曲循环让 wav 内部回绕；其余档播完交完成逻辑切歌/停住
                    w.setLooping(loopMode(s) == PlaylistStore.LOOP_ONE);
                    applyVolumeIfChanged(s);
                    applySpeedIfChanged(s);
                    if (shouldPlayNow(s) && !s.manualPaused) {
                        try { w.play(); } catch (Throwable ignored) { }
                        s.wasShould = true;
                    } else {
                        s.wasShould = false;
                    }
                    Log.i(TAG, "[audiohost] softdec wav ready " + originalName
                            + " -> " + ff.getName() + " scene=" + s.scene);
                } else {
                    w.close();
                    // 软解产物也播不了：判坏文件停住
                    badFiles.add(originalName);
                    handleBadFile(s, originalName);
                }
            });
        }, "audiohost-decode").start();
    }

    /**
     * 永久坏文件兜底：停掉该槽并落 completed（看门狗不再重启）；
     * 挂了歌单就尝试换下一首（advanceInList 内部跳过坏文件，最多一圈）；
     * 没歌单或整圈全坏 → 停住并打明确 warn。
     */
    private void handleBadFile(Slot s, String name) {
        release(s);
        s.completed = true;
        Log.w(TAG, "[audiohost] bad file skipped " + name + " scene=" + s.scene);
        if (PlaylistStore.slotPlaylist(this, s.scene) != null) {
            advanceInList(s, +1);
        }
        writeAudioState();
    }

    private boolean audioFileExists(String name) {
        if (name == null || name.isEmpty()) return false;
        File f = new File(MediaLibrary.dir(this), name);
        return f.exists() && f.length() > 0;
    }

    /**
     * 在当前槽挂载的歌单队列内切歌。没挂歌单就安全返回，绝不退化成遍历素材库；
     * 跳过坏文件，最多沿队列找一圈；整圈全坏则停住。保留用户手动暂停状态。
     */
    private void advanceInList(Slot s, int dir) {
        PlaylistStore.Playlist pl = PlaylistStore.slotPlaylist(this, s.scene);
        Log.i(TAG, "[audiohost] advance scene=" + s.scene + " pl=" + (pl == null ? "null" : pl.id));
        if (pl == null) return;
        int size = pl.size();
        if (size <= 0) return;
        boolean keepPause = s.manualPaused;
        for (int i = 0; i < size; i++) {
            PlaylistStore.Song next = PlaylistStore.step(this, s.scene, dir);
            if (next == null || next.name == null || next.name.isEmpty()) break;
            if (badFiles.contains(next.name)) continue; // 坏文件跳过，继续找下一首
            if (!audioFileExists(next.name)) {
                // 歌单留下的是已删除/没导过来的文件名：跳过，不能让 player.name 变空
                badFiles.add(next.name);
                Log.w(TAG, "[audiohost] playlist missing file skipped " + next.name
                        + " scene=" + s.scene);
                continue;
            }
            load(s, next.name);
            s.manualPaused = keepPause;
            return;
        }
        // 整圈都是坏文件：停住，completed 落标记，看门狗不重启
        release(s);
        s.completed = true;
        Log.w(TAG, "[audiohost] playlist all bad, stop scene=" + s.scene);
        writeAudioState();
    }

    private boolean isPlayingNow(Slot s) {
        try {
            if (s.wav != null) return s.wav.isPlaying();
            return s.player != null && s.player.isPlaying();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 回到 0 并立刻播（每次进入桌面/锁屏、手动重播都用它） */
    private void restartAtZero(Slot s) {
        if (!s.prepared) return;
        Log.i(TAG, "[audiohost] restartAtZero scene=" + s.scene + " name=" + s.name);
        s.completed = false;
        s.manualPaused = false;
        try {
            if (s.wav != null) {
                applyVolumeIfChanged(s);
                s.wav.seekToMs(0);
                s.wav.play();
                dbg("restartAtZero ok scene=" + s.scene + " name=" + s.name
                        + " playing=" + s.wav.isPlaying());
                return;
            }
            if (s.player != null) {
                applyVolumeIfChanged(s);
                s.player.seekTo(0);
                s.player.start();
            }
        } catch (Throwable t) {
            dbg("restartAtZero fail scene=" + s.scene + " name=" + s.name + " err="
                    + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    private void start(Slot s) {
        if (!s.prepared) return;
        try {
            if (s.wav != null) {
                if (!s.wav.isPlaying()) {
                    applyVolumeIfChanged(s);
                    s.wav.play();
                    dbg("start ok scene=" + s.scene + " name=" + s.name
                            + " playing=" + s.wav.isPlaying());
                }
                return;
            }
            if (s.player != null && !s.player.isPlaying()) {
                applyVolumeIfChanged(s);
                s.player.start();
            }
        } catch (Throwable t) {
            dbg("start fail scene=" + s.scene + " name=" + s.name + " err="
                    + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    private void pause(Slot s) {
        // 不依赖 prepared：哪怕标记被重置弄脏，只要还有活着的播放器就先停住，避免两路叠音
        try {
            if (s.wav != null) {
                if (s.wav.isPlaying()) s.wav.pause();
                return;
            }
            if (s.player != null && s.player.isPlaying()) s.player.pause();
        } catch (Throwable ignored) {
        }
    }

    private void release(Slot s) {
        s.prepared = false;
        WavLoopPlayer w = s.wav;
        s.wav = null;
        if (w != null) w.close();
        MediaPlayer mp = s.player;
        s.player = null;
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) { }
            try { mp.release(); } catch (Throwable ignored) { }
        }
        s.name = null;
        s.vol = -1;
        s.speed = -1f;
        s.wasShould = false;
        s.manualPaused = false;
        s.playRequested = false;
        s.completed = false;
        s.softPending = false;
        s.gen++;
    }

    /** 每 tick 读一次该素材的倍速文件，变了才下发（不重新解码） */
    private void applySpeedIfChanged(Slot s) {
        if (s.name == null) return;
        if (s.wav == null && s.player == null) return;
        float sp = MediaLibrary.speedOf(this, s.name);
        if (Math.abs(sp - s.speed) <= 0.01f) return;
        s.speed = sp;
        Log.i(TAG, "[audiohost] speed " + sp + "x " + s.name + " lock=" + s.lock);
        try {
            if (s.wav != null) s.wav.setSpeed(sp);
        } catch (Throwable ignored) {
        }
        try {
            if (s.player != null) {
                boolean playing = s.player.isPlaying();
                MediaPlayerHelper.applySpeedKeepingState(s.player, sp, playing);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 每 tick 读一次音量文件，变了才下发（不重新解码、不碰系统媒体音量）。
     * 音量只取该曲目素材自己的 .volume（未设置固定 100），不再有全局默认音量兜底，
     * 也不拿全局音量再乘一次；每条素材的音量在设置页单独调。
     */
    private void applyVolumeIfChanged(Slot s) {
        if (s.wav == null && s.player == null) return;
        int v = (s.name == null || s.name.isEmpty())
                ? 100
                : MediaLibrary.effectiveVolumeOf(this, s.name);
        if (v < 0) v = 0;
        if (v > 100) v = 100;
        if (v == s.vol) return;
        s.vol = v;
        // 用户要求：整体声音砍掉 1/4（每一档都只有原来的 3/4），故统一乘 0.75。
        // 不再做"抵消系统音量"的补偿：App 增益只按 0..100% 走，
        // 系统媒体音量怎么调就怎么变，这是用户明确选择的行为。
        float gain = v / 100f * 0.75f;
        try {
            if (s.wav != null) s.wav.setGain(gain);
        } catch (Throwable ignored) {
        }
        try {
            if (s.player != null) {
                s.player.setVolume(gain, gain);
            }
        } catch (Throwable ignored) {
        }
    }

    /* ===================== 悬浮球控制 / 进度上报 ===================== */

    private void writeAudioState() {
        try {
            JSONObject root = new JSONObject();
            boolean enabled = AudioMode.isPlayerEnabled(this);
            root.put("mode", enabled ? AudioMode.MODE_PLAYER : AudioMode.MODE_BGM);
            root.put("keyguard", keyguardLocked);
            // 只读状态输出：桌面壁纸是否可见（供悬浮球按 BGM 门控决定显隐），不参与本服务门控
            root.put("deskVisible", deskVisible);
            root.put("desk", slotJson(desk));
            root.put("lock", slotJson(lock));
            // 启用播放器时额外给面板一个 player 对象；BGM 模式下面板只读 desk/lock
            if (enabled) root.put("player", slotJson(player));
            PlaybackState.writeAudio(this, root);
        } catch (Throwable ignored) {
        }
    }

    private JSONObject slotJson(Slot s) throws Exception {
        JSONObject o = new JSONObject();
        String name = s.name == null ? "" : s.name;
        o.put("name", name);
        o.put("label", PlaybackState.label(this, name));
        // 播放器槽没有"声音开关"概念：on 固定 false，面板也不显示开关文案；BGM 槽保留开关兜底
        o.put("on", s.scene == PlaylistStore.SCENE_PLAYER ? false : AudioTrack.isOn(this, s.lock));
        // 循环规则随歌单挂载自动决定：1=单曲循环 2=歌单循环；loop 布尔保留给旧读取方
        int mode = loopMode(s);
        o.put("loopMode", mode);
        o.put("loop", true);
        // 歌单队列信息：没挂歌单时 playlist 为空串、index/count 为 0、hasPlaylist=false
        PlaylistStore.Playlist pl = PlaylistStore.slotPlaylist(this, s.scene);
        String plName = "";
        int plIndex = 0, plCount = 0;
        if (pl != null) {
            plName = pl.name;
            plCount = pl.size();
            int idx = PlaylistStore.slotIndex(this, s.scene);
            if (idx < 0 || idx >= plCount) idx = 0;
            plIndex = idx + 1;
        }
        o.put("playlist", plName);
        o.put("playlistIndex", plIndex);
        o.put("playlistCount", plCount);
        o.put("hasPlaylist", pl != null && plCount > 0);
        o.put("playing", isPlayingNow(s));
        o.put("paused", s.manualPaused);
        o.put("prepared", s.prepared);
        o.put("completed", s.completed);
        o.put("vol", Math.max(0, s.vol));
        long pos = 0;
        long dur = 0;
        try {
            if (s.wav != null) {
                pos = s.wav.positionMs();
                dur = s.wav.durationMs();
            } else if (s.player != null) {
                pos = s.player.getCurrentPosition();
                dur = s.player.getDuration();
            }
        } catch (Throwable ignored) {
        }
        o.put("pos", Math.max(0, pos));
        o.put("dur", Math.max(0, dur));
        return o;
    }

    /**
     * 悬浮球/播放器面板发来的音频命令。
     * 只做线程安全的播放器调用，真正的状态判定仍由 sync() 每 tick 兜底。
     */
    private void controlAudio(boolean lock, String cmd, long ms) {
        // 路由：播放器启用时所有命令走 player 槽，忽略 EXTRA_LOCK 的桌面/锁屏含义；
        // BGM 模式才按 EXTRA_LOCK 定位 desk/lock。
        Slot s = AudioMode.isPlayerEnabled(this) ? player : (lock ? this.lock : desk);
        if (cmd == null) return;
        try {
            if (PlaybackState.CMD_PAUSE.equals(cmd)) {
                s.manualPaused = true;
                s.playRequested = false;
                pause(s);
            } else if (PlaybackState.CMD_PLAY.equals(cmd)) {
                s.manualPaused = false;
                s.playRequested = true;
                if (s.completed) restartAtZero(s);
                else start(s);
            } else if (PlaybackState.CMD_RESTART.equals(cmd)) {
                restartAtZero(s);
            } else if (PlaybackState.CMD_SEEK.equals(cmd)) {
                if (s.wav != null) s.wav.seekToMs(ms);
                else if (s.player != null) s.player.seekTo((int) Math.max(0, ms));
                s.completed = false;
            } else if (PlaybackState.CMD_PREV.equals(cmd)) {
                // 通知栏/悬浮球点上一首：即使用户刚暂停过，也直接切到上一首并开始播
                s.manualPaused = false;
                s.playRequested = true;
                s.lastLoadAtMs = 0;
                advanceInList(s, -1);
            } else if (PlaybackState.CMD_NEXT.equals(cmd)) {
                s.manualPaused = false;
                s.playRequested = true;
                s.lastLoadAtMs = 0;
                advanceInList(s, +1);
            } else if (PlaybackState.CMD_RELOAD.equals(cmd)) {
                // 单曲 / 歌单来源切换后重建这一路：让 MediaPlayer / Wav 的循环开关与当前来源一致
                rebuildLoop(s);
            }
            writeAudioState();
            boolean playerMode = AudioMode.isPlayerEnabled(this);
            updateMediaSession(playerMode);
            updateNotification(playerMode);
        } catch (Throwable t) {
            Log.w(TAG, "[audiohost] control " + cmd + " fail " + t);
        }
    }

    /** 播放来源变了（单曲 ↔ 歌单）：按当前指针重建该槽，保留手动暂停状态 */
    private void rebuildLoop(Slot s) {
        String want = activeWant(s.scene);
        boolean keepPause = s.manualPaused;
        release(s);
        if (want != null && !want.isEmpty()) {
            load(s, want);
            s.manualPaused = keepPause;
        }
        writeAudioState();
    }

    /* ===================== 屏幕与锁屏 ===================== */

    private void registerReceivers() {
        readScreen();
        readKeyguard();
        appForeground = MediaLibrary.readSettingInt(this, KEY_APP_FG, 0) != 0;

        // 两个接收器各管各的广播：以前共用一个 filter，每条广播两个接收器都会跑一遍，白费
        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_USER_PRESENT);

        screenRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String a = intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(a)) {
                    readScreen();
                    readKeyguard();
                    sync();
                } else if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                    screenOn = false;
                    keyguardLocked = true;
                    sync();
                } else if (Intent.ACTION_USER_PRESENT.equals(a)) {
                    // 解锁：锁屏音频要立刻闭嘴，不等 tick
                    readKeyguard();
                    sync();
                }
            }
        };

        // 同应用控制通道：设置页前后台、壁纸可见性，都走广播，立刻响应
        IntentFilter ctrlFilter = new IntentFilter();
        ctrlFilter.addAction(ACTION_APP_FG);
        ctrlFilter.addAction(ACTION_APP_BG);
        ctrlFilter.addAction(ACTION_DESK_VIS);
        ctrlFilter.addAction(MediaLibrary.ACTION_MATERIAL_RESET);
        ctrlFilter.addAction(PlaybackState.ACTION_AUDIO_CMD);
        ctrlFilter.addAction(AudioMode.ACTION_MODE_CHANGED);

        ctrlRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String a = intent.getAction();
                if (ACTION_APP_FG.equals(a)) {
                    appForeground = true;
                    // 播放器启用时 BGM 本就关闭、player 槽绕过应用前台门控：这里两路都不暂停
                    if (!AudioMode.isPlayerEnabled(context)) {
                        pause(desk);
                        pause(lock);
                    }
                    Log.i(TAG, "[audiohost] app foreground, pause now");
                } else if (AudioMode.ACTION_MODE_CHANGED.equals(a)) {
                    // 开关切换：立刻 sync，内部先 teardownAll 停旧、再按新状态建，不等 tick
                    Log.i(TAG, "[audiohost] mode changed broadcast, immediate sync");
                    sync();
                } else if (ACTION_APP_BG.equals(a)) {
                    appForeground = false;
                    sync();
                } else if (ACTION_DESK_VIS.equals(a)) {
                    deskVisible = intent.getBooleanExtra(EXTRA_VISIBLE, true);
                    sync();
                } else if (MediaLibrary.ACTION_MATERIAL_RESET.equals(a)) {
                    /*
                     * 任一槽换了素材：立刻 sync 一次。
                     * sync 里读到 _reset_at 变新 → 两路播放器都置空重建，
                     * 从 0 开始，和视频那一路同一时刻起播（不再等 800ms 的 tick）。
                     */
                    Log.i(TAG, "[audiohost] material reset, immediate sync");
                    sync();
                } else if (PlaybackState.ACTION_AUDIO_CMD.equals(a)) {
                    String cmd = intent.getStringExtra(PlaybackState.EXTRA_CMD);
                    long ms = intent.getLongExtra(PlaybackState.EXTRA_MS, 0);
                    boolean lockSlot = intent.getBooleanExtra(PlaybackState.EXTRA_LOCK, false);
                    // 该路 BGM 被手动停止：忽略这条命令，别把声音拉回来
                    if (!AudioMode.isPlayerEnabled(context)
                            && (lockSlot ? AudioMode.isBgmStoppedLock(context)
                                         : AudioMode.isBgmStoppedDesk(context))) {
                        Log.i(TAG, "[audiohost] bgm stopped, ignore audio cmd " + cmd);
                        return;
                    }
                    controlAudio(lockSlot, cmd, ms);
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenRx, screenFilter, Context.RECEIVER_NOT_EXPORTED);
                registerReceiver(ctrlRx, ctrlFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenRx, screenFilter);
                registerReceiver(ctrlRx, ctrlFilter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "[audiohost] register fail " + t);
        }
    }

    private void unregisterReceivers() {
        if (screenRx != null) {
            try { unregisterReceiver(screenRx); } catch (Throwable ignored) { }
            screenRx = null;
        }
        // ★ 以前只注销了 screenRx，ctrlRx 留在系统里 —— 服务销毁后广播还会打到
        //   已经死掉的接收器上，既漏内存也可能在重启时重复响应
        if (ctrlRx != null) {
            try { unregisterReceiver(ctrlRx); } catch (Throwable ignored) { }
            ctrlRx = null;
        }
    }

    /* ===================== 媒体会话 / 通知栏播放器 ===================== */

    private void initMediaSession() {
        try {
            mediaSession = new MediaSession(this, "LiveWallPlayer");
            mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() {
                    controlAudio(false, PlaybackState.CMD_PLAY, 0);
                }
                @Override public void onPause() {
                    controlAudio(false, PlaybackState.CMD_PAUSE, 0);
                }
                @Override public void onSkipToNext() {
                    controlAudio(false, PlaybackState.CMD_NEXT, 0);
                }
                @Override public void onSkipToPrevious() {
                    controlAudio(false, PlaybackState.CMD_PREV, 0);
                }
                @Override public void onSeekTo(long pos) {
                    controlAudio(false, PlaybackState.CMD_SEEK, pos);
                }
                @Override public void onStop() {
                    controlAudio(false, PlaybackState.CMD_PAUSE, 0);
                }
            });
            mediaSession.setActive(false);
        } catch (Throwable t) {
            mediaSession = null;
            Log.w(TAG, "[media] session init fail " + t);
        }
    }

    /** 把 player 槽的曲目/进度/播放态同步给系统媒体会话；BGM 模式则停用会话 */
    private void updateMediaSession(boolean playerMode) {
        if (mediaSession == null) return;
        try {
            if (!playerMode || player.name == null) {
                mediaSession.setActive(false);
                return;
            }
            long pos = 0, dur = 0;
            try {
                if (player.wav != null) {
                    pos = player.wav.positionMs();
                    dur = player.wav.durationMs();
                } else if (player.player != null) {
                    pos = player.player.getCurrentPosition();
                    dur = player.player.getDuration();
                }
            } catch (Throwable ignored) {
            }
            String title = PlaybackState.label(this, player.name);
            String album = "";
            try {
                PlaylistStore.Playlist pl = PlaylistStore.slotPlaylist(this, PlaylistStore.SCENE_PLAYER);
                if (pl != null) album = pl.name;
            } catch (Throwable ignored) {
            }
            MediaMetadata md = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "流影")
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, Math.max(0, dur))
                    .build();
            mediaSession.setMetadata(md);

            boolean playing = player.prepared && isPlayingNow(player)
                    && !player.manualPaused && !player.completed;
            int state = playing
                    ? android.media.session.PlaybackState.STATE_PLAYING
                    : android.media.session.PlaybackState.STATE_PAUSED;
            long actions = android.media.session.PlaybackState.ACTION_PLAY
                    | android.media.session.PlaybackState.ACTION_PAUSE
                    | android.media.session.PlaybackState.ACTION_PLAY_PAUSE
                    | android.media.session.PlaybackState.ACTION_SEEK_TO
                    | android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT
                    | android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS;
            mediaSession.setPlaybackState(new android.media.session.PlaybackState.Builder()
                    .setActions(actions)
                    .setState(state, Math.max(0, pos), 1f)
                    .build());
            mediaSession.setActive(true);
        } catch (Throwable t) {
            Log.w(TAG, "[media] state fail " + t);
        }
    }

    private PendingIntent mediaActionIntent(String cmd, int requestCode) {
        Intent i = new Intent(this, AudioHostService.class);
        i.setAction(ACTION_MEDIA_CMD);
        i.putExtra(EXTRA_MEDIA_CMD, cmd);
        return PendingIntent.getService(this, requestCode, i,
                Build.VERSION.SDK_INT >= 23
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification(boolean playerMode) {
        Intent open = new Intent(this, SettingsActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 100, open,
                Build.VERSION.SDK_INT >= 23
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);

        boolean hasTrack = playerMode && player.name != null;
        boolean playing = hasTrack && isPlayingNow(player)
                && !player.manualPaused && !player.completed;
        String title = hasTrack ? PlaybackState.label(this, player.name) : "壁纸音频";
        String sub;
        if (hasTrack) {
            sub = (playing ? "正在播放" : "已暂停") + " · 流影";
            try {
                PlaylistStore.Playlist pl = PlaylistStore.slotPlaylist(this, PlaylistStore.SCENE_PLAYER);
                if (pl != null) {
                    int idx = PlaylistStore.slotIndex(this, PlaylistStore.SCENE_PLAYER);
                    if (idx >= 0 && pl.size() > 0) sub = pl.name + " · " + (idx + 1) + "/" + pl.size()
                            + (playing ? " · 正在播放" : " · 已暂停");
                }
            } catch (Throwable ignored) {
            }
        } else {
            sub = "桌面/锁屏壁纸音频待命";
        }

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(sub)
                .setContentIntent(pi)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC);

        if (hasTrack && mediaSession != null) {
            Notification.Action prev = new Notification.Action.Builder(
                    android.R.drawable.ic_media_previous, "上一首",
                    mediaActionIntent(MEDIA_CMD_PREV, 201)).build();
            Notification.Action toggle = new Notification.Action.Builder(
                    playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                    playing ? "暂停" : "播放",
                    mediaActionIntent(MEDIA_CMD_TOGGLE, 202)).build();
            Notification.Action next = new Notification.Action.Builder(
                    android.R.drawable.ic_media_next, "下一首",
                    mediaActionIntent(MEDIA_CMD_NEXT, 203)).build();
            b.addAction(prev).addAction(toggle).addAction(next);
            b.setStyle(new Notification.MediaStyle()
                    .setMediaSession(mediaSession.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }
        return b.build();
    }

    private void updateNotification(boolean playerMode) {
        try {
            boolean hasTrack = playerMode && player.name != null;
            boolean playing = hasTrack && isPlayingNow(player)
                    && !player.manualPaused && !player.completed;
            String key = playerMode + "|" + (player.name == null ? "" : player.name)
                    + "|" + playing + "|" + player.manualPaused + "|" + player.completed;
            if (key.equals(lastNotifKey)) return;
            lastNotifKey = key;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(playerMode));
        } catch (Throwable t) {
            Log.w(TAG, "[media] notify fail " + t);
        }
    }

    /* ===================== 前台通知 ===================== */

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    "壁纸音频", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    private void goForeground() {
        Notification n = buildNotification(false);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "[audiohost] startForeground fail " + t);
            // 前台化失败就别裸跑：Android 12+ 会在几秒内直接杀进程并抛 RemoteServiceException
            stopSelf();
        }
    }
}
