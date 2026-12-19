package com.baba.livewall;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 音频使用方式：壁纸背景音乐是常驻底座，音乐播放器是随时可开启的独立层。
 *
 * ★ 3.29 最终口径（替换早期"二选一永久模式"的设计，历史注释留在这里避免误解）：
 *   默认状态 = BGM（桌面/锁屏四槽 + 场景门控 + 每槽循环 + 预设）。
 *   用户点「打开音乐播放器」后 player_enabled=true：
 *     · BGM 两槽立即暂停并停止输出（必要时 release），不是音量降 0；
 *     · 播放器接管音频页与悬浮球；
 *     · 只要 player_enabled 仍为 true，即使播放器暂停，BGM 也不恢复；
 *   点「退出播放器 / 回到壁纸 BGM」后 player_enabled=false：释放播放器，BGM 按当前
 *   四槽与场景门控恢复。
 *
 *   两者任何时刻不能同时出声；切换只切路由，不动素材/歌单/参数/预设。
 *
 *   持久化：player_enabled 默认 false。进程重启后若仍为 true，BGM 继续保持关闭，
 *   播放器保持"已启用但暂停"，等用户按播放 —— 不会开机自动出声。
 */
public final class AudioMode {

    /** 保留旧常量名，语义已变成"播放器是否启用" */
    public static final String MODE_PLAYER = "player";
    public static final String MODE_BGM = "bgm";

    /** 开关变化广播：AudioHostService / FloatingPlayerService / 设置页收到后重建路由 */
    public static final String ACTION_MODE_CHANGED = "com.baba.livewall.action.AUDIO_MODE_CHANGED";

    private static final String PREF = "livewall_audio_mode";
    /** 布尔开关，替代早期互斥的 audio_mode 字符串 */
    private static final String KEY_PLAYER_ENABLED = "player_enabled";
    /** BGM 手动停止（分路）：true 时对应一路播放器彻底释放（不是音量 0） */
    private static final String KEY_BGM_STOPPED_DESK = "bgm_stopped_desk";
    private static final String KEY_BGM_STOPPED_LOCK = "bgm_stopped_lock";
    /** 旧版本遗留的 audio_mode 键：只读来迁移一次，不再作为模式来源 */
    private static final String KEY_LEGACY_MODE = "audio_use_mode";

    private AudioMode() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 音乐播放器是否已启用（启用期间 BGM 必须保持关闭） */
    public static boolean isPlayerEnabled(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (!p.contains(KEY_PLAYER_ENABLED)) {
            // 旧版本若存过 audio_mode=player，迁移成启用状态；其余一律按 BGM 底座
            boolean legacyPlayer = MODE_PLAYER.equals(p.getString(KEY_LEGACY_MODE, ""));
            p.edit().putBoolean(KEY_PLAYER_ENABLED, legacyPlayer).apply();
            return legacyPlayer;
        }
        return p.getBoolean(KEY_PLAYER_ENABLED, false);
    }

    public static void setPlayerEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_PLAYER_ENABLED, enabled).apply();
        try {
            ctx.sendBroadcast(new android.content.Intent(ACTION_MODE_CHANGED)
                    .setPackage(ctx.getPackageName()));
        } catch (Throwable ignored) {
        }
    }

    /**
     * BGM 手动停止状态（只对壁纸背景音乐层生效，不影响音乐播放器层）。
     * 停止 = 这一路的播放器彻底释放（不是音量 0），不再耗电；恢复后按原配置继续。
     */
    public static boolean isBgmStoppedDesk(Context ctx) {
        return prefs(ctx).getBoolean(KEY_BGM_STOPPED_DESK, false);
    }

    public static void setBgmStoppedDesk(Context ctx, boolean stopped) {
        prefs(ctx).edit().putBoolean(KEY_BGM_STOPPED_DESK, stopped).apply();
        notifyModeChanged(ctx);
    }

    public static boolean isBgmStoppedLock(Context ctx) {
        return prefs(ctx).getBoolean(KEY_BGM_STOPPED_LOCK, false);
    }

    public static void setBgmStoppedLock(Context ctx, boolean stopped) {
        prefs(ctx).edit().putBoolean(KEY_BGM_STOPPED_LOCK, stopped).apply();
        notifyModeChanged(ctx);
    }

    /** 两路 BGM 都被手动停止（此时宿主服务可以整个退出省电） */
    public static boolean isBgmStopped(Context ctx) {
        return isBgmStoppedDesk(ctx) && isBgmStoppedLock(ctx);
    }

    private static void notifyModeChanged(Context ctx) {
        try {
            ctx.sendBroadcast(new android.content.Intent(ACTION_MODE_CHANGED)
                    .setPackage(ctx.getPackageName()));
        } catch (Throwable ignored) {
        }
    }

    /* ---- 兼容层：给按旧 API 写好的代码用，语义映射到布尔开关 ---- */

    public static boolean isPlayer(Context ctx) {
        return isPlayerEnabled(ctx);
    }

    public static boolean isBgm(Context ctx) {
        return !isPlayerEnabled(ctx);
    }

    /** 不再有"必须先选模式"这件事：默认就是 BGM */
    public static boolean hasChoice(Context ctx) {
        return true;
    }

    public static String get(Context ctx) {
        return isPlayerEnabled(ctx) ? MODE_PLAYER : MODE_BGM;
    }

    /** 只接受 PLAYER/BGM；PLAYER 等价于启用播放器 */
    public static void set(Context ctx, String mode) {
        setPlayerEnabled(ctx, MODE_PLAYER.equals(mode));
    }

    public static String label(String mode) {
        return MODE_PLAYER.equals(mode) ? "音乐播放器" : "壁纸背景音乐";
    }

    public static String label(Context ctx) {
        return label(get(ctx));
    }
}
