package com.baba.livewall;

import android.content.res.Resources;
import android.os.Build;
import android.service.wallpaper.WallpaperService;
import android.view.SurfaceHolder;

/**
 * VideoWallpaperService 宿主服务。
 *
 * 结构（这是 Android 唯一合法的写法，已用编译探针验证）：
 *   WallpaperService.Engine 的构造器是包内可见的，
 *   只有「写在某个 extends WallpaperService 的类内部的子类」才被允许。
 *   所以在服务类里放一个内部 Engine，把生命周期事件转发给 VideoEngine。
 */
public class VideoWallpaperService extends WallpaperService {

    @Override
    public Engine onCreateEngine() {
        return new E();
    }

    private class E extends Engine {
        private final VideoEngine render = new VideoEngine();
        private final android.os.Handler hb = new android.os.Handler(android.os.Looper.getMainLooper());
        private int slotFlags = 0;
        private boolean lockSlot = false;
        private boolean rxRegistered = false;
        private boolean resetRxRegistered = false;
        private boolean cmdRxRegistered = false;

        /** 悬浮球发来的视频命令（暂停/继续/拖进度/重播） */
        private final android.content.BroadcastReceiver cmdRx =
                new android.content.BroadcastReceiver() {
                    @Override
                    public void onReceive(android.content.Context c, android.content.Intent i) {
                        try {
                            String cmd = i.getStringExtra(PlaybackState.EXTRA_CMD);
                            long ms = i.getLongExtra(PlaybackState.EXTRA_MS, 0);
                            if (cmd != null) render.controlVideo(cmd, ms);
                        } catch (Throwable ignored) {
                        }
                    }
                };

        /**
         * 素材变更广播（设置页换素材 / 换音频槽都会发）。
         *
         * 收到就立刻催引擎重载：原来靠 2 秒一次的指针轮询，用户点完「使用」
         * 回到桌面还能看到旧片子最多 2 秒。现在换素材这一下就重来。
         */
        private final android.content.BroadcastReceiver resetRx =
                new android.content.BroadcastReceiver() {
                    @Override
                    public void onReceive(android.content.Context c, android.content.Intent i) {
                        try {
                            render.materialResetNudge();
                        } catch (Throwable ignored) {
                        }
                    }
                };

        /**
         * 系统亮屏广播：电源键亮屏 / 解锁亮屏都会同步收到。
         *
         * 为什么必须有它：实测 ColorOS/MT6895 亮屏后要 9.6 秒才回调
         * onVisibilityChanged(true)，这段时间壁纸一帧都不画 = 长黑屏。
         * 广播是同步的，收到就立刻催引擎恢复，能把黑屏压到系统本身亮屏动画的时长。
         */
        private final android.content.BroadcastReceiver screenRx =
                new android.content.BroadcastReceiver() {
                    @Override
                    public void onReceive(android.content.Context c, android.content.Intent i) {
                        try {
                            render.screenOnNudge();
                        } catch (Throwable ignored) {
                        }
                    }
                };
        /** 每 4 秒把"这个槽活着 + 系统给的 flags"写进文件，主进程据此判断使用中 */
        private final Runnable beat = new Runnable() {
            @Override
            public void run() {
                MediaLibrary.writeSvcHeartbeat(VideoWallpaperService.this,
                        MediaLibrary.TYPE_VIDEO, lockSlot, slotFlags);
                hb.postDelayed(this, 4000);
            }
        };
        /**
         * 音频不再挂在壁纸引擎里。
         *
         * 壁纸被系统换成静态图之后这个服务根本不会被创建，声音就跟着一起没了 ——
         * 音频现在由主进程的 AudioHostService（前台服务）统一负责，
         * 和当前壁纸是谁完全无关。这里只管画面。
         */

