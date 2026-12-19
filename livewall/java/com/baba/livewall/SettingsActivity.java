package com.baba.livewall;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.EditText;
import android.app.WallpaperManager;
import android.app.WallpaperInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * 设置界面。
 *
 * 核心交互：
 *   1. 素材库：可保存多个视频/动图，列表点选切换，不用重复导入，可删除
 *   2. 重复点击拦截：已经是当前壁纸就直接提示"已成功，无需重复设置"，不再打开预览页
 *   3. 恢复系统壁纸：随时能撤掉
 */
public class SettingsActivity extends Activity {

    private static final String PKG = "com.baba.livewall";
    private static final int REQ_MEDIA = 1001;
    private static final int REQ_COMPOSE = 1003;
    /** 通知权限（Android 13+ 的 POST_NOTIFICATIONS） */
    private static final int REQ_NOTIF = 1004;
    /** 悬浮窗「显示在其他应用上层」授权页 */
    private static final int REQ_OVERLAY = 1007;
    /** 平台账号登录页（WebView 官方登录） */
    private static final int REQ_ACCOUNT = 1008;
    /** 导出落点：系统「下载」目录下的子文件夹，写死在代码里，不再弹选择器 */
    private static final String EXPORT_DIR = "Download/LiveWall";

    /** 批量导入/压缩包导入的统计盒子 */
    private static final class BatchStats {
        int videos, audios, images, skipped, failed;
        long extractedBytes;
        String firstError;

        int total() { return videos + audios + images; }

        void fail(String why) {
            failed++;
            if (firstError == null || firstError.isEmpty()) firstError = why;
        }
    }

    private LinearLayout listBox;
    /** 素材列表的滚动窗口（固定三格高，多的在里面滑） */
    private ScrollView videoListScroll, audioListScroll;
    /** 列表窗口下方的提示：还有几条在框里，怎么滑 */
    private TextView videoListHint, audioListHint;
    /**
     * 列表内容指纹（2026-11-21 优化）。
     *
     * 重刷列表的触发点很多：收到「素材指针变更」广播（一次"两路都用"会发两次）、
     * 从构图页回来、切页、开关声音……每次都把整张表 removeAllViews 再重建，
     * 等于每回都白扔 30 多个 View、重新解码缩略图、滚动条还要等 120ms 才能归位。
     * 现在先算一串指纹（条目顺序 + 名称 + 尺寸/时间 + 是否在用 + 排序 + 搜索词 + 导出态
     * + 系统槽位状态），和上次一模一样就直接返回，一个 View 都不动。
     */
    private String lastVideoSig, lastAudioSig;
    private TextView tabVideo;
    private TextView tabAudio;
    /** 视频 / 音频两页的搜索词（空 = 不过滤） */
    private String videoQuery = "";
    private String audioQuery = "";
    private int tabIndex = 0;
    /*
     * ★ 两页横向容器的真实高度（v3.40.3）：
     *   视频页和音频页塞在同一个 HorizontalScrollView 里左右滑，这个容器的
     *   WRAP_CONTENT 拿到的是较矮那一页的高度 —— 音频页多出来的歌单卡、
     *   「设置桌面/设置锁屏」和素材列表全被裁在可视区外，外层页面也滚不到，
     *   表现就是"音频页怎么拖都不动、按钮坐标全是 0"。
     *   改成：切到哪一页，就把容器高度换成那一页的真实高度。
     */
    private HorizontalScrollView tabHsv;
    private LinearLayout tabPageVideo, tabPageAudio;
    private int tabPageWidth = 0;
    /** 列表排序：0 = 导入时间新→旧，1 = 导入时间旧→新，2 = 最近使用优先 */
    private int sortMode = 0;
    private final java.util.List<TextView> sortBtns = new java.util.ArrayList<>();
    private LinearLayout audioListBox;
    /** 点音符块试听：唯一一套轻量试听弹窗用的播放器（仅 BGM 模式保留） */
    private WavLoopPlayer previewWav;
    /** BGM 歌单列表容器 / 滚动窗口 / 提示（桌面 / 锁屏挂载） */
    private LinearLayout playlistBox;
    private ScrollView playlistListScroll;
    private TextView playlistListHint;
    private LinearLayout bgmPlaylistCard;
    /** PLAYER 歌单列表容器 / 滚动窗口 / 提示（播放器挂载） */
    private LinearLayout playerPlaylistBox;
    private ScrollView playerPlaylistScroll;
    private TextView playerPlaylistHint;
    private LinearLayout playerPlaylistCard;
    /** 壁纸视频轮播队列 */
    private LinearLayout videoPlaylistCard;
    private LinearLayout videoPlaylistBox;
    private ScrollView videoPlaylistScroll;
    private TextView videoPlaylistHint;
    /** 音频页主体容器 */
    private LinearLayout audioBody;
    /** BGM 底座顶部条：标题 +「打开音乐播放器」按钮 */
    private LinearLayout bgmTopBar;
    private TextView bgmTopAction;
    /** BGM 底座顶部条第二个按钮：停止 BGM / 恢复 BGM（停止 = 彻底释放，不是音量 0） */
    private TextView bgmStopAction;
    /** 播放器层顶部条：黄色提示 +「退出播放器」按钮 */
    private LinearLayout playerTopBar;
    private TextView playerTopAction;
    /** PLAYER 轻量「正在播放」条（曲名 + 播放/暂停，无上下首、无大卡片） */
    private LinearLayout playerNowBar;
    private TextView playerNowTitle;
    private TextView playerNowToggle;

    /** 素材导出：多选模式 / 已选素材（文件名当 key） */
    private boolean exportMode = false;
    private final java.util.Set<String> exportSel = new java.util.HashSet<>();
    /** 缩略图解码线程池：固定 2 线程，避免一屏十几个素材同时开线程解码把内存打爆 */
    private static final java.util.concurrent.ExecutorService THUMB_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    private TextView importBtn;
    /** 悬浮播放球开关 */
    private TextView floatingBtn;
    private boolean pendingFloating;
    /** 冷启动只恢复一次悬浮球服务；进程重建时字段自然重置 */
    private boolean ballRestored = false;
    private TextView currentLine;
    private TextView restoreBtn;
    private TextView lockNote;
    /** 预设列表容器 */
    private LinearLayout presetBox;
    private ScrollView presetListScroll;
    private TextView presetListHint;

    /*
     * 「使用」是一次带取消语义的操作：
     *   点使用 → 先把指针临时换到这张（预览才看得到它）→ 进系统预览页。
     *   用户在系统页点了「设为」并成功换壁纸，系统壁纸 id 会变 → 结算；
     *   直接返回、什么都没设 → id 没变 → 把指针还原，界面保持原样。
     *
     * ★ 这里不再预设"放桌面还是放锁屏"：系统页里有「选择范围」，
     *   最终由系统和用户在那儿决定。回来只看**系统实际结果**：
     *   哪个槽现在是本 App 的壁纸、哪个槽的 id 变了，指针就跟着落到哪。
     */
    private String pendingType;
    private String pendingId;
    /** -1=还没确定（回来按系统结果推）；0=桌面；1=锁屏 */
    private int pendingSlot = -1;
    /** 进系统页的时间戳：回来得太快（<3 秒）说明用户根本没点「设为」，别把指针改掉 */
    private long pendingAtMs = 0;
    private String pendOldDesk;
    private String pendOldLock;
    /** 进系统页之前桌面跑的是哪一类服务（video / gif / null 读不到） */
    private String pendDeskType = null;
    /** 进系统页之前桌面是不是"桌面锁屏共用一份" */
    private boolean pendDeskShared = false;
    private int pendSysId = -1;
    private int pendLockId = -1;
    /**
     * 这次「使用」有没有真的离开过本页（进系统页一定会 onPause）。
     *
     * 加这一条是因为：从构图页回来时 onActivityResult 先跑，startUse 里立刻拉起系统页，
     * 紧接着 onResume 又跑一次 —— 旧逻辑会在这一瞬间就把指针还原，用户还没看到系统页，
     * 设置就被"撤销"了。现在只有确实离开过，才允许结算。
     */
    private boolean pendingLeft = false;

