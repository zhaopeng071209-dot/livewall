package com.baba.livewall;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 每张素材自己的「构图」参数。
 *
 * ============================================================
 * 为什么要有这个类
 * ============================================================
 *   旧版把画面方向/填满方式做成了两套全局设置（桌面一套、锁屏一套），
 *   所有素材共用 —— 换一张素材，方向不会跟过去，用户还得再点一遍按钮。
 *
 *   现在改成"每张素材记自己的"：
 *     素材 A 转 12°、放大 1.4 倍、往下挪一点；
 *     素材 B 保持自动。
 *   切换素材时各自套用自己的参数，互不影响。
 *
 *   存储：files/library/<素材文件名>.tf，一行纯文本。
 *   走纯文本文件而不是 SharedPreferences，原因和 active 指针一样：
 *   壁纸引擎跑在 :wallpaper 独立进程，SharedPreferences 跨进程不可靠。
 *
 *   没有 .tf 文件 = 从没调过 = 自动（横屏素材自动转 90°、居中铺满）。
 *   这是"默认即最终结果"的落地方式，用户不调也能直接用。
 */
public final class MediaTransform {

    /** 旋转角度（度，顺时针，可为任意浮点值） */
    public float angle = 0f;
    /** 缩放倍数，相对于"刚好盖满屏幕"的基准；1.0 = 盖满 */
    public float scale = 1f;
    /** 水平平移，单位是屏幕宽度（0.2 = 往右挪屏宽的 20%，可以超出 1） */
    public float dx = 0f;
    /** 垂直平移，单位是屏幕高度 */
    public float dy = 0f;
    /** true = 用户手动调过；false = 自动 */
    public boolean custom = false;

    private MediaTransform() {}

    /** 参数文件路径；文件名带 .tf 后缀，list() 里会被过滤掉，不会当成素材 */
    public static File file(Context ctx, String name) {
        return new File(MediaLibrary.dir(ctx), name + ".tf");
    }

    /** 读一张素材的参数；文件不存在 → 自动 */
    public static MediaTransform load(Context ctx, String name) {
        if (name == null || name.isEmpty()) return new MediaTransform();
        return parse(file(ctx, name));
    }

