package com.baba.livewall;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.SurfaceHolder;

/**
 * 无素材时显示的提示画面。
 *
 * 为什么需要它：
 *   以前没有素材时会播放"兜底动画"，用户看到有动的画面，
 *   会误以为"我选的视频生效了"，其实是假象，极易误判成 Bug。
 *   现在改为明确文字提示，用户一眼就知道该回去导入素材。
 */
final class EmptyHint {

    /** 背景色：用深蓝而不是纯黑，避免用户误判成'黑屏/挂了' */
    private static final int BG = 0xFF0E1626;

    private EmptyHint() {}

    /**
     * 画一个居中的空状态提示。
     *
     * @param title 主标题，比如"视频壁纸 · 未设置素材"
     * @param line2 第二行说明
     * @param hint  第三行操作引导
     */
    static void draw(SurfaceHolder holder, int w, int h,
                     String title, String line2, String hint) {
        draw(holder, w, h, title, line2, hint, null);
    }

    /**
     * 画一张占位图（当前素材的缩略图），铺满屏幕。
     *
     * 用在哪：壁纸服务刚重建（比如刚设完锁屏壁纸、从系统壁纸页回来）时，
     * 解码器还没吐出第一帧，屏幕原本会先黑一下。这里先用缩略图顶上，
     * 用户看到的是上一条素材画面，等首帧到了再无缝换过来。
     */
    static void drawImage(SurfaceHolder holder, int w, int h, android.graphics.Bitmap bmp) {
        if (w <= 0 || h <= 0 || bmp == null || bmp.isRecycled()) return;
        Canvas c = null;
        try {
            c = holder.lockCanvas();
            if (c == null) return;
            c.drawColor(0xFF000000);
            float s = Math.max(w / (float) bmp.getWidth(), h / (float) bmp.getHeight());
            float dw = bmp.getWidth() * s;
            float dh = bmp.getHeight() * s;
            android.graphics.Rect dst = new android.graphics.Rect(
                    (int) ((w - dw) / 2f), (int) ((h - dh) / 2f),
                    (int) ((w + dw) / 2f), (int) ((h + dh) / 2f));
            c.drawBitmap(bmp, null, dst, null);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    holder.unlockCanvasAndPost(c);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 带 diag 诊断行的版本：把引擎真实失败原因画上屏 */
    static void draw(SurfaceHolder holder, int w, int h,
                     String title, String line2, String hint, String diag) {
        if (w <= 0 || h <= 0) return;

        Canvas c = null;
        try {
            c = holder.lockCanvas();
            if (c == null) return;

            c.drawColor(BG);

            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTextAlign(Paint.Align.CENTER);

            float cx = w / 2f;
            float baseY = h * 0.44f;

            // 柔和圆形色块 + 一圈"活动中"的光环（证明引擎在跑，不是死黑）
            long t = android.os.SystemClock.uptimeMillis();
            float pulse = (float) ((Math.sin(t / 700.0) + 1.0) * 0.5);
            Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
            glow.setColor(Color.parseColor("#1E3A5F"));
            glow.setAlpha((int) (70 + 50 * pulse));
            c.drawCircle(cx, baseY - h * 0.06f, Math.min(w, h) * 0.16f, glow);

            // 外圈呼吸环
            Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Math.max(2f, w * 0.005f));
            ring.setColor(Color.parseColor("#3E6FA0"));
            ring.setAlpha((int) (60 + 100 * pulse));
            c.drawCircle(cx, baseY - h * 0.06f,
                    Math.min(w, h) * (0.16f + 0.05f * pulse), ring);

            // 标题
            p.setColor(Color.WHITE);
            p.setTextSize(Math.max(28f, w * 0.055f));
            p.setFakeBoldText(true);
            c.drawText(title, cx, baseY, p);

            // 第二行
            p.setFakeBoldText(false);
            p.setColor(Color.parseColor("#9E9EBB"));
            p.setTextSize(Math.max(20f, w * 0.036f));
            c.drawText(line2, cx, baseY + h * 0.062f, p);

            // 操作引导（带一个圆角框，看起来像按钮提示）
            String btnText = hint;
            p.setTextSize(Math.max(22f, w * 0.040f));
            float tw = p.measureText(btnText);
            float padH = w * 0.06f;
            float padV = h * 0.018f;
            RectF btn = new RectF(
                    cx - tw / 2 - padH,
                    baseY + h * 0.115f - padV,
                    cx + tw / 2 + padH,
                    baseY + h * 0.115f + p.getTextSize() + padV);

            Paint btnBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            btnBg.setColor(Color.parseColor("#8ECDF7"));
            c.drawRoundRect(btn, btn.height() / 2f, btn.height() / 2f, btnBg);

            p.setColor(Color.parseColor("#0B0B12"));
            float textY = (btn.top + btn.bottom) / 2f
                    - (p.descent() + p.ascent()) / 2f;
            c.drawText(btnText, cx, textY, p);

        } finally {
            if (c != null) {
                try {
                    holder.unlockCanvasAndPost(c);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
