package com.baba.livewall;

import android.media.MediaPlayer;

/**
 * 播放器的公共工具（v3.8 精简）。
 *
 * ★ 历史：这里原来是"唯一的起播实现"（start/prepare 两条数据源路径）。
 *   换成无缝循环播放器（LoopVideoPlayer：双实例 + setNextMediaPlayer）之后，
 *   起播逻辑只存在于那一处，这里的 start/prepare 已经没有任何调用方 ——
 *   整段删掉，避免两份实现互相对不上（这次删的是真正的死代码）。
 *
 * 现在只剩两个所有播放路径都要用的工具：套倍速、安静释放。
 */
public final class MediaPlayerHelper {

    private MediaPlayerHelper() {}

    /**
     * 套播放速度（统一 0.2×～2.5×）。
     *
     * ★ 坑：MediaPlayer 在暂停状态调用 setPlaybackParams 会隐式开始播放。
     *    所以"要不要保持暂停"由调用方决定，用下面那个带 keepPlaying 的重载。
     */
    public static void applySpeed(MediaPlayer mp, float speed) {
        if (mp == null) return;
        try {
            android.media.PlaybackParams pp = new android.media.PlaybackParams();
            pp.setSpeed(MediaLibrary.clampSpeed(speed));
            mp.setPlaybackParams(pp);
        } catch (Throwable ignored) { }
    }

    /** 设置倍速并保持原来的播放/暂停状态 */
    public static void applySpeedKeepingState(MediaPlayer mp, float speed, boolean keepPlaying) {
        if (mp == null) return;
        applySpeed(mp, speed);
        if (!keepPlaying) {
            try { mp.pause(); } catch (Throwable ignored) { }
        }
    }

    public static void releaseQuietly(MediaPlayer mp) {
        if (mp == null) return;
        try { mp.setOnErrorListener(null); } catch (Throwable ignored) { }
        try { mp.stop(); } catch (Throwable ignored) { }
        try { mp.reset(); } catch (Throwable ignored) { }
        try { mp.release(); } catch (Throwable ignored) { }
    }
}