    /**
     * 素材指针变更广播（本应用内部）。
     *
     * 原来界面的「使用中」只在 onResume / 手动刷新时重算，指针变了但界面还停在旧字样，
     * 最长会差两秒。现在指针一落盘就发广播，设置页收到立刻重画那几行 —— 所见即当前状态。
     */
    private boolean matRxRegistered = false;
    private boolean uiRefreshPending = false;
    private final android.os.Handler uiHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** 音频行「播放/暂停」按钮按曲目名登记，定时跟宿主真实状态改字 */
    private final java.util.Map<String, TextView> audioRowPlayBtns = new java.util.HashMap<>();
    /** 播放器「正在播放」条每秒跟一次宿主真实状态，避免按钮和通知栏各说各的 */
    private final Runnable playerBarTick = new Runnable() {
        @Override
        public void run() {
            refreshPlayerNowBar();
            uiHandler.postDelayed(this, 1200);
        }
    };
    private final android.content.BroadcastReceiver matRx =
            new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context c, android.content.Intent i) {
                    scheduleUiRefresh();
                }
            };

    @Override
    protected void attachBaseContext(android.content.Context base) {
        // 界面是按固定 dp 排的：系统字体调到最大、或开了汉字注音之后，
        // 每个字都被撑大，整页会宽出屏幕（用户看到的"左右拉长"）。
        // 这里把字体缩放锁在 1.0，界面尺寸就稳定了；系统那套放大只影响别的 App。
        android.content.res.Configuration cfg =
                new android.content.res.Configuration(base.getResources().getConfiguration());
        cfg.fontScale = 1.0f;
        super.attachBaseContext(base.createConfigurationContext(cfg));
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 覆盖安装后第一次启动：收旧版素材、清旧残留（不改其他行为）
        UpdateTakeover.run(this);
        buildUi();
        // 从 QQ / 微信 / 文件管理器「用其他应用打开」进来的文件，直接导入
        handleExternalIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleExternalIntent(intent);
    }

    /** 外部发来的文件：按有无真实轨道分流，和选择器导入走同一套 */
    private void handleExternalIntent(Intent it) {
        if (it == null || it.getAction() == null) return;
        String a = it.getAction();
        Uri u = null;
        if (Intent.ACTION_SEND.equals(a)) {
            Object extra = it.getParcelableExtra(Intent.EXTRA_STREAM);
            if (extra instanceof Uri) u = (Uri) extra;
        } else if (Intent.ACTION_VIEW.equals(a)) {
            u = it.getData();
        }
        if (u == null) return;
        importUri(u);
    }

    @Override
    protected void onStart() {
        super.onStart();
        /*
         * 用 onStart/onStop 成对登记，不能用 onResume：系统浮层（权限框、选择器）
         * 只走 onPause→onResume，不走 onStop，onResume 里加计数会永久多记一次，
         * 回到桌面后宿主还以为 App 在前台，BGM 一直不恢复。
         */
        AppUiState.activityResumed();
        // 打开本应用就闭嘴（用户明确要求），宿主立刻收到
        AudioHostService.setAppForeground(this, true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerMatRx();
        settlePendingUse();
        refreshAll();
        uiHandler.removeCallbacks(playerBarTick);
        uiHandler.post(playerBarTick);
        syncAudioHost();
        // 冷启动恢复一次：用户已开悬浮球且有悬浮窗权限，就把服务拉活；
        // 权限没授予什么都不做（不跳授权页、不 Toast）。球显隐由服务侧 applyBallVisibility 自判。
        if (!ballRestored) {
            ballRestored = true;
            if (FloatingPlayerService.isEnabled(this)
                    && android.provider.Settings.canDrawOverlays(this)) {
                FloatingPlayerService.start(this);
            }
        }
        if (pendingFloating) {
            pendingFloating = false;
            if (android.provider.Settings.canDrawOverlays(this)) {
                enableFloatingBall();
            } else {
                Toast.makeText(this, "没有悬浮窗权限，悬浮球未开启", Toast.LENGTH_SHORT).show();
                paintFloating();
            }
        }
    }

    /**
     * 注册「素材指针变更」广播。
     *
     * 收广播只做一件事：把列表上的「使用中」和顶部状态行按最新指针重画一遍。
     * 60ms 去抖：一次「两路都用」会写两个指针、发两次广播，合并成一次重画，
     * 避免列表连着重构两遍（滚动位置也会跳）。
     */
    private void registerMatRx() {
        if (matRxRegistered) return;
        try {
            android.content.IntentFilter f = new android.content.IntentFilter();
            f.addAction(MediaLibrary.ACTION_MATERIAL_RESET);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(matRx, f, RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(matRx, f);
            }
            matRxRegistered = true;
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "[ui] mat rx fail " + t);
        }
    }

    private void unregisterMatRx() {
        if (!matRxRegistered) return;
        try { unregisterReceiver(matRx); } catch (Throwable ignored) { }
        matRxRegistered = false;
    }

    private void scheduleUiRefresh() {
        if (uiRefreshPending) return;
        uiRefreshPending = true;
        uiHandler.postDelayed(() -> {
            uiRefreshPending = false;
            if (isFinishing() || isDestroyed()) return;
            refreshAllPreservingScroll();
        }, 60);
    }

    /** 重画列表，但把两个列表窗口的滚动位置原样放回去 */
    private void refreshAllPreservingScroll() {
        final int y1 = videoListScroll != null ? videoListScroll.getScrollY() : 0;
        final int y2 = audioListScroll != null ? audioListScroll.getScrollY() : 0;
        refreshAll();
        // 列表是重建的，要等它量完高度再滚，否则会被夹回 0
        if (videoListScroll != null) {
            videoListScroll.postDelayed(() -> {
                try { videoListScroll.scrollTo(0, y1); } catch (Throwable ignored) { }
            }, 120);
        }
        if (audioListScroll != null) {
            audioListScroll.postDelayed(() -> {
                try { audioListScroll.scrollTo(0, y2); } catch (Throwable ignored) { }
            }, 120);
        }
    }

    /**
     * 音频宿主只在"用户真的用过音频"之后才拉起来。
     *
     * 桌面音频开关的默认值就是 1（从没点过也算开），
     * 如果按默认值无条件启动，用户打开 App 就白得一个常驻通知 ——
     * 所以拿 setting_audio_on.txt 是否被写过当"用户确实启用过"的凭据。
     */
    /**
     * 音频宿主（前台服务）的启动 / 停止。
     *
     * 音频已经和壁纸彻底解耦：壁纸被系统换成静态图、换成别的 App，
     * 都不影响出声。只要两个开关里有任一个是开的、而且对应槽有素材，
     * 就让宿主一直跑着；全关就停掉，不留常驻通知。
     */
    private void syncAudioHost() {
        // 开关默认就是"开"，所以只看"开关开着 + 这一槽有素材"，不看开关文件有没有被写过。
        // 只看文件的话，用户从没点过开关就会被误判成"没启用"，声音永远起不来。
        boolean desk = AudioTrack.isOn(this, false)
                && MediaLibrary.activeName(this, MediaLibrary.TYPE_AUDIO, false) != null;
        boolean lock = AudioTrack.isOn(this, true)
                && MediaLibrary.activeName(this, MediaLibrary.TYPE_AUDIO, true) != null;
        // 播放器层启用且队列里有曲目时，宿主也要在跑（路由走 SCENE_PLAYER）
        boolean player = AudioMode.isPlayerEnabled(this)
                && PlaylistStore.currentSong(this, PlaylistStore.SCENE_PLAYER) != null;
        if (desk || lock || player) {
            AudioHostService.ensure(this);
        } else {
            AudioHostService.stop(this);
        }
    }

    /* ===================== 主界面 ===================== */

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(46), dp(20), dp(40));
        root.setBackgroundColor(Color.parseColor("#0B0B12"));
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText(getString(R.string.app_name));
        title.setTextColor(Color.WHITE);
        title.setTextSize(27f);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("用你自己的视频或动图，做专属动态壁纸");
        sub.setTextColor(Color.parseColor("#9E9EBB"));
        sub.setTextSize(13f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        root.addView(sub, lp);

        // ---- 状态条 ----
        LinearLayout curBar = new LinearLayout(this);
        curBar.setOrientation(LinearLayout.VERTICAL);
        curBar.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(Color.parseColor("#1B2740"));
        cbg.setCornerRadius(dp(12));
        cbg.setStroke(dp(1), Color.parseColor("#2E4A73"));
        curBar.setBackground(cbg);

        currentLine = new TextView(this);
        currentLine.setTextSize(13f);
        currentLine.setTextColor(Color.parseColor("#8ECDF7"));
        curBar.addView(currentLine);

        restoreBtn = actionButton("恢复系统壁纸", this::confirmRestore);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        curBar.addView(restoreBtn, rlp);

        /*
         * 使用说明：把用到的每一个权限/系统访问逐条摊开写清原因。
         * 放在最顶层「恢复系统壁纸」下面，用户想核对权限时第一眼能找到。
         */
        TextView usageBtn = smallBtn("权限说明", Color.parseColor("#8ECDF7"));
        usageBtn.setOnClickListener(v -> showUsage());
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(10);
        curBar.addView(usageBtn, ulp);

        /*
         * 桌面和锁屏的"恢复"本来就是同一个系统壁纸页，
         * 分两个按钮纯属重复 —— 合并成一个，进去后在弹窗里选范围即可。
         */

        /*
         * 锁屏说明行（文案在 refreshAll 里统一写，这里只建控件）。
         *
         * 事实基线：系统只认一份动态壁纸，桌面和锁屏指向同一个 WallpaperService，
         * 所以"换壁纸组件"这件事本软件做不了（SET_WALLPAPER_COMPONENT 是签名权限）。
         * 但内容层面能分开 —— 引擎按锁屏状态自己切素材和方向，
         * 于是桌面和锁屏可以各用各的图、各转各的角度。
         * 这一行同时充当"把锁屏换回系统壁纸"的入口。
         */
        lockNote = new TextView(this);
        // 文案统一在 refreshAll() 里设置，这里不写，避免两处不一致
        lockNote.setTextColor(Color.parseColor("#6E6E8A"));
        lockNote.setTextSize(11f);
        lockNote.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(10);
        curBar.addView(lockNote, nlp);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        clp.bottomMargin = dp(20);
        root.addView(curBar, clp);

        // ---- 导入入口（独立一行，不属于视频/音频任何一块）----
        /*
         * 用户只要一个「导入素材」：系统按文件类型自动分流，
         * 音频进下面的音频栏，视频/动图进视频栏，不让他自己判断"该放哪个模块"。
         *
         * 命名不再单独开一个入口：素材列表里点一下那一行就能改名，
         * 少一层"先选择再改名"的面板（用户明确说不要那种面板）。
         */
        LinearLayout importBar = new LinearLayout(this);
        importBar.setOrientation(LinearLayout.VERTICAL);
        root.addView(importBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        importBtn = addButtons(importBar, new Act("导入素材", this::pickMedia));
        importBtn.setOnClickListener(v -> {
            if (exportMode) onExportDone();
            else pickMedia();
        });
        // 导入独占一条长条；其余入口并排一行。
        addButtons(importBar, new Act("素材导出", this::toggleExportMode),
                new Act("平台账号", this::showAccountDialog),
                new Act("预设", this::showPresetDialog));

        /*
         * ★ 视频 / 音频改成左右两页，不再上下无限往下延伸。
         *   素材一多，音频被压到很下面，每次都要翻半天 —— 这是用户明确提的问题。
         *   两页各自带搜索，按名字过滤。
         */
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabLp.topMargin = dp(18);
        root.addView(tabRow, tabLp);

        tabVideo = tabButton("视频");
        tabAudio = tabButton("音频");
        LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        t1.rightMargin = dp(8);
        tabRow.addView(tabVideo, t1);
        tabRow.addView(tabAudio, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        /*
         * ★ 两页改成"叠放 + 按 tab 显隐"（v3.40.3）：
         *   以前塞在同一个 HorizontalScrollView 里左右滑，这个横向容器的高度
         *   只认较矮那页 —— 音频页多出来的歌单卡、「设置桌面/设置锁屏」和素材列表
         *   全被裁在可视区外，外层也滚不到（按钮坐标恒为 0，怎么拖都不动）。
         *   叠放后每页高度由自己的内容决定，外层 ScrollView 正常滚。
         */
        FrameLayout pages = new FrameLayout(this);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(12);
        root.addView(pages, hlp);

        final int pageW = getResources().getDisplayMetrics().widthPixels - dp(40);
        tabPageWidth = pageW;

        // ---- 第 1 页：视频 / 动图 ----
        LinearLayout pVideo = new LinearLayout(this);
        pVideo.setOrientation(LinearLayout.VERTICAL);
        pVideo.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pages.addView(pVideo);
        tabPageVideo = pVideo;

        // 视频轮播队列在列表上方；搜索/排序仍然紧贴视频列表。
        buildVideoPlaylistCard(pVideo);
        addSearchBox(pVideo, false);
        LinearLayout cMedia = newCard(pVideo, "视频",
                "视频、GIF、动态 WebP、APNG、实况照片都能用\n"
                        + "点最左边的缩略图可以看完整内容；点「使用」进构图页");
        listBox = listBox(cMedia, false);

        // ---- 第 2 页：音频（纯音乐播放器 / 壁纸背景音乐 双模式） ----
        LinearLayout pAudio = new LinearLayout(this);
        pAudio.setOrientation(LinearLayout.VERTICAL);
        pAudio.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pages.addView(pAudio);
        tabPageAudio = pAudio;
        // 默认停在视频页
        pAudio.setVisibility(View.GONE);

        audioBody = new LinearLayout(this);
        audioBody.setOrientation(LinearLayout.VERTICAL);
        pAudio.addView(audioBody, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶部两态：BGM 底座条 / 播放器层黄条，按 player_enabled 显隐
        buildBgmTopBar(audioBody);
        buildPlayerTopBar(audioBody);

        // 播放器队列歌单卡 与 BGM 桌面/锁屏歌单卡各建一份，按层显隐
        buildPlayerPlaylistCard(audioBody);
        buildPlaylistCard(audioBody);
        buildPlayerNowBar(audioBody);

        // 搜索/排序必须紧贴「音频」列表；歌单和循环放在它上面，不再把两者隔开。
        addSearchBox(audioBody, true);

        LinearLayout cAudio = newCard(audioBody, "音频", null);
        TextView audioInfo = infoPill();
        audioInfo.setOnClickListener(v -> showInfo("音频", audioInfoBody()));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(5);
        cAudio.addView(audioInfo, dlp);

        audioListBox = listBox(cAudio, true);

        tabVideo.setOnClickListener(v -> goTab(0));
        tabAudio.setOnClickListener(v -> goTab(1));

        // ---- 本机解码能力 ----
        /*
         * ★ 这张卡片必须"问设备"，不能写死 ——
         *   同一个 APK 会装到别人手机上，各家解码器不一样。
         *   下面的清单是启动时从 MediaCodecList 现读的，
         *   换一台手机打开，这里显示的就会是那台手机的真实能力。
         */
        StringBuilder capDesc = new StringBuilder();
        capDesc.append("这里问的是手机的解码器，不是本应用的限制 —— 换台手机会跟着变。\n\n")
                .append("常见容器：MP4 / MOV / M4V / 3GP / MKV / WebM / TS。\n")
                .append("AVI、FLV、WMV、RMVB 安卓系统本身就没有对应的解析器（取决于厂商有没有额外加），")
                .append("这类文件一般要先转成 MP4。\n")
                .append("导入时会拿这个文件当场试解析和解码：放不了就直接告诉你原因，不会导进来当摆设。\n\n")
                .append("本机视频解码：\n").append(VideoCompat.deviceVideoReport());
        String audio = VideoCompat.deviceAudioReport();
        if (!audio.isEmpty()) capDesc.append("\n\n本机音频解码：\n").append(audio);
        capDesc.append("\n\n素材会复制进 App 私有目录，原文件删掉也不影响；")
                .append("可以保存多个素材随时切换，不用重复导入。");
        newCard(root, "这台手机能放什么", capDesc.toString());

        setContentView(sv);
        paintTabs();
    }

    private void toggleFloatingBall() {
        boolean enabled = FloatingPlayerService.isEnabled(this);
        boolean granted = android.provider.Settings.canDrawOverlays(this);
        if (enabled && !granted) {
            // 已开但权限被系统收回：点这里去授权，不要直接关掉
            pendingFloating = true;
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(i, REQ_OVERLAY);
            } catch (Throwable t) {
                pendingFloating = false;
                Toast.makeText(this, "这台手机没有悬浮窗授权页", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (enabled) {
            FloatingPlayerService.setEnabled(this, false);
            FloatingPlayerService.stop(this);
            Toast.makeText(this, "悬浮球已关闭", Toast.LENGTH_SHORT).show();
            paintFloating();
            return;
        }
        if (!granted) {
            pendingFloating = true;
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(i, REQ_OVERLAY);
            } catch (Throwable t) {
                pendingFloating = false;
                Toast.makeText(this, "这台手机没有悬浮窗授权页", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        enableFloatingBall();
    }

    private void enableFloatingBall() {
        FloatingPlayerService.setEnabled(this, true);
        FloatingPlayerService.start(this);
        Toast.makeText(this, "悬浮球已开启，回桌面即可看到", Toast.LENGTH_SHORT).show();
        paintFloating();
    }

    private void paintFloating() {
        if (floatingBtn == null) return;
        boolean enabled = FloatingPlayerService.isEnabled(this);
        boolean granted = android.provider.Settings.canDrawOverlays(this);
        // 按钮是亮蓝底：文字必须始终用深色。之前启用后改成绿色，
        // 绿字压在蓝底上对比度太低，用户看不清。状态统一放进弹窗里说明。
        floatingBtn.setTextColor(Color.parseColor("#0B0B12"));
        if (!enabled) {
            floatingBtn.setText("悬浮播放球");
        } else if (!granted) {
            floatingBtn.setText("悬浮播放球");
        } else {
            floatingBtn.setText("悬浮播放球");
        }
    }


    private LinearLayout newCard(LinearLayout parent, String name, String desc) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor("#171726"));
        g.setCornerRadius(dp(18));
        card.setBackground(g);

        // 标题行：标题 +「说明」小按钮。说明正文不再常驻占高度，点开才看。
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView t = new TextView(this);
        t.setText(name);
        t.setTextColor(Color.WHITE);
        t.setTextSize(17f);
        titleRow.addView(t, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (desc != null && !desc.trim().isEmpty()) {
            TextView info = infoPill();
            info.setOnClickListener(v -> showInfo(name, desc));
            titleRow.addView(info);
        }
        card.addView(titleRow);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(16);
        parent.addView(card, clp);
        return card;
    }

    /** 卡片标题行右侧的轻量操作按钮（如「新建歌单」「新建播放列表」） */
    private void addTitleAction(LinearLayout card, String text, Runnable onClick) {
        if (card == null || card.getChildCount() == 0) return;
        View titleRow = card.getChildAt(0);
        if (!(titleRow instanceof LinearLayout)) return;
        TextView b = smallBtn(text, Color.parseColor("#7ED6A5"));
        b.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        ((LinearLayout) titleRow).addView(b, 1, lp);
    }

    /** 统一的小「说明」按钮：只占一个小胶囊，正文点开弹窗看 */
    private TextView infoPill() {
        TextView info = new TextView(this);
        info.setText("说明");
        info.setTextSize(11f);
        info.setTextColor(Color.parseColor("#8ECDF7"));
        info.setGravity(Gravity.CENTER);
        info.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x00000000);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), Color.parseColor("#3A3A4E"));
        info.setBackground(bg);
        return info;
    }

    private void showInfo(String title, String body) {
        if (body == null || body.trim().isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton("知道了", null)
                .show();
    }

    /**
     * 素材列表容器（内容动态填充）。
     *
     * ★ 只露三格，多的在框里滑：
     *   以前列表是"有多少铺多长"，素材一多整页被拉得老长，下面的解码能力、脚注
     *   要翻半天。现在固定一个能放三行的窗口，第 4 条起在窗口内滚动，
     *   窗口高度按前三条的实际高度量出来（行高会随名字换行变化，写死会露半个）。
     */
    private LinearLayout listBox(LinearLayout card, boolean isAudio) {
        /*
         * ★ 2026-11-21 「三行窗口滑不动」的真正原因（第一版修错了，记下来）：
         *   整页外面还套着一层 ScrollView。手指在列表窗口里往上拖时，外层
         *   ScrollView 在自己的 onInterceptTouchEvent 里先判断"我这页还能滚"，
         *   于是直接把整个手势抢走 —— 内层窗口永远收不到 MOVE，表现出来就是
         *   "明明还有第 4 条在底下，怎么拖都拖不动，整页却在跟着走"。
         *   内层本身是 scrollable 的（dump 里 scrollable=true），只是轮不到它。
         *
         *   ✗ 第一版把拦截写在 setOnTouchListener 里 → 不生效：
         *     行里有「使用 / 删除」这些可点控件，DOWN 被它们吃掉，
         *     ScrollView 自己的 OnTouchListener 压根不会被调用。
         *   ✓ 现在写在 onInterceptTouchEvent 里：DOWN 分发到子控件之前，
         *     ScrollView 作为父容器一定会先走这里，此时把
         *     requestDisallowInterceptTouchEvent(true) 打出去，
         *     整串手势（DOWN→UP）就归本窗口所有，外层不许拦。
         *
         *   于是：
         *     · 窗口内上下滑 = 只滚内层列表，外层页面纹丝不动；
         *     · 滚到顶/底再继续拖，也不会甩给外层去滚页面（正是要的）；
         *     · 在窗口外面按下的手势，外层照常滚页面，一点不受影响。
         */
        ScrollView sv = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent p = getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        sv.setVerticalScrollBarEnabled(false);
        sv.setScrollbarFadingEnabled(false);
        sv.setClipToPadding(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(12);
        card.addView(sv, slp);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        sv.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setTextSize(11f);
        hint.setTextColor(Color.parseColor("#8A8AA6"));
        hint.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(6);
        card.addView(hint, hlp);

        if (isAudio) { audioListScroll = sv; audioListHint = hint; }
        else { videoListScroll = sv; videoListHint = hint; }
        return box;
    }

    /**
     * 把列表窗口收到"三格"：内容超过三条才收紧高度并打开滚动条，
     * 不足三条就保持自适应（不然会留一大块空框）。
     */
    private void applyListWindow(ScrollView sv, LinearLayout box) {
        if (sv == null || box == null) return;
        final TextView hint = (sv == videoListScroll) ? videoListHint
                : (sv == audioListScroll) ? audioListHint
                : (sv == playlistListScroll) ? playlistListHint
                : (sv == playerPlaylistScroll) ? playerPlaylistHint
                : (sv == videoPlaylistScroll) ? videoPlaylistHint : presetListHint;
        box.post(() -> windowInner(sv, box, hint));
        /*
         * ★ 再量一次（v3.40.6，Android 16 上暴露）。
         *   post 那一次经常在子项还没测量完就跑了：前三条的高度读出来只有半行，
         *   窗口被收成一条缝，只剩素材名，下面的按钮全被压扁、也滑不动。
         *   260ms 后布局稳定再算一次，尺寸没变时不会触发重排。
         */
        box.postDelayed(() -> windowInner(sv, box, hint), 260);
    }

    /** applyListWindow 的实际计算：按前三条的高度收紧，最少保证三行完整可点 */
    private void windowInner(ScrollView sv, LinearLayout box, TextView hint) {
        int n = box.getChildCount();
        int rows = Math.min(3, n);
        int sum = 0;
        for (int i = 0; i < rows; i++) {
            View c = box.getChildAt(i);
            if (c == null) continue;
            sum += (c.getHeight() > 0 ? c.getHeight() : c.getMeasuredHeight());
            ViewGroup.LayoutParams p = c.getLayoutParams();
            if (p instanceof LinearLayout.LayoutParams) {
                sum += ((LinearLayout.LayoutParams) p).bottomMargin;
            }
        }
        /*
         * ★ 高度下限：一条都量不出来时按 96dp 估，量出来了就用真实行高。
         *   没有这条兜底，测量偏早会把窗口设成半行高。
         */
        int rowH = 0;
        if (n > 0) {
            View c0 = box.getChildAt(0);
            if (c0 != null) rowH = Math.max(c0.getHeight(), c0.getMeasuredHeight());
        }
        int floor = Math.max(rowH, dp(96)) * Math.max(rows, 1);
        if (sum < floor) sum = floor;
        boolean need = n > rows;
        ViewGroup.LayoutParams lp = sv.getLayoutParams();
        int want = need ? sum : ViewGroup.LayoutParams.WRAP_CONTENT;
        boolean changed = false;
        if (lp.height != want) {
            lp.height = want;
            sv.setLayoutParams(lp);
            changed = true;
        }
        if (sv.isVerticalScrollBarEnabled() != need) {
            sv.setVerticalScrollBarEnabled(need);
            changed = true;
        }
        if (hint != null) {
            if (need) {
                String txt = "共 " + n + " 条 · 在这个框里上下滑动，看底下剩下 " + (n - rows) + " 条";
                if (!txt.contentEquals(hint.getText())) hint.setText(txt);
                if (hint.getVisibility() != View.VISIBLE) hint.setVisibility(View.VISIBLE);
            } else if (hint.getVisibility() != View.GONE) {
                hint.setVisibility(View.GONE);
            }
        }
        // 尺寸/滚动条都没变就别再触发一次布局：每次重刷都 requestLayout 会把
        // 正在滚的窗口弹回原位，也有概率把外层整页带偏
        if (changed) sv.requestLayout();
    }

    /** 顶部 Tab 按钮（视频 / 音频），选中态在 paintTabs 里统一画 */
    private TextView tabButton(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14f);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(16), dp(10), dp(16), dp(10));
        return t;
    }

    private void paintTabs() {
        if (tabVideo == null || tabAudio == null) return;
        int onBg = Color.parseColor("#1B2740");
        int offBg = Color.parseColor("#171726");
        int onFg = Color.parseColor("#8ECDF7");
        int offFg = Color.parseColor("#8A8AA6");
        tabVideo.setBackground(roundBg(tabIndex == 0 ? onBg : offBg));
        tabVideo.setTextColor(tabIndex == 0 ? onFg : offFg);
        tabAudio.setBackground(roundBg(tabIndex == 1 ? onBg : offBg));
        tabAudio.setTextColor(tabIndex == 1 ? onFg : offFg);
    }

    private GradientDrawable roundBg(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        return g;
    }

    /**
     * 把左右两页的容器高度换成"当前这一页"的真实高度。
     *
     * 横向容器的 WRAP_CONTENT 只认较矮那一页，音频页比视频页高，
     * 多出来的部分会被裁在可视区外、外层也滚不到 —— 这就是音频页
     * 「设置桌面/设置锁屏」坐标恒为 0 的根因。
     */
    private void goTab(int idx) {
        tabIndex = idx;
        paintTabs();
        if (tabPageVideo != null) {
            tabPageVideo.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        }
        if (tabPageAudio != null) {
            tabPageAudio.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * 每一页顶上的搜索框：按名字过滤。
     *
     * 用 onTextChanged 立刻重刷列表，素材一多不用翻到底。
     */
    private void addSearchBox(LinearLayout page, boolean audio) {
        EditText e = new EditText(this);
        e.setHint(audio ? "搜索音频名称" : "搜索视频名称");
        e.setSingleLine(true);
        e.setTextSize(13f);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(Color.parseColor("#6E6E8A"));
        e.setPadding(dp(18), dp(10), dp(18), dp(10));
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor("#171726"));
        g.setCornerRadius(dp(14));
        g.setStroke(dp(1), Color.parseColor("#2A2A3C"));
        e.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(10);
        page.addView(e, lp);

        e.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override
            public void afterTextChanged(android.text.Editable s) {
                if (audio) audioQuery = s == null ? "" : s.toString();
                else videoQuery = s == null ? "" : s.toString();
                refreshAll();
            }
        });

        // 排序入口：点了弹三选一（导入时间新→旧 / 旧→新 / 最近使用优先）
        LinearLayout sortRow = new LinearLayout(this);
        sortRow.setOrientation(LinearLayout.HORIZONTAL);
        sortRow.setGravity(Gravity.END);
        TextView sortBtn = smallBtn("", Color.parseColor("#8ECDF7"));
        sortBtn.setOnClickListener(v -> showSortDialog());
        sortBtns.add(sortBtn);
        sortRow.addView(sortBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(8);
        page.addView(sortRow, slp);
    }

    /** 排序名称 */
    private String sortModeText() {
        if (sortMode == 1) return "导入时间（旧→新）";
        if (sortMode == 2) return "最近使用优先";
        return "导入时间（新→旧）";
    }

    /** 按当前排序模式给列表排序（同分时保持传入顺序） */
    private void sortByMode(java.util.List<MediaLibrary.Item> list) {
        if (sortMode == 1) {
            java.util.Collections.sort(list, (a, b) -> Long.compare(a.timeMs, b.timeMs));
        } else if (sortMode == 2) {
            java.util.Collections.sort(list, (a, b) -> {
                if (a.usedAt != b.usedAt) return Long.compare(b.usedAt, a.usedAt);
                return Long.compare(b.timeMs, a.timeMs);
            });
        } else {
            java.util.Collections.sort(list, (a, b) -> Long.compare(b.timeMs, a.timeMs));
        }
    }

    /** 选排序方式 */
    private void showSortDialog() {
        final String[] names = {"导入时间（新→旧）", "导入时间（旧→新）", "最近使用优先"};
        new AlertDialog.Builder(this)
                .setTitle("素材排序")
                .setSingleChoiceItems(names, sortMode, (d, which) -> {
                    sortMode = which;
                    MediaLibrary.writeSettingLong(this, "setting_sort_mode", which);
                    d.dismiss();
                    refreshAll();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void updateSortBtns() {
        for (TextView b : sortBtns) b.setText("排序：" + sortModeText());
    }

    /**
     * 搜索打分（0 = 不显示），既看显示名也看文件名。
     *
     * 规则：不要求输入完整名字，只要输入的字和素材名有重合就留下；
     * 重合度越高越靠前，连续整段命中 > 拆开按顺序命中；同分保持原来的先后顺序。
     */
    private int scoreOf(String display, String fileName, String q) {
        if (q == null) return 1;
        String s = q.trim().toLowerCase();
        if (s.isEmpty()) return 1;
        String d = (display == null ? "" : display).toLowerCase();
        String n = (fileName == null ? "" : fileName).toLowerCase();
        int a = scoreOne(d, s);
        // 显示名命中一律排在“只命中文件名/时间戳”的前面，避免文件名里的数字喧宾夺主
        if (a > 0) return a * 2 + 500;
        return scoreOne(n, s);
    }

    /** 单个字段的重合度打分：连续命中最高，其次按「字符按顺序出现」的比例 */
    private int scoreOne(String n, String s) {
        if (n == null || n.isEmpty() || s == null || s.isEmpty()) return 0;
        int idx = n.indexOf(s);
        if (idx >= 0) {
            // 连续整段命中：命中的字越多越靠前，起始位置越靠前越靠前
            return 100000 + s.length() * 500 + (200 - Math.min(idx, 199));
        }
        int i = 0, matched = 0, runs = 0;
        boolean inRun = false;
        for (int k = 0; k < n.length() && i < s.length(); k++) {
            if (n.charAt(k) == s.charAt(i)) {
                i++; matched++;
                if (!inRun) { runs++; inRun = true; }
            } else {
                inRun = false;
            }
        }
        if (matched == 0) return 0;
        if (matched == s.length()) {
            // 所有字都按顺序出现，只是中间夹了别的字：越紧凑越靠前
            return 50000 + matched * 100 - runs * 10;
        }
        // 只重合了一部分：重合得越多越靠前
        return matched * 1000 / s.length();
    }


    /* ===================== 按钮 ===================== */

    private static final class Act {
        final String label;
        final Runnable run;
        Act(String l, Runnable r) { label = l; run = r; }
    }

    private TextView addButtons(LinearLayout card, Act... acts) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView first = null;
        for (Act a : acts) {
            TextView btn = new TextView(this);
            btn.setText(a.label);
            btn.setTextSize(13f);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(dp(10), dp(13), dp(10), dp(13));
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(22));
            g.setColor(Color.parseColor("#8ECDF7"));
            btn.setTextColor(Color.parseColor("#0B0B12"));
            btn.setBackground(g);
            btn.setOnClickListener(v -> a.run.run());

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = dp(8);
            lp.topMargin = dp(14);
            row.addView(btn, lp);
            if (first == null) first = btn;
        }
        card.addView(row);
        return first;
    }

    /**
     * 状态条里的「恢复 xx 壁纸」按钮。
     *
     * 两个按钮共用这一份外观 —— 同类动作必须长得完全一样，
     * 不能出现"一个灰得按不动、一个亮着能按"。壁纸在不在生效，
     * 只写在上面的状态文字里，按钮本身永远可点（点了没可恢复的会提示一句）。
     */
    private TextView actionButton(String text, Runnable action) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(13f);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(11), dp(12), dp(11));
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.TRANSPARENT);
        g.setCornerRadius(dp(20));
        g.setStroke(dp(1), Color.parseColor("#E57373"));
        b.setBackground(g);
        b.setTextColor(Color.parseColor("#E57373"));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    /* ===================== 权限说明 ===================== */

    /**
     * 把用到的每一项权限/系统访问逐条摊开：要什么、为什么、不给会怎样。
     * 末尾给用户一句承诺：以后每个需要权限的功能都按这个格式写进这里。
     */
    private void showUsage() {
        TextView tv = new TextView(this);
        tv.setTextColor(Color.parseColor("#D6D6E6"));
        tv.setTextSize(13f);
        tv.setLineSpacing(dp(5), 1f);
        tv.setText(
                "一、选文件 —— 系统文件选择器（不申请存储权限）\n"
                        + "   导入时弹的是系统自己的选择器，只把「你选中的那一个文件」临时交给本应用，"
                        + "所以不会出现「访问所有文件」那种授权框。文件随即复制进 App 私有目录，原文件删掉也不影响播放。\n"
                        + "   不给会怎样：不选文件就没有素材，这项本身不存在「拒绝」。\n\n"
                        + "二、前台服务 · 媒体播放\n"
                        + "   FOREGROUND_SERVICE、FOREGROUND_SERVICE_MEDIA_PLAYBACK（normal 级，安装即得，不弹框）\n"
                        + "   音频要从壁纸里独立出来：壁纸被系统换成静态图之后，壁纸进程根本不存在，"
                        + "声音只能由一个普通的前台服务接管。Android 14 起，后台出声必须声明 mediaPlayback 类型，否则几秒内被系统掐掉。\n"
                        + "   不给会怎样：音频只能在壁纸活着的时候响，切回系统壁纸就哑了。\n\n"
                        + "三、前台服务通知（系统要求，Android 13 起由你决定是否显示）\n"
                        + "   前台服务要挂一条通知，这是 Android 的规则；POST_NOTIFICATIONS 是 Android 13 起的运行时权限。\n"
                        + "   不给会怎样：服务照样跑、照样出声，只是下拉栏看不到这条通知；"
                        + "媒体控制按钮也不会出现在通知栏和锁屏。\n\n"
                        + "四、绑定壁纸 —— BIND_WALLPAPER\n"
                        + "   signature 级权限，系统在你把本应用设为壁纸时自动授予，你不需要手动开任何开关。\n"
                        + "   不给会怎样：系统不会把画面交给本应用，动态壁纸根本渲染不出来。\n"
                        + "   ★ 桌面和锁屏怎么分开：\n"
                        + "   视频 / 动图：点「使用」→ 预览、构图、倍速；壁纸组件还没挂时进系统壁纸页点"
                        + "「设为壁纸」并选「桌面 / 锁屏 / 两者」，已挂时直接写指针生效。\n"
                        + "   音频：点「使用」→ App 内选「设为桌面声音 / 设为锁屏声音 / 两路都用」，不经过系统壁纸页。\n"
                        + "   选哪个就只写哪个槽，另一边原样不动；视频、音频各有两槽，四路可以任意混搭。\n"
                        + "   桌面/锁屏各用各的素材和方向；两边都清空时，桌面会停在最后一帧。"
                        + "锁屏要换回系统壁纸，点首页「锁屏换回系统壁纸：点这里」那行小字。\n\n"
                        + "五、悬浮播放球 —— SYSTEM_ALERT_WINDOW（special 级，你手动授权）\n"
                        + "   只服务壁纸层：桌面/锁屏 BGM、视频轮播的进度与播放控制。\n"
                        + "   音乐播放器已经改用通知栏/锁屏的媒体控制，不再需要悬浮球。\n"
                        + "   只在你打开「悬浮播放球」开关时才申请；关掉开关立即停服务、移除小球。\n"
                        + "   不给会怎样：悬浮球打不开，壁纸、音频和通知栏播放器完全不受影响。\n\n"
                        + "六、开机自启 —— RECEIVE_BOOT_COMPLETED（普通权限，安装即得）\n"
                        + "   重启或本应用升级后，把桌面/锁屏 BGM 的音频宿主和悬浮球拉回来；"
                        + "不启动壁纸服务。壁纸由系统 WallpaperService 在开机/解锁后自动恢复，"
                        + "所以有没有这个广播，锁屏和桌面都会正常亮。\n"
                        + "   不给会怎样：壁纸照常显示；只是重启后 BGM 要等打开 App 或壁纸服务重新绑定才恢复。\n\n"
                        + "七、其余没有申请的权限\n"
                        + "   · 存储 / 所有文件访问：素材走系统选择器复制，不需要。\n"
                        + "   · 使用情况访问（PACKAGE_USAGE_STATS）：不申请。\n"
                        + "   · 网络（INTERNET）：只用于链接导入和平台账号登录，全部走 https。\n"
                        + "     不给会怎样：本地导入、播放、壁纸全部照常，只是链接导入用不了。\n"
                        + "   · 无障碍服务（AccessibilityService）：不申请。\n"
                        + "   ↑ 不用这些权限也不会让 BGM 一直响：桌面壁纸不是本应用、"
                        + "或壁纸引擎不出帧时，BGM 会自动停；回到桌面再恢复。\n\n"
                        + "以后每个需要权限的功能，都会在这里这样写清楚：要什么、为什么、不给会怎样。");
        ScrollView sv = new ScrollView(this);
        sv.setPadding(dp(20), dp(8), dp(20), dp(8));
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("权限说明")
                .setView(sv)
                .setPositiveButton("权限状态 · 逐条申请", (d, w) -> showPermissionSheet())
                .setNegativeButton("知道了", null)
                .show();
    }

    /**
     * 使用说明的下一层：把上面写过的权限逐条列出来，附当前真实状态。
     *
     * ★ 能由用户决定的是通知和悬浮窗两项：
     *   通知是 Android 13+ 的运行时权限，悬浮窗是 special 级、要跳系统页手动授权。
     *   其它几项要么安装即得、要么系统签名级，做了开关也只是假的。
     */
    private void showPermissionSheet() {
        final android.app.Dialog dlg = new android.app.Dialog(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(roundBg(Color.parseColor("#15151F")));
        root.setPadding(dp(16), dp(14), dp(16), dp(16));

        TextView title = new TextView(this);
        title.setText("权限状态");
        title.setTextColor(Color.parseColor("#EAEAF2"));
        title.setTextSize(16f);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("绿＝已生效，橙＝还没给。点右侧按钮处理能由你决定的那几项。");
        hint.setTextColor(Color.parseColor("#8A8AA6"));
        hint.setTextSize(11f);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(6);
        root.addView(hint, hp);

        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(460));
        sp.topMargin = dp(10);
        root.addView(sv, sp);

        boolean fg = checkSelfPermission("android.permission.FOREGROUND_SERVICE")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        addPermRow(list, "前台服务 · 媒体播放",
                "FOREGROUND_SERVICE / FOREGROUND_SERVICE_MEDIA_PLAYBACK\n"
                        + "安装时由系统自动授予，不弹框。没有它，壁纸换成静态图后"
                        + "音频几秒内就会被系统掐掉。",
                fg ? "已授予" : "未授予", fg ? "#7FD6A0" : "#F0A85A", null, null);

        boolean notif = notifGranted();
        String notifAction = (Build.VERSION.SDK_INT < 33 || notif) ? null : "申请";
        addPermRow(list, "通知（播放控制）",
                "音乐播放器要靠这条媒体通知控制；Android 13 起由你决定是否允许。\n"
                        + "不允许也能出声，但通知栏和锁屏不会出现上一首/播放暂停/下一首按钮。",
                notif ? "已授予" : "未授予", notif ? "#7FD6A0" : "#F0A85A", notifAction,
                v -> {
                    if (Build.VERSION.SDK_INT >= 33) {
                        requestPermissions(
                                new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
                        dlg.dismiss();
                    }
                });

        boolean desk = slotService(false) != null;
        boolean lock = slotService(true) != null;
        addPermRow(list, "绑定壁纸（BIND_WALLPAPER）",
                ((desk || lock) ? "本应用正在作为壁纸运行" : "当前壁纸不是本应用")
                        + "\nsignature 级权限，只在把本应用设为壁纸时由系统授予，不能手动开关。",
                (desk || lock) ? "已生效" : "未生效",
                (desk || lock) ? "#7FD6A0" : "#F0A85A",
                "去选壁纸", v -> {
                    dlg.dismiss();
                    openWallpaperPicker();
                });

        boolean overlayOk = android.provider.Settings.canDrawOverlays(this);
        boolean ballOn = FloatingPlayerService.isEnabled(this);
        addPermRow(list, "悬浮播放球（只服务壁纸 BGM / 轮播）",
                "音乐播放器已改用通知栏/锁屏控制，不再依赖悬浮球。\n"
                        + "悬浮球只在壁纸层用：桌面/锁屏 BGM、视频轮播的进度与播放。\n"
                        + "只画一个可拖动的小球，不读屏幕内容、不模拟点击。\n"
                        + "不给也不影响壁纸、音频和通知栏播放器。",
                overlayOk ? (ballOn ? "已开启" : "已授权") : "未授权",
                overlayOk ? "#7FD6A0" : "#F0A85A",
                overlayOk ? "管理" : "去授权", v -> {
                    if (!overlayOk) {
                        try {
                            startActivityForResult(new Intent(
                                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + getPackageName())), REQ_OVERLAY);
                        } catch (Throwable ignored) {
                        }
                    } else {
                        dlg.dismiss();
                        showFloatingDialog();
                    }
                });

        addPermRow(list, "其他不需要的权限",
                "· 存储 / 所有文件访问：素材走系统文件选择器复制，不需要。\n"
                        + "· 使用情况访问（PACKAGE_USAGE_STATS）：同样放弃。\n"
                        + "不用它也不会让 BGM 一直响：桌面壁纸不是本应用、或壁纸引擎不出帧时，BGM 会自动停。",
                "不申请", "#8A8AA6", null, null);

        TextView close = smallBtn("关闭", Color.parseColor("#8ECDF7"));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.topMargin = dp(12);
        cp.gravity = Gravity.END;
        close.setOnClickListener(v -> dlg.dismiss());
        root.addView(close, cp);

        dlg.setContentView(root);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    Color.TRANSPARENT));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.5f);
        }
        dlg.show();
    }

    /** 权限面板里的一行：名称 + 状态 + 说明（+ 可选按钮） */
    private void addPermRow(LinearLayout list, String name, String detail,
                            String state, String stateColor, String action,
                            View.OnClickListener onAct) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(12));
        row.setBackground(roundBg(Color.parseColor("#1C1C2A")));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);

        TextView n = new TextView(this);
        n.setText(name);
        n.setTextColor(Color.parseColor("#EAEAF2"));
        n.setTextSize(14f);
        head.addView(n, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView st = new TextView(this);
        st.setText(state);
        st.setTextSize(11f);
        st.setTextColor(Color.parseColor(stateColor));
        head.addView(st);
        row.addView(head);

        TextView d = new TextView(this);
        d.setText(detail);
        d.setTextColor(Color.parseColor("#8A8AA6"));
        d.setTextSize(11f);
        d.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams dp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp2.topMargin = dp(4);
        row.addView(d, dp2);

        if (action != null && onAct != null) {
            TextView b = smallBtn(action, Color.parseColor("#8ECDF7"));
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bl.topMargin = dp(8);
            bl.gravity = Gravity.END;
            b.setOnClickListener(onAct);
            row.addView(b, bl);
        }

        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(6);
        list.addView(row, rp);
    }

    /** 打开系统的动态壁纸选择页（不动指针，用户自己选桌面还是锁屏） */
    private void openWallpaperPicker() {
        try {
            startActivity(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER));
        } catch (Throwable t) {
            Toast.makeText(this, "请到 桌面长按 → 壁纸 → 动态壁纸 里选 流影",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Android 13 起通知是运行时权限；更低版本安装即得 */
    private boolean notifGranted() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /* ===================== 刷新 ===================== */

    /**
     * 指针丢了但壁纸其实在跑：把"引擎正在播的那一份"补回指针。
     *
     * 壁纸引擎在指针为空时会退回库里最新的一份（只读不改），所以画面和"最新那份"一致。
     * 不补的话界面会写"未使用"，而桌面上明明放得好好的 —— 就是"明明在播却说没用"。
     * 只在服务心跳还活着时才补，没在跑就不瞎写。
     */
    private void repairSlotPointers() {
        for (boolean lock : new boolean[]{false, true}) {
            /*
             * 一个槽同一时刻只显示一种素材类型，但服务可以同时画视频/动图，
             * 所以按 _slot_kind 来修，不能按系统绑的是哪个服务来修。
             */
            String type = slotKindOf(lock);
            if (type == null) continue;

            if (!slotMounted(lock)) continue;
            if (MediaLibrary.activeName(this, type, lock) != null) continue;
            List<MediaLibrary.Item> all = MediaLibrary.list(this, type);
            if (all.isEmpty()) continue;
            MediaLibrary.setActive(this, type, all.get(0).name, lock);
            android.util.Log.i("LiveWall", "[use] repair " + type + " lock=" + lock
                    + " -> " + all.get(0).name);
        }
    }

    private void refreshAll() {
        ensureSlotOwnership();
        repairSlotPointers();
        sortMode = (int) MediaLibrary.readSettingLong(this, "setting_sort_mode", 0);
        updateSortBtns();
        String cur = currentWallpaperName();
        boolean mine = cur != null;
        currentLine.setText(mine
                ? "当前正在使用：" + cur
                : "当前壁纸不是本 App（被系统或主题商店重置了）。"
                        + "点素材的「使用」重新绑一次就回来");

        /*
         * ★ 按钮外观和文案不随状态变，也永远可点。
         *   以前"生效时红、不生效时灰 + 加后缀"，结果是「恢复桌面壁纸」灰得按不动、
         *   「恢复锁屏壁纸」却能按 —— 同类按钮自相矛盾。状态统一只写在上面的状态行里。
         */
        if (restoreBtn != null) restoreBtn.setVisibility(ViewGroup.VISIBLE);
        if (lockNote != null) {
            lockNote.setText("锁屏换回系统壁纸：点这里");
            lockNote.setClickable(true);
            lockNote.setOnClickListener(v -> openSystemWallpaperPicker());
        }
        fillList(mine);
        fillAudioList();
        // 列表画完了再量高度：超过三条就把窗口收到三格、打开内部滚动
        applyListWindow(videoListScroll, listBox);
        applyListWindow(audioListScroll, audioListBox);

        renderAudioPage();
        refreshVideoPlaylistList();
        paintFloating();

        // 开关/指针一变，宿主的启停也跟着变（幂等，重复调无害）
        syncAudioHost();
        refreshPresetList();
    }

    /** 渲染素材列表：视频和动图混在一栏，按导入时间倒序 */
    private void fillList(boolean anyActive) {
        List<MediaLibrary.Item> items = MediaLibrary.listAll(this);
        sortByMode(items);
        final List<MediaLibrary.Item> shownItems = filterByQuery(items, videoQuery);

        /*
         * 系统槽位状态在这里只取一次，往下传给每一行。
         * 原来 buildItemRow 里每行都调两遍 slotService()（读进程心跳/出帧时间戳文件，
         * 兜底还要问 WallpaperManager）—— 10 行就是 20 次系统查询，一次重刷白烧这些 IO。
         */
        final String deskSvc = slotService(false);
        final String lockSvc = slotService(true);
        final boolean shares = lockSharesDesk();

        String sig = listSignature('V', videoQuery, anyActive, shownItems, deskSvc, lockSvc, shares);
        if (sig.equals(lastVideoSig)) return;   // 内容一模一样：不重建、不闪、滚动条也不跳
        lastVideoSig = sig;

        listBox.removeAllViews();

        if (items.isEmpty()) {
            listBox.addView(emptyLine("还没有素材，点上面的「导入素材」"));
            return;
        }

        int shown = 0;
        for (MediaLibrary.Item it : shownItems) {
            listBox.addView(buildItemRow(it, anyActive, deskSvc, lockSvc, shares));
            shown++;
        }
        if (shown == 0) listBox.addView(emptyLine("没有匹配的素材"));
    }

    /**
     * 列表指纹：只要它没变，列表就完全不需要重建。
     *
     * 必须把「会影响这一行长相」的东西都算进去：条目顺序、名称（改名会变）、
     * 尺寸/时间文案、桌面/锁屏指针、排序模式、搜索词、是否在用（anyActive）、
     * 导出多选态、系统当前承载的组件。少算一项就会出现"状态变了但界面没跟着变"。
     */
    private String listSignature(char kind, String query, boolean anyActive,
                                 List<MediaLibrary.Item> items,
                                 String deskSvc, String lockSvc, boolean shares) {
        StringBuilder sb = new StringBuilder(64 + items.size() * 40);
        sb.append(kind).append('|').append(query).append('|').append(anyActive)
                .append('|').append(exportMode)
                .append('|').append(sortMode)
                .append('|').append(deskSvc).append('|').append(lockSvc).append('|').append(shares);
        for (MediaLibrary.Item it : items) {
            sb.append('\n').append(it.name).append(',').append(it.type)
                    .append(',').append(it.active).append(',').append(it.lockActive)
                    .append(',').append(it.label).append(',').append(it.timeText())
                    .append(',').append(it.sizeText());
        }
        return sb.toString();
    }

    /**
     * 按搜索词过滤 + 打分排序。
     *
     * 视频页和音频页以前各写了一份几乎一样的循环（打分、排序、收集），
     * 改一处忘另一处就会两边行为不一致 —— 统一到这里。
     */
    private java.util.List<MediaLibrary.Item> filterByQuery(
            List<MediaLibrary.Item> items, String query) {
        final String q = query == null ? "" : query.trim();
        java.util.List<MediaLibrary.Item> hit = new java.util.ArrayList<>();
        java.util.Map<MediaLibrary.Item, Integer> scores = new java.util.HashMap<>();
        for (MediaLibrary.Item it : items) {
            int sc = scoreOf(MediaLibrary.labelOf(this, it.name), it.name, q);
            if (sc > 0) {
                hit.add(it);
                scores.put(it, sc);
            }
        }
        if (!q.isEmpty()) {
            // 分数相同就保持原来的顺序（Collections.sort 是稳定排序）
            java.util.Collections.sort(hit, (x, y) ->
                    Integer.compare(scores.get(y), scores.get(x)));
        }
        return hit;
    }

    private TextView emptyLine(String s) {
        TextView empty = new TextView(this);
        empty.setText(s);
        empty.setTextColor(Color.parseColor("#6E6E8A"));
        empty.setTextSize(12f);
        return empty;
    }

    /** 音频列表：单独一栏，只有音频 */
    private void fillAudioList() {
        if (audioListBox == null) return;
        List<MediaLibrary.Item> items = MediaLibrary.listAudio(this);
        sortByMode(items);
        final List<MediaLibrary.Item> shownItems = filterByQuery(items, audioQuery);

        PlaylistStore.Song nowSong = PlaylistStore.currentSong(this, PlaylistStore.SCENE_PLAYER);
        String sig = listSignature('A', audioQuery, true, shownItems, "", "", true)
                + "|player=" + AudioMode.isPlayerEnabled(this)
                + "|now=" + (nowSong == null ? "" : nowSong.name);
        if (sig.equals(lastAudioSig)) return;
        lastAudioSig = sig;

        audioListBox.removeAllViews();
        audioRowPlayBtns.clear();

        if (items.isEmpty()) {
            audioListBox.addView(emptyLine("还没有音频。点上面的「导入素材」选一首，会自动分到这一栏"));
            return;
        }

        int shown = 0;
        for (MediaLibrary.Item it : shownItems) {
            audioListBox.addView(buildAudioRow(it));
            shown++;
        }
        if (shown == 0) audioListBox.addView(emptyLine("没有匹配的音频"));
    }

    private void refreshAudioRows() {
        lastAudioSig = null;
        fillAudioList();
    }

    /* ===================== BGM 底座 / 音乐播放器层 ===================== */

    /** BGM 底座顶部条：标题 +「打开音乐播放器」 */
    private void buildBgmTopBar(LinearLayout parent) {
        bgmTopBar = new LinearLayout(this);
        bgmTopBar.setOrientation(LinearLayout.HORIZONTAL);
        bgmTopBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#171726"));
        bg.setCornerRadius(dp(12));
        bgmTopBar.setBackground(bg);
        bgmTopBar.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView title = new TextView(this);
        title.setText("壁纸背景音乐");
        title.setTextColor(Color.WHITE);
        title.setTextSize(14f);
        bgmTopBar.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        bgmTopAction = smallBtn("打开音乐播放器", Color.parseColor("#8ECDF7"));
        bgmTopAction.setOnClickListener(v -> openPlayerLayer());
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b1.rightMargin = dp(8);
        bgmTopBar.addView(bgmTopAction, b1);

        bgmStopAction = smallBtn("停止 BGM", Color.parseColor("#E88C8C"));
        bgmStopAction.setOnClickListener(v -> toggleBgmStop());
        bgmTopBar.addView(bgmStopAction);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(bgmTopBar, lp);
    }

    /** 播放器层顶部条：黄条提示 BGM 已暂停 +「退出播放器」 */
    private void buildPlayerTopBar(LinearLayout parent) {
        playerTopBar = new LinearLayout(this);
        playerTopBar.setOrientation(LinearLayout.HORIZONTAL);
        playerTopBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#2A2410"));
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), Color.parseColor("#C9A96A"));
        playerTopBar.setBackground(bg);
        playerTopBar.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView tip = new TextView(this);
        tip.setText("音乐播放器使用中，BGM 已暂停；播放控制看通知栏/锁屏");
        tip.setTextColor(Color.parseColor("#C9A96A"));
        tip.setTextSize(12f);
        playerTopBar.addView(tip, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        playerTopAction = smallBtn("退出播放器", Color.parseColor("#7ED6A5"));
        playerTopAction.setOnClickListener(v -> exitPlayerLayer());
        playerTopBar.addView(playerTopAction);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(playerTopBar, lp);
    }

    /** 按 player_enabled 显隐两层控件；切换不动素材/歌单/参数/预设 */
    private void renderAudioPage() {
        boolean player = AudioMode.isPlayerEnabled(this);
        if (bgmTopBar != null) bgmTopBar.setVisibility(player ? View.GONE : View.VISIBLE);
        if (playerTopBar != null) playerTopBar.setVisibility(player ? View.VISIBLE : View.GONE);
        if (bgmPlaylistCard != null) bgmPlaylistCard.setVisibility(player ? View.GONE : View.VISIBLE);
        if (playerPlaylistCard != null) playerPlaylistCard.setVisibility(player ? View.VISIBLE : View.GONE);
        refreshPlaylistList();
        refreshPlayerNowBar();
    }

    /** 「音频」卡的说明正文：按当前层动态取，点「说明」才看 */
    private String audioInfoBody() {
        boolean player = AudioMode.isPlayerEnabled(this);
        String base = player
                ? "音乐库：点播放交给播放器；控制看通知栏/锁屏，不再需要悬浮球。\n"
                        + "Android 13 起要允许通知，否则通知栏没有播放按钮；不给也能出声。"
                : "BGM 配给桌面/锁屏；悬浮球管壁纸层的 BGM、视频轮播。\n"
                        + "开悬浮球才有壁纸层控制；不开不影响 BGM 播放。\n"
                        + "桌面壁纸不是本应用、或壁纸引擎不出帧时，BGM 会自动停；回到桌面再恢复。\n"
                        + "手机重启后 BGM 不会自己响，打开一次本应用即恢复（壁纸不受影响）。";
        return base + "\n\n素材的音量、音质、倍速各管各的；挂了歌单就整份歌单循环，"
                + "没挂歌单就当前单曲循环。悬浮球里可在这两种模式间切换。";
    }

    /** 打开播放器层：宿主收到 ACTION_MODE_CHANGED 立刻停 BGM；界面不自己起播放器 */
    private void openPlayerLayer() {
        AudioMode.setPlayerEnabled(this, true);
        if (Build.VERSION.SDK_INT >= 33 && !notifGranted()) {
            // 通知栏播放器依赖通知权限；不给也能出声，但下拉栏没有控制按钮
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
        }
        Toast.makeText(this, "已打开音乐播放器，BGM 已暂停；播放控制看通知栏/锁屏（没有通知权限时不会出现按钮）",
                Toast.LENGTH_SHORT).show();
        renderAudioPage();
        refreshAll();
    }

    /** 退出播放器层：宿主释放播放器，BGM 按当前四槽与门控恢复 */
    private void exitPlayerLayer() {
        AudioMode.setPlayerEnabled(this, false);
        Toast.makeText(this, "已退出播放器，回到壁纸 BGM", Toast.LENGTH_SHORT).show();
        renderAudioPage();
        refreshAll();
    }

    /**
     * 停止 BGM：弹窗细分桌面 / 锁屏 / 两路。
     * 停止 = 这一路播放器彻底释放（不是音量 0）+ 音频素材/歌单退出「使用中」，
     * 要再播就直接点素材的「使用」重新设置（会自动解除停止标记）。
     */
    private void toggleBgmStop() {
        boolean deskStopped = AudioMode.isBgmStoppedDesk(this);
        boolean lockStopped = AudioMode.isBgmStoppedLock(this);
        new AlertDialog.Builder(this)
                .setTitle("停止壁纸 BGM")
                .setMessage("停止 = 彻底释放这一路的播放器（不是音量 0），对应音频/歌单退出使用状态；"
                        + "要重新播放，点音频的「使用」再选一次即可。")
                .setPositiveButton(deskStopped ? "桌面声音（已停止）" : "停止桌面声音", (d, w) -> {
                    if (deskStopped) {
                        Toast.makeText(this, "桌面声音已停止；重新播放请点音频的「使用」",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        stopBgmRoute(false);
                    }
                })
                .setNegativeButton(lockStopped ? "锁屏声音（已停止）" : "停止锁屏声音", (d, w) -> {
                    if (lockStopped) {
                        Toast.makeText(this, "锁屏声音已停止；重新播放请点音频的「使用」",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        stopBgmRoute(true);
                    }
                })
                .setNeutralButton((deskStopped && lockStopped) ? "两路都已停止" : "两路都停", (d, w) -> {
                    if (deskStopped && lockStopped) {
                        Toast.makeText(this, "两路 BGM 都已停止；重新播放请点音频的「使用」",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        stopBgmRoute(false);
                        stopBgmRoute(true);
                    }
                })
                .show();
    }

    /** 停掉一路 BGM：置停止标记（广播让宿主 release），清空该路指针并解除歌单绑定 */
    private void stopBgmRoute(boolean lock) {
        if (lock) {
            AudioMode.setBgmStoppedLock(this, true);
            PlaylistStore.clearSlotPlaylist(this, PlaylistStore.SCENE_LOCK);
            MediaLibrary.clearActive(this, MediaLibrary.TYPE_AUDIO, true);
        } else {
            AudioMode.setBgmStoppedDesk(this, true);
            PlaylistStore.clearSlotPlaylist(this, PlaylistStore.SCENE_DESK);
            MediaLibrary.clearActive(this, MediaLibrary.TYPE_AUDIO, false);
        }
        Toast.makeText(this, lock
                        ? "锁屏声音已停止并退出使用；要重新播放，点音频的「使用」"
                        : "桌面声音已停止并退出使用；要重新播放，点音频的「使用」",
                Toast.LENGTH_SHORT).show();
        // 两路都空了（都停了或都没有素材）就把宿主一起关掉：
        // 不留一个空服务挂着前台通知空转，真正做到"停止后不耗电"
        try {
            String dName = MediaLibrary.activeName(this, MediaLibrary.TYPE_AUDIO, false);
            String lName = MediaLibrary.activeName(this, MediaLibrary.TYPE_AUDIO, true);
            boolean deskEmpty = AudioMode.isBgmStoppedDesk(this) || dName == null || dName.isEmpty();
            boolean lockEmpty = AudioMode.isBgmStoppedLock(this) || lName == null || lName.isEmpty();
            if (deskEmpty && lockEmpty && !AudioMode.isPlayerEnabled(this)) {
                try {
                    android.app.NotificationManager nm =
                            (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                    if (nm != null) nm.cancel(1001);
                } catch (Throwable ignored) {
                }
                AudioHostService.stop(this);
            }
        } catch (Throwable ignored) {
        }
        renderAudioPage();
        refreshAll();
    }

    /** 播放器队列歌单卡（SCENE_PLAYER） */
    private void buildPlayerPlaylistCard(LinearLayout parent) {
        playerPlaylistCard = newCard(parent, "播放歌单",
                "挂到音乐播放器后整份歌单循环；没挂歌单时当前单曲循环。素材的音量/音质/倍速仍各管各的。");
        addTitleAction(playerPlaylistCard, "新建歌单", this::askNewPlaylist);

        playerPlaylistBox = new LinearLayout(this);
        playerPlaylistBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent p = getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        sv.setVerticalScrollBarEnabled(false);
        sv.setScrollbarFadingEnabled(false);
        sv.setClipToPadding(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(12);
        playerPlaylistCard.addView(sv, slp);
        sv.addView(playerPlaylistBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        playerPlaylistHint = new TextView(this);
        playerPlaylistHint.setTextSize(11f);
        playerPlaylistHint.setTextColor(Color.parseColor("#8A8AA6"));
        playerPlaylistHint.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(6);
        playerPlaylistCard.addView(playerPlaylistHint, hlp);
        playerPlaylistScroll = sv;
    }

    /** 播放器层唯一一条轻量「正在播放」条：曲名 + 播放/暂停（控制主体在通知栏/锁屏） */
    private void buildPlayerNowBar(LinearLayout parent) {
        playerNowBar = new LinearLayout(this);
        playerNowBar.setOrientation(LinearLayout.HORIZONTAL);
        playerNowBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#12301F"));
        bg.setCornerRadius(dp(12));
        playerNowBar.setBackground(bg);
        playerNowBar.setPadding(dp(12), dp(10), dp(12), dp(10));

        playerNowTitle = new TextView(this);
        playerNowTitle.setTextColor(Color.WHITE);
        playerNowTitle.setTextSize(13f);
        playerNowTitle.setMaxLines(1);
        playerNowTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        playerNowBar.addView(playerNowTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        playerNowToggle = smallBtn("暂停", Color.parseColor("#7ED6A5"));
        playerNowToggle.setOnClickListener(v -> togglePlayerNow());
        playerNowBar.addView(playerNowToggle);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(playerNowBar, lp);
    }

    /** 刷新正在播放条：无曲目 / 非播放器层时整条隐藏 */
    private void refreshPlayerNowBar() {
        if (playerNowBar == null) return;
        if (!AudioMode.isPlayerEnabled(this)) {
            playerNowBar.setVisibility(View.GONE);
            return;
        }
        PlaylistStore.Song s = PlaylistStore.currentSong(this, PlaylistStore.SCENE_PLAYER);
        if (s == null || s.name == null || s.name.isEmpty()) {
            playerNowBar.setVisibility(View.GONE);
            return;
        }
        playerNowBar.setVisibility(View.VISIBLE);
        playerNowTitle.setText(PlaybackState.label(this, s.name));
        boolean playing = playerPlayingNow();
        if (playerNowToggle != null) {
            playerNowToggle.setText(playing ? "暂停" : "播放");
        }
        // 行内按钮也按真实状态改字；没有这一步，正在播放时行里还写着「播放」
        for (java.util.Map.Entry<String, TextView> e : audioRowPlayBtns.entrySet()) {
            TextView b = e.getValue();
            if (b == null) continue;
            boolean current = s.name != null && s.name.equals(e.getKey());
            b.setText(current && playing ? "暂停" : "播放");
        }
    }

    /** 直接读宿主落盘的播放状态；比 UI 上的旧点击记忆可靠 */
    private boolean playerPlayingNow() {
        try {
            org.json.JSONObject o = PlaybackState.readAudio(this);
            org.json.JSONObject p = o == null ? null : o.optJSONObject("player");
            return p != null && p.optBoolean("playing")
                    && !p.optBoolean("paused") && !p.optBoolean("completed");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void togglePlayerNow() {
        boolean playing = playerPlayingNow();
        sendAudioCmd(playing ? PlaybackState.CMD_PAUSE : PlaybackState.CMD_PLAY, false);
        playerNowToggle.setText(playing ? "播放" : "暂停");
    }

    /** 播放器层点「播放」：写单首选择并把 play 命令交给宿主（按 SCENE_PLAYER 队列播） */
    private void playAsPlayer(MediaLibrary.Item it) {
        AudioHostService.ensure(this);
        PlaylistStore.setPlayerSong(this, it.name);
        sendAudioCmd(PlaybackState.CMD_PLAY, false);
        Toast.makeText(this, "正在播放：" + PlaybackState.label(this, it.name),
                Toast.LENGTH_SHORT).show();
        refreshAll();
    }

    /** 播放歌单挂载 / 取消；挂载后按整份歌单循环，取消后当前这首单曲循环 */
    private void togglePlayerPlaylist(String playlistId) {
        if (PlaylistStore.slotPlaylistId(this, PlaylistStore.SCENE_PLAYER).equals(playlistId)) {
            PlaylistStore.Song cur = PlaylistStore.currentSong(this, PlaylistStore.SCENE_PLAYER);
            if (cur != null) PlaylistStore.setPlayerSong(this, cur.name);
            PlaylistStore.clearSlotPlaylist(this, PlaylistStore.SCENE_PLAYER);
            sendAudioCmd(PlaybackState.CMD_RELOAD, false);
            Toast.makeText(this, "已取消播放歌单，当前这首继续单曲循环", Toast.LENGTH_SHORT).show();
        } else {
            PlaylistStore.setSlotPlaylist(this, PlaylistStore.SCENE_PLAYER, playlistId);
            AudioHostService.ensure(this);
            sendAudioCmd(PlaybackState.CMD_RELOAD, false);
            sendAudioCmd(PlaybackState.CMD_PLAY, false);
            Toast.makeText(this, "已挂这份歌单并按歌单循环", Toast.LENGTH_SHORT).show();
        }
        refreshPlaylistList();
        refreshAll();
    }

    /** 同应用内音频命令：startService 送到 AudioHostService，路由由宿主按当前层决定 */
    private void sendAudioCmd(String cmd, boolean lock) {
        try {
            Intent i = new Intent(this, AudioHostService.class);
            i.setAction(PlaybackState.ACTION_AUDIO_CMD);
            i.putExtra(PlaybackState.EXTRA_CMD, cmd);
            i.putExtra(PlaybackState.EXTRA_LOCK, lock);
            /*
             * 宿主可能已经被"停止 BGM"关掉了，这里要用 startForegroundService 把它拉回来。
             * 裸 startService 在 App 退到后台之后（Android 8+）会被系统拒绝，
             * 命令被 catch 吞掉，界面就出现"挂了歌单却没声音"。
             * 服务端 onCreate 里已经 goForeground()，满足 5 秒内进前台的要求。
             */
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {
        }
    }

    /* ===================== 歌单 / 自动循环 ===================== */

    /** 音频页「歌单」卡：歌单列表（三格高，内部滑动） */
    private void buildPlaylistCard(LinearLayout parent) {
        bgmPlaylistCard = newCard(parent, "音频歌单",
                "多首音频按顺序排成一份歌单；挂到桌面/锁屏后整份歌单循环，没挂时单曲循环。\n"
                        + "素材的音量/音质/倍速仍各管各的，写在每条素材自己身上。");
        addTitleAction(bgmPlaylistCard, "新建歌单", this::askNewPlaylist);
        LinearLayout card = bgmPlaylistCard;

        playlistBox = new LinearLayout(this);
        playlistBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent p = getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        sv.setVerticalScrollBarEnabled(false);
        sv.setScrollbarFadingEnabled(false);
        sv.setClipToPadding(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(12);
        card.addView(sv, slp);
        sv.addView(playlistBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        playlistListHint = new TextView(this);
        playlistListHint.setTextSize(11f);
        playlistListHint.setTextColor(Color.parseColor("#8A8AA6"));
        playlistListHint.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(6);
        card.addView(playlistListHint, hlp);
        playlistListScroll = sv;
    }

    /* ===================== 视频轮播队列 ===================== */

    private void buildVideoPlaylistCard(LinearLayout parent) {
        videoPlaylistCard = newCard(parent, "壁纸播放列表",
                "视频轮播队列：桌面 / 锁屏各挂一份，挂了就按列表循环自动换片，没挂时单条视频循环。\n"
                        + "只记文件名，不复制视频；每条素材的倍速/帧率/画质仍各管各的。");
        addTitleAction(videoPlaylistCard, "新建播放列表", this::askNewVideoPlaylist);
        LinearLayout card = videoPlaylistCard;

        videoPlaylistBox = new LinearLayout(this);
        videoPlaylistBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent p = getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        sv.setVerticalScrollBarEnabled(false);
        sv.setScrollbarFadingEnabled(false);
        sv.setClipToPadding(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(12);
        card.addView(sv, slp);
        sv.addView(videoPlaylistBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        videoPlaylistHint = new TextView(this);
        videoPlaylistHint.setTextSize(11f);
        videoPlaylistHint.setTextColor(Color.parseColor("#8A8AA6"));
        videoPlaylistHint.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(6);
        card.addView(videoPlaylistHint, hlp);
        videoPlaylistScroll = sv;
    }

    private void refreshVideoPlaylistList() {
        if (videoPlaylistBox == null) return;
        videoPlaylistBox.removeAllViews();
        java.util.List<VideoPlaylistStore.Playlist> all = VideoPlaylistStore.list(this);
        if (all.isEmpty()) {
            videoPlaylistBox.addView(emptyLine("还没有播放列表。点上面「新建播放列表」，把视频排成轮播队列。"));
            applyListWindow(videoPlaylistScroll, videoPlaylistBox);
            return;
        }
        String deskId = VideoPlaylistStore.slotPlaylistId(this, false);
        String lockId = VideoPlaylistStore.slotPlaylistId(this, true);
        for (VideoPlaylistStore.Playlist p : all) {
            videoPlaylistBox.addView(buildVideoPlaylistRow(p, deskId, lockId));
        }
        applyListWindow(videoPlaylistScroll, videoPlaylistBox);
    }

    private View buildVideoPlaylistRow(VideoPlaylistStore.Playlist p, String deskId, String lockId) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor("#171726"));
        row.setBackground(bg);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        TextView name = new TextView(this);
        name.setText(p.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(14f);
        row.addView(name);

        TextView summary = new TextView(this);
        summary.setText(p.summary());
        summary.setTextColor(Color.parseColor("#9E9EBB"));
        summary.setTextSize(11f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(2);
        row.addView(summary, stlp);

        StringBuilder mountSb = new StringBuilder();
        if (p.id.equals(deskId)) mountSb.append("桌面轮播");
        if (p.id.equals(lockId)) mountSb.append(mountSb.length() > 0 ? " · 锁屏轮播" : "锁屏轮播");
        TextView mount = new TextView(this);
        mount.setText(mountSb.length() > 0 ? mountSb.toString() : "未挂载");
        mount.setTextColor(Color.parseColor(mountSb.length() > 0 ? "#7ED6A5" : "#6E6E8A"));
        mount.setTextSize(11f);
        LinearLayout.LayoutParams mtlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mtlp.topMargin = dp(2);
        row.addView(mount, mtlp);

        LinearLayout btns1 = new LinearLayout(this);
        btns1.setOrientation(LinearLayout.HORIZONTAL);
        btns1.setPadding(0, dp(8), 0, 0);
        TextView rename = rowBtn("改名", Color.parseColor("#C9A96A"));
        rename.setOnClickListener(v -> askRenameVideoPlaylist(p));
        btns1.addView(rename, equalBtnLp(6));
        TextView del = rowBtn("删除", Color.parseColor("#E57373"));
        del.setOnClickListener(v -> confirmRemoveVideoPlaylist(p));
        btns1.addView(del, equalBtnLp(0));
        row.addView(btns1);

        LinearLayout btns2 = new LinearLayout(this);
        btns2.setOrientation(LinearLayout.HORIZONTAL);
        btns2.setPadding(0, dp(6), 0, 0);
        boolean deskMount = p.id.equals(deskId);
        TextView deskBtn = rowBtn(deskMount ? "取消桌面" : "设置桌面",
                deskMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
        deskBtn.setOnClickListener(v -> toggleVideoSlot(false, p.id));
        btns2.addView(deskBtn, equalBtnLp(6));
        boolean lockMount = p.id.equals(lockId);
        TextView lockBtn = rowBtn(lockMount ? "取消锁屏" : "设置锁屏",
                lockMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
        lockBtn.setOnClickListener(v -> toggleVideoSlot(true, p.id));
        btns2.addView(lockBtn, equalBtnLp(0));
        row.addView(btns2);

        row.setOnClickListener(v -> showVideoPlaylistDetail(p.id));
        return row;
    }

    private void toggleVideoSlot(boolean lock, String playlistId) {
        if (VideoPlaylistStore.slotPlaylistId(this, lock).equals(playlistId)) {
            // 退回单壁纸档时，把当前正在播的这一条钉成单曲
            VideoPlaylistStore.Clip cur = VideoPlaylistStore.currentClip(this, lock);
            if (cur != null) MediaLibrary.setActive(this, MediaLibrary.TYPE_VIDEO, cur.name, lock);
            VideoPlaylistStore.clearSlotPlaylist(this, lock);
            Toast.makeText(this, (lock ? "锁屏" : "桌面") + "已取消视频轮播，当前这条继续单壁纸循环",
                    Toast.LENGTH_SHORT).show();
        } else {
            VideoPlaylistStore.setSlotPlaylist(this, lock, playlistId);
            Toast.makeText(this, (lock ? "锁屏" : "桌面") + "已挂视频轮播；从第一条开始按列表循环",
                    Toast.LENGTH_SHORT).show();
        }
        refreshVideoPlaylistList();
        refreshAll();
    }

    private void askNewVideoPlaylist() {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("播放列表名称");
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(8), dp(18), 0);
        wrap.addView(et);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("新建视频播放列表")
                .setView(wrap)
                .setPositiveButton("创建", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    VideoPlaylistStore.create(this, et.getText().toString());
                    refreshVideoPlaylistList();
                    dlg.dismiss();
                }));
        dlg.show();
    }

    private void askRenameVideoPlaylist(VideoPlaylistStore.Playlist p) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(p.name);
        et.setSelection(et.getText().length());
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(8), dp(18), 0);
        wrap.addView(et);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("播放列表改名")
                .setView(wrap)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    if (VideoPlaylistStore.rename(this, p.id, et.getText().toString())) {
                        refreshVideoPlaylistList();
                        dlg.dismiss();
                    } else {
                        Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show();
                    }
                }));
        dlg.show();
    }

    private void confirmRemoveVideoPlaylist(VideoPlaylistStore.Playlist p) {
        new AlertDialog.Builder(this)
                .setTitle("删除播放列表")
                .setMessage("删掉「" + p.name + "」？视频文件本身不会删，只是不再按这份队列轮播。")
                .setPositiveButton("删除", (d, w) -> {
                    VideoPlaylistStore.remove(this, p.id);
                    refreshVideoPlaylistList();
                    Toast.makeText(this, "播放列表已删除", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showVideoPlaylistDetail(String playlistId) {
        VideoPlaylistStore.Playlist p = VideoPlaylistStore.find(this, playlistId);
        if (p == null) {
            Toast.makeText(this, "这份播放列表已经不存在了", Toast.LENGTH_SHORT).show();
            refreshVideoPlaylistList();
            return;
        }

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(12), dp(18), dp(6));

        TextView title = new TextView(this);
        title.setText(p.name + "　" + p.summary());
        title.setTextColor(Color.WHITE);
        title.setTextSize(14f);
        col.addView(title);

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setView(col)
                .setNegativeButton("关闭", null)
                .create();

        LinearLayout mountRow = new LinearLayout(this);
        mountRow.setOrientation(LinearLayout.HORIZONTAL);
        mountRow.setPadding(0, dp(8), 0, 0);
        boolean deskMount = p.id.equals(VideoPlaylistStore.slotPlaylistId(this, false));
        TextView deskBtn = rowBtn(deskMount ? "取消桌面" : "设置桌面",
                deskMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
        deskBtn.setOnClickListener(v -> {
            dlg.dismiss();
            toggleVideoSlot(false, p.id);
            showVideoPlaylistDetail(p.id);
        });
        mountRow.addView(deskBtn, rowBtnLp(0));
        boolean lockMount = p.id.equals(VideoPlaylistStore.slotPlaylistId(this, true));
        TextView lockBtn = rowBtn(lockMount ? "取消锁屏" : "设置锁屏",
                lockMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
        lockBtn.setOnClickListener(v -> {
            dlg.dismiss();
            toggleVideoSlot(true, p.id);
            showVideoPlaylistDetail(p.id);
        });
        mountRow.addView(lockBtn, rowBtnLp(6));
        col.addView(mountRow);

        TextView queueTitle = new TextView(this);
        queueTitle.setText("队列");
        queueTitle.setTextColor(Color.parseColor("#8A8AA6"));
        queueTitle.setTextSize(12f);
        LinearLayout.LayoutParams qtlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qtlp.topMargin = dp(10);
        col.addView(queueTitle, qtlp);

        ScrollView clipScroll = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent par = getParent();
                    if (par != null) par.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        clipScroll.setVerticalScrollBarEnabled(false);
        LinearLayout clipBox = new LinearLayout(this);
        clipBox.setOrientation(LinearLayout.VERTICAL);
        clipScroll.addView(clipBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(78) * 3);
        cslp.topMargin = dp(6);
        col.addView(clipScroll, cslp);

        if (p.size() == 0) {
            clipBox.addView(emptyLine("队列为空：从下面的视频素材里挑几个加入。"));
        }
        for (int i = 0; i < p.size(); i++) {
            VideoPlaylistStore.Clip c = p.clipAt(i);
            clipBox.addView(buildVideoClipRow(p, c.name, i,
                    () -> { dlg.dismiss(); showVideoPlaylistDetail(p.id); }));
        }

        TextView addTitle = new TextView(this);
        addTitle.setText("从当前视频素材加入");
        addTitle.setTextColor(Color.parseColor("#8A8AA6"));
        addTitle.setTextSize(12f);
        LinearLayout.LayoutParams atlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        atlp.topMargin = dp(10);
        col.addView(addTitle, atlp);

        ScrollView addScroll = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent par = getParent();
                    if (par != null) par.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        addScroll.setVerticalScrollBarEnabled(false);
        LinearLayout addBox = new LinearLayout(this);
        addBox.setOrientation(LinearLayout.VERTICAL);
        addScroll.addView(addBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams aslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(64) * 3);
        aslp.topMargin = dp(6);
        col.addView(addScroll, aslp);

        boolean any = false;
        for (MediaLibrary.Item vid : MediaLibrary.list(this, MediaLibrary.TYPE_VIDEO)) {
            if (p.indexOf(vid.name) >= 0) continue;
            any = true;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView nm = new TextView(this);
            nm.setText(vid.label != null ? vid.label : vid.name);
            nm.setTextColor(Color.WHITE);
            nm.setTextSize(13f);
            row.addView(nm, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView add = rowBtn("加入", Color.parseColor("#7ED6A5"));
            add.setOnClickListener(v -> {
                VideoPlaylistStore.addClip(this, p.id, vid.name);
                Toast.makeText(this, "已加入轮播队列", Toast.LENGTH_SHORT).show();
                dlg.dismiss();
                showVideoPlaylistDetail(p.id);
            });
            row.addView(add, rowBtnLp(0));
            addBox.addView(row);
        }
        if (!any) addBox.addView(emptyLine("其余视频都已在这份队列里。"));

        dlg.show();
    }

    private View buildVideoClipRow(VideoPlaylistStore.Playlist p, String name, int index,
                                   Runnable reopen) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor("#171726"));
        row.setBackground(bg);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        TextView nm = new TextView(this);
        nm.setText((index + 1) + ". " + name);
        nm.setTextColor(Color.WHITE);
        nm.setTextSize(13f);
        row.addView(nm);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(8), 0, 0);
        TextView up = rowBtn("上移", Color.parseColor("#8ECDF7"));
        up.setEnabled(index > 0);
        up.setOnClickListener(v -> {
            VideoPlaylistStore.moveClip(this, p.id, name, -1);
            reopen.run();
        });
        btns.addView(up, rowBtnLp(0));
        TextView down = rowBtn("下移", Color.parseColor("#8ECDF7"));
        down.setEnabled(index < p.size() - 1);
        down.setOnClickListener(v -> {
            VideoPlaylistStore.moveClip(this, p.id, name, 1);
            reopen.run();
        });
        btns.addView(down, rowBtnLp(6));
        TextView out = rowBtn("移出", Color.parseColor("#E57373"));
        out.setOnClickListener(v -> {
            VideoPlaylistStore.removeClip(this, p.id, name);
            reopen.run();
        });
        btns.addView(out, rowBtnLp(6));
        row.addView(btns);
        return row;
    }

    private void refreshPlaylistList() {
        boolean player = AudioMode.isPlayerEnabled(this);
        java.util.List<PlaylistStore.Playlist> all = PlaylistStore.list(this);
        if (player) {
            if (playerPlaylistBox == null) return;
            playerPlaylistBox.removeAllViews();
            if (all.isEmpty()) {
                playerPlaylistBox.addView(emptyLine("还没有歌单。点上面「新建歌单」，把多首排成一份队列。"));
                applyListWindow(playerPlaylistScroll, playerPlaylistBox);
                return;
            }
            String playerId = PlaylistStore.slotPlaylistId(this, PlaylistStore.SCENE_PLAYER);
            for (PlaylistStore.Playlist p : all) {
                playerPlaylistBox.addView(buildPlaylistRow(p, playerId, "", true));
            }
            applyListWindow(playerPlaylistScroll, playerPlaylistBox);
            return;
        }
        if (playlistBox == null) return;
        playlistBox.removeAllViews();
        if (all.isEmpty()) {
            playlistBox.addView(emptyLine("还没有歌单。点上面「新建歌单」，把多首音频排成一份队列。"));
            applyListWindow(playlistListScroll, playlistBox);
            return;
        }
        String deskId = PlaylistStore.slotPlaylistId(this, false);
        String lockId = PlaylistStore.slotPlaylistId(this, true);
        for (PlaylistStore.Playlist p : all) {
            playlistBox.addView(buildPlaylistRow(p, deskId, lockId, false));
        }
        applyListWindow(playlistListScroll, playlistBox);
    }

    private View buildPlaylistRow(PlaylistStore.Playlist p, String deskId, String lockId,
                                  boolean playerPane) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor("#171726"));
        row.setBackground(bg);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        TextView name = new TextView(this);
        name.setText(p.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(14f);
        row.addView(name);

        TextView summary = new TextView(this);
        summary.setText(p.summary());
        summary.setTextColor(Color.parseColor("#9E9EBB"));
        summary.setTextSize(11f);
        summary.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(2);
        row.addView(summary, stlp);

        TextView mount = new TextView(this);
        boolean mountOn;
        if (playerPane) {
            mountOn = p.id.equals(deskId);
            mount.setText(mountOn ? "已挂播放器队列" : "未挂到播放器队列 · 点行查看");
            mount.setTextColor(Color.parseColor(mountOn ? "#7ED6A5" : "#6E6E8A"));
        } else {
            StringBuilder mountSb = new StringBuilder();
            if (p.id.equals(deskId)) mountSb.append("已挂桌面");
            if (p.id.equals(lockId)) mountSb.append(mountSb.length() > 0 ? " · 已挂锁屏" : "已挂锁屏");
            mountOn = mountSb.length() > 0;
            if (mountOn) {
                mount.setText(mountSb.toString());
                mount.setTextColor(Color.parseColor("#7ED6A5"));
            } else {
                mount.setText("未挂载");
                mount.setTextColor(Color.parseColor("#6E6E8A"));
            }
        }
        mount.setTextSize(11f);
        LinearLayout.LayoutParams mtlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mtlp.topMargin = dp(2);
        row.addView(mount, mtlp);

        // 第一行：改名 / 删除（等宽）
        LinearLayout btns1 = new LinearLayout(this);
        btns1.setOrientation(LinearLayout.HORIZONTAL);
        btns1.setPadding(0, dp(8), 0, 0);
        TextView rename = rowBtn("改名", Color.parseColor("#C9A96A"));
        rename.setOnClickListener(v -> askRenamePlaylist(p));
        btns1.addView(rename, equalBtnLp(6));
        TextView del = rowBtn("删除", Color.parseColor("#E57373"));
        del.setOnClickListener(v -> confirmRemovePlaylist(p));
        btns1.addView(del, equalBtnLp(0));
        row.addView(btns1, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 第二行：播放器层「播放这个歌单」；BGM 层「设置桌面 / 设置锁屏」（等宽）
        LinearLayout btns2 = new LinearLayout(this);
        btns2.setOrientation(LinearLayout.HORIZONTAL);
        btns2.setPadding(0, dp(6), 0, 0);
        if (playerPane) {
            TextView playBtn = rowBtn(mountOn ? "取消播放器挂载" : "播放这个歌单",
                    mountOn ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
            playBtn.setOnClickListener(v -> togglePlayerPlaylist(p.id));
            btns2.addView(playBtn, equalBtnLp(0));
        } else {
            boolean deskMount = p.id.equals(deskId);
            TextView deskMountBtn = rowBtn(deskMount ? "取消桌面" : "设置桌面",
                    deskMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
            deskMountBtn.setOnClickListener(v -> toggleSlotPlaylist(false, p.id));
            btns2.addView(deskMountBtn, equalBtnLp(6));

            boolean lockMount = p.id.equals(lockId);
            TextView lockMountBtn = rowBtn(lockMount ? "取消锁屏" : "设置锁屏",
                    lockMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
            lockMountBtn.setOnClickListener(v -> toggleSlotPlaylist(true, p.id));
            btns2.addView(lockMountBtn, equalBtnLp(0));
        }
        row.addView(btns2, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 整行（标题/摘要/状态区）点行进详情；按钮自身 clickable 消费点击，不会再触发行点击
        row.setOnClickListener(v -> showPlaylistDetail(p.id));

        return row;
    }

    /** 等宽按钮布局：weight=1 平分一行，避免文字被压成竖排 */
    private LinearLayout.LayoutParams equalBtnLp(int rightMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(rightMarginDp);
        return lp;
    }

    private LinearLayout.LayoutParams rowBtnLp(int leftMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        if (leftMarginDp > 0) lp.leftMargin = dp(leftMarginDp);
        return lp;
    }

    private void toggleSlotPlaylist(boolean lock, String playlistId) {
        if (PlaylistStore.slotPlaylistId(this, lock).equals(playlistId)) {
            // 退回单曲档时，把“当前正在播的这首”钉成单曲，而不是退回挂载前的旧曲目
            PlaylistStore.Song cur = PlaylistStore.currentSong(this, lock);
            if (cur != null) MediaLibrary.setActive(this, MediaLibrary.TYPE_AUDIO, cur.name, lock);
            PlaylistStore.clearSlotPlaylist(this, lock);
            // 这一路之前被「停止 BGM」停过的话，这里也要解除停止：用户点挂了歌单就是要听
            if (lock) AudioMode.setBgmStoppedLock(this, false);
            else AudioMode.setBgmStoppedDesk(this, false);
            MediaLibrary.writeSettingInt(this, lock ? "audio_on_lock" : "audio_on", 1);
            sendAudioCmd(PlaybackState.CMD_RELOAD, lock);
            Toast.makeText(this, (lock ? "锁屏" : "桌面") + "已取消歌单挂载，当前这首继续单曲循环",
                    Toast.LENGTH_SHORT).show();
        } else {
            PlaylistStore.setSlotPlaylist(this, lock, playlistId);
            // 挂了歌单就是要听：先解除这一路的「停止 BGM」标记、把开关打开，
            // 否则下面的 CMD_RELOAD 会被服务端的停止守卫直接丢掉，界面显示已挂却没声音
            if (lock) AudioMode.setBgmStoppedLock(this, false);
            else AudioMode.setBgmStoppedDesk(this, false);
            MediaLibrary.writeSettingInt(this, lock ? "audio_on_lock" : "audio_on", 1);
            // 强制这一槽重建播放器：第 1 首可能正是当前在播的素材，不重载会
            // 继续用旧的无缝循环 WavLoopPlayer，永远播不完、切不了下一首
            sendAudioCmd(PlaybackState.CMD_RELOAD, lock);
            Toast.makeText(this, (lock ? "锁屏" : "桌面") + "已挂这份歌单，按歌单循环",
                    Toast.LENGTH_SHORT).show();
        }
        refreshPlaylistList();
        refreshAll();
    }

    private void askNewPlaylist() {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("歌单名称");
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(8), dp(18), 0);
        wrap.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("新建歌单")
                .setView(wrap)
                .setPositiveButton("创建", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String name = et.getText().toString().trim();
                    PlaylistStore.create(this, name);
                    refreshPlaylistList();
                    refreshAll();
                    dlg.dismiss();
                }));
        dlg.show();
    }

    private void askRenamePlaylist(PlaylistStore.Playlist p) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(p.name);
        et.setSelection(et.getText().length());
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(8), dp(18), 0);
        wrap.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("歌单改名")
                .setView(wrap)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String name = et.getText().toString().trim();
                    if (PlaylistStore.rename(this, p.id, name)) {
                        refreshPlaylistList();
                        refreshAll();
                        dlg.dismiss();
                    } else {
                        Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show();
                    }
                }));
        dlg.show();
    }

    private void confirmRemovePlaylist(PlaylistStore.Playlist p) {
        new AlertDialog.Builder(this)
                .setTitle("删除歌单")
                .setMessage("删掉歌单「" + p.name + "」？音频文件本身不会删，只是不再按这份队列播。")
                .setPositiveButton("删除", (d, w) -> {
                    PlaylistStore.remove(this, p.id);
                    refreshPlaylistList();
                    refreshAll();
                    Toast.makeText(this, "歌单已删除", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 素材是否挂在桌面/锁屏歌单里，返回行内小字标记 */
    private String playlistTags(String name) {
        StringBuilder sb = new StringBuilder();
        if (AudioMode.isPlayerEnabled(this)) {
            PlaylistStore.Playlist pl = PlaylistStore.slotPlaylist(this, PlaylistStore.SCENE_PLAYER);
            if (pl != null && pl.indexOf(name) >= 0) sb.append("播放歌单 ");
        } else {
            PlaylistStore.Playlist d = PlaylistStore.slotPlaylist(this, false);
            PlaylistStore.Playlist l = PlaylistStore.slotPlaylist(this, true);
            if (d != null && d.indexOf(name) >= 0) sb.append("桌面歌单 ");
            if (l != null && l.indexOf(name) >= 0) sb.append("锁屏歌单");
        }
        return sb.toString().trim();
    }

    /** 歌单详情：曲目队列（三格高内部滑动）+ 挂载 + 从素材列表加入 */
    private void showPlaylistDetail(String playlistId) {
        PlaylistStore.Playlist p = PlaylistStore.find(this, playlistId);
        if (p == null) {
            Toast.makeText(this, "这份歌单已经不存在了", Toast.LENGTH_SHORT).show();
            refreshPlaylistList();
            return;
        }

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(12), dp(18), dp(6));

        TextView title = new TextView(this);
        title.setText(p.name + "　" + p.summary());
        title.setTextColor(Color.WHITE);
        title.setTextSize(14f);
        col.addView(title);

        // 挂载按钮：播放器层挂 SCENE_PLAYER；BGM 底座挂桌面 / 锁屏各自独立
        LinearLayout mountRow = new LinearLayout(this);
        mountRow.setOrientation(LinearLayout.HORIZONTAL);
        mountRow.setPadding(0, dp(8), 0, 0);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setView(col)
                .setNegativeButton("关闭", null)
                .create();
        // 歌单增删只改 prefs；关闭弹窗时把卡片摘要和素材行内的歌单标签一起刷新
        dlg.setOnDismissListener(d -> {
            refreshPlaylistList();
            refreshAudioRows();
        });
        if (AudioMode.isPlayerEnabled(this)) {
            boolean playerMount = p.id.equals(
                    PlaylistStore.slotPlaylistId(this, PlaylistStore.SCENE_PLAYER));
            TextView playBtn = rowBtn(playerMount ? "取消播放器挂载" : "播放这个歌单",
                    playerMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
            playBtn.setOnClickListener(v -> {
                dlg.dismiss();
                togglePlayerPlaylist(p.id);
                showPlaylistDetail(p.id);
            });
            mountRow.addView(playBtn, rowBtnLp(0));
        } else {
            boolean deskMount = p.id.equals(PlaylistStore.slotPlaylistId(this, false));
            boolean lockMount = p.id.equals(PlaylistStore.slotPlaylistId(this, true));
            TextView deskBtn = rowBtn(deskMount ? "取消桌面" : "设置桌面",
                    deskMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
            deskBtn.setOnClickListener(v -> {
                dlg.dismiss();
                toggleSlotPlaylist(false, p.id);
                showPlaylistDetail(p.id);
            });
            mountRow.addView(deskBtn, rowBtnLp(0));
            TextView lockBtn = rowBtn(lockMount ? "取消锁屏" : "设置锁屏",
                    lockMount ? Color.parseColor("#E57373") : Color.parseColor("#7ED6A5"));
            lockBtn.setOnClickListener(v -> {
                dlg.dismiss();
                toggleSlotPlaylist(true, p.id);
                showPlaylistDetail(p.id);
            });
            mountRow.addView(lockBtn, rowBtnLp(6));
        }
        col.addView(mountRow);

        // 曲目列表：三格高，内部滑动
        java.util.Set<String> present = new java.util.HashSet<>();
        for (MediaLibrary.Item a : MediaLibrary.listAudio(this)) present.add(a.name);

        ScrollView songScroll = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent par = getParent();
                    if (par != null) par.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        songScroll.setVerticalScrollBarEnabled(false);
        LinearLayout songBox = new LinearLayout(this);
        songBox.setOrientation(LinearLayout.VERTICAL);
        songScroll.addView(songBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(86) * 3);
        sslp.topMargin = dp(10);
        col.addView(songScroll, sslp);

        if (p.size() == 0) {
            songBox.addView(emptyLine("歌单为空：从下面的音频素材里挑一首加入。"));
        }
        for (int i = 0; i < p.size(); i++) {
            PlaylistStore.Song s = p.songAt(i);
            songBox.addView(buildSongRow(p, s.name, present.contains(s.name), i,
                    () -> { dlg.dismiss(); showPlaylistDetail(p.id); }));
        }

        // 可加入的音频素材（不复制文件，只记文件名）
        TextView addTitle = new TextView(this);
        addTitle.setText("从当前音频素材加入");
        addTitle.setTextColor(Color.parseColor("#8A8AA6"));
        addTitle.setTextSize(12f);
        LinearLayout.LayoutParams atl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        atl.topMargin = dp(12);
        col.addView(addTitle, atl);

        ScrollView addScroll = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent par = getParent();
                    if (par != null) par.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        addScroll.setVerticalScrollBarEnabled(false);
        LinearLayout addBox = new LinearLayout(this);
        addBox.setOrientation(LinearLayout.VERTICAL);
        addScroll.addView(addBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams aslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(86) * 3);
        aslp.topMargin = dp(6);
        col.addView(addScroll, aslp);

        boolean any = false;
        for (MediaLibrary.Item a : MediaLibrary.listAudio(this)) {
            if (p.indexOf(a.name) >= 0) continue;
            any = true;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView nm = new TextView(this);
            nm.setText(a.label != null ? a.label : a.name);
            nm.setTextColor(Color.WHITE);
            nm.setTextSize(13f);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(nm, nlp);
            TextView add = rowBtn("加入", Color.parseColor("#7ED6A5"));
            add.setOnClickListener(v -> {
                PlaylistStore.addSong(this, p.id, a.name);
                Toast.makeText(this, "已加入歌单", Toast.LENGTH_SHORT).show();
                dlg.dismiss();
                showPlaylistDetail(p.id);
            });
            row.addView(add, rowBtnLp(0));
            addBox.addView(row);
        }
        if (!any) addBox.addView(emptyLine("其余音频都已在这份歌单里。"));

        dlg.show();
    }

    private View buildSongRow(PlaylistStore.Playlist p, String songName, boolean exists, int index,
                              Runnable reopen) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor("#171726"));
        row.setBackground(bg);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        TextView nm = new TextView(this);
        nm.setText(songName);
        nm.setTextColor(exists ? Color.WHITE : Color.parseColor("#E57373"));
        nm.setTextSize(13f);
        row.addView(nm);
        if (!exists) {
            TextView miss = new TextView(this);
            miss.setText("素材缺失：文件已被删，移出歌单即可");
            miss.setTextColor(Color.parseColor("#E57373"));
            miss.setTextSize(10f);
            row.addView(miss);
        }

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(8), 0, 0);

        TextView up = rowBtn("上移", Color.parseColor("#8ECDF7"));
        up.setEnabled(index > 0);
        up.setOnClickListener(v -> {
            PlaylistStore.moveSong(this, p.id, songName, -1);
            reopen.run();
        });
        btns.addView(up, rowBtnLp(0));

        TextView down = rowBtn("下移", Color.parseColor("#8ECDF7"));
        down.setEnabled(index < p.size() - 1);
        down.setOnClickListener(v -> {
            PlaylistStore.moveSong(this, p.id, songName, 1);
            reopen.run();
        });
        btns.addView(down, rowBtnLp(6));

        TextView param = rowBtn("参数", Color.parseColor("#C9A96A"));
        param.setOnClickListener(v -> showSongParamsDialog(p.id, songName));
        btns.addView(param, rowBtnLp(6));

        TextView out = rowBtn("移出", Color.parseColor("#E57373"));
        out.setOnClickListener(v -> {
            PlaylistStore.removeSong(this, p.id, songName);
            reopen.run();
        });
        btns.addView(out, rowBtnLp(6));

        row.addView(btns);
        return row;
    }

    /** 歌单内单条素材的参数：只写这条素材自己的 sidecar，不写歌单数据 */
    private void showSongParamsDialog(String playlistId, String songName) {
        MediaLibrary.Item songItem = null;
        for (MediaLibrary.Item a : MediaLibrary.listAudio(this)) {
            if (a.name.equals(songName)) { songItem = a; break; }
        }
        if (songItem == null || songItem.file == null) {
            Toast.makeText(this, "素材文件已缺失，无法调参数", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(12), dp(18), dp(6));

        TextView note = new TextView(this);
        note.setText("这里调的是「" + songName + "」自己的音量/音质/倍速；歌单只记队列，不存参数。");
        note.setTextColor(Color.parseColor("#6E6E8A"));
        note.setTextSize(10f);
        col.addView(note);

        // 音量（素材自己保存的原始值）
        TextView volLabel = new TextView(this);
        volLabel.setText("音量（素材自身值）");
        volLabel.setTextColor(Color.parseColor("#8A8AA6"));
        volLabel.setTextSize(12f);
        col.addView(volLabel);
        int curVol = MediaLibrary.volumeOf(this, songName);
        android.widget.SeekBar sb = new android.widget.SeekBar(this);
        sb.setMax(100);
        sb.setProgress(curVol);
        TextView pct = new TextView(this);
        pct.setText(curVol + "%");
        pct.setTextColor(Color.parseColor("#8ECDF7"));
        pct.setTextSize(12f);
        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.setGravity(Gravity.CENTER_VERTICAL);
        volRow.addView(sb, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        volRow.addView(pct);
        col.addView(volRow);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                pct.setText(p + "%");
                if (!fromUser) return;
                MediaLibrary.clearPresetParams(SettingsActivity.this, songName);
                MediaLibrary.setVolume(SettingsActivity.this, songName, p);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) { }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                MediaLibrary.clearPresetParams(SettingsActivity.this, songName);
                MediaLibrary.setVolume(SettingsActivity.this, songName, s.getProgress());
            }
        });

        // 音质 100/75/50
        TextView aqLabel = new TextView(this);
        aqLabel.setText("音质（素材自身值）");
        aqLabel.setTextColor(Color.parseColor("#8A8AA6"));
        aqLabel.setTextSize(12f);
        col.addView(aqLabel);
        LinearLayout aqRow = new LinearLayout(this);
        aqRow.setOrientation(LinearLayout.HORIZONTAL);
        final int[] aqValues = {100, 75, 50};
        final String[] aqLabels = {"100%", "75%", "50%"};
        final int[] aq = {MediaLibrary.audioQualityOf(this, songName)};
        final TextView[] aqBtns = new TextView[aqValues.length];
        for (int i = 0; i < aqValues.length; i++) {
            final int idx = i;
            TextView b = smallBtn(aqLabels[i], Color.parseColor("#8ECDF7"));
            b.setOnClickListener(v -> {
                aq[0] = aqValues[idx];
                MediaLibrary.clearPresetParams(SettingsActivity.this, songName);
                MediaLibrary.setAudioQuality(SettingsActivity.this, songName, aq[0]);
                paintChoiceButtons(aqBtns, aqValues, aq[0]);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(6);
            aqRow.addView(b, lp);
            aqBtns[i] = b;
        }
        col.addView(aqRow);
        paintChoiceButtons(aqBtns, aqValues, aq[0]);

        // 倍速
        TextView spLabel = new TextView(this);
        spLabel.setText("倍速（素材自身值）");
        spLabel.setTextColor(Color.parseColor("#8A8AA6"));
        spLabel.setTextSize(12f);
        LinearLayout.LayoutParams spl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spl.topMargin = dp(8);
        col.addView(spLabel, spl);
        LinearLayout speedRow = SpeedBar.build(this, MediaLibrary.speedOf(this, songName), v -> {
            MediaLibrary.clearPresetParams(SettingsActivity.this, songName);
            MediaLibrary.setSpeed(SettingsActivity.this, songName, v);
        });
        col.addView(speedRow);

        new AlertDialog.Builder(this)
                .setTitle(songName)
                .setView(col)
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 音频行「歌单」入口：选一份歌单把这首加进去（addSong 天然去重） */
    private void showAddToPlaylistDialog(MediaLibrary.Item it) {
        java.util.List<PlaylistStore.Playlist> all = PlaylistStore.list(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(12), dp(18), dp(6));

        TextView title = new TextView(this);
        title.setText("把「" + (it.label != null ? it.label : it.name) + "」加入哪份歌单");
        title.setTextColor(Color.WHITE);
        title.setTextSize(14f);
        col.addView(title);

        ScrollView boxScroll = new ScrollView(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    ViewParent par = getParent();
                    if (par != null) par.requestDisallowInterceptTouchEvent(true);
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        boxScroll.setVerticalScrollBarEnabled(false);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        boxScroll.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(86) * 3);
        blp.topMargin = dp(10);
        col.addView(boxScroll, blp);

        if (all.isEmpty()) {
            box.addView(emptyLine("还没有歌单，先回音频页「歌单」卡新建一份。"));
        }
        for (PlaylistStore.Playlist p : all) {
            boolean in = p.indexOf(it.name) >= 0;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView nm = new TextView(this);
            nm.setText(p.name + "　" + p.summary());
            nm.setTextColor(in ? Color.parseColor("#6E6E8A") : Color.WHITE);
            nm.setTextSize(13f);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(nm, nlp);
            TextView btn = rowBtn(in ? "已在歌单" : "加入",
                    in ? Color.parseColor("#6E6E8A") : Color.parseColor("#7ED6A5"));
            btn.setEnabled(!in);
            btn.setOnClickListener(v -> {
                PlaylistStore.addSong(this, p.id, it.name);
                Toast.makeText(this, "已加入「" + p.name + "」", Toast.LENGTH_SHORT).show();
                refreshPlaylistList();
                refreshAudioRows();
                refreshAll();
            });
            row.addView(btn, rowBtnLp(0));
            box.addView(row);
        }

        new AlertDialog.Builder(this)
                .setView(col)
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 音频一行：音符块 + 名称 + 状态 + 行操作。
     * 播放器层：播放 / 加入歌单 / 参数 / 删除；BGM 层：使用 / 参数 / 删除 / 加入歌单。
     */
    private View buildAudioRow(MediaLibrary.Item it) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));

        final boolean player = AudioMode.isPlayerEnabled(this);

        // 音符块（音频没有缩略图，用一个音符占位，保持和视频行一致的结构）
        TextView icon = new TextView(this);
        icon.setText("♪");
        icon.setTextSize(24f);
        icon.setGravity(Gravity.CENTER);
        icon.setTextColor(Color.parseColor("#8ECDF7"));
        GradientDrawable ibg = new GradientDrawable();
        ibg.setCornerRadius(dp(10));
        ibg.setColor(Color.parseColor("#1E1E2E"));
        icon.setBackground(ibg);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(58), dp(58));
        ilp.rightMargin = dp(12);
        row.addView(icon, ilp);

        if (player) {
            // 播放器层：点音符 = 正式播放，交给宿主（不另造试听播放器）
            icon.setOnClickListener(v -> playAsPlayer(it));
            icon.setOnLongClickListener(v -> {
                playAsPlayer(it);
                return true;
            });
        } else {
            // BGM 底座：点音符 = 唯一一套轻量试听弹窗（长按同义）
            icon.setOnClickListener(v -> showAudioPreview(it));
            icon.setOnLongClickListener(v -> {
                showAudioPreview(it);
                return true;
            });
        }

        // 使用中高亮：BGM 看四槽指针；播放器层看当前播放器曲目
        boolean inUse;
        if (player) {
            PlaylistStore.Song ps = PlaylistStore.currentSong(this, PlaylistStore.SCENE_PLAYER);
            inUse = ps != null && it.name.equals(ps.name);
        } else {
            inUse = it.active || it.lockActive;
        }
        applyRowLook(row, it, inUse, false, player ? "当前曲目" : "使用中");

        // 归属歌单的小字标记
        String tags = playlistTags(it.name);
        if (!tags.isEmpty()) {
            TextView tag = new TextView(this);
            tag.setText(tags);
            tag.setTextColor(Color.parseColor("#C9A96A"));
            tag.setTextSize(10f);
            ViewGroup col = row.getChildAt(1) instanceof ViewGroup
                    ? (ViewGroup) row.getChildAt(1) : null;
            if (col instanceof LinearLayout) {
                LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tl.topMargin = dp(2);
                ((LinearLayout) col).addView(tag, tl);
            }
        }

        // 名称/状态占一整行，操作按钮放到下面一行；四个按钮挤在同一行会把名称压到只剩几个字
        LinearLayout content = row.getChildAt(1) instanceof LinearLayout
                ? (LinearLayout) row.getChildAt(1) : null;
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        if (content != null) {
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.topMargin = dp(6);
            content.addView(actions, alp);
        }

        final TextView dot;
        if (player) {
            // 播放器层行操作：播放 / 加入歌单 / 参数 / 删除；不出现使用/桌面/锁屏
            TextView playBtn = rowBtn("播放", Color.parseColor("#7ED6A5"));
            playBtn.setOnClickListener(v -> {
                PlaylistStore.Song cur = PlaylistStore.currentSong(
                        SettingsActivity.this, PlaylistStore.SCENE_PLAYER);
                if (cur != null && it.name.equals(cur.name)) {
                    boolean playing = playerPlayingNow();
                    sendAudioCmd(playing ? PlaybackState.CMD_PAUSE
                            : PlaybackState.CMD_PLAY, false);
                    playBtn.setText(playing ? "播放" : "暂停");
                } else {
                    playAsPlayer(it);
                }
            });
            audioRowPlayBtns.put(it.name, playBtn);
            TextView addPl = rowBtn("歌单", Color.parseColor("#C9A96A"));
            addPl.setOnClickListener(v -> showAddToPlaylistDialog(it));
            TextView paramBtn = rowBtn("参数", Color.parseColor("#C9A227"));
            paramBtn.setOnClickListener(v -> showMaterialParams(it));
            TextView delBtn = rowBtn("删除", Color.parseColor("#E57373"));
            delBtn.setOnClickListener(v -> confirmDelete(it));
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bp.rightMargin = dp(6);
            actions.addView(playBtn, bp);
            actions.addView(addPl, bp);
            actions.addView(paramBtn, bp);
            actions.addView(delBtn);
            if (exportMode) {
                playBtn.setVisibility(View.GONE);
                addPl.setVisibility(View.GONE);
                paramBtn.setVisibility(View.GONE);
                delBtn.setVisibility(View.GONE);
            }
            dot = buildSelectDot(it);
            actions.addView(dot);
        } else {
            // BGM 底座行操作：使用 / 参数 / 删除 / 加入歌单
            dot = addRowActions(actions, it, () -> showAudioSlotDialog(it));
            TextView addPl = rowBtn("歌单", Color.parseColor("#C9A96A"));
            addPl.setOnClickListener(v -> showAddToPlaylistDialog(it));
            if (exportMode) addPl.setVisibility(View.GONE);
            LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ap.rightMargin = dp(6);
            actions.addView(addPl, ap);
        }

        // 平时整行点一下 = 改名；多选时整行点一下 = 勾选/取消
        row.setOnClickListener(v -> {
            if (exportMode) toggleSelect(it.name, dot);
            else askRename(it);
        });

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(8);
        row.setLayoutParams(rowLp);
        return row;
    }

    /**
     * 音频「使用」：先把倍速定下来，再选放桌面 / 锁屏 / 两路都用。
     * （实现在下方 onUseClick 附近，和视频入口放一起，避免两处文案不一致。）
     */

    private void useAudio(MediaLibrary.Item it, boolean lock) {
        // 点「使用素材」：清掉这条素材身上的预设覆盖层，回到素材自己保存的参数
        MediaLibrary.clearPresetParams(this, it.name);
        // 重新点「使用」= 解除这一路的 BGM 停止标记，重新开始播放
        if (lock) AudioMode.setBgmStoppedLock(this, false);
        else AudioMode.setBgmStoppedDesk(this, false);
        MediaLibrary.setActive(this, MediaLibrary.TYPE_AUDIO, it.name, lock);
        MediaLibrary.markUsed(this, it.name);
        // 选完顺手把这一槽的声音打开，不然"选了却不响"像坏了
        MediaLibrary.writeSettingInt(this, lock ? "audio_on_lock" : "audio_on", 1);
        // 写指针会触发全局重置广播：视频那一面也会从头播（用户口径：任一素材更换 = 全部重置）
        // 播放交给 AudioHostService：它按"亮屏/锁屏/息屏"自己判，界面只负责改指针和开关
        refreshAll();
    }

    /** 一行素材：缩略图 + 名称 + 大小时间 + 使用/删除 */
    /**
     * 素材行（视频 / 音频）共用的外观：选中态描边 + 名称 / 桌面锁屏状态 / 附加信息。
     *
     * 以前两个 build 方法各写一遍同样的三行文字和配色，改字号得改两处，漏一处就两头不一致。
     */
    private void applyRowLook(LinearLayout row, MediaLibrary.Item it,
                              boolean deskUse, boolean lockUse) {
        applyRowLook(row, it, deskUse, lockUse, "使用中");
    }

    private void applyRowLook(LinearLayout row, MediaLibrary.Item it,
                              boolean deskUse, boolean lockUse, String badgeText) {
        boolean inUse = deskUse || lockUse;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        if (inUse) {
            bg.setColor(Color.parseColor("#12301F"));
            bg.setStroke(dp(1), Color.parseColor("#4CAF50"));
        } else {
            bg.setColor(Color.parseColor("#12121C"));
        }
        row.setBackground(bg);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        String label = it.label != null ? it.label
                : (it.timeText().isEmpty() ? it.name : it.timeText());
        name.setText(label);
        name.setTextColor(inUse ? Color.parseColor("#7ED6A5") : Color.WHITE);
        name.setTextSize(13f);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(name);

        /*
         * ★ 只标一个「使用中」，不写桌面/锁屏（2026-11-21 用户口径）。
         *   系统把两边绑成一份（which=3），说"哪一槽在用"只能靠猜，猜错就是两次都标使用中。
         *   用户要的是"这条到底有没有被用上"：有指针就是用了，没指针就是没用。
         */
        if (inUse) {
            TextView tag = new TextView(this);
            tag.setText(badgeText == null ? "使用中" : badgeText);
            tag.setTextColor(Color.parseColor("#4CAF50"));
            tag.setTextSize(10f);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tl.topMargin = dp(2);
            col.addView(tag, tl);
        }

        TextView meta = new TextView(this);
        // 起了名就把导入时间挪到这行，免得信息丢了
        meta.setText(it.label != null && !it.timeText().isEmpty()
                ? it.timeText() + "　·　" + it.sizeText() : it.sizeText());
        meta.setTextColor(Color.parseColor("#6E6E8A"));
        meta.setTextSize(11f);
        col.addView(meta);
    }

    /** 悬浮球模块：普通按钮点开后弹窗，不再在首页占一张大卡片 */
    private void showFloatingDialog() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(14), dp(20), dp(6));

        TextView status = new TextView(this);
        boolean enabled = FloatingPlayerService.isEnabled(this);
        boolean granted = android.provider.Settings.canDrawOverlays(this);
        status.setText("当前状态：" + (!enabled ? "未开启" : granted ? "已开启" : "已开启，但还没有悬浮窗权限"));
        status.setTextColor(Color.parseColor("#8ECDF7"));
        status.setTextSize(13f);
        col.addView(status);

        TextView desc = new TextView(this);
        desc.setText("面板控制 桌面/锁屏 两路播放：曲目、进度、播放暂停、上一首/下一首（仅歌单内）、单曲 / 歌单循环切换。\n"
                + "需要「显示在其他应用上层」权限；小球不打开时不会占屏幕。");
        desc.setTextColor(Color.parseColor("#8A8AA6"));
        desc.setTextSize(11f);
        desc.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(10);
        col.addView(desc, dlp);

        TextView toggle = actionButton(
                !enabled ? "打开悬浮球" : granted ? "关闭悬浮球" : "去授权",
                () -> {
                    toggleFloatingBall();
                });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(14);
        col.addView(toggle, tlp);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("悬浮播放球")
                .setView(col)
                .setNegativeButton("关闭", null)
                .create();
        toggle.setOnClickListener(v -> {
            dlg.dismiss();
            toggleFloatingBall();
        });
        dlg.show();
    }

    /** 预设模块：普通按钮点开后弹窗，列表沿用视频/音频列表的三格窗口 */
    private void showPresetDialog() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(10), dp(20), dp(4));

        buildPresetModule(col);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("预设")
                .setView(col)
                .setNegativeButton("关闭", null)
                .create();
        dlg.setOnDismissListener(d -> {
            presetBox = null;
            presetListScroll = null;
            presetListHint = null;
        });
        dlg.show();
        refreshPresetList();
    }

    /**
     * 预设卡片：保存当前四槽配置；已有预设可以一键应用或删除。
     */
    private void buildPresetCard(LinearLayout root) {
        LinearLayout card = newCard(root, "预设",
                "把当前桌面/锁屏用的视频、音频，连同每条素材自己的音量、画质、帧率、倍速、构图存成一套。\n"
                        + "可以存多套，随时一键切回来");
        buildPresetModule(card);
    }

    private void buildPresetModule(LinearLayout card) {
        TextView desc = new TextView(this);
        desc.setText("把当前桌面/锁屏用的视频、音频，连同每条素材自己的音量、画质、帧率、音质、倍速、构图存成一套。\n"
                + "可以存多套，随时一键切回来。点「使用素材」用素材自己的参数，点「应用预设」用预设保存的参数，两边互不影响。");
        desc.setTextColor(Color.parseColor("#8A8AA6"));
        desc.setTextSize(11f);
        desc.setLineSpacing(dp(3), 1f);
        card.addView(desc);

        if (AudioMode.isPlayerEnabled(this)) {
            TextView pNote = new TextView(this);
            pNote.setText("当前为音乐播放器层：预设里的音频槽位仅壁纸 BGM 模式生效；"
                    + "应用预设只更新 BGM 配置，不会退出播放器，也不会自动让 BGM 出声。");
            pNote.setTextColor(Color.parseColor("#C9A96A"));
            pNote.setTextSize(11f);
            pNote.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams pnl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pnl.topMargin = dp(6);
            card.addView(pNote, pnl);
        }

        TextView save = actionButton("保存当前为一套预设", this::showSavePresetDialog);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(10);
        card.addView(save, slp);

        presetBox = new LinearLayout(this);
        presetBox.setOrientation(LinearLayout.VERTICAL);

        presetListScroll = new ScrollView(this);
        presetListScroll.setVerticalScrollBarEnabled(false);
        presetListScroll.addView(presetBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);
        card.addView(presetListScroll, blp);

        presetListHint = new TextView(this);
        presetListHint.setTextSize(11f);
        presetListHint.setTextColor(Color.parseColor("#8A8AA6"));
        presetListHint.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(6);
        card.addView(presetListHint, hlp);
        refreshPresetList();
    }

    private void refreshPresetList() {
        if (presetBox == null) return;
        presetBox.removeAllViews();
        List<PresetStore.Preset> presets = PresetStore.list(this);
        if (presets.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有预设。先选好素材和参数，再点上面保存。");
            empty.setTextColor(Color.parseColor("#6E6E8A"));
            empty.setTextSize(11f);
            presetBox.addView(empty);
            applyListWindow(presetListScroll, presetBox);
            return;
        }
        for (PresetStore.Preset p : presets) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(10), dp(8), dp(10), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#1E1E2E"));
            bg.setCornerRadius(dp(10));
            row.setBackground(bg);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(8);
            presetBox.addView(row, rlp);

            TextView name = new TextView(this);
            name.setText(p.name);
            name.setTextColor(Color.parseColor("#ECEFF4"));
            name.setTextSize(13f);
            row.addView(name);

            TextView sum = new TextView(this);
            sum.setText(p.summary());
            sum.setTextColor(Color.parseColor("#6E6E8A"));
            sum.setTextSize(10f);
            LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sumLp.topMargin = dp(2);
            row.addView(sum, sumLp);

            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(8);
            row.addView(btns, blp);

            TextView apply = smallBtn("应用这套", Color.parseColor("#7ED6A5"));
            apply.setOnClickListener(v -> applyPreset(p));
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.rightMargin = dp(8);
            btns.addView(apply, alp);

            TextView rename = smallBtn("改名", Color.parseColor("#8ECDF7"));
            rename.setOnClickListener(v -> renamePreset(p));
            LinearLayout.LayoutParams nlp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp2.rightMargin = dp(8);
            btns.addView(rename, nlp2);

            TextView detail = smallBtn("详情", Color.parseColor("#C9A96A"));
            detail.setOnClickListener(v -> showPresetDetail(p));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.rightMargin = dp(8);
            btns.addView(detail, dlp);

            TextView del = smallBtn("删除", Color.parseColor("#E57373"));
            del.setOnClickListener(v -> confirmDeletePreset(p));
            btns.addView(del);
        }
        applyListWindow(presetListScroll, presetBox);
    }

    /** 预设详情：只读弹窗，展示这套预设保存的四个槽位和每条素材的参数 */
    private void showPresetDetail(PresetStore.Preset p) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(12), dp(20), dp(4));

        addDetailLine(col, "预设名", p.name);
        addDetailLine(col, "桌面视频", presetSlotText(p.deskVideo));
        addDetailLine(col, "锁屏视频", presetSlotText(p.lockVideo));
        String audioSuffix = AudioMode.isPlayerEnabled(this) ? "（仅壁纸 BGM 模式生效）" : "";
        addDetailLine(col, "桌面音频", presetSlotText(p.deskAudio) + audioSuffix);
        addDetailLine(col, "锁屏音频", presetSlotText(p.lockAudio) + audioSuffix);

        TextView paramsTitle = new TextView(this);
        paramsTitle.setText("每条素材保存的参数");
        paramsTitle.setTextColor(Color.parseColor("#8ECDF7"));
        paramsTitle.setTextSize(12f);
        LinearLayout.LayoutParams ptl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ptl.topMargin = dp(14);
        col.addView(paramsTitle, ptl);

        if (p.profiles.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("这套预设没有保存素材参数。");
            empty.setTextColor(Color.parseColor("#6E6E8A"));
            empty.setTextSize(11f);
            col.addView(empty);
        } else {
            for (Map.Entry<String, PresetStore.Profile> e : p.profiles.entrySet()) {
                PresetStore.Profile pr = e.getValue();
                String type = "audio".equals(pr.type) ? "音频" : "视频";
                TextView name = new TextView(this);
                name.setText(e.getKey() + "  ·  " + type
                        + (materialExists(e.getKey()) ? "" : "  · 素材缺失"));
                name.setTextColor(Color.parseColor("#ECEFF4"));
                name.setTextSize(12f);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                nlp.topMargin = dp(10);
                col.addView(name, nlp);

                StringBuilder sb = new StringBuilder();
                if ("audio".equals(pr.type)) {
                    sb.append("音量 ").append(pr.volume).append("%")
                            .append(" · 音质 ").append(pr.aquality).append("%")
                            .append(" · 倍速 ").append(fmtSpeed(pr.speed));
                } else {
                    sb.append("帧率 ").append(pr.fps == 0 ? "无上限" : (pr.fps + "fps"))
                            .append(" · 画质 ").append(pr.quality).append("%")
                            .append(" · 倍速 ").append(fmtSpeed(pr.speed));
                }
                sb.append(" · 构图 ").append(pr.tfCustom
                        ? String.format(java.util.Locale.US, "旋转 %.0f° / 缩放 %.2f× / 偏移 %.2f,%.2f",
                        pr.angle, pr.scale, pr.dx, pr.dy)
                        : "自动");
                TextView detail = new TextView(this);
                detail.setText(sb.toString());
                detail.setTextColor(Color.parseColor("#8A8AA6"));
                detail.setTextSize(11f);
                detail.setLineSpacing(dp(2), 1f);
                col.addView(detail);
            }
        }

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle("预设详情")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .show();
    }

    private void addDetailLine(LinearLayout col, String label, String value) {
        TextView tv = new TextView(this);
        tv.setText(label + "：" + value);
        tv.setTextColor(Color.parseColor("#D6D6E6"));
        tv.setTextSize(11f);
        tv.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        col.addView(tv, lp);
    }


    /** 素材文件是否还在素材目录里（预设详情标缺失用） */
    private boolean materialExists(String name) {
        if (name == null || name.isEmpty()) return false;
        return new java.io.File(MediaLibrary.dir(this), name).exists();
    }

    /** 预设详情里的槽位文案：未设置 / 正常名 / 名 + 素材缺失标记 */
    private String presetSlotText(String name) {
        if (name == null || name.isEmpty()) return "未设置（应用时会清空这一路）";
        return materialExists(name) ? name : name + "（素材缺失）";
    }

    private static String fmtSpeed(float speed) {
        return String.format(java.util.Locale.US, "%.2f×", speed);
    }

    /** 预设名字随时可改，不影响已经存下来的素材和参数 */
    private void renamePreset(PresetStore.Preset p) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(p.name);
        input.setSelection(input.getText().length());
        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle("修改预设名字")
                .setView(wrap)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    PresetStore.rename(this, p.id, input.getText().toString());
                    refreshPresetList();
                })
                .show();
    }

    private void applyPreset(PresetStore.Preset p) {
        // 只回写 BGM 四槽配置：不退出播放器层、不发播放命令、不主动让 BGM 出声；
        // 播放器层是否继续播由宿主按 SCENE_PLAYER 路由自行保持。
        int missing = PresetStore.apply(this, p);
        refreshAll();
        String msg = "已应用「" + p.name + "」";
        if (missing > 0) msg += "；有 " + missing + " 条素材已经不在了，对应槽位已清空";
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void confirmDeletePreset(PresetStore.Preset p) {
        new AlertDialog.Builder(this)
                .setTitle("删除预设")
                .setMessage("确定删除「" + p.name + "」？素材文件本身不会删。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    PresetStore.remove(this, p.id);
                    refreshPresetList();
                })
                .show();
    }

    private void showSavePresetDialog() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("给这套预设起个名字");
        input.setText("预设 " + (PresetStore.list(this).size() + 1));
        input.setSelection(input.getText().length());
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (AudioMode.isPlayerEnabled(this)) {
            TextView note = new TextView(this);
            note.setText("当前在播放器层：保存的音频槽来自壁纸 BGM 配置，"
                    + "不会把播放器队列 / 当前曲目写进桌面 / 锁屏。");
            note.setTextColor(Color.parseColor("#C9A96A"));
            note.setTextSize(11f);
            note.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = dp(8);
            wrap.addView(note, nlp);
        }
        new AlertDialog.Builder(this)
                .setTitle("保存当前为一套预设")
                .setView(wrap)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    PresetStore.saveCurrent(this, input.getText().toString());
                    refreshPresetList();
                    Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    /**
     * 每素材参数：视频存 .fps / .quality，音频存 .volume。
     * 没单独设过的素材会自动跟随全局默认值；这里保存后就只影响这一条。
     */
    private void showMaterialParams(MediaLibrary.Item it) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(16), dp(20), dp(8));

        TextView title = new TextView(this);
        title.setText((it.label != null && !it.label.isEmpty() ? it.label : it.name)
                + " · 单独参数");
        title.setTextColor(Color.parseColor("#ECEFF4"));
        title.setTextSize(15f);
        col.addView(title);

        TextView note = new TextView(this);
        note.setText("只影响这一条素材；其他素材不受影响。没有单独设过的素材会跟随全局默认值。");
        note.setTextColor(Color.parseColor("#6E6E8A"));
        note.setTextSize(11f);
        note.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(6);
        col.addView(note, nlp);

        if (MediaLibrary.TYPE_VIDEO.equals(it.type)) {
            addVideoParamChoices(col, it);
        } else if (MediaLibrary.TYPE_AUDIO.equals(it.type)) {
            addAudioParamChoices(col, it);
        } else {
            TextView t = new TextView(this);
            t.setText("这一类素材没有可单独调整的参数。");
            t.setTextColor(Color.parseColor("#8A8AA6"));
            t.setTextSize(12f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(12);
            col.addView(t, lp);
        }

        new AlertDialog.Builder(this)
                .setView(col)
                .setPositiveButton("完成", null)
                .show();
    }

    private void addVideoParamChoices(LinearLayout col, MediaLibrary.Item it) {
        final int[] fps = {MediaLibrary.videoFpsOf(this, it.name)};
        final int[] quality = {MediaLibrary.videoQualityOf(this, it.name)};

        addParamLabel(col, "帧率上限");
        LinearLayout fpsRow = new LinearLayout(this);
        fpsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams frlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        frlp.topMargin = dp(6);
        col.addView(fpsRow, frlp);

        final int[] fpsValues = {30, 60, 90, 0};
        final String[] fpsLabels = {"30", "60", "90", "无上限"};
        final TextView[] fpsBtns = new TextView[fpsValues.length];
        for (int i = 0; i < fpsValues.length; i++) {
            final int idx = i;
            TextView b = smallBtn(fpsLabels[i], Color.parseColor("#8ECDF7"));
            b.setOnClickListener(v -> {
                fps[0] = fpsValues[idx];
                MediaLibrary.clearPresetParams(this, it.name);
                MediaLibrary.setVideoFps(this, it.name, fps[0]);
                paintChoiceButtons(fpsBtns, fpsValues, fps[0]);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(6);
            fpsRow.addView(b, lp);
            fpsBtns[i] = b;
        }
        paintChoiceButtons(fpsBtns, fpsValues, fps[0]);

        addParamLabel(col, "画质（只允许往下调）");
        LinearLayout qRow = new LinearLayout(this);
        qRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams qrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrlp.topMargin = dp(6);
        col.addView(qRow, qrlp);

        final int[] qValues = {100, 75, 50};
        final String[] qLabels = {"100%", "75%", "50%"};
        final TextView[] qBtns = new TextView[qValues.length];
        for (int i = 0; i < qValues.length; i++) {
            final int idx = i;
            TextView b = smallBtn(qLabels[i], Color.parseColor("#8ECDF7"));
            b.setOnClickListener(v -> {
                quality[0] = qValues[idx];
                MediaLibrary.clearPresetParams(this, it.name);
                MediaLibrary.setVideoQuality(this, it.name, quality[0]);
                paintChoiceButtons(qBtns, qValues, quality[0]);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(6);
            qRow.addView(b, lp);
            qBtns[i] = b;
        }
        paintChoiceButtons(qBtns, qValues, quality[0]);

        TextView tip = new TextView(this);
        tip.setText("画质切换会重建一次壁纸画面（黑一下），之后一直按新档位渲染。视频素材本身不出声，声音请用音频素材单独加。");
        tip.setTextColor(Color.parseColor("#6E6E8A"));
        tip.setTextSize(10f);
        tip.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(10);
        col.addView(tip, tlp);
    }

    private void addAudioParamChoices(LinearLayout col, MediaLibrary.Item it) {
        final int cur = MediaLibrary.volumeOf(this, it.name);
        addParamLabel(col, "音量（这条音频单独保存）");

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(6);
        col.addView(row, rlp);

        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        sb.setProgress(cur);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.rightMargin = dp(10);
        row.addView(sb, slp);

        TextView pct = new TextView(this);
        pct.setText(cur + "%");
        pct.setTextColor(Color.parseColor("#8ECDF7"));
        pct.setTextSize(12f);
        row.addView(pct);

        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                pct.setText(p + "%");
                if (!fromUser) return;
                MediaLibrary.clearPresetParams(SettingsActivity.this, it.name);
                MediaLibrary.setVolume(SettingsActivity.this, it.name, p);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) { }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                MediaLibrary.clearPresetParams(SettingsActivity.this, it.name);
                MediaLibrary.setVolume(SettingsActivity.this, it.name, s.getProgress());
            }
        });

        addParamLabel(col, "音质（只允许往下调，100% = 保持原样）");
        LinearLayout aqRow = new LinearLayout(this);
        aqRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams aqlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aqlp.topMargin = dp(6);
        col.addView(aqRow, aqlp);
        final int[] aqValues = {100, 75, 50};
        final String[] aqLabels = {"100%", "75%", "50%"};
        final int[] aq = {MediaLibrary.audioQualityOf(this, it.name)};
        final TextView[] aqBtns = new TextView[aqValues.length];
        for (int i = 0; i < aqValues.length; i++) {
            final int idx = i;
            TextView b = smallBtn(aqLabels[i], Color.parseColor("#8ECDF7"));
            b.setOnClickListener(v -> {
                aq[0] = aqValues[idx];
                MediaLibrary.clearPresetParams(this, it.name);
                MediaLibrary.setAudioQuality(this, it.name, aq[0]);
                paintChoiceButtons(aqBtns, aqValues, aq[0]);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(6);
            aqRow.addView(b, lp);
            aqBtns[i] = b;
        }
        paintChoiceButtons(aqBtns, aqValues, aq[0]);

        addParamLabel(col, "这条音频的播放倍速");
        LinearLayout speedRow = SpeedBar.build(this, MediaLibrary.speedOf(this, it.name), v -> {
            MediaLibrary.clearPresetParams(SettingsActivity.this, it.name);
            MediaLibrary.setSpeed(SettingsActivity.this, it.name, v);
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(6);
        col.addView(speedRow, sp);

        TextView tip = new TextView(this);
        tip.setText("这里显示/修改的是素材自己保存的值；若当前正按某套预设播放，生效值以预设为准。"
                + "改完立即生效：正在壁纸里播的这一条会在 1 秒内套用新音量/倍速/音质。");
        tip.setTextColor(Color.parseColor("#6E6E8A"));
        tip.setTextSize(10f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(10);
        col.addView(tip, tlp);
    }

    private void addParamLabel(LinearLayout col, String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(Color.parseColor("#8A8AA6"));
        label.setTextSize(12f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        col.addView(label, lp);
    }

    private void paintChoiceButtons(TextView[] btns, int[] values, int selected) {
        for (int i = 0; i < btns.length; i++) {
            boolean on = values[i] == selected;
            btns[i].setTextColor(on ? Color.WHITE : Color.parseColor("#8ECDF7"));
            btns[i].setBackgroundColor(on ? Color.parseColor("#2D6CDF") : Color.parseColor("#1E1E2E"));
        }
    }

    /**
     * 素材行右侧的「使用 / 删除 / 多选圆圈」。
     *
     * @return 那个多选圆圈，调用方拿它做"整行点击也能勾选"的反馈
     */
    private TextView addRowActions(LinearLayout row, MediaLibrary.Item it, Runnable onUse) {
        TextView useBtn = rowBtn("使用", Color.parseColor("#8ECDF7"));
        useBtn.setOnClickListener(v -> onUse.run());
        LinearLayout.LayoutParams useLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        useLp.rightMargin = dp(6);
        row.addView(useBtn, useLp);

        TextView paramBtn = rowBtn("参数", Color.parseColor("#C9A227"));
        paramBtn.setOnClickListener(v -> showMaterialParams(it));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.rightMargin = dp(6);
        row.addView(paramBtn, plp);

        TextView delBtn = rowBtn("删除", Color.parseColor("#E57373"));
        delBtn.setOnClickListener(v -> confirmDelete(it));
        row.addView(delBtn);

        // 多选阶段把「使用/删除」藏掉：这个状态下点错就是删素材，代价太大
        if (exportMode) {
            useBtn.setVisibility(View.GONE);
            paramBtn.setVisibility(View.GONE);
            delBtn.setVisibility(View.GONE);
        }
        TextView dot = buildSelectDot(it);
        row.addView(dot);
        return dot;
    }

    /** 一行素材：缩略图 + 名称 + 大小时间 + 使用/删除 */
    private View buildItemRow(MediaLibrary.Item it, boolean anyActive,
                              String deskSvc, String lockSvc, boolean shares) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));

        boolean deskUse = itemOnSlot(it, false, false);
        /*
         * ★ 锁屏标记只看"锁屏槽当前素材类型 + 锁屏指针"（2026-11-23 再修）。
         *   两个服务现在都能画视频/动图，不能再按服务类型判断；
         *   系统虽然可能把组件绑成一份（which=3），两槽素材仍各管各的。
         */
        boolean lockUse = itemOnSlot(it, true, shares);

        // ---- 缩略图：点一下看完整内容 ----
        ImageView thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable tbg = new GradientDrawable();
        tbg.setCornerRadius(dp(10));
        tbg.setColor(Color.parseColor("#1E1E2E"));
        thumb.setBackground(tbg);
        thumb.setClipToOutline(true);
        thumb.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(58), dp(58));
        tlp.rightMargin = dp(12);
        row.addView(thumb, tlp);
        loadThumb(thumb, it);
        thumb.setOnClickListener(v -> showPreview(it));

        // ---- 中间文字 ----
        applyRowLook(row, it, deskUse, lockUse);

        // ---- 右侧：使用 / 删除 / 多选圆圈 ----
        final TextView dot = addRowActions(row, it, () -> onUseClick(it));

        // 平时整行点一下 = 改名；多选时整行点一下 = 勾选/取消，比只能点小圆圈好按
        row.setOnClickListener(v -> {
            if (exportMode) toggleSelect(it.name, dot);
            else askRename(it);
        });

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(8);
        row.setLayoutParams(rowLp);
        return row;
    }

    /** 后台生成缩略图，好了再贴上去，列表滚动不卡 */
    private void loadThumb(ImageView iv, MediaLibrary.Item it) {
        final String tag = it.name;
        iv.setTag(tag);
        // 固定线程池：以前每行 new Thread，一屏 10 个素材就是 10 个线程同时解码
        THUMB_POOL.execute(() -> {
            final android.graphics.Bitmap bm =
                    Thumb.get(getApplicationContext(), it.file, Thumb.isVideoLike(it.name));
            if (bm == null) return;
            runOnUiThread(() -> {
                if (tag.equals(iv.getTag())) iv.setImageBitmap(bm);
            });
        });
    }

    /* ===================== 素材导出 ===================== */
    /** 点「素材导出」：整块进多选模式，每行右边出现小圆圈，底部「导入素材」变成「完成」 */
    private void toggleExportMode() {
        exportMode = true;
        exportSel.clear();
        if (importBtn != null) importBtn.setText("完成");
        refreshAll();
    }

    /** 点「完成」：先问格式，再导选中的那些 */
    private void onExportDone() {
        if (exportSel.isEmpty()) {
            exitExportMode();
            Toast.makeText(this, "没选素材，已退出导出", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("导出 " + exportSel.size() + " 个素材")
                .setItems(new String[]{"打包成压缩包（ZIP）", "各自导出成单个文件"},
                        (d, w) -> {
                            if (w == 0) exportSelectedZip();
                            else exportSelectedFiles();
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 退出多选模式，恢复「导入素材」 */
    private void exitExportMode() {
        exportMode = false;
        exportSel.clear();
        if (importBtn != null) importBtn.setText("导入素材");
        refreshAll();
    }

    /** 素材行右边的小圆圈：多选模式下点它切换选中（绿色打勾） */
    private TextView buildSelectDot(MediaLibrary.Item it) {
        TextView dot = new TextView(this);
        dot.setGravity(Gravity.CENTER);
        dot.setTextSize(13f);
        dot.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(26), dp(26));
        lp.leftMargin = dp(8);
        dot.setLayoutParams(lp);
        dot.setVisibility(exportMode ? View.VISIBLE : View.GONE);
        paintSelectDot(dot, it.name);
        dot.setOnClickListener(v -> toggleSelect(it.name, dot));
        return dot;
    }

    /** 多选模式下切换一个素材的选中状态（圆圈和整行点击都走这里） */
    private void toggleSelect(String key, TextView dot) {
        if (!exportMode) return;
        if (exportSel.contains(key)) exportSel.remove(key);
        else exportSel.add(key);
        paintSelectDot(dot, key);
    }

    private void paintSelectDot(TextView dot, String key) {
        boolean on = exportSel.contains(key);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(13));
        g.setColor(on ? Color.parseColor("#4CAF50") : 0x00000000);
        g.setStroke(dp(1), Color.parseColor(on ? "#4CAF50" : "#4A4A5E"));
        dot.setBackground(g);
        dot.setText(on ? "✓" : "");
    }

    /** 当前选中的素材（按文件名匹配） */
    private List<MediaLibrary.Item> selectedItems() {
        List<MediaLibrary.Item> out = new java.util.ArrayList<>();
        for (MediaLibrary.Item it : MediaLibrary.listAll(this)) {
            if (exportSel.contains(it.name)) out.add(it);
        }
        return out;
    }

    /** 打包成 LiveWall.zip，直接写进「下载/LiveWall」，不再弹任何选择器 */
    private void exportSelectedZip() {
        final List<MediaLibrary.Item> items = selectedItems();
        if (items.isEmpty()) {
            exitExportMode();
            return;
        }
        Toast.makeText(this, "正在打包 " + items.size() + " 个素材…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            File zip = new File(getCacheDir(), "LiveWall.zip");
            String msg;
            try {
                try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                        new java.io.BufferedOutputStream(new java.io.FileOutputStream(zip)))) {
                    for (MediaLibrary.Item it : items) {
                        if (it.file == null || !it.file.exists()) continue;
                        zos.putNextEntry(new java.util.zip.ZipEntry("LiveWall/" + exportFileName(it)));
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(it.file)) {
                            copyInto(fis, zos);
                        }
                        zos.closeEntry();
                    }
                }
                msg = saveToDownloads(zip, "LiveWall.zip", "application/zip");
            } catch (Throwable t) {
                android.util.Log.w("LiveWall", "[export] zip 打包失败", t);
                msg = "打包失败：" + t.getClass().getSimpleName();
            } finally {
                //noinspection ResultOfMethodCallIgnored
                zip.delete();
            }
            final String m = msg;
            runOnUiThread(() -> {
                Toast.makeText(this, m == null ? "已导出：" + EXPORT_DIR + "/LiveWall.zip" : m,
                        Toast.LENGTH_LONG).show();
                exitExportMode();
            });
        }, "export-zip").start();
    }

    /** 导出用的文件名：素材自己的名字 + 原扩展名（非法字符换成下划线，不重复叠扩展名） */
    private String exportFileName(MediaLibrary.Item it) {
        String ext = "";
        int dot = it.name.lastIndexOf('.');
        if (dot > 0) ext = it.name.substring(dot);
        String label = MediaLibrary.labelOf(this, it.name);
        if (label == null || label.trim().isEmpty()) label = "素材";
        label = label.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (label.isEmpty()) label = "素材";
        // 用户起名时自己带了扩展名（例如「我的猫.mp4」）就不要再加一遍
        if (!ext.isEmpty() && label.toLowerCase(java.util.Locale.US)
                .endsWith(ext.toLowerCase(java.util.Locale.US))) {
            return label;
        }
        return label + ext;
    }

    /** 全工程唯一的流拷贝：以前有五处手写的 64KB 循环，改成一个方法 */
    private static void copyInto(java.io.InputStream in, java.io.OutputStream out)
            throws java.io.IOException {
        byte[] b = new byte[64 * 1024];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }

    /** 各自导出成单个文件，统一丢进「下载/LiveWall」 */
    private void exportSelectedFiles() {
        final List<MediaLibrary.Item> items = selectedItems();
        if (items.isEmpty()) {
            exitExportMode();
            return;
        }
        Toast.makeText(this, "正在导出 " + items.size() + " 个素材…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int ok = 0, fail = 0;
            String firstErr = null;
            for (MediaLibrary.Item it : items) {
                if (it.file == null || !it.file.exists()) {
                    fail++;
                    if (firstErr == null) firstErr = "素材文件不见了";
                    continue;
                }
                String err = saveToDownloads(it.file, exportFileName(it), guessMime(it.name));
                if (err == null) {
                    ok++;
                } else {
                    fail++;
                    if (firstErr == null) firstErr = err;
                }
            }
            final int okf = ok, failf = fail;
            final String fe = firstErr;
            runOnUiThread(() -> {
                String m;
                if (okf > 0) {
                    m = "已导出 " + okf + " 个素材到「" + EXPORT_DIR + "」"
                            + (failf > 0 ? "（" + failf + " 个失败：" + fe + "）" : "");
                } else {
                    m = "导出失败：" + (fe == null ? "没写进去" : fe);
                }
                Toast.makeText(this, m, Toast.LENGTH_LONG).show();
                exitExportMode();
            });
        }, "export-files").start();
    }

    /**
     * 导出时给系统「下载」用的 MIME。
     *
     * ★ 这里必须覆盖所有可能入库的格式：
     *   写成 octet-stream 的话，别人（QQ、微信、文件管理器）点开时
     *   系统不知道这是什么，图标是空白、也没有"用播放器打开"的选项。
     *   以前只认 9 种，其余全落到 octet-stream —— 补齐。
     */
    private static String guessMime(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mov") || n.endsWith(".qt")) return "video/quicktime";
        if (n.endsWith(".ts") || n.endsWith(".m2ts") || n.endsWith(".mts")) return "video/mp2t";
        if (n.endsWith(".3gp") || n.endsWith(".3gpp")) return "video/3gpp";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".flv")) return "video/x-flv";
        if (n.endsWith(".wmv")) return "video/x-ms-wmv";
        if (n.endsWith(".rmvb") || n.endsWith(".rm")) return "video/x-pn-realvideo";
        if (n.endsWith(".mpg") || n.endsWith(".mpeg")) return "video/mpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".apng")) return "image/apng";
        if (n.endsWith(".avif")) return "image/avif";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a") || n.endsWith(".mp4a")) return "audio/mp4";
        if (n.endsWith(".aac")) return "audio/aac";
        if (n.endsWith(".flac")) return "audio/flac";
        if (n.endsWith(".wav")) return "audio/x-wav";
        if (n.endsWith(".ogg") || n.endsWith(".oga")) return "audio/ogg";
        if (n.endsWith(".opus")) return "audio/opus";
        if (n.endsWith(".amr")) return "audio/amr";
        if (n.endsWith(".wma")) return "audio/x-ms-wma";
        if (n.endsWith(".ape")) return "audio/x-ape";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    /**
     * 把本地文件写进系统的「下载/LiveWall」。
     *
     * 为什么不再用 SAF 让用户自己挑目录：QQ / 微信对外暴露的是只读视图，
     * 写进它们的目录，在 QQ 自己的「文件」列表里也不会出现。
     * 走 MediaStore 写公共下载目录，任何文件管理器都看得到，也不需要任何存储权限。
     *
     * @return null 表示成功，其它是直接能显示给用户的失败原因
     */
    private String saveToDownloads(File src, String display, String mime) {
        if (Build.VERSION.SDK_INT < 29) {
            // Android 9 及以下没有 RELATIVE_PATH，退回应用专属下载目录
            File dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) return "导出失败：没有可写目录";
            File dst = new File(dir, display);
            try (java.io.FileInputStream in = new java.io.FileInputStream(src);
                 java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
                copyInto(in, out);
                return "已导出到 " + dst.getAbsolutePath();
            } catch (Throwable t) {
                return "导出失败：" + t.getClass().getSimpleName();
            }
        }
        Uri uri = null;
        try {
            android.content.ContentResolver cr = getContentResolver();
            android.net.Uri collection = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            // 先删同名旧条目，避免系统加「LiveWall (1).zip」这种后缀
            try {
                cr.delete(collection,
                        android.provider.MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                                + android.provider.MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                        new String[]{display, EXPORT_DIR + "%"});
            } catch (Throwable ignored) {}
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, display);
            cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, mime);
            cv.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, EXPORT_DIR);
            cv.put(android.provider.MediaStore.Downloads.IS_PENDING, 1);
            uri = cr.insert(collection, cv);
            if (uri == null) return "导出失败：系统没给出保存位置";
            try (java.io.OutputStream os = cr.openOutputStream(uri)) {
                if (os == null) throw new java.io.IOException("openOutputStream 返回 null");
                try (java.io.FileInputStream in = new java.io.FileInputStream(src)) {
                    copyInto(in, os);
                }
            }
            // IS_PENDING 归零，文件才对文件管理器可见
            android.content.ContentValues done = new android.content.ContentValues();
            done.put(android.provider.MediaStore.Downloads.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return null;
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "[export] 写下载目录失败 " + display, t);
            if (uri != null) {
                try { getContentResolver().delete(uri, null, null); } catch (Throwable ignored) {}
            }
            return "导出失败：" + t.getClass().getSimpleName();
        }
    }


    /* ===================== 音频试听 ===================== */

    /**
     * 唯一一套轻量试听：点音符块弹出试听弹窗。
     *
     * 进度条（可拖动）、倍速（只在本次试听生效，不写素材 sidecar）、播放/暂停，
     * 以及跳去「设为壁纸音频」。试听参数套当前生效值（effective 音量/音质/倍速），
     * 响度和壁纸里一致；试听期间给宿主写静音标记，避免叠成两份声音。
     */
    private void showAudioPreview(MediaLibrary.Item it) {
        stopAudioPreview();
        writePreviewMute(true);

        final String name = it.name;
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(12), dp(18), dp(4));

        TextView title = new TextView(this);
        title.setText(it.label != null ? it.label : it.timeText());
        title.setTextColor(Color.WHITE);
        title.setTextSize(14f);
        col.addView(title);

        final android.widget.SeekBar seek = new android.widget.SeekBar(this);
        seek.setPadding(0, dp(8), 0, 0);
        col.addView(seek, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView time = new TextView(this);
        time.setTextColor(Color.parseColor("#9E9EBB"));
        time.setTextSize(11f);
        col.addView(time);

        // 试听套当前生效值：倍速 / 音质 / 音量都按 effective 读，和壁纸里听到的一致
        final int quality = MediaLibrary.effectiveAudioQualityOf(this, name);
        final float[] speed = {MediaLibrary.effectiveSpeedOf(this, name)};
        final WavLoopPlayer[] wRef = new WavLoopPlayer[1];
        final boolean[] tracking = {false};

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, 0);
        final TextView playPause = smallBtn("暂停", Color.parseColor("#8ECDF7"));
        row.addView(playPause);
        LinearLayout speedRow = SpeedBar.build(this, speed[0], v -> {
            speed[0] = v;
            // 只作用于这次预览 —— 不写 .speed 文件，别把试听时调的速度漏到壁纸上
            WavLoopPlayer w = wRef[0];
            if (w != null) w.setSpeed(v);
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = dp(10);
        row.addView(speedRow, slp);
        col.addView(row);

        TextView note = new TextView(this);
        note.setText("预览里的倍速只在这次试听生效；要让它设成壁纸后也按这个速度，点「设为壁纸音频」时再选。");
        note.setTextColor(Color.parseColor("#6E6E8A"));
        note.setTextSize(10f);
        note.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(8);
        col.addView(note, nlp);

        final TextView useBtn = smallBtn("设为壁纸音频", Color.parseColor("#7ED6A5"));
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(12);
        col.addView(useBtn, ulp);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setView(col)
                .setNegativeButton("关闭", null)
                .create();

        useBtn.setOnClickListener(v -> {
            dlg.dismiss();
            showAudioSlotDialog(it);
        });

        seek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                if (fromUser) time.setText(msText(p) + " / " + msText(sb.getMax()));
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar sb) {
                tracking[0] = true;
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar sb) {
                tracking[0] = false;
                int target = sb.getProgress();
                // 跳转未落地时 positionMs 直接返回目标毫秒：先把 UI 设到目标，再在同一试听实例上 seek
                seek.setProgress(target);
                time.setText(msText(target) + " / " + msText(sb.getMax()));
                WavLoopPlayer w = wRef[0];
                if (w != null) w.seekToMs(target);
            }
        });

        playPause.setOnClickListener(v -> {
            WavLoopPlayer w = wRef[0];
            if (w == null) return;
            try {
                if (w.isPlaying()) {
                    w.pause();
                    playPause.setText("播放");
                } else {
                    w.play();
                    playPause.setText("暂停");
                }
            } catch (Throwable ignored) {
            }
        });

        // 预览也用 WavLoopPlayer（和壁纸同一套 PCM 播放），响度和壁纸完全一致
        final WavLoopPlayer w0 = new WavLoopPlayer();
        w0.setQuality(quality); // prepare 前先定音质档位，否则重开轨才生效
        wRef[0] = w0;
        final java.io.File audioFile = it.file;
        new Thread(() -> {
            boolean ok;
            try {
                ok = w0.open(audioFile, getCacheDir()) && w0.prepare();
            } catch (Throwable t) {
                ok = false;
            }
            final boolean okf = ok;
            runOnUiThread(() -> {
                if (wRef[0] != w0) return; // 弹窗已经关了
                if (!okf) {
                    Toast.makeText(this, "这个音频放不出来", Toast.LENGTH_SHORT).show();
                    w0.close();
                    return;
                }
                w0.setGain(currentGain(name));
                w0.setSpeed(speed[0]);
                w0.setLooping(true);
                w0.play();
                long dur = w0.durationMs();
                seek.setMax((int) Math.max(1, dur));
                time.setText(msText(0) + " / " + msText((int) dur));
                previewWav = w0;
            });
        }, "preview-open").start();

        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                WavLoopPlayer w = wRef[0];
                if (w != null) {
                    try {
                        w.setGain(currentGain(name)); // 音量滑块动了就跟着变
                        if (!tracking[0]) {
                            long pos = w.positionMs();
                            seek.setProgress((int) Math.min(pos, seek.getMax()));
                            time.setText(msText((int) pos) + " / " + msText((int) w.durationMs()));
                        }
                    } catch (Throwable ignored) {
                    }
                }
                h.postDelayed(this, 300);
            }
        };
        dlg.setOnShowListener(d -> h.post(tick));
        dlg.setOnDismissListener(d -> {
            h.removeCallbacks(tick);
            wRef[0] = null; // 先摘引用，后台解完不再往已关的弹窗上挂
            stopAudioPreview();
        });
        dlg.show();
    }

    /** 当前生效增益：只用这条音频自己的音量（未设置 = 100%），不再回落全局默认音量 */
    private float currentGain(String name) {
        int v = (name == null || name.isEmpty()) ? 100
                : MediaLibrary.effectiveVolumeOf(this, name);
        v = Math.max(0, Math.min(100, v));
        return v / 100f * 0.75f;
    }

    /** 停止试听并恢复音频宿主 */
    private void stopAudioPreview() {
        if (previewWav != null) {
            try { previewWav.close(); } catch (Throwable ignored) {}
            previewWav = null;
        }
        // 试听结束，把音频宿主放回来
        writePreviewMute(false);
        refreshAudioRows();
    }

    /**
     * 试听期间给音频宿主写一个"静音标记"文件。
     *
     * 为什么用文件而不是广播/绑定：宿主和这里跨进程，
     * 整个素材库本来就靠纯文本文件通信，沿用同一套最省事，
     * 而且宿主自己 800ms 轮询，杀掉 App 也不会留下"永远静音"的状态吗——
     * 会留下，所以 onStop 里 stopAudioPreview() 必须真的执行到。
     */
    private void writePreviewMute(boolean mute) {
        try {
            File f = new File(MediaLibrary.dir(this), "_audio_preview_mute");
            if (mute) {
                if (!f.exists()) {
                    f.getParentFile().mkdirs();
                    f.createNewFile();
                }
            } else if (f.exists()) {
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 「使用」流程离开本页了：允许回来时结算（见 settlePendingUse 开头的守卫）
        if (pendingType != null) pendingLeft = true;
        // 离开设置页就把试听停掉，别在后台一直响
        stopAudioPreview();
        // 退到后台/回桌面：把声音交还给宿主，它按屏幕和锁屏状态自己决定响哪一路
        AppUiState.activityStopped();
        AudioHostService.setAppForeground(this, AppUiState.isSettingsVisible());
        /*
         * ★ 回桌面后由壁纸服务负责把宿主拉起来（v3.40.4），这里不再自己 ensure。
         *   退后台时用 startForegroundService 会被 Android 12+ 挡掉，
         *   而 service 内部那条 5 秒前台化超时还可能把整个进程带走。
         */
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(playerBarTick);
        unregisterMatRx();
        /*
         * 系统页是 startActivity 拉起的，本页一定会 onPause。
         * 这里置位比 onStop 更早，避免"从构图页回来那一瞬的 onResume"误结算。
         */
        if (pendingType != null) pendingLeft = true;
    }

    /**
     * 点缩略图：弹窗看完整内容。
     *
     * 视频：画面 + 可拖动进度条 + 0.2×～2.5× 倍速 + 播放/暂停；
     *       倍速会按"这个素材"存下来，设成壁纸后也按这个速度播。
     * 动图：原速循环播放（动图没有进度/倍速的概念）。
     */
    private void showPreview(MediaLibrary.Item it) {
        File playable = MediaLibrary.resolvePlayable(this, it.file);
        boolean video = Thumb.isVideoLike(playable.getName());

        if (!video) {
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setBackgroundColor(Color.BLACK);
            try {
                Drawable d;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    d = ImageDecoder.decodeDrawable(
                            ImageDecoder.createSource(playable), (decoder, info, source) -> {
                                try { decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE); }
                                catch (Throwable ignored) {}
                            });
                } else {
                    d = Drawable.createFromPath(playable.getAbsolutePath());
                }
                if (d instanceof AnimatedImageDrawable) {
                    AnimatedImageDrawable a = (AnimatedImageDrawable) d;
                    a.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                    a.start();
                }
                iv.setImageDrawable(d);
            } catch (Throwable ignored) {}
            AlertDialog animDlg = new AlertDialog.Builder(this)
                    .setView(iv)
                    .setPositiveButton("关闭", null)
                    .create();
            animDlg.show();
            return;
        }

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        final android.widget.VideoView vv = new android.widget.VideoView(this);
        col.addView(vv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(380)));

        final android.widget.SeekBar seek = new android.widget.SeekBar(this);
        seek.setPadding(dp(14), dp(6), dp(14), 0);
        col.addView(seek, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView time = new TextView(this);
        time.setTextColor(Color.parseColor("#9E9EBB"));
        time.setTextSize(11f);
        time.setPadding(dp(16), 0, dp(16), 0);
        col.addView(time);

        final float[] speed = {MediaLibrary.effectiveSpeedOf(this, it.name)};
        final android.media.MediaPlayer[] mpRef = new android.media.MediaPlayer[1];
        final boolean[] playing = {true};
        final boolean[] tracking = {false};

        final TextView playPause = smallBtn("暂停", Color.parseColor("#8ECDF7"));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(8), dp(14), dp(2));
        row.addView(playPause);
        LinearLayout speedRow = SpeedBar.build(this, speed[0], v -> {
            speed[0] = v;
            // 只作用于这次预览 —— 不写 .speed 文件，别把试听时调的速度漏到壁纸上
            applySpeedTo(mpRef[0], v);
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = dp(10);
        row.addView(speedRow, slp);
        col.addView(row);

        TextView note = new TextView(this);
        note.setText("预览里的倍速只在这次试听生效；设成壁纸的速度在「使用 → 构图页」里调。");
        note.setTextColor(Color.parseColor("#6E6E8A"));
        note.setTextSize(10f);
        note.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(8);
        nlp.leftMargin = dp(14);
        nlp.rightMargin = dp(14);
        col.addView(note, nlp);

        vv.setOnPreparedListener(mp -> {
            mpRef[0] = mp;
            mp.setLooping(true);
            mp.setVolume(0f, 0f);
            applySpeedTo(mp, speed[0]);
            seek.setMax(Math.max(1, mp.getDuration()));
            vv.start();
        });

        final android.os.Handler seekH = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable[] seekTask = new Runnable[1];
        seek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                if (!fromUser) return;
                time.setText(msText(p) + " / " + msText(sb.getMax()));
                // 拖动中不立刻 seek：150ms 防抖，避免每个进度回调都重定位 VideoView
                seekH.removeCallbacks(seekTask[0]);
                final int target = p;
                seekTask[0] = () -> {
                    try { vv.seekTo(target); } catch (Throwable ignored) {}
                };
                seekH.postDelayed(seekTask[0], 150);
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar sb) {
                tracking[0] = true;
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar sb) {
                tracking[0] = false;
                seekH.removeCallbacks(seekTask[0]);
                seekTask[0] = null;
                // 松手立即 seek 一次（防抖任务已撤，不会重复定位）
                try { vv.seekTo(sb.getProgress()); } catch (Throwable ignored) {}
            }
        });

        playPause.setOnClickListener(v -> {
            if (mpRef[0] == null) return;
            if (playing[0]) {
                try { vv.pause(); } catch (Throwable ignored) {}
                playing[0] = false;
                playPause.setText("播放");
            } else {
                try { vv.start(); } catch (Throwable ignored) {}
                playing[0] = true;
                playPause.setText("暂停");
            }
        });

        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                android.media.MediaPlayer mp = mpRef[0];
                if (mp != null && !tracking[0]) {
                    try {
                        int pos = vv.getCurrentPosition();
                        seek.setProgress(Math.min(pos, seek.getMax()));
                        time.setText(msText(pos) + " / " + msText(mp.getDuration()));
                    } catch (Throwable ignored) {
                    }
                }
                h.postDelayed(this, 300);
            }
        };

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(it.label != null ? it.label : it.timeText())
                .setView(col)
                .setPositiveButton("关闭", null)
                .create();
        dlg.setOnDismissListener(d -> {
            h.removeCallbacks(tick);
            seekH.removeCallbacks(seekTask[0]);
            try { vv.stopPlayback(); } catch (Throwable ignored) {}
        });
        dlg.show();
        vv.setVideoPath(playable.getAbsolutePath());
        h.post(tick);
    }

    /** 给预览用的 MediaPlayer 套倍速（播放中调用是安全的） */
    private static void applySpeedTo(android.media.MediaPlayer mp, float speed) {
        if (mp == null) return;
        try {
            android.media.PlaybackParams pp = new android.media.PlaybackParams();
            pp.setSpeed(MediaLibrary.clampSpeed(speed));
            mp.setPlaybackParams(pp);
        } catch (Throwable ignored) {
        }
    }

    /** 毫秒 → m:ss */
    private static String msText(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    /** 某个槽当前绑的是不是本 App 的壁纸，返回服务名；不是则 null */
    /**
     * 桌面和锁屏是不是同一份壁纸（mWhich=3）。
     * 系统把一份动态壁纸铺到两边时，锁屏没有独立实例，
     * 界面上的"锁屏使用中"就得跟着桌面那份素材走。
     */
    private boolean lockSharesDesk() {
        String d = slotService(false);
        String l = slotService(true);
        int sid = -1, lid = -1;
        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            sid = wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM);
            lid = wm.getWallpaperId(WallpaperManager.FLAG_LOCK);
        } catch (Throwable ignored) {
        }
        android.util.Log.i("LiveWall", "[use] shares deskSvc=" + d + " lockSvc=" + l
                + " sid=" + sid + " lid=" + lid
                + " ptr desk=" + MediaLibrary.activeName(this, MediaLibrary.TYPE_VIDEO, false)
                + "/" + MediaLibrary.activeName(this, MediaLibrary.TYPE_GIF, false)
                + " lock=" + MediaLibrary.activeName(this, MediaLibrary.TYPE_VIDEO, true)
                + "/" + MediaLibrary.activeName(this, MediaLibrary.TYPE_GIF, true));
        /*
         * ★ 先看壁纸服务自己报的 flags（getWallpaperFlags，33F 才有）：
         *   flags 同时含 SYSTEM|LOCK = 这一份壁纸桌面锁屏都用，就是共用。
         *   这是最准的一手信息，不依赖已经失效的 getWallpaperInfo()。
         */
        int deskFlags = Math.max(MediaLibrary.svcFlags(this, MediaLibrary.TYPE_VIDEO, false),
                MediaLibrary.svcFlags(this, MediaLibrary.TYPE_GIF, false));
        if (deskFlags != 0) {
            return (deskFlags & WallpaperManager.FLAG_LOCK) != 0;
        }
        if (sid > 0 && lid > 0) return sid == lid;
        // 本机实测：桌面和锁屏共用一份动态壁纸时，系统根本没有"单独锁屏壁纸"，
        // getWallpaperId(FLAG_LOCK) 回 -1 —— 这种情况就是共用
        if (sid > 0 && lid == -1) return true;
        return d != null && l != null && d.equals(l);
    }

    private String slotService(boolean lock) {
        String VSVC = "com.baba.livewall.VideoWallpaperService";
        String GSVC = "com.baba.livewall.GifWallpaperService";
        /*
         * ★ 第一判据是"谁真的在出帧"（v3.8）：
         *   ColorOS 上换壁纸后旧服务实例经常不销毁 —— 心跳照写、flags 也可能是旧值，
         *   只看心跳会把"已经换下去的引擎"当成正在使用，列表两行都标使用中、删素材也误拦。
         *   引擎每画一帧会写一次 render 时间戳（8 秒节流），谁的新谁在画。
         */
        long now = System.currentTimeMillis();
        boolean vPaint = MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, lock)
                && now - MediaLibrary.renderBeatMs(this, MediaLibrary.TYPE_VIDEO, lock) < 15000;
        boolean gPaint = MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, lock)
                && now - MediaLibrary.renderBeatMs(this, MediaLibrary.TYPE_GIF, lock) < 15000;
        if (vPaint && gPaint) {
            // 切换瞬间两个都还在出帧：取时间戳新的那个
            return MediaLibrary.renderBeatMs(this, MediaLibrary.TYPE_VIDEO, lock)
                    >= MediaLibrary.renderBeatMs(this, MediaLibrary.TYPE_GIF, lock) ? VSVC : GSVC;
        }
        if (vPaint) return VSVC;
        if (gPaint) return GSVC;

        /*
         * 还没写过出帧时间戳（刚装、刚换壁纸）→ 退回心跳 + flags。
         * flags = 0 说明系统没把这个实例绑到任何槽，是被换下来的旧实例，不算在用。
         */
        boolean vLive = MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, lock);
        boolean gLive = MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, lock);
        boolean vOk = vLive && MediaLibrary.svcFlags(this, MediaLibrary.TYPE_VIDEO, lock) != 0;
        boolean gOk = gLive && MediaLibrary.svcFlags(this, MediaLibrary.TYPE_GIF, lock) != 0;
        if (vOk && gOk) {
            return MediaLibrary.svcBeatMs(this, MediaLibrary.TYPE_VIDEO, lock)
                    >= MediaLibrary.svcBeatMs(this, MediaLibrary.TYPE_GIF, lock) ? VSVC : GSVC;
        }
        if (vOk) return VSVC;
        if (gOk) return GSVC;

        // 兜底：系统 API（本机 Android 14 常常给 null，所以放在最后）
        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            WallpaperInfo info;
            if (lock) {
                info = Build.VERSION.SDK_INT >= 34
                        ? wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK) : null;
                // 只有"桌面和锁屏共用同一份"（id 相同）才回退到桌面那份；
                // 锁屏是静态图或别的动态壁纸时 id 不同，不能算本 App 在用
                if (info == null && Build.VERSION.SDK_INT >= 34) {
                    int sid = wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM);
                    int lid = wm.getWallpaperId(WallpaperManager.FLAG_LOCK);
                    if (sid > 0 && sid == lid) info = wm.getWallpaperInfo();
                }
            } else {
                info = wm.getWallpaperInfo();
            }
            if (info == null || !PKG.equals(info.getPackageName())) return null;
            return info.getComponent().getClassName();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 点「使用」：进「预览 · 构图 · 倍速」页。
     *
     * 页面里直接选放到桌面、锁屏还是两处（旧版就是靠这一步做到四路独立的），
     * 不再弹窗、也不再把"选哪一路"推给系统页去猜。
     */
    private void openComposition(MediaLibrary.Item it) {
        Intent i = new Intent(this, CompositionActivity.class);
        i.putExtra(CompositionActivity.EXTRA_NAME, it.name);
        i.putExtra(CompositionActivity.EXTRA_TYPE, it.type);
        // 打开时默认选中它现在所在的槽：两槽都有→两个都用；只在锁屏→锁屏；否则桌面
        int initSlot = (it.active && it.lockActive) ? 2 : (it.lockActive ? 1 : 0);
        i.putExtra(CompositionActivity.EXTRA_SLOT, initSlot);
        startActivityForResult(i, REQ_COMPOSE);
    }

    /** 构图页回来时按文件名找回那一项 */
    private MediaLibrary.Item findItem(String name, String type) {
        if (name == null) return null;
        for (MediaLibrary.Item it : MediaLibrary.list(this, type)) {
            if (it.name.equals(name)) return it;
        }
        return null;
    }

    private boolean sameKind(String serviceClass, String type) {
        if (serviceClass == null) return false;
        return serviceClass.endsWith(MediaLibrary.TYPE_VIDEO.equals(type)
                ? ".VideoWallpaperService" : ".GifWallpaperService");
    }

    /** 最后一次心跳是哪类服务，用于服务已经不可见、心跳过期后的类型兜底。 */
    private String lastKnownSlotType(boolean lock) {
        long v = MediaLibrary.svcBeatMs(this, MediaLibrary.TYPE_VIDEO, lock);
        long g = MediaLibrary.svcBeatMs(this, MediaLibrary.TYPE_GIF, lock);
        if (v <= 0 && g <= 0) return null;
        return v >= g ? MediaLibrary.TYPE_VIDEO : MediaLibrary.TYPE_GIF;
    }

    /**
     * 这一槽现在该显示哪类素材。
     *
     * 有 _slot_kind 就直接认它；老数据没有类型指针时，才按当前绑定的服务类型兜底。
     * 不能再用「服务类型 == 素材类型」判断：两个服务都已经能画两类素材了。
     */
    private String slotKindOf(boolean lock) {
        String kind = MediaLibrary.slotKind(this, lock);
        if (kind != null) return kind;
        String svc = slotService(lock);
        if (sameKind(svc, MediaLibrary.TYPE_VIDEO)) return MediaLibrary.TYPE_VIDEO;
        if (sameKind(svc, MediaLibrary.TYPE_GIF)) return MediaLibrary.TYPE_GIF;
        return lastKnownSlotType(lock);
    }

    /** 这条素材现在是不是这一槽正在用的那一类、并且指针也指向它。 */
    private boolean itemOnSlot(MediaLibrary.Item it, boolean lock, boolean shares) {
        boolean active = lock ? it.lockActive : it.active;
        if (!active) return false;
        String kind = slotKindOf(lock);
        if (kind != null) return kind.equals(it.type);
        // 没有类型指针的老数据：共用锁屏时按指针算，否则按服务类型算
        if (lock && shares) return true;
        return sameKind(slotService(lock), it.type);
    }

    /**
     * 点「使用」：直接进系统页，不再问"桌面还是锁屏"。
     *
     * 问也没用 —— App 改不了最终绑定，系统页里的「选择范围」才是真正说了算的。
     * 那一步只用于记账：这台机器一设锁屏，系统会把桌面也绑成同一份共用壁纸，
     * 不记事根本分不出用户到底想放哪。所以改成：回来先按系统结果自动判断，
     * 只有两槽被绑成同一份、真分不出来时，才事后问一句。
     */
    /**
     * 点「使用」的入口分流（按用户 2026-11-21 的口径重做）：
     *
     *   视频 / 动图：直接进「预览 · 构图 · 倍速」页 —— 不再弹任何菜单。
     *       页面里先看它动起来，再拖构图、调倍速；点「下一步：设置壁纸」保存参数，
     *       然后交给系统壁纸页挂组件。桌面还是锁屏由系统页里那一下决定。
     *
     *   音频：App 内直接设。声音不依赖壁纸组件，只需要选放桌面、放锁屏，还是两路都用。
     */
    private void onUseClick(MediaLibrary.Item it) {
        if (MediaLibrary.TYPE_AUDIO.equals(it.type)) {
            showAudioSlotDialog(it);
            return;
        }
        openComposition(it);
    }

    /**
     * 音频「使用」：先定倍速，再选放桌面 / 放锁屏 / 两路都用。
     *
     * 音频不依赖壁纸组件，所以这一项完全在 App 内完成，不进系统页。
     * 只写选中的那一路（或两路），另一路的指针一个字都不动 —— 四路各自独立。
     */
    private void showAudioSlotDialog(MediaLibrary.Item it) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(18), dp(12), dp(18), dp(6));

        TextView tip = new TextView(this);
        tip.setText("播放速度（设到哪一路，哪一路就按这个速度播）");
        tip.setTextColor(Color.parseColor("#9E9EBB"));
        tip.setTextSize(12f);
        col.addView(tip);

        final float[] speed = {MediaLibrary.speedOf(this, it.name)};
        LinearLayout speedRow = SpeedBar.build(this, speed[0], v -> speed[0] = v);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        col.addView(speedRow, slp);

        new AlertDialog.Builder(this)
                .setTitle(it.label != null ? it.label : "设为壁纸音频")
                .setView(col)
                .setPositiveButton("设为桌面声音", (d, w) -> {
                    MediaLibrary.setSpeed(this, it.name, speed[0]);
                    useAudio(it, false);
                })
                .setNegativeButton("设为锁屏声音", (d, w) -> {
                    MediaLibrary.setSpeed(this, it.name, speed[0]);
                    useAudio(it, true);
                })
                .setNeutralButton("两路都用", (d, w) -> {
                    MediaLibrary.setSpeed(this, it.name, speed[0]);
                    useAudio(it, false);
                    useAudio(it, true);
                })
                .show();
    }

    /**
     * 构图页点「应用」之后的落地。
     *
     * ★ 四路独立的落点：
     *   1. 目标槽已经真的跑着同一种壁纸服务 → 直接写这个槽的指针，立刻生效；
     *   2. 目标槽不是本应用 / 不是同一种服务（比如桌面是 Gif、锁屏还是系统视频壁纸）
     *      → 记下用户选的落点，借系统页把组件挂一次；回来按这个落点记账。
     */
    private void applyUse(MediaLibrary.Item it, String type, int slot) {
        /*
         * 目标槽已有本应用的壁纸服务时，仅更新该槽的素材指针；
         * 两个壁纸服务均可渲染视频与动图，因此不按素材类型区分服务归属。
         * 仅当目标槽完全没有本应用服务时，才引导用户在系统壁纸页完成一次绑定。
         */
        boolean deskOurs = slotMounted(false);
        boolean lockOurs = slotMounted(true);
        /*
         * ★ ColorOS 一类只维护一份壁纸组件的系统（v3.40.2）：
         *   getWallpaperId(FLAG_LOCK) 恒为 0，锁屏看到的就是桌面这一份，
         *   所以"锁屏没独立服务"不等于"锁屏没挂本应用"。
         *   不补这一条，选「只设锁屏」会被永远推去系统页，而系统页在 ColorOS 上
         *   只有「设为桌面和锁屏壁纸」一个按钮，回来还要被回滚 —— 3.18~3.27 本来是通的。
         */
        boolean noSeparateLock = false;
        try {
            WallpaperManager wm0 = WallpaperManager.getInstance(this);
            noSeparateLock = wm0.getWallpaperId(WallpaperManager.FLAG_LOCK) <= 0;
        } catch (Throwable ignored) {
        }
        boolean lockReady = lockOurs || (deskOurs && noSeparateLock);
        boolean needSystem = slot == 2 ? !(deskOurs && lockReady)
                : (slot == 1 ? !lockReady : !deskOurs);

        android.util.Log.i("LiveWall", "[use] applyUse slot=" + slot
                + " type=" + type + " deskOurs=" + deskOurs + " lockOurs=" + lockOurs
                + " noSepLock=" + noSeparateLock + " lockReady=" + lockReady
                + " needSystem=" + needSystem);
        // 点「使用素材」：清掉这条素材的预设覆盖层，回到素材自己保存的参数
        MediaLibrary.clearPresetParams(this, it.name);

        if (needSystem) {
            startUse(it, type, slot);
            return;
        }

        MediaLibrary.clearPreviewOverride(this);
        if (slot == 2) {
            MediaLibrary.setActive(this, type, it.name, false);
            MediaLibrary.setActive(this, type, it.name, true);
        } else {
            MediaLibrary.setActive(this, type, it.name, slot == 1);
        }
        MediaLibrary.markUsed(this, it.name);
        refreshAll();
        android.util.Log.i("LiveWall", "[use] direct apply done slot=" + slot
                + " desk=" + MediaLibrary.activeName(this, type, false)
                + " lock=" + MediaLibrary.activeName(this, type, true));
        Toast.makeText(this,
                slot == 0 ? "已设为桌面壁纸"
                        : (slot == 1 ? "已设为锁屏壁纸" : "桌面和锁屏都已设置"),
                Toast.LENGTH_SHORT).show();
    }

    /** 这个槽现在有没有本应用的壁纸服务（不分视频/动图，两个服务都能渲染两类素材）。 */
    private boolean slotMounted(boolean lock) {
        return MediaLibrary.slotOwned(this, lock) || serviceEvidence(lock);
    }

    /** 非持久证据：心跳/系统组件还在。只用于第一次把归属标记种下来。 */
    private boolean serviceEvidence(boolean lock) {
        return slotService(lock) != null
                || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, lock)
                || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, lock);
    }

    /**
     * 升级/首次启动补种归属标记：
     *  - 服务心跳还新鲜 → 确实是本应用在挂；
     *  - 或者槽里已经有本应用写过的 active 指针 → 旧版本已经挂成功过。
     * 标记一旦写下，就不再受 12 秒心跳过期影响。
     */
    /**
     * 覆盖安装后系统可能已经把动态壁纸摘掉了（ColorOS 常见），
     * 但 SharedPreferences 里的归属标记还在，id 甚至也可能不变。
     * 所以每次版本号变化，先把归属标记和旧心跳清掉：这次安装后的第一次应用必须重新走系统页挂载，
     * 挂上之后标记才重新成立，后续切换才全在应用内。
     */
    private void resetOwnershipOnUpgrade() {
        int now;
        try {
            now = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return;
        }
        int last = MediaLibrary.readSettingInt(this, "_last_run_version", 0);
        if (now <= 0 || now == last) return;
        MediaLibrary.clearSlotOwned(this, false);
        MediaLibrary.clearSlotOwned(this, true);
        MediaLibrary.clearSlotKind(this, false);
        MediaLibrary.clearSlotKind(this, true);
        MediaLibrary.clearSvcHeartbeat(this, MediaLibrary.TYPE_VIDEO, false);
        MediaLibrary.clearSvcHeartbeat(this, MediaLibrary.TYPE_VIDEO, true);
        MediaLibrary.clearSvcHeartbeat(this, MediaLibrary.TYPE_GIF, false);
        MediaLibrary.clearSvcHeartbeat(this, MediaLibrary.TYPE_GIF, true);
        MediaLibrary.writeSettingInt(this, "_last_run_version", now);
        android.util.Log.i("LiveWall", "[owned] version " + last + " -> " + now
                + ", reset ownership");
    }

    private void ensureSlotOwnership() {
        resetOwnershipOnUpgrade();
        for (boolean lock : new boolean[]{false, true}) {
            /*
             * ★ 先验系统此刻到底是不是本应用。
             *   用户可能在系统设置里换回了静态壁纸，但 App 里的 active 指针还在；
             *   只看指针会把"已经被系统替换掉"的槽继续当成自己的，下一次又假装应用成功。
             */
            if (systemWallpaperReplaced(lock)) {
                MediaLibrary.clearSlotOwned(this, lock);
                MediaLibrary.clearActive(this, MediaLibrary.TYPE_VIDEO, lock);
                MediaLibrary.clearActive(this, MediaLibrary.TYPE_GIF, lock);
                MediaLibrary.clearSlotKind(this, lock);
                android.util.Log.i("LiveWall", "[use] system replaced, clear slot lock=" + lock);
                continue;
            }
            /*
             * 升级到 3.32 时还没有 _slot_kind：趁壁纸服务心跳还新鲜，
             * 按此刻真正绑定的服务把类型补下来。补晚了一步的话，
             * Gif 服务会被误当成视频槽，桌面画面就会换成另一个指针。
             */
            if (MediaLibrary.slotKind(this, lock) == null) {
                String svc = slotService(lock);
                String inferred = null;
                if (sameKind(svc, MediaLibrary.TYPE_VIDEO)) {
                    inferred = MediaLibrary.TYPE_VIDEO;
                } else if (sameKind(svc, MediaLibrary.TYPE_GIF)) {
                    inferred = MediaLibrary.TYPE_GIF;
                } else {
                    // 服务不可见时心跳会过期，但最后一次心跳仍能说明这个槽原来绑的是哪类服务
                    inferred = lastKnownSlotType(lock);
                }
                if (inferred != null) MediaLibrary.setSlotKind(this, inferred, lock);
            }
            if (MediaLibrary.slotOwned(this, lock)) continue;
            /*
             * 系统把动态壁纸绑成"桌面+锁屏共用一份"时，锁屏拿不到独立 id（常为 -1）。
             * 这时桌面已经是本应用，锁屏必然也跟着本应用，直接补锁屏归属，
             * 否则锁屏会被误判成"没挂载"，下一次又进系统页。
             */
            if (lock && MediaLibrary.slotOwned(this, false)) {
                try {
                    int lid = WallpaperManager.getInstance(this)
                            .getWallpaperId(WallpaperManager.FLAG_LOCK);
                    if (lid <= 0) {
                        MediaLibrary.markSlotOwned(this, true);
                        android.util.Log.i("LiveWall",
                                "[use] seed shared lock, lid=" + lid);
                        continue;
                    }
                } catch (Throwable ignored) {
                }
            }
            /*
             * 只凭"服务真的还在出帧/心跳还新鲜"来种归属标记。
             * 不能凭 active 指针补种：用户可能在系统里换回静态壁纸，
             * 指针还留着，补种就会把已经被系统换掉的槽继续当成自己的。
             */
            if (serviceEvidence(lock)) {
                MediaLibrary.markSlotOwned(this, lock);
                android.util.Log.i("LiveWall", "[use] seed owned lock=" + lock
                        + " kind=" + MediaLibrary.slotKind(this, lock));
            }
        }
    }

    /**
     * 系统壁纸是否已经被换成别的（不是本应用）。
     *
     * 只用 getWallpaperInfo() 的非空结果判断；本机 Android 14 有时返回 null，
     * 这时不能反推"被替换"，否则会把正常挂着的槽误清掉。
     */
    private boolean systemWallpaperReplaced(boolean lock) {
        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            if (!lock) {
                WallpaperInfo info = wm.getWallpaperInfo();
                return info != null && !PKG.equals(info.getPackageName());
            }
            if (Build.VERSION.SDK_INT >= 34) {
                WallpaperInfo info = wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK);
                if (info != null) return !PKG.equals(info.getPackageName());
                int sid = wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM);
                int lid = wm.getWallpaperId(WallpaperManager.FLAG_LOCK);
                if (sid > 0 && sid == lid) {
                    WallpaperInfo sys = wm.getWallpaperInfo();
                    return sys != null && !PKG.equals(sys.getPackageName());
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 点「使用」：壁纸由系统页设置，App 只记录素材给哪个槽。
     *
     * ★ 这台机器（ColorOS/Android 14）实测：dumpsys 里桌面和锁屏永远是同一份
     *   WallpaperData（which=3，id 每次设置都递增），系统页里选「主屏幕」还是「锁定屏幕」
     *   都没法在事后读出来 —— 所以"事后猜"注定猜错，还会把两边一起换掉。
     *   正确做法：
     *     1. 第一次挂载：交给系统页（ACTION_CHANGE_LIVE_WALLPAPER），回来只记账；
     *     2. 之后切素材完全不碰系统壁纸，只改指针 —— 引擎自己按锁屏状态切素材，
     *        桌面和锁屏就能显示两张不同的图。
     */
    private void startUse(MediaLibrary.Item it, String type, int wantSlot) {
        String svc = MediaLibrary.TYPE_VIDEO.equals(type)
                ? "VideoWallpaperService" : "GifWallpaperService";

        android.util.Log.i("LiveWall", "[use] start type=" + type + " name=" + it.name
                + " wantSlot=" + wantSlot + " -> system page");

        /*
         * 走到这里说明目标槽还不是这种壁纸服务：必须借系统页挂一次。
         * 不能在这里再判断"桌面已经挂过"就直接写指针 —— 那正是锁屏设置失败的根因。
         */

        // 首次挂载：交给系统页
        pendingType = type;
        pendingId = it.name;
        pendingSlot = wantSlot;
        pendingAtMs = System.currentTimeMillis();
        pendingLeft = false;   // 还没离开本页；真的进了系统页再置位（见 onPause）
        pendOldDesk = MediaLibrary.activeName(this, type, false);
        pendOldLock = MediaLibrary.activeName(this, type, true);
        pendDeskType = MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, false)
                ? MediaLibrary.TYPE_VIDEO
                : (MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, false)
                        ? MediaLibrary.TYPE_GIF : null);
        pendDeskShared = pendDeskType != null
                && (MediaLibrary.svcFlags(this, pendDeskType, false)
                        & WallpaperManager.FLAG_LOCK) != 0;

        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            pendSysId = wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM);
            pendLockId = wm.getWallpaperId(WallpaperManager.FLAG_LOCK);
        } catch (Throwable t) {
            pendSysId = -1;
            pendLockId = -1;
        }

        // 预览页读的是引擎当前指针：两槽都临时指向它，系统页里才看得见这一张。
        MediaLibrary.setActive(this, type, it.name, false);
        MediaLibrary.setActive(this, type, it.name, true);
        /*
         * 视频引擎会优先读桌面/锁屏的轮播队列；不盖这一层，系统预览页会显示
         * 桌面上正在轮播的另一条视频，而不是用户刚点的那条（应用结果却是对的）。
         */
        MediaLibrary.setPreviewOverride(this, it.name, type, wantSlot == 1);
        Toast.makeText(this,
                "第一次挂载要借系统页；挂上以后，切换素材都在应用内完成，不再进系统设置。",
                Toast.LENGTH_SHORT).show();
        applyWallpaper(svc);
    }

    /**
     * 回到本页时结算上一次「使用」。
     *
     * 不预先问"桌面还是锁屏"（问了也改不了系统最终绑定），而是看系统实际结果反推：
     *   1. 锁屏冒出一个独立的同类服务 → 用户设的是锁屏
     *   2. 桌面原本独占、现在变成共用（实例 flags 多了 LOCK）→ 一定是设了锁屏
     *   3. 桌面服务类型换了（视频 ↔ 动图）→ 用户设的是桌面
     *   4. 桌面还是本 App、也还是独占 → 用户设的是桌面（只是换了素材）
     * 只有"本来就共用、这次还是共用"时才真分不出来，那时候才问一句。
     */
    private void settlePendingUse() {
        if (pendingType == null) return;
        /*
         * ★ 只有确实离开过本页才结算。
         *   从构图页回来的那一瞬，onActivityResult 拉起系统页、紧接着 onResume 又跑，
         *   不拦住的话会在用户还没看到系统页时就把指针还原 —— 表现就是"设了却像没设"。
         */
        if (!pendingLeft) return;
        pendingLeft = false;
        // 系统页已经回来（或超时），预览临时覆盖不再需要，先清掉
        MediaLibrary.clearPreviewOverride(this);
        // 超时保护：拉起系统页失败、或用户在中途被杀，别让 pending 永远挂着
        if (pendingAtMs > 0 && System.currentTimeMillis() - pendingAtMs > 120_000L) {
            pendingType = null;
            pendingId = null;
            return;
        }
        final String type = pendingType;
        final String id = pendingId;
        final String oldDesk = pendOldDesk;
        final String oldLock = pendOldLock;
        final int wantSlot = pendingSlot;
        final String prevDeskType = pendDeskType;
        final boolean prevShared = pendDeskShared;
        pendingType = null;
        pendingId = null;
        if (type == null || id == null) return;

        String svcClass = MediaLibrary.TYPE_VIDEO.equals(type)
                ? ".VideoWallpaperService" : ".GifWallpaperService";

        int sysIdNow = -1;
        int lockIdNow = -1;
        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            sysIdNow = wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM);
            lockIdNow = wm.getWallpaperId(WallpaperManager.FLAG_LOCK);
        } catch (Throwable ignored) {
        }

        String deskSvc = slotService(false);
        String lockSvc = slotService(true);
        // 两个服务都能渲染两类素材，所以这里只问"槽上有没有本应用的服务"，不问类型
        boolean deskOurs = slotMounted(false);
        boolean lockOurs = slotMounted(true);

        boolean anyChanged = (sysIdNow > 0 && sysIdNow != pendSysId)
                || (lockIdNow > 0 && lockIdNow != pendLockId);

        String deskTypeNow = MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, false)
                ? MediaLibrary.TYPE_VIDEO
                : (MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, false)
                        ? MediaLibrary.TYPE_GIF : null);
        boolean deskSharedNow = deskTypeNow != null
                && (MediaLibrary.svcFlags(this, deskTypeNow, false)
                        & WallpaperManager.FLAG_LOCK) != 0;

        /*
         * 系统壁纸页中选择的槽位，由系统返回的 wallpaper id、flags
         * 与下述判断逻辑共同确定。
         */
        String pick = null;

        /*
         * ★ 系统页可能被用户直接返回，也可能被 OEM 只挂到桌面。
         *   目标槽没有真正挂上本应用时，绝不能假装成功写指针 —— 那正是"提示已设为锁屏、
         *   锁屏却没变"的来源。这里先验目标槽，没挂上就还原并明说。
         */
        /*
         * ★ ColorOS 一类"只维护一份壁纸组件"的系统（v3.40.1）：
         *   getWallpaperId(FLAG_LOCK) 恒为 0，锁屏看到的其实就是桌面这一份；
         *   getWallpaperInfo() 又常常返回 null，心跳在冷启动瞬间也还没写。
         *   以前只认 flags 里的 FLAG_LOCK + 心跳，会把"已经挂上"判成"锁屏没挂上"，
         *   于是回滚指针 —— 桌面已经换了新图、列表却还标旧素材，用户每次换都被拦。
         *   这里加两条实测得到的判据：
         *   1) 系统壁纸 id 变了 = 用户刚在系统页点了「设为」，新挂的就是预览里的本应用；
         *   2) 系统没有独立锁屏壁纸（lockId<=0）时，桌面挂载即等于锁屏共用。
         */
        boolean deskMounted = deskOurs || (sysIdNow > 0 && sysIdNow != pendSysId);
        boolean lockMounted = lockOurs || deskSharedNow
                || (deskMounted && lockIdNow <= 0);
        boolean targetMounted = wantSlot == 1 ? lockMounted
                : (wantSlot == 0 ? deskMounted : (deskMounted && lockMounted));
        if (wantSlot >= 0 && !targetMounted) {
            restoreSlot(type, oldDesk, false);
            restoreSlot(type, oldLock, true);
            refreshAll();
            Toast.makeText(this,
                    wantSlot == 1
                            ? "系统页没有把锁屏挂上，锁屏仍是原来的壁纸；请再点一次「应用」，在系统页点「设为」"
                            : (wantSlot == 0
                            ? "系统页没有把桌面挂上，请再点一次「应用」并在系统页点「设为」"
                            : "系统页没有把桌面和锁屏都挂上，请再点一次「应用」并在系统页点「设为」"),
                    Toast.LENGTH_LONG).show();
            return;
        }

        // 用户什么都没设（直接返回）：两槽都还原成进来之前的样子。
        // 「点了使用立刻返回」（<3 秒、id 没变、也没有系统页点击记录）才算没设；
        // 组件不变时系统 id 不会变，光看 id 变化会把设成功的当成没设。
        long spentMs = pendingAtMs > 0 ? (System.currentTimeMillis() - pendingAtMs) : 9999;
        if (!anyChanged && pick == null && spentMs < 3000) {
            restoreSlot(type, oldDesk, false);
            restoreSlot(type, oldLock, true);
            refreshAll();
            return;
        }

        int slot;
        if (wantSlot >= 0) {
            slot = wantSlot;
        } else if (pick != null) {
            slot = "lock".equals(pick) ? 1 : ("both".equals(pick) ? 2 : 0);
        } else if (lockOurs && !deskOurs) {
            slot = 1;                       // 锁屏出现了独立的同类服务
        } else if (deskSharedNow && !prevShared) {
            slot = 1;                       // 从独占变共用 = 刚设的是锁屏
        } else if (deskOurs && prevDeskType != null && !prevDeskType.equals(type)) {
            slot = 0;                       // 桌面换了壁纸类型
        } else if (deskOurs && !deskSharedNow) {
            slot = 0;                       // 桌面还是独占的同一类
        } else {
            slot = -1;                      // 真模糊，问一句
        }

        android.util.Log.i("LiveWall", "[use] settle type=" + type + " slot=" + slot
                + " deskOurs=" + deskOurs + " lockOurs=" + lockOurs
                + " sharedNow=" + deskSharedNow + " prevShared=" + prevShared
                + " changed=" + anyChanged);

        // 用户在 App 里已经明确选了「两个都用」：两槽都写，一个都不丢
        if (slot == 2) {
            MediaLibrary.markSlotOwned(this, false);
            MediaLibrary.markSlotOwned(this, true);
            MediaLibrary.setActive(this, type, id, false);
            MediaLibrary.setActive(this, type, id, true);
            MediaLibrary.markUsed(this, id);
            refreshAll();
            return;
        }
        if (slot < 0) {
            /*
             * ★ 不再追问（2026-11-21 用户明确要求）：
             *   系统把两边绑成一份又看不出这次动的是哪边时，直接两边都记成这张素材。
             *   用户眼睛看到什么就是什么，App 不再弹「你选的是哪一项」。
             */
            android.util.Log.i("LiveWall", "[use] ambiguous slot, default both");
            slot = 2;
        }
        applySlot(type, id, slot, oldDesk, oldLock);
    }

    /**
     * 把这次设的素材记到指定槽，另一槽恢复原样。
     *
     * ★ 不再用「slotService 认不认这一槽」来决定写不写指针（2026-11-21 重做）。
     *   旧逻辑一旦心跳/构图判断失误，就会把刚设好的槽 clear 掉 ——
     *   用户看到的就是"系统页明明设置成功，回来却没改"。
     *   现在只认一个事实：本应用的壁纸服务有没有在跑（有心跳 = 系统真的挂上了）。
     *   挂上了就按 pick 记到对应槽；挂不上就说明用户什么都没设，两槽全部还原。
     */
    private void applySlot(String type, String id, int slot, String oldDesk, String oldLock) {
        android.util.Log.i("LiveWall", "[use] applySlot type=" + type + " slot=" + slot);
        /*
         * ★ 证据必须按「目标槽」逐个判（2026-11-25，设备无关）。
         *
         * 旧写法是把两槽的心跳/组件证据 OR 在一起，只要有一路活着就认为"挂上了"。
         * 后果：OEM（实测 ColorOS/Android 16）覆盖安装同一份 APK 后把桌面重置成静态，
         * 锁屏那份服务还活着 → 桌面也被判成"已挂" → 给桌面种了归属标记，
         * 从此 App 永远认为桌面是动态壁纸，点「使用」只写指针、再不进系统页，
         * 桌面壁纸彻底回不来。
         *
         * 现在桌面只看桌面、锁屏只看锁屏；真挂上的那一路照常记，没挂上的那一路
         * 清掉指针和归属标记（UI 上就不再假装"使用中"），下次点「使用」会重新进系统页。
         */
        boolean deskSeen = slotHasOurService(false);
        boolean lockSeen = slotHasOurService(true);
        android.util.Log.i("LiveWall", "[use] seen desk=" + deskSeen + " lock=" + lockSeen
                + " wantSlot=" + slot);

        boolean wantDesk = slot != 1;
        boolean wantLock = slot != 0;

        int applied = slot;
        String miss = null;

        if (wantDesk && !deskSeen && wantLock && !lockSeen) {
            // 两路一个都没挂上：用户其实什么都没设成，两槽都还原
            android.util.Log.i("LiveWall", "[use] 两路都没挂上，restore both");
            restoreSlot(type, oldDesk, false);
            restoreSlot(type, oldLock, true);
            refreshAll();
            Toast.makeText(this, "系统页没有把壁纸挂上，请再点一次「使用」并在系统页点「设为」",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (wantDesk && !deskSeen) {
            applied = 1;
            miss = "桌面";
        } else if (wantLock && !lockSeen) {
            applied = 0;
            miss = "锁屏";
        }

        // 点「使用素材」：清掉预设覆盖层，回到素材自己保存的参数
        MediaLibrary.clearPresetParams(this, id);
        if (applied == 2) {
            MediaLibrary.markSlotOwned(this, false);
            MediaLibrary.markSlotOwned(this, true);
            MediaLibrary.setActive(this, type, id, false);
            MediaLibrary.setActive(this, type, id, true);
        } else if (applied == 1) {
            MediaLibrary.markSlotOwned(this, true);
            MediaLibrary.setActive(this, type, id, true);
            // 用户本来就只设锁屏（slot==1）：桌面原样保留；
            // 用户想设两路但桌面没挂上：桌面那壁纸已经不在了，清指针，别留个假「使用中」
            if (slot == 1) restoreSlot(type, oldDesk, false);
            else forgetSlot(type, false);
        } else {
            MediaLibrary.markSlotOwned(this, false);
            MediaLibrary.setActive(this, type, id, false);
            if (slot == 0) restoreSlot(type, oldLock, true);
            else forgetSlot(type, true);
        }
        MediaLibrary.markUsed(this, id);

        // 同一个槽只会跑一种壁纸服务：另一类已经没心跳了，它的指针就是残留，顺手清掉
        clearStaleOther(type, false);
        clearStaleOther(type, true);
        refreshAll();

        if (miss != null) {
            Toast.makeText(this, "这次只设上了" + (applied == 1 ? "锁屏" : "桌面")
                    + "；" + miss + "那一路的壁纸已经被系统重置，"
                    + "要恢复请再点一次「使用」，在系统页点「设为」", Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 这个槽此刻是不是真的挂在本应用的壁纸服务上（设备无关，不认机型）。
     *
     * 判据从强到弱：
     *   1. 系统组件 WallpaperManager.getWallpaperInfo：最权威、设置完立刻能读到，
     *      比心跳更早，避免"刚设完心跳还没写"被误判成没挂；
     *   2. 本应用引擎的实例证据 slotService（出帧/心跳 + flags）；
     *   3. 原始心跳兜底。
     * 只看「这一槽」，绝不拿另一槽的服务当证据。
     *
     * 兼容：桌面 getWallpaperInfo() 所有版本可用；锁屏 API 34+ 才有 getWallpaperInfo(FLAG_LOCK)，
     * 更低版本查不到就退回心跳判据，旧机行为与之前一致。
     */
    private boolean slotHasOurService(boolean lock) {
        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            android.app.WallpaperInfo info;
            if (lock) {
                if (Build.VERSION.SDK_INT < 34) {
                    info = null;
                } else {
                    info = wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK);
                    if (info == null) {
                        int sid = wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM);
                        int lid = wm.getWallpaperId(WallpaperManager.FLAG_LOCK);
                        // 桌面和锁屏共用同一份时才回退到桌面那份
                        if (sid > 0 && sid == lid) info = wm.getWallpaperInfo();
                    }
                }
            } else {
                info = wm.getWallpaperInfo();
            }
            if (info != null) return PKG.equals(info.getPackageName());
            // info == null：这一槽是静态壁纸/系统默认。
            // 桌面能确定不是我们；锁屏在 API 34+ 也能确定，老系统查不了才看心跳。
            if (!lock) return false;
            if (Build.VERSION.SDK_INT >= 34) return false;
        } catch (Throwable ignored) {
        }
        return slotService(lock) != null
                || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, lock)
                || MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, lock);
    }

    /** 这一槽已经不再由本应用渲染：清指针 + 清归属标记，列表上不再显示「使用中」 */
    private void forgetSlot(String type, boolean lock) {
        MediaLibrary.clearSlotOwned(this, lock);
        MediaLibrary.clearActive(this, MediaLibrary.TYPE_VIDEO, lock);
        MediaLibrary.clearActive(this, MediaLibrary.TYPE_GIF, lock);
        android.util.Log.i("LiveWall", "[use] forget slot lock=" + lock + " type=" + type);
    }

    /** 另一类（视频/动图）在这个槽已经不在画了，清掉它的指针，避免列表上留着假的使用中 */
    private void clearStaleOther(String type, boolean lock) {
        String other = MediaLibrary.TYPE_VIDEO.equals(type)
                ? MediaLibrary.TYPE_GIF : MediaLibrary.TYPE_VIDEO;
        if (MediaLibrary.activeName(this, other, lock) == null) return;
        /*
         * ★ 这个槽现在实际挂的还是「另一类」服务时，绝不能清它的指针。
         *   系统页刚挂完时新引擎可能还没来得及写心跳，svcAlive 会短暂为 false；
         *   只凭心跳清指针会把桌面明明还在跑的动图记成“没用”，列表就只剩一个使用中。
         */
        String slotSvc = slotService(lock);
        if (slotSvc != null && slotSvc.endsWith(
                MediaLibrary.TYPE_VIDEO.equals(other)
                        ? ".VideoWallpaperService" : ".GifWallpaperService")) {
            return;
        }
        if (MediaLibrary.svcAlive(this, other, lock)) return;
        MediaLibrary.clearActive(this, other, lock);
    }

    private void restoreSlot(String type, String name, boolean lock) {
        if (name == null) MediaLibrary.clearActive(this, type, lock);
        else MediaLibrary.setActive(this, type, name, lock);
    }

    /**
     * 点素材行 → 直接改名。
     *
     * ★ 为什么没有「素材命名」这个独立入口：
     *   用户明确否掉了那种"先弹一个列表再选一条"的面板 —— 素材本来就列在
     *   主界面上，点哪一行就改哪一行，弹一个输入框就够了，不用多一层选择。
     */
    private void askRename(MediaLibrary.Item it) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(it.label != null ? it.label : "");
        et.setHint("留空则显示导入时间");
        et.setSelection(et.getText().length());

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(8), dp(18), 0);
        wrap.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("素材改名")
                .setView(wrap)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        String typed = et.getText().toString().trim();
                        if (!typed.isEmpty() && nameTaken(it.type, it.name, typed)) {
                            Toast.makeText(this, "「" + typed + "」已经被另一条素材用了，换一个",
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        MediaLibrary.setLabel(this, it.type, it.name, typed);
                        refreshAll();
                        dlg.dismiss();
                    });
            // 点素材就是想改名：直接把输入法拉起来，省得再点一次输入框
            et.requestFocus();
            et.postDelayed(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(et,
                            android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                }
            }, 250);
        });
        dlg.show();
    }

    /** 同类型的素材列表（音频单独一栏，其余混在一起） */
    private java.util.List<MediaLibrary.Item> listOfType(String type) {
        if (MediaLibrary.TYPE_AUDIO.equals(type)) return MediaLibrary.listAudio(this);
        return MediaLibrary.listAll(this);
    }

    /** 这条素材没起名时显示的默认名（导入时间） */
    private String defaultNameOf(String type, String fileName) {
        for (MediaLibrary.Item it : listOfType(type)) {
            if (it.name.equals(fileName)) return it.timeText();
        }
        return "";
    }

    /** 这个名字是否已经被同类型另一条素材占用 */
    private boolean nameTaken(String type, String fileName, String name) {
        if (name == null || name.isEmpty()) return false;
        for (MediaLibrary.Item it : listOfType(type)) {
            if (it.name.equals(fileName)) continue;
            String cur = (it.label != null && !it.label.isEmpty()) ? it.label : it.timeText();
            if (cur.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    /**
     * 刚导入的素材：起名。
     *
     * 两条规则（用户明确提的）：
     *   1. 视频自带音轨时，视频名和音频名两个输入框分别设置
     *   2. 默认名（导入时间）如果和另一条素材重名，就**不许**留空蒙过去，必须改名；
     *      点取消等于放弃这次导入，文件会删掉、指针恢复原样
     */
    private void askNamesForNew(final String type, final String fileName,
                                final String audioName, final Runnable onAbort) {
        if (fileName == null) return;
        final String defV = defaultNameOf(type, fileName);
        final String defA = audioName == null ? "" : defaultNameOf(MediaLibrary.TYPE_AUDIO, audioName);

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(8), dp(18), 0);

        String firstLabel;
        if (MediaLibrary.TYPE_AUDIO.equals(type)) firstLabel = "音频名称";
        else if (MediaLibrary.TYPE_GIF.equals(type)) firstLabel = "动图名称";
        else firstLabel = "视频名称";

        TextView t1 = new TextView(this);
        t1.setText(firstLabel + "（留空就用「" + defV + "」）");
        t1.setTextColor(Color.parseColor("#8A8AA6"));
        t1.setTextSize(11f);
        wrap.addView(t1);

        final EditText etV = new EditText(this);
        etV.setHint(defV);
        etV.setSingleLine(true);
        wrap.addView(etV);

        final EditText etA;
        if (audioName != null) {
            TextView t2 = new TextView(this);
            t2.setText("音频名称（这条视频自带的音轨，已存进音频栏；留空用「" + defA + "」）");
            t2.setTextColor(Color.parseColor("#8A8AA6"));
            t2.setTextSize(11f);
            LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            l2.topMargin = dp(10);
            wrap.addView(t2, l2);

            etA = new EditText(this);
            etA.setHint(defA);
            etA.setSingleLine(true);
            wrap.addView(etA);
        } else {
            etA = null;
        }

        final boolean[] done = new boolean[]{false};
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("给新素材起名字")
                .setMessage("名字不能和已有素材重复；默认名撞车时必须改一个才能保存。")
                .setView(wrap)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消（不导入）", null)
                .create();

        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String typed = etV.getText().toString().trim();
                String vn = typed.isEmpty() ? defV : typed;
                if (vn.isEmpty()) {
                    Toast.makeText(this, "还没名字，先起一个", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (nameTaken(type, fileName, vn)) {
                    Toast.makeText(this, "「" + vn + "」已经被另一条素材用了，换一个",
                            Toast.LENGTH_SHORT).show();
                    return;
                }

                String an = null;
                String typedA = "";
                if (etA != null) {
                    typedA = etA.getText().toString().trim();
                    an = typedA.isEmpty() ? defA : typedA;
                    if (nameTaken(MediaLibrary.TYPE_AUDIO, audioName, an)) {
                        Toast.makeText(this, "音频名「" + an + "」已经被另一条音频用了，换一个",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                }

                MediaLibrary.setLabel(this, type, fileName, typed.isEmpty() ? "" : typed);
                if (etA != null) {
                    MediaLibrary.setLabel(this, MediaLibrary.TYPE_AUDIO, audioName,
                            typedA.isEmpty() ? "" : typedA);
                }
                done[0] = true;
                refreshAll();
                Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
                dlg.dismiss();
            });
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
                done[0] = true;
                dlg.dismiss();
                onAbort.run();
            });
        });
        dlg.setOnCancelListener(d -> {
            if (!done[0]) onAbort.run();
        });
        dlg.show();
    }

    /** 素材行右侧的小按钮：比通用 smallBtn 更窄，给名字/状态留出宽度 */
    private TextView rowBtn(String text, int color) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(10f);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(8), dp(6), dp(8), dp(6));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(12));
        g.setColor(Color.TRANSPARENT);
        g.setStroke(dp(1), color);
        b.setBackground(g);
        b.setTextColor(color);
        return b;
    }

    private TextView smallBtn(String text, int color) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(11f);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(14));
        g.setColor(Color.TRANSPARENT);
        g.setStroke(dp(1), color);
        b.setBackground(g);
        b.setTextColor(color);
        return b;
    }

    /* ===================== 当前壁纸 ===================== */

    /**
     * 当前生效的壁纸名称。
     *
     * ★ 为什么需要缓存：
     *   getWallpaperInfo() 在系统切换壁纸的瞬间会短暂返回 null，
     *   或 getPackageName() 一时对不上。如果直接拿这个结果去控制
     *   「恢复系统壁纸」按钮的显隐，用户就会看到按钮忽然消失。
     *
     *   所以：读到有效值就缓存下来；读到 null 时先返回上次的结果，
     *   只有连续多次都读不到才判定为「不是本 App 的壁纸」。
     */
    /**
     * 当前生效的本 App 壁纸服务简名（"VideoWallpaperService" / "GifWallpaperService"），
     * 不是本 App 的壁纸则返回 null。
     *
     * ★ 全工程只在这里问一次系统。
     *   旧版 currentWallpaperName() 和 isCurrentlyActive() 各自写了一遍
     *   "getWallpaperInfo + 比包名 + 比服务名"，两份逻辑迟早会不一致。
     *   状态一律以系统实时结果为准，不做"读到 null 就沿用上次"的缓存 ——
     *   那种缓存会让用户用系统换掉壁纸后本页仍显示"正在使用"。
     */
    private String currentServiceName() {
        // 心跳优先：Android 14 上 getWallpaperInfo() 对普通应用常回 null
        if (MediaLibrary.svcAlive(this, MediaLibrary.TYPE_VIDEO, false)) {
            return "VideoWallpaperService";
        }
        if (MediaLibrary.svcAlive(this, MediaLibrary.TYPE_GIF, false)) {
            return "GifWallpaperService";
        }
        try {
            WallpaperManager wm = WallpaperManager.getInstance(this);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                WallpaperInfo info = wm.getWallpaperInfo();
                if (info == null) return null;
                String pkg = info.getPackageName();
                if (pkg == null || !pkg.contains("baba.livewall")) return null;
                String cls = info.getServiceName();
                if (cls == null) return "";
                int dot = cls.lastIndexOf('.');
                return dot >= 0 ? cls.substring(dot + 1) : cls;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 给用户看的状态文案；null = 不是本软件壁纸 */
    private String currentWallpaperName() {
        String svc = currentServiceName();
        if (svc == null) return null;
        if (svc.startsWith("Video")) return "视频壁纸";
        if (svc.startsWith("Gif")) return "动图壁纸";
        return "本软件壁纸";
    }

    /* ===================== 选素材 ===================== */

    /** 从 content uri 读显示名（判断是不是 zip 用） */
    private String queryDisplayName(Uri uri) {
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                try {
                    int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (c.moveToFirst() && idx >= 0) return c.getString(idx);
                } finally {
                    c.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return uri.getLastPathSegment();
    }

    /**
     * 导入 ZIP：解包 → 逐个按真实轨道分流（视频 / 动图 / 音频）。
     *
     * 分流规则和单文件导入完全一致：先看有没有视频轨，再看有没有音频轨，
     * 都没有才按扩展名当图片；带音轨的视频在后面会走 MediaSplit 拆成纯画面 + 纯声音。
     * 批量导入不抢"当前使用"指针，用户原来设的壁纸不会被顶掉。
     */
    private void importZip(Uri uri) {
        Toast.makeText(this, "正在解包…", Toast.LENGTH_SHORT).show();
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            File tmpDir = new File(getCacheDir(), "unzip_" + System.currentTimeMillis());
            //noinspection ResultOfMethodCallIgnored
            tmpDir.mkdirs();
            int ok = 0, skip = 0;
            String firstErr = null;
            // 解压总量上限：防"压缩包炸弹"把手机存储写爆（一个 5MB 的包能解出几个 GB）
            long totalOut = 0;
            final long maxOut = 1024L * 1024 * 1024;
            try (java.io.InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) throw new java.io.IOException("压缩包打不开");
                try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                        new java.io.BufferedInputStream(is))) {
                    byte[] buf = new byte[64 * 1024];
                    java.util.zip.ZipEntry e;
                    while ((e = zis.getNextEntry()) != null) {
                        String nm = e.getName();
                        if (e.isDirectory() || nm.contains("__MACOSX")
                                || nm.endsWith(".DS_Store") || nm.startsWith(".")) {
                            zis.closeEntry();
                            continue;
                        }
                        // 只用最后一段文件名，杜绝 ../ 之类的路径穿越
                        File out = new File(tmpDir, new File(nm).getName());
                        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(out)) {
                            int n;
                            while ((n = zis.read(buf)) > 0) {
                                totalOut += n;
                                if (totalOut > maxOut) throw new java.io.IOException("压缩包解出来超过 1GB");
                                fo.write(buf, 0, n);
                            }
                        }
                        zis.closeEntry();

                        MediaLibrary.Result r = MediaLibrary.addAnyFile(appCtx, out, false);
                        if (r.ok) {
                            ok++;
                        } else {
                            skip++;
                            if (firstErr == null) firstErr = r.message;
                        }
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                    }
                }
            } catch (Throwable t) {
                if (firstErr == null) firstErr = String.valueOf(t);
            }
            deleteTree(tmpDir);

            final int okf = ok, skipf = skip;
            final String errf = firstErr;
            runOnUiThread(() -> {
                refreshAll();
                String m = "导入完成：成功 " + okf + " 个";
                if (skipf > 0) {
                    m += "，跳过 " + skipf + " 个（" + (errf == null ? "格式不认识" : errf) + "）";
                }
                Toast.makeText(this, m, Toast.LENGTH_LONG).show();
            });
        }, "import-zip").start();
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** 导入素材：选本地文件，或粘贴平台链接 / 视频音频直链 */
    private void pickMedia() {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("粘贴 B 站 / 抖音 / 快手 / 微博 / 小红书链接，或视频音频直链");

        // 剪贴板里已经有链接的话，直接帮用户填进去，省一次粘贴
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                    && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                String clip = cs == null ? "" : cs.toString().trim();
                if (clip.length() < 500 && LinkImporter.looksSupported(clip)) et.setText(clip);
            }
        } catch (Throwable ignored) {
        }

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(8), dp(18), 0);
        wrap.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView support = new TextView(this);
        support.setText("当前账号：B 站" + (AccountStore.has(this, AccountStore.BILI) ? "已登录" : "未登录")
                + " · 小红书" + (AccountStore.has(this, AccountStore.XHS) ? "已登录" : "未登录")
                + "\n\n支持情况：\n"
                + "· B 站：免登录最高 720p；登录后可尝试更高清晰度（受平台限制）\n"
                + "· 抖音：免登录，自动去水印（图文作品不支持）\n"
                + "· 快手、微博：免登录（微博只支持公开视频）\n"
                + "· 小红书：必须登录；未登录会直接拒绝导入\n"
                + "· mp4 / mp3 等直链：免登录\n"
                + "暂不支持：AcFun（m3u8 分片）");
        support.setTextColor(Color.parseColor("#8A8AA6"));
        support.setTextSize(11f);
        support.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(12);
        wrap.addView(support, slp);

        TextView accountLink = new TextView(this);
        accountLink.setText("平台账号登录 / 退出 →");
        accountLink.setTextColor(Color.parseColor("#8ECDF7"));
        accountLink.setTextSize(12f);
        accountLink.setPadding(0, dp(10), 0, dp(4));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(2);
        wrap.addView(accountLink, alp);

        final AlertDialog[] importDlg = new AlertDialog[1];
        accountLink.setOnClickListener(v -> {
            if (importDlg[0] != null) importDlg[0].dismiss();
            showAccountDialog();
        });

        TextView credit = new TextView(this);
        credit.setText("来源声明：链接导入功能源自「" + LinkImporter.ORIGIN_NAME + "」。"
                + "想体验原版加强版下载功能，点此下载原版应用。");
        credit.setTextColor(Color.parseColor("#8ECDF7"));
        credit.setTextSize(10.5f);
        credit.setLineSpacing(dp(3), 1f);
        credit.setPadding(0, dp(8), 0, dp(6));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(2);
        wrap.addView(credit, clp);
        credit.setOnClickListener(v -> openExternal(LinkImporter.ORIGIN_URL));

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("链接导入")
                .setView(wrap)
                .setPositiveButton("开始链接导入", null)
                .setNeutralButton("选文件", (d, w) -> pickFile())
                .setNegativeButton("取消", null)
                .create();
        importDlg[0] = dlg;
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String typed = et.getText().toString().trim();
                if (typed.isEmpty()) {
                    Toast.makeText(this, "先粘贴一条链接", Toast.LENGTH_SHORT).show();
                    return;
                }
                dlg.dismiss();
                startLinkImport(typed);
            });
            et.requestFocus();
            et.postDelayed(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(et,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }, 250);
        });
        dlg.show();
    }

    /** 平台账号：只支持确实需要登录的平台，登录页走官方网页 */
    private void showAccountDialog() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(8), dp(18), dp(4));

        TextView intro = new TextView(this);
        intro.setText("登录只用于让链接导入拿到该平台的公开内容；账号密码在本 App 的网页登录页里输入，"
                + "App 只保存登录后的 Cookie，不上传。想登就登，不登也不影响本地导入和其他平台。");
        intro.setTextColor(Color.parseColor("#8A8AA6"));
        intro.setTextSize(11f);
        intro.setLineSpacing(dp(3), 1f);
        root.addView(intro);

        final AlertDialog[] holder = new AlertDialog[1];
        buildAccountRow(root, AccountStore.BILI, holder);
        buildAccountRow(root, AccountStore.XHS, holder);

        TextView note = new TextView(this);
        note.setText("抖音不需要登录：它走的是匿名分享页数据，不涉及账号。\n"
                + "快手、微博同样是公开链接，不需要登录。");
        note.setTextColor(Color.parseColor("#F0A85A"));
        note.setTextSize(11f);
        note.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        np.topMargin = dp(12);
        root.addView(note, np);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("平台账号")
                .setView(root)
                .setNegativeButton("关闭", null)
                .create();
        holder[0] = dlg;
        dlg.show();
    }

    private void buildAccountRow(LinearLayout parent, final String platform,
                                 final AlertDialog[] holder) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(12);
        parent.addView(row, rp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(AccountStore.label(platform));
        name.setTextColor(Color.parseColor("#EAEAF2"));
        name.setTextSize(14f);
        texts.addView(name);

        final TextView status = new TextView(this);
        boolean logged = AccountStore.has(this, platform);
        status.setText(logged ? "已保存登录凭据" : "未登录");
        status.setTextColor(Color.parseColor(logged ? "#7FD6A0" : "#F0A85A"));
        status.setTextSize(11f);
        status.setPadding(0, dp(3), 0, 0);
        texts.addView(status);

        TextView login = new TextView(this);
        login.setText(logged ? "重新登录" : "登录");
        login.setTextColor(Color.parseColor("#8ECDF7"));
        login.setTextSize(12f);
        login.setPadding(dp(10), dp(8), dp(10), dp(8));
        login.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            Intent i = new Intent(this, AccountLoginActivity.class);
            i.putExtra(AccountLoginActivity.EXTRA_PLATFORM, platform);
            startActivityForResult(i, REQ_ACCOUNT);
        });
        row.addView(login);

        final TextView clear = new TextView(this);
        clear.setText("清除");
        clear.setTextColor(Color.parseColor("#B0B0C8"));
        clear.setTextSize(12f);
        clear.setPadding(dp(10), dp(8), dp(2), dp(8));
        clear.setVisibility(logged ? View.VISIBLE : View.GONE);
        clear.setOnClickListener(v -> {
            AccountStore.clear(this, platform);
            status.setText("未登录");
            status.setTextColor(Color.parseColor("#F0A85A"));
            login.setText("登录");
            clear.setVisibility(View.GONE);
            Toast.makeText(this, AccountStore.label(platform) + "凭据已清除",
                    Toast.LENGTH_SHORT).show();
        });
        row.addView(clear);
    }

    /** 从链接导入：解析 → 下载到缓存 → 进素材库 */
    private void startLinkImport(String text) {
        final AlertDialog prog = new AlertDialog.Builder(this)
                .setTitle("正在导入")
                .setMessage("解析链接…")
                .setCancelable(true)
                .create();
        prog.show();

        LinkImporter.importLink(this, text, new LinkImporter.Callback() {
            @Override
            public void onProgress(String message) {
                if (!isFinishing() && !isDestroyed()) prog.setMessage(message);
            }

            @Override
            public void onSuccess(String fileName, String label) {
                if (isFinishing() || isDestroyed()) return;
                try { prog.dismiss(); } catch (Throwable ignored) {}
                String show = label == null || label.trim().isEmpty() ? "新素材" : label.trim();
                Toast.makeText(SettingsActivity.this, "已导入：" + show, Toast.LENGTH_LONG).show();
                refreshAll();
            }

            @Override
            public void onError(String message) {
                if (isFinishing() || isDestroyed()) return;
                try { prog.dismiss(); } catch (Throwable ignored) {}
                new AlertDialog.Builder(SettingsActivity.this)
                        .setTitle("导入失败")
                        .setMessage(message)
                        .setPositiveButton("知道了", null)
                        .show();
            }
        });
    }

    /** 原来那条路：系统文件选择器。批量选，导入时只收真正的视频/音频轨。 */
    private void pickFile() {
        String mime = "*/*";
        String title = "选择图片 / 视频 / 音频 / 压缩包（可多选）";

        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.setType(mime);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(i, REQ_MEDIA);
            return;
        } catch (Throwable ignored) {}
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType(mime);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(i, title), REQ_MEDIA);
            return;
        } catch (Throwable ignored) {}
        try {
            Intent i = new Intent(Intent.ACTION_PICK);
            i.setType(mime);
            startActivityForResult(i, REQ_MEDIA);
            return;
        } catch (Throwable t) {
            Toast.makeText(this, "这台手机没有可用的文件选择器", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        // 悬浮窗授权页回来了：不管 resultCode，直接看系统真实授权状态
        if (requestCode == REQ_OVERLAY) {
            pendingFloating = false;
            if (android.provider.Settings.canDrawOverlays(this)) {
                enableFloatingBall();
            } else {
                Toast.makeText(this, "没有悬浮窗权限，悬浮球未开启", Toast.LENGTH_SHORT).show();
                paintFloating();
            }
            return;
        }

        // 平台账号登录回来了
        if (requestCode == REQ_ACCOUNT) {
            if (resultCode == RESULT_OK) {
                String p = data == null ? null : data.getStringExtra(AccountLoginActivity.EXTRA_PLATFORM);
                if (p != null) {
                    Toast.makeText(this, AccountStore.label(p) + "登录凭据已保存",
                            Toast.LENGTH_SHORT).show();
                }
                showAccountDialog();
            }
            return;
        }

        // 构图页回来了：构图和倍速已经存好，落点（桌面/锁屏/两者）也带回来了
        if (requestCode == REQ_COMPOSE) {
            if (resultCode == RESULT_OK && data != null) {
                String name = data.getStringExtra(CompositionActivity.RESULT_NAME);
                String type = data.getStringExtra(CompositionActivity.RESULT_TYPE);
                int slot = data.getIntExtra(CompositionActivity.RESULT_SLOT, 0);
                MediaLibrary.Item it = findItem(name, type);
                if (it != null) applyUse(it, type, slot);
            }
            return;
        }

        if (resultCode != RESULT_OK || data == null) return;

        java.util.ArrayList<Uri> uris = new java.util.ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        }
        Uri single = data.getData();
        if (single != null && uris.isEmpty()) uris.add(single);
        if (uris.isEmpty()) return;

        // 多选：批量筛查，只导入真的有视频轨/音频轨的文件
        if (uris.size() > 1) {
            importUris(uris);
            return;
        }

        final Uri uri = uris.get(0);
        // 压缩包：解包后逐个按「真实轨道/图片」分流，不改当前使用指针
        String dn = queryDisplayName(uri);
        if (isZipUri(uri, dn)) {
            importUris(java.util.Collections.singletonList(uri));
            return;
        }
        // 单选时保留旧行为：图片/动图仍然可以作为壁纸素材导入
        if (isImageUri(uri, dn)) {
            importUri(uri);
            return;
        }
        // 单选但既没有视频轨也没有音频轨：按用户口径直接失败，不把文档塞进素材库
        if (MediaLibrary.mediaTrackKind(this, uri) == 0) {
            new AlertDialog.Builder(this)
                    .setTitle("导入失败")
                    .setMessage("这个文件里没有图片、视频或音频内容。")
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        importUri(uri);
    }

    /**
     * 批量导入：图片 / 视频 / 音频都收；压缩包要拆开继续找素材，其他杂项才排除。
     * 一条都不剩时报"导入失败"，不会把文档、空压缩包塞进素材库。
     */
    private void importUris(final java.util.List<Uri> uris) {
        Toast.makeText(this, "正在检查 " + uris.size() + " 个文件…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final BatchStats st = new BatchStats();
            for (Uri uri : uris) {
                try {
                    processImportUri(uri, st, 0);
                } catch (Throwable t) {
                    st.fail(String.valueOf(t));
                }
            }

            android.util.Log.i("LiveWall", "[batch] selected=" + uris.size()
                    + " images=" + st.images + " videos=" + st.videos
                    + " audios=" + st.audios + " skipped=" + st.skipped
                    + " failed=" + st.failed);
            runOnUiThread(() -> {
                refreshAll();
                if (st.total() == 0) {
                    String why = st.firstError == null ? "" : "\n首个错误：" + st.firstError;
                    new AlertDialog.Builder(this)
                            .setTitle("导入失败")
                            .setMessage("选中的文件和压缩包里没有可用的图片、视频或音频。"
                                    + "其他类型已排除。" + why)
                            .setPositiveButton("知道了", null)
                            .show();
                    return;
                }
                String msg = "导入完成：图片 " + st.images + " 个，视频 " + st.videos
                        + " 个，音频 " + st.audios + " 个";
                if (st.skipped > 0) msg += "；已排除 " + st.skipped + " 个非素材文件";
                if (st.failed > 0) msg += "；失败 " + st.failed + " 个";
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            });
        }, "batch-import").start();
    }

    /** 一个选中项：压缩包拆，图片/视频/音频入库，其余跳过 */
    private void processImportUri(Uri uri, BatchStats st, int depth) throws Exception {
        String dn = queryDisplayName(uri);
        if (isZipUri(uri, dn)) {
            processZipUri(uri, st, depth);
            return;
        }
        processMediaUri(uri, dn, st);
    }

    private void processMediaUri(Uri uri, String dn, BatchStats st) throws Exception {
        int kind = MediaLibrary.mediaTrackKind(getApplicationContext(), uri);
        if (kind > 0) {
            addImported(MediaLibrary.addAny(getApplicationContext(), uri, false), st);
            return;
        }
        if (isImageUri(uri, dn)) {
            addImported(MediaLibrary.addAny(getApplicationContext(), uri, false), st);
            return;
        }
        st.skipped++;
    }

    private void addImported(MediaLibrary.Result res, BatchStats st) {
        if (!res.ok || res.id == null) {
            st.fail(res.message == null ? "导入失败" : res.message);
            return;
        }
        String type = MediaLibrary.typeOf(res.id);
        if (MediaLibrary.TYPE_VIDEO.equals(type)) {
            st.videos++;
            splitVideoAudio(res.id, st);
        } else if (MediaLibrary.TYPE_AUDIO.equals(type)) {
            st.audios++;
        } else if (MediaLibrary.TYPE_GIF.equals(type)) {
            st.images++;
        } else {
            st.skipped++;
        }
    }

    /** 带音轨的视频继续沿用现有设计：画面留视频，声音拆成独立音频素材 */
    private void splitVideoAudio(String videoId, BatchStats st) {
        File video = new File(MediaLibrary.dir(getApplicationContext()), videoId);
        if (!MediaSplit.hasAudio(video)) return;
        File tmpV = new File(MediaLibrary.dir(getApplicationContext()), videoId + ".vs");
        File tmpA = new File(MediaLibrary.dir(getApplicationContext()),
                "audio_" + System.currentTimeMillis() + ".m4a");
        boolean ok = MediaSplit.split(video, tmpV, tmpA);
        if (!ok) {
            try { tmpV.delete(); } catch (Throwable ignored) {}
            try { tmpA.delete(); } catch (Throwable ignored) {}
            return;
        }
        File bak = new File(MediaLibrary.dir(getApplicationContext()), videoId + ".bak");
        if (video.renameTo(bak) && tmpV.renameTo(video)) {
            try { bak.delete(); } catch (Throwable ignored) {}
            st.audios++;
        } else {
            if (bak.exists()) bak.renameTo(video);
            try { tmpV.delete(); } catch (Throwable ignored) {}
            try { tmpA.delete(); } catch (Throwable ignored) {}
        }
    }

    private boolean isZipUri(Uri uri, String displayName) {
        if (displayName != null && displayName.toLowerCase(java.util.Locale.US).endsWith(".zip")) {
            return true;
        }
        try {
            String mime = getContentResolver().getType(uri);
            if (mime != null) {
                String low = mime.toLowerCase(java.util.Locale.US);
                return low.contains("zip") || low.contains("x-zip-compressed");
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 压缩包：不整个丢，拆开只把图片/视频/音频(以及嵌套 zip)拿出来 */
    private void processZipUri(Uri uri, BatchStats st, int depth) throws Exception {
        if (depth > 1) {
            st.skipped++;
            return;
        }
        File tmpDir = new File(getCacheDir(), "unzip_" + System.nanoTime());
        //noinspection ResultOfMethodCallIgnored
        tmpDir.mkdirs();
        try (java.io.InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) throw new java.io.IOException("压缩包打不开");
            processZipStream(is, tmpDir, st, depth);
        } finally {
            deleteTree(tmpDir);
        }
    }

    private void processZipStream(java.io.InputStream is, File tmpDir,
                                 BatchStats st, int depth) throws Exception {
        int entryCount = 0;
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                new java.io.BufferedInputStream(is))) {
            byte[] buf = new byte[64 * 1024];
            java.util.zip.ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > 2000) throw new java.io.IOException("压缩包文件太多");
                String nm = e.getName();
                if (e.isDirectory() || nm.contains("__MACOSX")
                        || nm.endsWith(".DS_Store") || nm.startsWith(".")) {
                    st.skipped++;
                    zis.closeEntry();
                    continue;
                }
                String base = new File(nm).getName();
                if (base.isEmpty()) {
                    st.skipped++;
                    zis.closeEntry();
                    continue;
                }
                // 嵌套 zip 也拆：导出包本身可能就是多层压缩
                if (base.toLowerCase(java.util.Locale.US).endsWith(".zip") && depth < 1) {
                    File nested = new File(tmpDir, "nested_" + System.nanoTime() + ".zip");
                    extractZipEntry(zis, nested, st);
                    try (java.io.InputStream nis = new java.io.FileInputStream(nested)) {
                        processZipStream(nis, tmpDir, st, depth + 1);
                    } finally {
                        //noinspection ResultOfMethodCallIgnored
                        nested.delete();
                    }
                    zis.closeEntry();
                    continue;
                }
                if (!isMaterialFileName(base)) {
                    st.skipped++;
                    zis.closeEntry();
                    continue;
                }
                File out = new File(tmpDir, System.nanoTime() + "_" + base);
                extractZipEntry(zis, out, st);
                MediaLibrary.Result res = MediaLibrary.addAnyFile(
                        getApplicationContext(), out, false);
                addImported(res, st);
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                zis.closeEntry();
            }
        }
    }

    private void extractZipEntry(java.util.zip.ZipInputStream zis, File out,
                                 BatchStats st) throws Exception {
        long total = 0;
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = zis.read(buf)) > 0) {
                total += n;
                st.extractedBytes += n;
                if (st.extractedBytes > 1024L * 1024 * 1024) {
                    throw new java.io.IOException("压缩包解出来超过 1GB");
                }
                fo.write(buf, 0, n);
            }
        }
        if (total <= 0) throw new java.io.IOException("压缩包里有空文件");
    }

    /** 压缩包内按扩展名先筛，再交给 addAnyFile 验真实轨道/图片 */
    private boolean isMaterialFileName(String name) {
        String low = name.toLowerCase(java.util.Locale.US);
        int dot = low.lastIndexOf('.');
        String ext = dot >= 0 ? low.substring(dot + 1) : "";
        switch (ext) {
            case "mp4": case "m4v": case "mov": case "webm": case "mkv":
            case "avi": case "3gp": case "ts": case "flv": case "wmv":
            case "mpg": case "mpeg":
            case "mp3": case "m4a": case "aac": case "wav": case "flac":
            case "ogg": case "opus": case "amr": case "wma": case "ape":
            case "mid": case "midi":
            case "jpg": case "jpeg": case "png": case "gif": case "webp":
            case "apng": case "heic": case "heif": case "bmp": case "avif":
                return true;
            default:
                return false;
        }
    }

    /** 单张图片/动图（不含视频/音频轨）仍然允许走旧的单文件导入 */
    private boolean isImageUri(Uri uri, String displayName) {
        try {
            String mime = getContentResolver().getType(uri);
            if (mime != null && mime.startsWith("image/")) return true;
        } catch (Throwable ignored) {}
        if (displayName == null) return false;
        String low = displayName.toLowerCase(java.util.Locale.US);
        return low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png")
                || low.endsWith(".gif") || low.endsWith(".webp") || low.endsWith(".apng")
                || low.endsWith(".heic") || low.endsWith(".heif") || low.endsWith(".bmp")
                || low.endsWith(".avif");
    }

    /** 统一导入入口：系统选择器选的、QQ/微信等外部「用其他应用打开」发来的都走这里 */
    private void importUri(final Uri uri) {
        // 导入会把指针指到新文件上，先记下原来的，取消导入时恢复
        final String oldDeskVideo = MediaLibrary.activeName(this, MediaLibrary.TYPE_VIDEO, false);
        final String oldLockVideo = MediaLibrary.activeName(this, MediaLibrary.TYPE_VIDEO, true);
        final String oldDeskGif = MediaLibrary.activeName(this, MediaLibrary.TYPE_GIF, false);
        final String oldLockGif = MediaLibrary.activeName(this, MediaLibrary.TYPE_GIF, true);
        final String oldDeskAudio = MediaLibrary.activeName(this, MediaLibrary.TYPE_AUDIO, false);
        final String oldLockAudio = MediaLibrary.activeName(this, MediaLibrary.TYPE_AUDIO, true);

        Toast.makeText(this, "正在导入…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final MediaLibrary.Result res = MediaLibrary.addAny(getApplicationContext(), uri);
            final String type = res.id != null ? MediaLibrary.typeOf(res.id) : null;
            File video = res.ok ? new File(MediaLibrary.dir(getApplicationContext()), res.id) : null;

            // 带音轨的视频：直接把文件拆成"纯画面 mp4 + 纯声音 m4a"，
            // 原文件里的音轨就此消失，不再额外占一份空间
            final String[] audioName = new String[]{null};
            boolean hasAudio = res.ok && MediaLibrary.TYPE_VIDEO.equals(type)
                    && MediaSplit.hasAudio(video);
            if (hasAudio) {
                File tmpV = new File(MediaLibrary.dir(getApplicationContext()), res.id + ".vs");
                File tmpA = new File(MediaLibrary.dir(getApplicationContext()),
                        "audio_" + System.currentTimeMillis() + ".m4a");
                android.util.Log.i("LiveWall", "[import] 拆分视频/音频 -> " + tmpA.getName());
                boolean ok = MediaSplit.split(video, tmpV, tmpA);
                if (ok) {
                    File bak = new File(MediaLibrary.dir(getApplicationContext()), res.id + ".bak");
                    if (video.renameTo(bak) && tmpV.renameTo(video)) {
                        try { bak.delete(); } catch (Throwable ignored) {}
                        audioName[0] = tmpA.getName();
                        android.util.Log.i("LiveWall", "[import] 拆分成功，视频 " + video.length()
                                + " 字节 / 音频 " + tmpA.length() + " 字节");
                    } else {
                        // 替换失败就回滚，宁可留着原样也不丢文件
                        if (bak.exists()) bak.renameTo(video);
                        try { tmpV.delete(); } catch (Throwable ignored) {}
                        try { tmpA.delete(); } catch (Throwable ignored) {}
                    }
                } else {
                    // 拆不开（比如容器不支持这条音频编码）：保留原视频，
                    // 播放照样是静音的，只是音频栏不会多一条
                    try { tmpV.delete(); } catch (Throwable ignored) {}
                    try { tmpA.delete(); } catch (Throwable ignored) {}
                }
            }

            runOnUiThread(() -> {
                if (!res.ok) {
                    Toast.makeText(this, "导入失败：" + res.message, Toast.LENGTH_LONG).show();
                    return;
                }
                refreshAll();
                askNamesForNew(type, res.id, audioName[0], () -> {
                    // 取消命名 = 放弃这次录入：把文件删掉、指针恢复原样
                    MediaLibrary.remove(this, type, res.id);
                    if (audioName[0] != null) {
                        MediaLibrary.remove(this, MediaLibrary.TYPE_AUDIO, audioName[0]);
                    }
                    restoreSlot(MediaLibrary.TYPE_VIDEO, oldDeskVideo, false);
                    restoreSlot(MediaLibrary.TYPE_VIDEO, oldLockVideo, true);
                    restoreSlot(MediaLibrary.TYPE_GIF, oldDeskGif, false);
                    restoreSlot(MediaLibrary.TYPE_GIF, oldLockGif, true);
                    restoreSlot(MediaLibrary.TYPE_AUDIO, oldDeskAudio, false);
                    restoreSlot(MediaLibrary.TYPE_AUDIO, oldLockAudio, true);
                    refreshAll();
                    Toast.makeText(this, "已取消，这次导入没有保存", Toast.LENGTH_SHORT).show();
                });
            });
        }).start();
    }

    /* ===================== 删除 ===================== */

    private void confirmDelete(MediaLibrary.Item it) {
        // 音频不判断：它只是音轨，删掉就是这条声音没了，指针跟着清掉，画面不受影响
        boolean inUse = !MediaLibrary.TYPE_AUDIO.equals(it.type)
                && isDeletingActiveMaterial(it.type, it.name);

        /*
         * 正在使用的素材允许删除：指针残留、服务心跳与界面标注三者难以完全同步，
         * 因此以提示后果的方式交由用户决定，不做硬性拦截。
         * 删除时同步清除对应的 active 指针，壁纸引擎在下一帧重新选取素材。
         */
        String title = inUse ? "这个素材正在使用" : "删除素材";
        String msg = inUse
                ? "删掉后，桌面/锁屏会用同类型的其他素材；同类没有别的素材就退回系统壁纸，"
                  + "画面会变。\n\n确定要删？"
                : "删掉这个素材？";

        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton(inUse ? "仍然删除" : "删除", (d, w) -> {
                    // 先把试听停了，别让它在后台继续响
                    stopAudioPreview();
                    if (MediaLibrary.TYPE_AUDIO.equals(it.type)) {
                        // 歌单里不能再留下已删除的文件名，否则“下一首”会变成待命
                        PlaylistStore.removeSongEverywhere(this, it.name);
                    }
                    MediaLibrary.remove(this, it.type, it.name);
                    refreshAll();
                    Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 判断「被删的这个素材」是不是当前壁纸正在用的那一个。
     *
     * ★ 修复的关键：
     *   旧逻辑只看类型 —— 只要是视频壁纸，删任何一个视频素材都会
     *   触发恢复系统壁纸，用户会觉得「我删了个不用的素材，怎么壁纸没了」。
     *
     *   正确做法：比对「被删的文件名」与「当前 active 指针指向的文件名」，
     *   两者相同才需要恢复壁纸。
     */
    private boolean isDeletingActiveMaterial(String type, String deletedFileName) {
        String desk = MediaLibrary.activeName(this, type, false);
        String lock = MediaLibrary.activeName(this, type, true);
        /*
         * ★ 只认"指针 + 服务真的在跑"两件事同时成立（v3.7 修正）：
         *   用户把壁纸换成动图之后，旧视频的 active 指针还留着（引擎不会主动清），
         *   列表已经显示"未使用"，但旧逻辑只看指针就跳"正在使用，不能删" ——
         *   素材彻底删不掉。
         *   现在再加一道心跳判定：那个类型的壁纸服务 12 秒内没心跳，
         *   说明它根本没在画，指针只是残留，允许删除（remove() 会顺手清指针）。
         */
        boolean deskAlive = desk != null && deletedFileName.equals(desk)
                && MediaLibrary.svcAlive(this, type, false);
        boolean lockAlive = lock != null && deletedFileName.equals(lock)
                && MediaLibrary.svcAlive(this, type, true);
        return deskAlive || lockAlive;
    }

    /* ===================== 应用壁纸 ===================== */

    /**
     * 应用壁纸：把用户直接送到系统预览页。
     *
     * ★ 不做"已经生效就不让点"的拦截。
     *   系统预览页里有一个「设为」，桌面还是锁屏由用户在那儿自己选；
     *   拦在外面看着聪明，实际上把锁屏这条路彻底堵死了。
     *   重复点最多再设一遍，代价比"进不去预览页"小得多。
     */
    private void applyWallpaper(String serviceSimpleName) {
        android.util.Log.i("LiveWall", "[apply] enter " + serviceSimpleName);
        String type = serviceSimpleName.startsWith("Video")
                ? MediaLibrary.TYPE_VIDEO : MediaLibrary.TYPE_GIF;

        // 1. 素材检查
        if (MediaLibrary.activeFile(this, type) == null) {
            android.util.Log.w("LiveWall", "[apply] no material for " + type);
            Toast.makeText(this,
                    MediaLibrary.TYPE_VIDEO.equals(type)
                            ? "还没有视频素材，请先点「导入视频」"
                            : "还没有动图素材，请先点「导入动图」",
                    Toast.LENGTH_LONG).show();
            return;
        }

        // 2. 直接进系统预览页，不做"已在生效"的拦截。
        //    重复点只是再进一次预览、最多重设一遍，比被拦在外面强。

        // 3. 打开系统预览页
        ComponentName cn = new ComponentName(PKG, PKG + "." + serviceSimpleName);
        launchSystemWallpaperPage(serviceSimpleName, cn);
    }
    /**
     * 跳转前先解释一次：点「设为此壁纸」后打开的页面是手机自带 / 商店的动态壁纸页面，
     * 不是本 App 自己画的界面 —— 很多国产 ROM 就是这么接这个 Intent 的，
     * 用户第一次看到会以为跳错了。解释清楚 + 告诉他在哪一项里点设置即可。
     */
    /**
     * 直接进系统页，App 内不再弹"接下来是手机自带页面"的解释框。
     *
     * 用户口径（2026-11-21）：点「使用」之后不要任何弹窗；桌面还是锁屏一律交给系统页，
     * 这里只留一条 Toast 说明下一步，随后立刻跳转。
     */
    private void launchSystemWallpaperPage(String serviceSimpleName, ComponentName cn) {
        String where = pendingSlot == 1 ? "锁屏"
                : (pendingSlot == 0 ? "桌面" : "锁屏和桌面");
        Toast.makeText(this,
                "系统页点「设为」→ 选「" + where + "」→ 再点右上角「应用」。\n"
                        + "只有第一次需要这样；之后在应用内切素材，不再进系统页。",
                Toast.LENGTH_LONG).show();
        doLaunchSystemPage(serviceSimpleName, cn);
    }

    /**
     * 三级跳转，按可用性从高到低试：
     *   A. CHANGE_LIVE_WALLPAPER（标准动态壁纸预览，Android 6+）
     *   B. LIVE_WALLPAPER_CHOOSER（动态壁纸选择器）
     *   C. ACTION_SET_WALLPAPER（系统壁纸设置页）
     * 每一级都先用 resolveActivity 判断有没有界面能接，没有就降级，
     * 避免旧版那种"点了没反应"。异常一律记日志，不静默吞掉原因。
     * 三级全失败才给手动步骤指引。
     *
     * 特意没有采用"启动后轮询窗口焦点判断是否跳转成功"这类方案：
     * 它会阻塞界面线程，通知栏弹出、分屏时还会误判。
     */
    private void doLaunchSystemPage(String serviceSimpleName, ComponentName cn) {
        final StringBuilder failLog = new StringBuilder();

        // ---- 方案 A：标准动态壁纸预览（Android 6+） ----
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                android.util.Log.i("LiveWall", "[apply] try A CHANGE_LIVE_WALLPAPER");
                Intent i = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
                i.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, cn);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // ★ 先问系统有没有能接这个 Intent 的界面，没有再降级，避免"点了没反应"
                if (i.resolveActivity(getPackageManager()) == null) {
                    throw new IllegalStateException("A:no-handler");
                }
                startActivity(i);
                android.util.Log.i("LiveWall", "[apply] A launched OK");
                Toast.makeText(this,
                        "在系统页面按提示设置就行；设好回到本 App 会自动识别",
                        Toast.LENGTH_LONG).show();
                return;
            } catch (Throwable t) {
                android.util.Log.w("LiveWall", "A CHANGE_LIVE_WALLPAPER 失败: " + t, t);
                failLog.append("A:").append(t.getClass().getSimpleName()).append(' ');
            }
        }

        // ---- 方案 B：动态壁纸选择器 ----
        try {
            Intent i = new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (i.resolveActivity(getPackageManager()) == null) {
                throw new IllegalStateException("B:no-handler");
            }
            startActivity(i);
            Toast.makeText(this, "请选择「" + wallpaperLabel(serviceSimpleName)
                    + "」并点「设为」", Toast.LENGTH_LONG).show();
            return;
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "B LIVE_WALLPAPER_CHOOSER 失败: " + t, t);
            failLog.append("B:").append(t.getClass().getSimpleName()).append(' ');
        }

        // ---- 方案 C：系统壁纸设置界面 ----
        try {
            Intent i = new Intent(Intent.ACTION_SET_WALLPAPER);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(Intent.createChooser(i, "选择壁纸"));
            Toast.makeText(this, "请在壁纸列表中选择动态壁纸",
                    Toast.LENGTH_LONG).show();
            return;
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "C SET_WALLPAPER 失败: " + t, t);
            failLog.append("C:").append(t.getClass().getSimpleName()).append(' ');
        }

        // ---- 全部失败：给出可执行的手动步骤 ----
        new AlertDialog.Builder(this)
                .setTitle("无法自动打开壁纸预览")
                .setMessage("这台手机的系统中没有接受本请求的界面。\n\n"
                        + "请手动设置，一定能成功：\n"
                        + "  1. 回到手机桌面\n"
                        + "  2. 长按桌面空白处\n"
                        + "  3. 选择「壁纸」→「动态壁纸」（部分机型在「更多壁纸」里）\n"
                        + "  4. 找到「" + wallpaperLabel(serviceSimpleName) + "」\n"
                        + "  5. 点击设置\n\n"
                        + "技术信息：" + failLog)
                .setPositiveButton("知道了", null)
                .show();
    }

    /** 服务名 → 用户可读名称 */
    private String wallpaperLabel(String serviceSimpleName) {
        if (serviceSimpleName != null
                && serviceSimpleName.startsWith("Video")) {
            return "视频壁纸";
        }
        return "动图壁纸";
    }

    /** 这套壁纸现在是不是已经生效（复用 currentServiceName，不再单独查一遍系统） */
    private boolean isCurrentlyActive(String serviceSimpleName) {
        String svc = currentServiceName();
        return svc != null && svc.equals(serviceSimpleName);
    }

    /* ===================== 恢复桌面壁纸 ===================== */

    /**
     * 「恢复桌面壁纸」：一点就直接打开系统壁纸页，让用户挑一张自带壁纸。
     *
     * ★ 不再先自己 clear 一遍再判断。
     *   clear() 对动态壁纸本来就不生效，还会同步卡住界面；
     *   反正换壁纸这件事最终必须由系统壁纸应用完成，
     *   那就不绕弯子 —— 一键直达，用户在系统页选一张就换掉了。
     */
    private void confirmRestore() {
        android.util.Log.i("LiveWall", "[restore] open system picker");
        openSystemWallpaperPicker();
    }

    /**
     * 打开系统壁纸页 —— 唯一真正能换掉动态壁纸的路。
     *
     * ★ 为什么不再自己 clear：
     *   clear() 对动态壁纸不生效（安卓不给 App 摘掉自己的动态壁纸），
     *   而且它是同步 Binder 调用，在主线程执行会直接把界面卡住。
     *   与其 clear 一遍再回头判断，不如一键直达系统壁纸页，用户选一张就换掉了。
     */
    private void openSystemWallpaperPicker() {
        // 用户主动换回系统壁纸：归属标记失效，下次再设流影时重新走一次系统挂载
        MediaLibrary.clearSlotOwned(this, false);
        MediaLibrary.clearSlotOwned(this, true);
        try {
            Intent i = new Intent(Intent.ACTION_SET_WALLPAPER);
            i.setPackage("com.oplus.wallpapers");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            android.util.Log.i("LiveWall", "[restore] opened oplus wallpaper page");
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(Intent.ACTION_SET_WALLPAPER);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            android.util.Log.i("LiveWall", "[restore] opened system wallpaper chooser");
        } catch (Throwable t) {
            android.util.Log.w("LiveWall", "[restore] no wallpaper picker: " + t);
            Toast.makeText(this,
                    "打不开系统的壁纸页面，请手动：设置 → 壁纸 → 选一张自带壁纸",
                    Toast.LENGTH_LONG).show();
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Toast.makeText(this, "没有可用的浏览器，请手动打开：\n" + url,
                    Toast.LENGTH_LONG).show();
        }
    }
}
