package com.baba.livewall;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;

/**
 * 预览 · 构图 · 倍速页。
 *
 * ============================================================
 * 它是干什么的
 * ============================================================
 *   点素材的「使用」之后直接进到这里（不再弹"直接设置 / 调整构图"的菜单）。
 *
 *   1. 先看：画面就是设成壁纸后的样子，视频会真的循环播放；
 *   2. 再调：单指拖动位置、双指缩放和旋转，下面的滑条调播放倍速；
 *   3. 选范围：桌面 / 锁屏 / 两个都用 —— 桌面和锁屏各存各的，互不影响；
 *   4. 最后点「应用」：壁纸组件已经挂上时，直接写对应的指针，立刻生效；
 *      本机还没挂过本应用壁纸时，才借系统页挂一次（桌面/锁屏只在第一次需要系统）。
 *
 *   调好的构图按"这张素材"存（MediaTransform），倍速也按"这张素材"存（.speed），
 *   以后每次切到这张都自动套用，不用再调一遍。
 *
 * ============================================================
 * 为什么预览和壁纸看起来一样
 * ============================================================
 *   两边用同一套公式：先按旋转后的包围盒算出"刚好盖满屏幕"的缩放，
 *   再乘用户自己的倍数，最后按屏幕宽/高做平移。
 */
public class CompositionActivity extends Activity {

    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_TYPE = "type";
    /** 打开时想默认选中的那一路：0 桌面 / 1 锁屏 / 2 两个都用 */
    public static final String EXTRA_SLOT = "slot";
    public static final String RESULT_NAME = "r_name";
    public static final String RESULT_TYPE = "r_type";
    /** 用户在这一页选的落点：0 桌面 / 1 锁屏 / 2 两个都用 */
    public static final String RESULT_SLOT = "r_slot";
    public static final String RESULT_LOCK = "r_lock";

    private String name;
    private String type;

    /** 整屏舞台，内容按"屏幕中心"摆放 */
    private FrameLayout stage;
    private View content;

    private MediaPlayer player;
    private Surface videoSurface;
    private AnimatedImageDrawable anim;

    private int mediaW = 0, mediaH = 0;
    private int boxW = 0, boxH = 0;
    /** 未旋转时"盖满屏幕"所需缩放，用来把 View 的初始尺寸定死，之后只改 scale 不改 layout */
    private float baseZero = 1f;

    /** 用户当前构图 */
    private float angle = 0f;
    private float userScale = 1f;
    private float dx = 0f;
    private float dy = 0f;
    /** 用户是否真的动过（没动过就不写参数文件，保持"自动"） */
    private boolean changed = false;

    private TextView hint;

    /** 视频预览的播放速度（0.2×～2.5×）；动图没有倍速概念，这一块会隐藏 */
    private LinearLayout speedBox;
    private float speed = 1f;
    private boolean isVideo = false;

