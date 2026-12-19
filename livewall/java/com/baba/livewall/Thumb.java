package com.baba.livewall;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;

/**
 * 素材缩略图：列表里每一行最左边那个小方图。
 *
 * ============================================================
 * 设计
 * ============================================================
 *   1. 结果缓存在 cacheDir/thumbs/<素材名>.thumb.jpg。
 *      缓存在 cache 目录，系统空间紧张时可以被回收，丢了会重新生成，不会丢数据。
 *   2. 视频取首帧（MediaMetadataRetriever），动图/图片解码第一帧。
 *   3. 生成可能比较慢（尤其视频第一帧解码），调用方一律放到后台线程，
 *      生成完再回主线程 setImageBitmap —— 列表滚动不会卡。
 *   4. 生成失败返回 null，界面显示一个占位方块，不影响任何功能。
 */
public final class Thumb {

    /** 缩略图最大边（像素）。列表里显示 56dp，256 足够清晰也够小 */
    private static final int MAX_SIDE = 256;

    private Thumb() {}

    private static File dir(Context ctx) {
        File d = new File(ctx.getCacheDir(), "thumbs");
        if (!d.exists()) {
            try { d.mkdirs(); } catch (Throwable ignored) {}
        }
        return d;
    }

    private static File cacheFile(Context ctx, String name) {
        return new File(dir(ctx), name + ".thumb.jpg");
    }

    /**
     * 取缩略图：命中缓存直接读，否则现场生成并写缓存。
     * 必须在后台线程调用。
     */
    public static Bitmap get(Context ctx, File media, boolean videoLike) {
        if (media == null || !media.exists() || media.length() <= 0) return null;
        String name = media.getName();

        // 1. 缓存
        File cf = cacheFile(ctx, name);
        if (cf.exists() && cf.length() > 0) {
            try {
                Bitmap b = BitmapFactory.decodeFile(cf.getAbsolutePath());
                if (b != null) return b;
            } catch (Throwable ignored) {
            }
        }

        // 2. 现场生成
        Bitmap bm = null;
        try {
            bm = videoLike ? fromVideo(media) : fromImage(media);
        } catch (Throwable ignored) {
            bm = null;
        }

        // 3. 写缓存（只写缩小后的）
        if (bm != null) {
            try {
                FileOutputStream out = new FileOutputStream(cf);
                bm.compress(Bitmap.CompressFormat.JPEG, 88, out);
                out.close();
            } catch (Throwable ignored) {
            }
        }
        return bm;
    }

    /** 视频首帧 */
    private static Bitmap fromVideo(File f) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            Bitmap frame = mmr.getFrameAtTime(0);
            if (frame == null) frame = mmr.getFrameAtTime(-1);
            if (frame == null) return null;
            return scale(frame);
        } catch (Throwable t) {
            return null;
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
    }

    /** 动图/图片首帧 */
    private static Bitmap fromImage(File f) {
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(f);
            Bitmap bm = ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                int w = info.getSize().getWidth();
                int h = info.getSize().getHeight();
                if (w > MAX_SIDE || h > MAX_SIDE) {
                    float s = Math.min((float) MAX_SIDE / w, (float) MAX_SIDE / h);
                    decoder.setTargetSize(Math.max(1, Math.round(w * s)),
                            Math.max(1, Math.round(h * s)));
                }
                try {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                } catch (Throwable ignored) {}
            });
            return bm == null ? null : scale(bm);
        } catch (Throwable t) {
            // 老系统 / 特殊格式兜底
            try {
                Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                return bm == null ? null : scale(bm);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * 壁纸占位专用：按屏幕宽度生成高清首帧（不写列表缩略图缓存，单独一份 .big.jpg）。
     *
     * 为什么单独做：列表缩略图最大边只有 256px，铺满 1080 宽的壁纸屏就是放大 4 倍多，
     * 用户看到的是满屏马赛克（"变糊了"）。壁纸占位需要接近屏幕分辨率的清晰图。
     *
     * 必须在后台线程调用（视频首帧解码可能要几十毫秒）。
     */
    public static Bitmap getLarge(Context ctx, File media, int targetW, boolean videoLike) {
        if (media == null || !media.exists() || media.length() <= 0) return null;
        int tw = Math.max(480, Math.min(1440, targetW));
        String name = media.getName();

        File cf = new File(dir(ctx), name + ".big" + tw + ".jpg");
        if (cf.exists() && cf.length() > 0) {
            try {
                Bitmap b = BitmapFactory.decodeFile(cf.getAbsolutePath());
                if (b != null) return b;
            } catch (Throwable ignored) {
            }
        }

        Bitmap bm = null;
        try {
            bm = videoLike ? fromVideoAt(media, tw) : fromImageAt(media, tw);
        } catch (Throwable ignored) {
            bm = null;
        }
        if (bm != null) {
            try {
                FileOutputStream out = new FileOutputStream(cf);
                bm.compress(Bitmap.CompressFormat.JPEG, 90, out);
                out.close();
            } catch (Throwable ignored) {
            }
        }
        return bm;
    }

    /** 视频首帧，按 maxSide 缩放 */
    private static Bitmap fromVideoAt(File f, int maxSide) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            Bitmap frame = mmr.getFrameAtTime(0);
            if (frame == null) frame = mmr.getFrameAtTime(-1);
            if (frame == null) return null;
            return scaleTo(frame, maxSide);
        } catch (Throwable t) {
            return null;
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
    }

    /** 图片/动图首帧，按 maxSide 缩放 */
    private static Bitmap fromImageAt(File f, int maxSide) {
        try {
            final int side = maxSide;
            ImageDecoder.Source src = ImageDecoder.createSource(f);
            Bitmap bm = ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                int w = info.getSize().getWidth();
                int h = info.getSize().getHeight();
                if (w > side || h > side) {
                    float s = Math.min((float) side / w, (float) side / h);
                    decoder.setTargetSize(Math.max(1, Math.round(w * s)),
                            Math.max(1, Math.round(h * s)));
                }
                try {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                } catch (Throwable ignored) {}
            });
            return bm == null ? null : scaleTo(bm, side);
        } catch (Throwable t) {
            try {
                Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                return bm == null ? null : scaleTo(bm, maxSide);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /** 等比缩到 MAX_SIDE 以内（已经够小就不动） */
    private static Bitmap scale(Bitmap src) {
        return scaleTo(src, MAX_SIDE);
    }

    /** 等比缩到 maxSide 以内 */
    private static Bitmap scaleTo(Bitmap src, int maxSide) {
        if (src == null) return null;
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        if (w <= maxSide && h <= maxSide) return src;
        float s = Math.min((float) maxSide / w, (float) maxSide / h);
        int nw = Math.max(1, Math.round(w * s));
        int nh = Math.max(1, Math.round(h * s));
        Bitmap out = Bitmap.createScaledBitmap(src, nw, nh, true);
        if (out != src) {
            try { src.recycle(); } catch (Throwable ignored) {}
        }
        return out;
    }

    /** 素材看起来是不是视频（扩展名判断，和引擎里的规则保持一致） */
    public static boolean isVideoLike(String fileName) {
        if (fileName == null) return false;
        String n = fileName.toLowerCase(Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm")
                || n.endsWith(".mov") || n.endsWith(".ts") || n.endsWith(".3gp")
                || n.endsWith(".m4v") || n.endsWith(".avi");
    }
}
