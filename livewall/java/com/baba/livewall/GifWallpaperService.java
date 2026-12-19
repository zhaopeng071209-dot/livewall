package com.baba.livewall;

import android.os.Build;
import android.service.wallpaper.WallpaperService;
import android.view.SurfaceHolder;

/**
 * GifWallpaperService 宿主服务。
 *
 * 结构（这是 Android 唯一合法的写法，已用编译探针验证）：
 *   WallpaperService.Engine 的构造器是包内可见的，
 *   只有「写在某个 extends WallpaperService 的类内部的子类」才被允许。
 *   所以在服务类里放一个内部 Engine，把生命周期事件转发给 GifEngine。
 */
public class GifWallpaperService extends WallpaperService {

    @Override
    public Engine onCreateEngine() {
        return new E();
    }

    private class E extends Engine {
        /*
         * ★ 2026-11-23：动图服务也改用统一的 VideoEngine。
         *   原来 GifEngine 用 Canvas 画 GIF，一旦画过 Canvas，这块 Surface 就再也不能
         *   建 EGL；用户先设 GIF、再切视频时视频会黑屏。统一引擎后：
         *     - 视频走视频纹理
         *     - GIF/静态图走 GL 2D 纹理
         *   两种素材都能在同一槽内互换，不再需要重新进系统页绑服务。
         */
        private final VideoEngine render = new VideoEngine();
        private final android.os.Handler hb = new android.os.Handler(android.os.Looper.getMainLooper());
        private int slotFlags = 0;
        private boolean lockSlot = false;
        private boolean rxRegistered = false;
        private boolean resetRxRegistered = false;

        /** 亮屏快通道：和视频壁纸同一套（部分 ROM 的 onVisibilityChanged 会迟到好几秒） */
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

        /** 素材变更广播：换了动图/视频/音频，都立刻重载，不等轮询 */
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

        private final Runnable beat = new Runnable() {
            @Override
            public void run() {
                MediaLibrary.writeSvcHeartbeat(GifWallpaperService.this,
                        MediaLibrary.TYPE_GIF, lockSlot, slotFlags);
                hb.postDelayed(this, 4000);
            }
        };
        /** 音频由主进程的 AudioHostService 统一负责，壁纸这里只管画面 */

        E() {
            render.setDefaultKind(MediaLibrary.TYPE_GIF);
            render.bind(GifWallpaperService.this);
        }

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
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
            MediaLibrary.writeSettingInt(GifWallpaperService.this, "gif_slot_flags", flags);
            android.util.Log.i("LiveWall", "[slot] gif flags=" + flags
                    + " lock=" + lock
                    + " surface=" + holder.getSurfaceFrame().width()
                    + "x" + holder.getSurfaceFrame().height());
            render.setSurfaceHolder(holder);
            render.handleCreate(holder);
            // ★ 壁纸服务常驻，顺手把音频宿主拉起来（装完版本/宿主被收掉后不用等用户打开设置页）
            //   延后 2.5 秒避开冷启动：立刻 startForegroundService 容易撞上 5 秒前台化超时
            try {
                hb.postDelayed(() -> {
                    try {
                        AudioHostService.ensure(GifWallpaperService.this);
                    } catch (Throwable ignored) {
                    }
                }, 2500);
            } catch (Throwable ignored) {
            }
            // 宿主可能是后重启的：先把当前的可见状态给它一份，别让它按默认值误判
            if (!lock) {
                AudioHostService.setDeskVisible(GifWallpaperService.this, isVisible());
            }
            hb.removeCallbacks(beat);
            hb.post(beat);

            try {
                android.content.IntentFilter f = new android.content.IntentFilter();
                f.addAction(android.content.Intent.ACTION_SCREEN_ON);
                f.addAction(android.content.Intent.ACTION_USER_PRESENT);
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(screenRx, f, android.content.Context.RECEIVER_EXPORTED);
                } else {
                    registerReceiver(screenRx, f);
                }
                rxRegistered = true;
            } catch (Throwable t) {
                android.util.Log.w("LiveWall", "[wake] gif rx fail " + t);
            }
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
                android.util.Log.w("LiveWall", "[reset] gif rx fail " + t);
            }
        }

        @Override
        public void onVisibilityChanged(boolean isVisible) {
            render.handleVisibility(isVisible);
            if (!lockSlot) {
                AudioHostService.setDeskVisible(GifWallpaperService.this, isVisible);
            }
        }

        @Override
        public void onDestroy() {
            hb.removeCallbacks(beat);
            if (rxRegistered) {
                try { unregisterReceiver(screenRx); } catch (Throwable ignored) { }
                rxRegistered = false;
            }
            if (resetRxRegistered) {
                try { unregisterReceiver(resetRx); } catch (Throwable ignored) { }
                resetRxRegistered = false;
            }
            MediaLibrary.clearSvcHeartbeat(GifWallpaperService.this, MediaLibrary.TYPE_GIF, lockSlot);
            render.handleDestroy();
            super.onDestroy();
        }
    }
}
