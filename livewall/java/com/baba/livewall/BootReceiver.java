package com.baba.livewall;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机 / 本应用升级之后，把音频宿主拉起来。
 *
 * 为什么需要它：AudioHostService 是主进程的前台服务，装新版本会把旧进程一起收掉，
 * 系统不会替我们重启 —— 用户装完就"听不到声音了"，只能打开设置页才恢复。
 * 监听 MY_PACKAGE_REPLACED 正好覆盖这个场景，BOOT_COMPLETED 覆盖重启手机。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String action = intent == null ? null : intent.getAction();
            if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                    && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                return;
            }
            // 两个开关都关着就没必要起宿主
            boolean deskOn = AudioTrack.isOn(context, false);
            boolean lockOn = AudioTrack.isOn(context, true);
            if (deskOn || lockOn) {
                AudioHostService.ensure(context);
            }
            // 悬浮球开着且授权还在：一并拉起来
            if (FloatingPlayerService.isEnabled(context)
                    && android.provider.Settings.canDrawOverlays(context)) {
                FloatingPlayerService.start(context);
            }
            android.util.Log.i("LiveWall", "[boot] audio host ensured after " + action);
        } catch (Throwable ignored) {
        }
    }
}
