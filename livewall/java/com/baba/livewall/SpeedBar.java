package com.baba.livewall;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;

/**
 * 倍速控件：一条连续滑块（0.2× ～ 2.5×，步进 0.05×），下面标出常用档点。
 *
 * ★ 为什么从"一排档位按钮"改成滑块：
 *   固定档位只能选那几种，1.2×、1.8× 这种永远选不到；用户要的是"彻底细分"。
 *   现在拖到哪就是哪，常用档位（0.2 / 0.5 / 0.75 / 1 / 1.5 / 2 / 2.5）标在滑轨下面当参考点。
 *
 * ★ 对外接口没变（build(Context, float, Callback), MIN, MAX, label），
 *   视频预览、音频预览、构图页、使用音频弹窗全都自动换成滑块。
 */
final class SpeedBar {

    /** 区间与步进：0.2× ～ 2.5×，0.05× 一档 */
    static final float MIN = 0.2f;
    static final float MAX = 2.5f;
    private static final float STEP = 0.05f;
    private static final int STEPS = Math.round((MAX - MIN) / STEP);

    /** 滑轨下面标出来的参考档点 */
    private static final float[] MARKS = {0.2f, 0.5f, 0.75f, 1f, 1.5f, 2f, 2.5f};

    interface Callback {
        void onSpeed(float speed);
    }

    private SpeedBar() {
    }

    static LinearLayout build(Context c, float current, Callback cb) {
        float cur = clamp(current);

        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(c);
        name.setText("倍速");
        name.setTextColor(Color.parseColor("#9E9EBB"));
        name.setTextSize(11f);
        top.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView value = new TextView(c);
        value.setText(label(cur));
        value.setTextColor(Color.parseColor("#8ECDF7"));
        value.setTextSize(13f);
        value.setGravity(Gravity.RIGHT);
        top.addView(value, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(top);

        final SeekBar sb = seek(c);
        sb.setMax(STEPS);
        sb.setProgress(toStep(cur));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(c, 2);
        box.addView(sb, slp);

        box.addView(new Ticks(c), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 30)));

        final boolean[] ready = {false};
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                float v = valueOf(p);
                value.setText(label(v));
                if (ready[0]) cb.onSpeed(v);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                float v = valueOf(s.getProgress());
                value.setText(label(v));
                if (ready[0]) cb.onSpeed(v);
            }
        });
        ready[0] = true;
        return box;
    }

    /* ===================== 工具 ===================== */

    /** "1×" / "1.25×" / "0.2×"；整数不带小数点，最多两位小数 */
    static String label(float v) {
        String s = String.format(Locale.US, "%.2f", clamp(v));
        s = s.replaceAll("0+$", "");
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s + "×";
    }

    static float clamp(float v) {
        if (v < MIN) return MIN;
        if (v > MAX) return MAX;
        return v;
    }

    /** 0.05 的整数倍，避免出现 0.30000001× 这种数字 */
    private static float valueOf(int progress) {
        float v = MIN + progress * STEP;
        return Math.round(v * 20f) / 20f;
    }

    private static int toStep(float v) {
        int p = Math.round((v - MIN) / STEP);
        if (p < 0) p = 0;
        if (p > STEPS) p = STEPS;
        return p;
    }

    private static SeekBar seek(Context c) {
        SeekBar sb = new SeekBar(c);
        sb.setPadding(0, dp(c, 10), 0, dp(c, 10));
        sb.setSplitTrack(false);

        // 滑轨：压暗的底 + 亮蓝进度
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#26263A"));
        bg.setCornerRadius(dp(c, 3));
        bg.setSize(0, dp(c, 5));

        GradientDrawable fg = new GradientDrawable();
        fg.setColor(Color.parseColor("#4A9EE0"));
        fg.setCornerRadius(dp(c, 3));
        fg.setSize(0, dp(c, 5));
        ClipDrawable progress = new ClipDrawable(fg, Gravity.LEFT, ClipDrawable.HORIZONTAL);

        LayerDrawable layers = new LayerDrawable(new Drawable[]{bg, progress});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        sb.setProgressDrawable(layers);

        // 圆点滑块
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(Color.parseColor("#8ECDF7"));
        thumb.setSize(dp(c, 18), dp(c, 18));
        thumb.setStroke(dp(c, 2), Color.parseColor("#0B0B12"));
        sb.setThumb(thumb);
        sb.setThumbOffset(0);
        return sb;
    }

    /** 滑轨下面的刻度：小圆点 + 数字，与滑块同一个坐标系 */
    private static final class Ticks extends View {
        private final float density;
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Ticks(Context c) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            dotPaint.setColor(Color.parseColor("#3A3A55"));
            textPaint.setColor(Color.parseColor("#6E6E8A"));
            textPaint.setTextSize(9f * density);
        }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0) return;
            float dotY = 4f * density;
            float baseline = h - 4f * density;
            for (float v : MARKS) {
                float x = (v - MIN) / (MAX - MIN) * w;
                cv.drawCircle(x, dotY, 2.2f * density, dotPaint);
                String t = plain(v);
                float tw = textPaint.measureText(t);
                float tx = x - tw / 2f;
                if (tx < 0) tx = 0;
                if (tx + tw > w) tx = w - tw;
                cv.drawText(t, tx, baseline, textPaint);
            }
        }

        private static String plain(float v) {
            if (Math.abs(v - Math.round(v)) < 0.01f) {
                return String.valueOf((int) Math.round(v));
            }
            String s = String.format(Locale.US, "%.2f", v);
            s = s.replaceAll("0+$", "");
            if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
            return s;
        }
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