    /** 预设覆盖层：.ptf 存在时优先用它（内容 auto = 自动构图） */
    public static MediaTransform loadPreset(Context ctx, String name) {
        if (name == null || name.isEmpty()) return new MediaTransform();
        File f = new File(MediaLibrary.dir(ctx), name + ".ptf");
        if (!f.exists()) return load(ctx, name);
        if (f.length() <= 0) return new MediaTransform();
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 512)];
            int n = in.read(buf);
            in.close();
            String s = n > 0 ? new String(buf, 0, n, "UTF-8").trim() : "";
            if (s.isEmpty() || "auto".equals(s)) return new MediaTransform();
            return parseContent(s);
        } catch (Throwable t) {
            return load(ctx, name);
        }
    }

    private static MediaTransform parse(File f) {
        MediaTransform t = new MediaTransform();
        if (f == null || !f.exists() || f.length() <= 0) return t;
        String s = null;
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 512)];
            int n = in.read(buf);
            in.close();
            if (n > 0) s = new String(buf, 0, n, "UTF-8").trim();
        } catch (Throwable ignored) {
            return t;
        }
        return parseContent(s);
    }

    private static MediaTransform parseContent(String s) {
        MediaTransform t = new MediaTransform();
        if (s == null || s.isEmpty()) return t;
        t.custom = true;
        // 格式：a=<角度>;s=<倍数>;x=<dx>;y=<dy>
        for (String kv : s.split(";")) {
            int eq = kv.indexOf('=');
            if (eq <= 0 || eq >= kv.length() - 1) continue;
            String k = kv.substring(0, eq).trim();
            String v = kv.substring(eq + 1).trim();
            try {
                if ("a".equals(k)) t.angle = Float.parseFloat(v);
                else if ("s".equals(k)) t.scale = Float.parseFloat(v);
                else if ("x".equals(k)) t.dx = Float.parseFloat(v);
                else if ("y".equals(k)) t.dy = Float.parseFloat(v);
            } catch (Throwable ignored) {
            }
        }
        // 脏数据兜底，避免出现过小的缩放导致整屏空白
        if (t.scale < 0.05f || t.scale > 40f) t.scale = 1f;
        return t;
    }

    /** 预设覆盖的构图；custom=false 时写 auto，让素材按自动方向显示 */
    public static void savePreset(Context ctx, String name, float angle, float scale,
                                 float dx, float dy, boolean custom) {
        if (name == null || name.isEmpty()) return;
        String body = custom
                ? "a=" + fmt(angle) + ";s=" + fmt(scale) + ";x=" + fmt(dx) + ";y=" + fmt(dy)
                : "auto";
        try {
            File f = new File(MediaLibrary.dir(ctx), name + ".ptf");
            FileOutputStream out = new FileOutputStream(f);
            out.write(body.getBytes("UTF-8"));
            out.flush();
            try { out.getFD().sync(); } catch (Throwable ignored) {}
            out.close();
        } catch (Throwable ignored) {
        }
    }

    public static void clearPreset(Context ctx, String name) {
        if (name == null) return;
        try { new File(MediaLibrary.dir(ctx), name + ".ptf").delete(); } catch (Throwable ignored) {}
    }

    /** 保存用户调好的参数（跨进程立即可见） */
    public static void save(Context ctx, String name,
                            float angle, float scale, float dx, float dy) {
        if (name == null || name.isEmpty()) return;
        String body = "a=" + fmt(angle)
                + ";s=" + fmt(scale)
                + ";x=" + fmt(dx)
                + ";y=" + fmt(dy);
        try {
            File f = file(ctx, name);
            FileOutputStream out = new FileOutputStream(f);
            out.write(body.getBytes("UTF-8"));
            out.flush();
            try { out.getFD().sync(); } catch (Throwable ignored) {}
            out.close();
        } catch (Throwable ignored) {
        }
    }

    /** 恢复成自动（删掉参数文件） */
    public static void clear(Context ctx, String name) {
        if (name == null) return;
        try { file(ctx, name).delete(); } catch (Throwable ignored) {}
    }

    /** 删素材时顺手把参数一起删掉，避免残留 */
    public static void removeWith(Context ctx, String name) {
        clear(ctx, name);
    }

    private static String fmt(float v) {
        return String.format(java.util.Locale.US, "%.3f", v);
    }

    /* ===================== 自动适配规则 ===================== */

    /**
     * 自动方向：屏幕竖、素材横 → 转 90°。
     *
     * 依据：16:9 的横拍视频铺到 20:9 的竖屏，等比铺满要裁掉约 68% 的宽度，
     * 人脸都保不住；转成竖向之后几乎不用裁，这才是真正的适配。
     */
    public static float autoAngle(int mediaW, int mediaH, int screenW, int screenH) {
        if (mediaW <= 0 || mediaH <= 0 || screenW <= 0 || screenH <= 0) return 0f;
        boolean screenPortrait = screenH >= screenW;
        boolean mediaLandscape = mediaW >= mediaH;
        if (screenPortrait && mediaLandscape) return 90f;
        if (!screenPortrait && !mediaLandscape) return 270f;
        return 0f;
    }

    /** 实际该用的角度：调过就用用户的，没调过用自动 */
    public float angleFor(int mediaW, int mediaH, int screenW, int screenH) {
        return custom ? angle : autoAngle(mediaW, mediaH, screenW, screenH);
    }

    /**
     * 为了让（旋转之后的）画面正好盖满屏幕所需的缩放：像素 / 素材像素。
     *
     * 用旋转后的轴对齐包围盒算，所以任意角度都成立：
     *   包围盒宽 = |w·cos| + |h·sin|，高 = |w·sin| + |h·cos|
     *   取 max(屏宽/包围盒宽, 屏高/包围盒高)
     */
    public static float coverScale(int mediaW, int mediaH, float angleDeg,
                                   int screenW, int screenH) {
        if (mediaW <= 0 || mediaH <= 0 || screenW <= 0 || screenH <= 0) return 1f;
        double rad = Math.toRadians(angleDeg);
        float c = (float) Math.abs(Math.cos(rad));
        float s = (float) Math.abs(Math.sin(rad));
        float boxW = mediaW * c + mediaH * s;
        float boxH = mediaW * s + mediaH * c;
        if (boxW <= 0 || boxH <= 0) return 1f;
        return Math.max(screenW / boxW, screenH / boxH);
    }

    /** 最终缩放（像素/素材像素）= 盖满所需 × 用户倍数 */
    public float totalScale(int mediaW, int mediaH, int screenW, int screenH) {
        float angle = angleFor(mediaW, mediaH, screenW, screenH);
        return coverScale(mediaW, mediaH, angle, screenW, screenH) * scale;
    }
}
