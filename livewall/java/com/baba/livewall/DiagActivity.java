package com.baba.livewall;

import android.app.Activity;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;

/**
 * 自检页：把素材库状态、动图解码结果全部实测一遍并显示。
 * 壁纸异常时用它区分"文件问题"和"引擎问题"。
 */
public class DiagActivity extends Activity {

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(50, 70, 50, 70);
        sv.addView(root);

        TextView tv = new TextView(this);
        tv.setTextSize(12f);
        tv.setTextIsSelectable(true);
        root.addView(tv);
        setContentView(sv);

        tv.setText(runDiag());
    }

    private String runDiag() {
        StringBuilder sb = new StringBuilder();

        sb.append("=== 1. 素材库目录 ===\n");
        File dir = MediaLibrary.dir(this);
        sb.append("dir=").append(dir.getAbsolutePath()).append("\n");
        sb.append("exists=").append(dir.exists())
          .append(" 可读=").append(dir.canRead()).append("\n");
        File[] all = dir.listFiles();
        sb.append("文件数=").append(all == null ? "null" : all.length).append("\n");
        if (all != null) {
            for (File f : all) {
                sb.append("  ").append(f.getName())
                  .append("  ").append(f.length()).append("B\n");
            }
        }

        // 两个指针文件（实际文件名带下划线前缀，和 MediaLibrary 里保持一致）
        File appDir = MediaLibrary.dir(this);
        for (String n : new String[]{"_active_video", "_active_gif"}) {
            File pf = new File(appDir, n);
            sb.append("指针 ").append(n).append(": ")
              .append(pf.exists() ? readSmall(pf) : "(不存在)").append("\n");
        }

        sb.append("\n=== 2. 动图素材 ===\n");
        sb.append(checkOne(MediaLibrary.TYPE_GIF)).append("\n");

        sb.append("\n=== 3. 视频素材 ===\n");
        sb.append(checkOne(MediaLibrary.TYPE_VIDEO)).append("\n");

        sb.append("\n=== 4. 壁纸服务可识别性（关键）===\n");
        sb.append(checkWallpaperService()).append("\n");

        sb.append("\n=== 5. 当前生效壁纸 ===\n");
        try {
            android.app.WallpaperInfo wi = android.app.WallpaperManager
                    .getInstance(this).getWallpaperInfo();
            sb.append(wi == null ? "(不是动态壁纸)"
                    : wi.getPackageName() + " / " + wi.getServiceName()).append("\n");
        } catch (Throwable t) {
            sb.append("读取失败: ").append(t).append("\n");
        }

        return sb.toString();
    }

    private String checkOne(String type) {
        StringBuilder sb = new StringBuilder();
        File f = MediaLibrary.activeFile(this, type);
        if (f == null) {
            sb.append("activeFile = null（没有选中素材）\n");
            return sb.toString();
        }
        sb.append("path=").append(f.getAbsolutePath()).append("\n");
        sb.append("len=").append(f.length())
          .append(" canRead=").append(f.canRead()).append("\n");
        sb.append("head=").append(hexHead(f)).append("\n");

        // ★ 实况照片检测（JPEG 尾部藏 MP4）
        if (type.equals(MediaLibrary.TYPE_GIF)) {
            try {
                MotionPhoto.Result mr = MotionPhoto.extract(f, MediaLibrary.dir(this));
                sb.append("实况照片: ")
                  .append(mr.ok() ? "YES 抽出视频 offset=" + mr.offset
                          + " 大小=" + (mr.video == null ? 0 : mr.video.length())
                          : "NO / " + mr.error)
                  .append("\n");
            } catch (Throwable t) {
                sb.append("实况照片检测异常: ").append(t).append("\n");
            }
        }

        // ImageDecoder 真解码（动图走这条）
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(f);
            Drawable d = ImageDecoder.decodeDrawable(src);
            sb.append("ImageDecoder: OK 类型=")
              .append(d == null ? "null" : d.getClass().getSimpleName());
            if (d != null) {
                sb.append(" 尺寸=").append(d.getIntrinsicWidth())
                  .append("x").append(d.getIntrinsicHeight());
                sb.append(" 是动图=").append(d instanceof AnimatedImageDrawable);
            }
            sb.append("\n");
        } catch (Throwable t) {
            sb.append("ImageDecoder 失败: ").append(t.getClass().getSimpleName())
              .append(" / ").append(t.getMessage()).append("\n");
        }
        return sb.toString();
    }

    /**
     * 检查壁纸服务是否被系统识别、能否被绑定。
     *
     * Android 的系统预览页（LiveWallpaperChange）启动后会 bindService
     * 绑定壁纸服务来显示预览。绑定失败它就立刻 finish —— 表现为
     * "点了设为此壁纸，只弹一句提示，什么都没发生"。
     *
     * 这里把 PackageManager 和 WallpaperManager 能看到的信息全打出来。
     */
    private String checkWallpaperService() {
        StringBuilder r = new StringBuilder();

        // ---- A. 用 WallpaperService.SERVICE_INTERFACE 查服务 ----
        try {
            android.content.Intent probe = new android.content.Intent(
                    android.service.wallpaper.WallpaperService.SERVICE_INTERFACE);
            java.util.List<android.content.pm.ResolveInfo> list =
                    getPackageManager().queryIntentServices(probe, 0);
            int mine = 0;
            for (android.content.pm.ResolveInfo ri : list) {
                if (ri.serviceInfo != null
                        && "com.baba.livewall".equals(ri.serviceInfo.packageName)) {
                    mine++;
                }
            }
            r.append("系统可查到壁纸服务总数=").append(list.size())
             .append("，其中本应用=").append(mine).append("\n");
        } catch (Throwable t) {
            r.append("queryIntentServices 失败: ").append(t).append("\n");
        }

        // ---- B. 逐个服务查 ComponentInfo 与 meta-data ----
        String[] names = {"VideoWallpaperService", "GifWallpaperService"};
        for (String n : names) {
            android.content.ComponentName cn = new android.content.ComponentName(
                    "com.baba.livewall", "com.baba.livewall." + n);
            try {
                android.content.pm.ServiceInfo si =
                        getPackageManager().getServiceInfo(cn, 0);
                r.append("[").append(n).append("] ")
                 .append("enabled=").append(si.enabled)
                 .append(" exported=").append(si.exported)
                 .append(" process=").append(si.processName)
                 .append(" perm=").append(si.permission)
                 .append("\n   metaData=").append(si.metaData != null)
                 .append("\n");
            } catch (Throwable t) {
                r.append("[").append(n).append("] ServiceInfo 读取失败: ")
                 .append(t.getClass().getSimpleName()).append("\n");
            }
        }

        // ---- C. 系统能否用它构造 WallpaperInfo（构造器非 public，用反射）----
        try {
            android.content.ComponentName vcn = new android.content.ComponentName(
                    "com.baba.livewall", "com.baba.livewall.VideoWallpaperService");
            java.lang.reflect.Constructor<android.app.WallpaperInfo> ctor =
                    android.app.WallpaperInfo.class.getDeclaredConstructor(
                            android.content.pm.ResolveInfo.class);
            ctor.setAccessible(true);
            android.content.pm.ResolveInfo ri = new android.content.pm.ResolveInfo();
            ri.serviceInfo = getPackageManager().getServiceInfo(vcn, 0);
            android.app.WallpaperInfo wi = ctor.newInstance(ri);
            r.append("WallpaperInfo 构造成功\n");
            r.append("  package=").append(wi.getPackageName()).append("\n");
            r.append("  service=").append(wi.getServiceName()).append("\n");
            r.append("  settingsActivity=").append(wi.getSettingsActivity()).append("\n");
            try {
                CharSequence d = wi.loadDescription(getPackageManager());
                r.append("  description=").append(d == null ? "null(空!)" : d).append("\n");
            } catch (Throwable t) {
                r.append("  description 加载失败: ").append(t).append("\n");
            }
            try {
                r.append("  thumbnail=").append(wi.loadThumbnail(getPackageManager()) == null
                        ? "null(空!)" : "有").append("\n");
            } catch (Throwable t) {
                r.append("  thumbnail 加载失败: ").append(t).append("\n");
            }
        } catch (Throwable t) {
            r.append("WallpaperInfo 构造失败: ").append(t).append("\n");
        }

        // ---- D. 尝试自己绑定一次（模拟系统预览页）----
        try {
            android.content.Intent bind = new android.content.Intent(
                    android.service.wallpaper.WallpaperService.SERVICE_INTERFACE);
            bind.setClassName("com.baba.livewall",
                    "com.baba.livewall.VideoWallpaperService");
            boolean ok = bindService(bind, new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                }
                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                }
            }, android.content.Context.BIND_AUTO_CREATE);
            r.append("自测 bindService=").append(ok ? "成功" : "失败").append("\n");
        } catch (Throwable t) {
            r.append("bindService 异常: ").append(t.getClass().getSimpleName())
             .append(" / ").append(t.getMessage()).append("\n");
        }

        return r.toString();
    }

    private String readSmall(File f) {
        try {
            byte[] b = new byte[(int) Math.min(f.length(), 200)];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(b);
            in.close();
            return new String(b, 0, n, "UTF-8").trim();
        } catch (Throwable t) {
            return "(读失败)";
        }
    }
private String hexHead(File f) {
        if (f == null || !f.exists()) return "N/A";
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] b = new byte[24];
            int n = in.read(b);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n; i++) {
                sb.append(String.format("%02X ", b[i]));
                if ((i + 1) % 12 == 0) sb.append("\n     ");
            }
            return sb.toString();
        } catch (Throwable t) {
            return "读取失败 " + t;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
    }
}