        E() {
            render.bind(VideoWallpaperService.this);
        }

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            /*
             * 问系统：我这个实例是桌面那份还是锁屏那份？
             * 只有锁屏独占（FLAG_LOCK 且不含 FLAG_SYSTEM）才算锁屏槽，
             * 桌面/共用都按桌面那份的设置走。
             */
            int flags = 0;
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    flags = getWallpaperFlags();
                } catch (Throwable ignored) {
                }
            }
            boolean lock = (flags & android.app.WallpaperManager.FLAG_LOCK) != 0
                    && (flags & android.app.WallpaperManager.FLAG_SYSTEM) == 0;
            slotFlags = flags;
            lockSlot = lock;
            render.setLockSlot(lock);
            // 把"系统给的是不是独立锁屏实例"记到文件，App 界面据此决定锁屏那两行能不能用
            MediaLibrary.writeSettingInt(VideoWallpaperService.this, "video_slot_flags", flags);
            android.util.Log.i("LiveWall", "[slot] video flags=" + flags
                    + " lock=" + lock
                    + " surface=" + holder.getSurfaceFrame().width()
                    + "x" + holder.getSurfaceFrame().height());
            render.setSurfaceHolder(holder);
            render.handleCreate(holder);
            /*
             * ★ 壁纸服务常驻，这里顺手把音频宿主拉起来 ——
             *   装完新版本 / 宿主被系统收掉之后，桌面音频不用等用户打开设置页才会响。
             *   延后 2.5 秒：壁纸服务刚创建时进程还在冷启动，
             *   立刻 startForegroundService 容易撞上系统的 5 秒前台化超时。
             */
            try {
                hb.postDelayed(() -> {
                    try {
                        AudioHostService.ensure(VideoWallpaperService.this);
                    } catch (Throwable ignored) {
                    }
                }, 2500);
            } catch (Throwable ignored) {
            }
            // 宿主可能是后重启的：先把当前的可见状态给它一份，别让它按默认值误判
            if (!lock) {
                AudioHostService.setDeskVisible(VideoWallpaperService.this, isVisible());
            }
            hb.removeCallbacks(beat);
            hb.post(beat);
            // 亮屏广播：要漏了 registerReceiver 会抛 IllegalArgumentException
            try {
                android.content.IntentFilter f = new android.content.IntentFilter();
                f.addAction(android.content.Intent.ACTION_SCREEN_ON);
                f.addAction(android.content.Intent.ACTION_USER_PRESENT);
                /*
                 * Android 13+ 动态注册必须显式给导出标志，否则直接抛
                 * IllegalStateException（被吞掉后广播永远收不到，亮屏加速就是死的）。
                 * ACTION_SCREEN_ON 由系统发出，用 RECEIVER_EXPORTED。
                 */
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(screenRx, f, android.content.Context.RECEIVER_EXPORTED);
                } else {
                    registerReceiver(screenRx, f);
                }
                rxRegistered = true;
            } catch (Throwable t) {
                android.util.Log.w("LiveWall", "[wake] rx register fail " + t);
            }
            // 素材变更广播：同一套导出规则（发广播的是本应用自己）
            try {
                android.content.IntentFilter rf = new android.content.IntentFilter();
                rf.addAction(MediaLibrary.ACTION_MATERIAL_RESET);
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(resetRx, rf, android.content.Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(resetRx, rf);
                }
                resetRxRegistered = true;
            } catch (Throwable t) {
                android.util.Log.w("LiveWall", "[reset] rx register fail " + t);
            }
            // 悬浮球控制通道
            try {
                android.content.IntentFilter cf = new android.content.IntentFilter();
                cf.addAction(PlaybackState.ACTION_VIDEO_CMD);
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(cmdRx, cf, android.content.Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(cmdRx, cf);
                }
                cmdRxRegistered = true;
            } catch (Throwable t) {
                android.util.Log.w("LiveWall", "[cmd] rx register fail " + t);
            }
        }

        @Override
        public void onVisibilityChanged(boolean isVisible) {
            render.handleVisibility(isVisible);
            /*
             * 告诉音频宿主"人还在不在桌面"。
             * 壁纸被任何全屏窗口盖住（进别的应用、进本应用设置页）都会变 false，
             * 宿主据此立刻停桌面音频 —— 这就是"一离开桌面就闭嘴"。
             * 只有桌面这份实例上报，锁屏实例不算桌面。
             */
            if (!lockSlot) {
                AudioHostService.setDeskVisible(VideoWallpaperService.this, isVisible);
            }
        }

        @Override
        public void onDestroy() {
            hb.removeCallbacks(beat);
            if (rxRegistered) {
                try {
                    unregisterReceiver(screenRx);
                } catch (Throwable ignored) {
                }
                rxRegistered = false;
            }
            if (resetRxRegistered) {
                try {
                    unregisterReceiver(resetRx);
                } catch (Throwable ignored) {
                }
                resetRxRegistered = false;
            }
            if (cmdRxRegistered) {
                try {
                    unregisterReceiver(cmdRx);
                } catch (Throwable ignored) {
                }
                cmdRxRegistered = false;
            }
            MediaLibrary.clearSvcHeartbeat(VideoWallpaperService.this, MediaLibrary.TYPE_VIDEO, lockSlot);
            render.handleDestroy();
            super.onDestroy();
        }
    }
}