    /**
     * 这条素材放到哪一路：0=桌面，1=锁屏，2=两路都用。
     *
     * 桌面与锁屏两个槽位各自独立：壁纸组件已绑定时，仅更新所选槽位的素材指针，
     * 不影响另一槽位；壁纸引擎在锁屏亮起时切换为锁屏槽位的素材，
     * 因此两处可分别设置不同素材。仅在本机尚未绑定本应用壁纸时，
     * 才需在系统壁纸页完成一次绑定。
     */
    private int targetSlot = 0;
    private TextView[] slotChips;
    private TextView applyBtn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        name = getIntent().getStringExtra(EXTRA_NAME);
        type = getIntent().getStringExtra(EXTRA_TYPE);
        targetSlot = getIntent().getIntExtra(EXTRA_SLOT, 0);
        if (name == null) {
            finish();
            return;
        }
        buildUi();
        loadMedia();
    }

    /* ===================== 界面 ===================== */

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#050508"));

        stage = new FrameLayout(this);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(stage, slp);

        // 屏幕边界：一圈很淡的描边，让人知道哪里是屏幕边
        View border = new View(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.TRANSPARENT);
        bg.setStroke(dp(1), Color.parseColor("#33FFFFFF"));
        border.setBackground(bg);
        border.setClickable(false);
        root.addView(border, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部：标题 + 操作说明
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(18), dp(44), dp(18), dp(14));

        TextView title = new TextView(this);
        title.setText("预览 · 构图 · 倍速");
        title.setTextColor(Color.WHITE);
        title.setTextSize(20f);
        top.addView(title);

        hint = new TextView(this);
        hint.setText("这就是设成壁纸后的样子。单指拖动位置，双指缩放和旋转；\n"
                + "下面调播放速度，再用胶囊选「桌面 / 锁屏 / 两个都用」。\n"
                + "第一次要借系统页挂上壁纸，之后选哪一路就只改哪一路。");
        hint.setTextColor(Color.parseColor("#B9B9D2"));
        hint.setTextSize(12f);
        hint.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(6);
        top.addView(hint, hlp);

        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        // 底部：重置 + 设置壁纸 + 取消
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(16), dp(12), dp(16), dp(28));
        GradientDrawable bbg = new GradientDrawable();
        bbg.setColor(Color.parseColor("#CC0B0B12"));
        bbg.setCornerRadius(dp(18));
        bottom.setBackground(bbg);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        // 倍速条：只有视频素材才显示（动图没有倍速）
        speedBox = new LinearLayout(this);
        speedBox.setOrientation(LinearLayout.VERTICAL);
        speedBox.setVisibility(ViewGroup.GONE);
        speedBox.setPadding(0, 0, 0, dp(10));
        bottom.addView(speedBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /*
         * 「用到哪里」：桌面 / 锁屏 / 两个都用。
         *
         * 这就是旧版能分开设置的那一步，现在放回构图页里（不再弹窗）：
         * 选哪个就只改哪个槽的指针，另一槽原样不动；视频和音频各两槽，
         * 四路可以任意混搭。壁纸组件没挂过时，才借系统页挂一次。
         */
        TextView slotTip = new TextView(this);
        slotTip.setText("用到哪里（桌面、锁屏各存各的，互不影响）");
        slotTip.setTextColor(Color.parseColor("#9E9EBB"));
        slotTip.setTextSize(11f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.bottomMargin = dp(6);
        bottom.addView(slotTip, stlp);

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        slotChips = new TextView[]{
                slotChip("桌面", 0), slotChip("锁屏", 1), slotChip("两个都用", 2)
        };
        for (int i = 0; i < slotChips.length; i++) {
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < slotChips.length - 1) clp.rightMargin = dp(8);
            chipRow.addView(slotChips[i], clp);
        }
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crlp.bottomMargin = dp(12);
        bottom.addView(chipRow, crlp);

        row.addView(button("恢复默认", "#6E6E8A", this::resetToAuto), weightLp(true));
        applyBtn = button("应用", "#8ECDF7", this::done);
        row.addView(applyBtn, weightLp(false));
        bottom.addView(row);

        TextView cancel = new TextView(this);
        cancel.setText("取消，什么都不改");
        cancel.setTextColor(Color.parseColor("#6E6E8A"));
        cancel.setTextSize(12f);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(0, dp(12), 0, 0);
        cancel.setOnClickListener(v -> finish());
        bottom.addView(cancel);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        blp.leftMargin = dp(14);
        blp.rightMargin = dp(14);
        blp.bottomMargin = dp(14);
        root.addView(bottom, blp);

        root.setOnTouchListener(this::onStageTouch);
        // 触摸交给根布局统一处理，子 View 不吃事件（否则拖不动）
        stage.setClickable(false);
        border.setClickable(false);

        setContentView(root);
        paintChips();
        root.post(this::onStageSized);
    }

    private LinearLayout.LayoutParams weightLp(boolean margin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (margin) lp.rightMargin = dp(8);
        return lp;
    }

    private TextView button(String text, String colorHex, Runnable action) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(13f);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(8), dp(13), dp(8), dp(13));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(20));
        g.setColor(Color.TRANSPARENT);
        g.setStroke(dp(1), Color.parseColor(colorHex));
        b.setBackground(g);
        b.setTextColor(Color.parseColor(colorHex));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    /** 「桌面 / 锁屏 / 两个都用」三选一的小胶囊 */
    private TextView slotChip(String text, int slot) {
        TextView c = new TextView(this);
        c.setText(text);
        c.setTextSize(12f);
        c.setGravity(Gravity.CENTER);
        c.setPadding(dp(6), dp(9), dp(6), dp(9));
        c.setOnClickListener(v -> {
            targetSlot = slot;
            paintChips();
            updateHint();
        });
        return c;
    }

    /** 把三颗胶囊画成"当前选中"的样子，顺便改应用按钮上的字 */
    private void paintChips() {
        if (slotChips == null) return;
        for (int i = 0; i < slotChips.length; i++) {
            boolean sel = (targetSlot == i);
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(16));
            g.setColor(sel ? Color.parseColor("#1E3F5A") : Color.parseColor("#00000000"));
            g.setStroke(dp(1), Color.parseColor(sel ? "#8ECDF7" : "#3C3C58"));
            slotChips[i].setBackground(g);
            slotChips[i].setTextColor(Color.parseColor(sel ? "#FFFFFF" : "#9E9EBB"));
        }
        if (applyBtn != null) {
            applyBtn.setText(targetSlot == 0 ? "应用到桌面"
                    : (targetSlot == 1 ? "应用到锁屏" : "应用到两处"));
        }
    }

    /** 拿到真正可用的舞台尺寸之后，按素材比例定好内容尺寸 */
    private void onStageSized() {
        boxW = stage.getWidth();
        boxH = stage.getHeight();
        if (boxW <= 0 || boxH <= 0) {
            stage.postDelayed(this::onStageSized, 120);
            return;
        }
        if (mediaW > 0 && mediaH > 0) {
            syncContentSize();
            applyComposition();
        }
    }

    /** 内容 View 的尺寸按"未旋转时刚好盖满屏幕"定死，之后只改变换，不改 layout */
    private void syncContentSize() {
        if (content == null || boxW <= 0 || boxH <= 0 || mediaW <= 0 || mediaH <= 0) return;
        baseZero = MediaTransform.coverScale(mediaW, mediaH, 0f, boxW, boxH);
        int pw = Math.max(1, Math.round(mediaW * baseZero));
        int ph = Math.max(1, Math.round(mediaH * baseZero));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(pw, ph, Gravity.CENTER);
        content.setLayoutParams(lp);
    }

    /** 把当前构图套到预览上（和壁纸引擎同一套公式） */
    private void applyComposition() {
        if (content == null || boxW <= 0 || boxH <= 0 || mediaW <= 0 || mediaH <= 0) return;
        float baseNow = MediaTransform.coverScale(mediaW, mediaH, angle, boxW, boxH);
        float ratio = (baseZero > 0f) ? baseNow / baseZero : 1f;
        content.setRotation(angle);
        content.setScaleX(ratio * userScale);
        content.setScaleY(ratio * userScale);
        content.setTranslationX(dx * boxW);
        content.setTranslationY(dy * boxH);
    }

    /* ===================== 手势 ===================== */

    private float lastX, lastY;
    private float lastDist = 0f, lastAngleDeg = 0f;
    private boolean dragging = false;

    private boolean onStageTouch(View v, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastX = e.getX();
                lastY = e.getY();
                dragging = true;
                if (e.getPointerCount() >= 2) initPinch(e);
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                initPinch(e);
                return true;

            case MotionEvent.ACTION_MOVE:
                if (!dragging) return true;
                if (e.getPointerCount() >= 2) {
                    float d = distance(e);
                    float a = angleBetween(e);
                    if (lastDist > 1f && d > 1f) {
                        userScale *= (d / lastDist);
                    }
                    float da = a - lastAngleDeg;
                    while (da > 180f) da -= 360f;
                    while (da < -180f) da += 360f;
                    angle += da;
                    lastDist = d;
                    lastAngleDeg = a;
                    userScale = clamp(userScale, 0.15f, 12f);
                    changed = true;
                    applyComposition();
                    updateHint();
                } else {
                    float x = e.getX(), y = e.getY();
                    dx += (x - lastX) / Math.max(1, boxW);
                    dy += (y - lastY) / Math.max(1, boxH);
                    lastX = x;
                    lastY = y;
                    changed = true;
                    applyComposition();
                    updateHint();
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                // 抬起一根手指后，剩下那根要重新记起点，否则会跳
                lastX = e.getX(0);
                lastY = e.getY(0);
                lastDist = 0f;
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                lastDist = 0f;
                return true;
        }
        return true;
    }

    private void initPinch(MotionEvent e) {
        lastDist = distance(e);
        lastAngleDeg = angleBetween(e);
    }

    private static float distance(MotionEvent e) {
        if (e.getPointerCount() < 2) return 0f;
        float dx0 = e.getX(1) - e.getX(0);
        float dy0 = e.getY(1) - e.getY(0);
        return (float) Math.sqrt(dx0 * dx0 + dy0 * dy0);
    }

    private static float angleBetween(MotionEvent e) {
        if (e.getPointerCount() < 2) return 0f;
        float dx0 = e.getX(1) - e.getX(0);
        float dy0 = e.getY(1) - e.getY(0);
        return (float) Math.toDegrees(Math.atan2(dy0, dx0));
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void updateHint() {
        if (hint == null) return;
        String where = targetSlot == 0 ? "桌面" : (targetSlot == 1 ? "锁屏" : "桌面和锁屏两处");
        hint.setText(String.format(Locale.US,
                "角度 %.1f°　缩放 %.2f×　位置 %+.0f%% / %+.0f%%\n"
                        + "将应用到：%s（点上面的胶囊可改；桌面和锁屏各存各的）",
                angle, userScale, dx * 100f, dy * 100f, where));
    }

    /* ===================== 载入素材 ===================== */

    private void loadMedia() {
        File raw = new File(MediaLibrary.dir(this), name);
        if (!raw.exists() || raw.length() <= 0) {
            Toast.makeText(this, "素材文件不见了", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        File playable = MediaLibrary.resolvePlayable(this, raw);
        boolean video = Thumb.isVideoLike(playable.getName());

        // 先把已有参数读出来（调过的素材要按他上次的样子打开）
        MediaTransform t = MediaTransform.load(this, name);
        if (t.custom) {
            angle = t.angle;
            userScale = t.scale;
            dx = t.dx;
            dy = t.dy;
            changed = true;
        }

        if (video) {
            setupVideo(playable);
            setupSpeedUi(true);
        } else {
            setupImage(playable);
            setupSpeedUi(false);
        }
    }

    /** 视频素材：预览下方给一条倍速选择；动图直接隐藏 */
    private void setupSpeedUi(boolean video) {
        if (speedBox == null) return;
        if (!video) {
            speedBox.setVisibility(ViewGroup.GONE);
            return;
        }
        isVideo = true;
        speed = MediaLibrary.speedOf(this, name);
        speedBox.removeAllViews();

        TextView tip = new TextView(this);
        tip.setText("预览播放速度（0.2×～2.5×，设成壁纸后也按这个速度播）");
        tip.setTextColor(Color.parseColor("#9E9EBB"));
        tip.setTextSize(11f);
        speedBox.addView(tip);

        LinearLayout row = SpeedBar.build(this, speed, v -> {
            speed = v;
            applyPlayerSpeed();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        speedBox.addView(row, lp);
        speedBox.setVisibility(ViewGroup.VISIBLE);
    }

    /** 把当前倍速套到预览播放器上（播放中调用是安全的） */
    private void applyPlayerSpeed() {
        MediaPlayer p = player;
        if (p == null) return;
        try {
            android.media.PlaybackParams pp = new android.media.PlaybackParams();
            pp.setSpeed(MediaLibrary.clampSpeed(speed));
            p.setPlaybackParams(pp);
        } catch (Throwable ignored) {
        }
    }

    private void setupVideo(File f) {
        TextureView tv = new TextureView(this);
        content = tv;
        stage.addView(tv);
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                startVideo(f, st);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                releasePlayer();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
    }

    private void startVideo(File f, SurfaceTexture st) {
        try {
            player = new MediaPlayer();
            // Surface 由我们自己持有，释放时要一起 release
            videoSurface = new Surface(st);
            player.setSurface(videoSurface);
            player.setLooping(true);
            player.setVolume(0f, 0f);
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            player.start();
            mediaW = player.getVideoWidth();
            mediaH = player.getVideoHeight();
            applyPlayerSpeed();
            if (!changed) angle = MediaTransform.autoAngle(mediaW, mediaH, boxW, boxH);
            syncContentSize();
            applyComposition();
        } catch (Throwable t) {
            Log.w("LiveWall", "compose video fail: " + t);
            Toast.makeText(this, "预览打不开这个视频，但设置壁纸仍可正常使用",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void setupImage(File f) {
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        content = iv;
        stage.addView(iv);
        try {
            Drawable d;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.Source src = ImageDecoder.createSource(f);
                d = ImageDecoder.decodeDrawable(src, (decoder, info, source) -> {
                    try { decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE); }
                    catch (Throwable ignored) {}
                });
            } else {
                d = Drawable.createFromPath(f.getAbsolutePath());
            }
            if (d == null) throw new IllegalStateException("decode null");
            if (d instanceof AnimatedImageDrawable) {
                anim = (AnimatedImageDrawable) d;
                anim.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                anim.start();
            }
            iv.setImageDrawable(d);
            mediaW = d.getIntrinsicWidth();
            mediaH = d.getIntrinsicHeight();
            if (!changed) angle = MediaTransform.autoAngle(mediaW, mediaH, boxW, boxH);
            syncContentSize();
            applyComposition();
        } catch (Throwable t) {
            Log.w("LiveWall", "compose image fail: " + t);
            Toast.makeText(this, "预览打不开这个素材", Toast.LENGTH_LONG).show();
        }
    }

    private void releasePlayer() {
        MediaPlayer p = player;
        player = null;
        try {
            if (p != null) {
                p.stop();
                p.release();
            }
        } catch (Throwable ignored) {}
        try { if (videoSurface != null) videoSurface.release(); } catch (Throwable ignored) {}
        videoSurface = null;
    }

    /* ===================== 操作 ===================== */

    /** 恢复默认：回到"自动"（居中、铺满、横屏自动竖过来），并抹掉存过的参数 */
    private void resetToAuto() {
        MediaTransform.clear(this, name);
        angle = mediaW > 0 ? MediaTransform.autoAngle(mediaW, mediaH, boxW, boxH) : 0f;
        userScale = 1f;
        dx = 0f;
        dy = 0f;
        changed = false;
        applyComposition();
        updateHint();
        Toast.makeText(this, "已恢复默认构图", Toast.LENGTH_SHORT).show();
    }

    /**
     * 点「应用」：先把构图和倍速按这张素材存起来，再把落点（桌面/锁屏/两者）带回去。
     *
     * 壁纸组件已经挂上时，设置页会直接写指针 —— 只改选中的那一路，另一路原样保留；
     * 组件还没挂过时，才去系统页挂一次。
     */
    private void done() {
        if (changed) {
            MediaTransform.save(this, name, angle, userScale, dx, dy);
        } else {
            MediaTransform.clear(this, name);
        }
        // 倍速独立于构图：即使一个手势都没动，速度也要存下来
        if (isVideo) MediaLibrary.setSpeed(this, name, speed);
        Intent data = new Intent();
        data.putExtra(RESULT_NAME, name);
        data.putExtra(RESULT_TYPE, type);
        data.putExtra(RESULT_SLOT, targetSlot);
        setResult(RESULT_OK, data);
        Log.i("LiveWall", "[compose] save angle=" + angle + " scale=" + userScale
                + " dx=" + dx + " dy=" + dy + " slot=" + targetSlot);
        finish();
    }

    @Override
    protected void onStart() {
        super.onStart();
        // 构图页也是本应用界面：BGM 必须在这里闭嘴，不能只靠设置页登记
        AppUiState.activityResumed();
        AudioHostService.setAppForeground(this, true);
    }

    @Override
    protected void onResume() {
        super.onResume();
    }

    @Override
    protected void onStop() {
        super.onStop();
        AppUiState.activityStopped();
        // finish() 会回到设置页，由设置页接着登记；其余情况（回桌面/进系统页）
        // 才把前台标记交还给宿主。
        AudioHostService.setAppForeground(this, isFinishing() || AppUiState.isSettingsVisible());
    }

    @Override
    protected void onPause() {
        super.onPause();
        releasePlayer();
        if (anim != null) {
            try { anim.stop(); } catch (Throwable ignored) {}
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
