package com.baba.livewall;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * 实况照片（Motion Photo / Live Photo）解析器。
 *
 * ============================================================
 * 格式原理
 * ============================================================
 *   一张实况照片 = 普通 JPEG + 尾部内嵌一段 MP4 视频。
 *
 *   结构：
 *     [FF D8 FF ...  JPEG 图像数据 ... FF D9]
 *     [MP4 数据（ftyp → moov → mdat）]
 *
 *   怎么知道视频从哪开始？
 *     JPEG 的 APP1 段里有一段 XMP 元数据（XML），包含：
 *       <GCamera:MotionPhoto>1</GCamera:MotionPhoto>
 *       <GCamera:MicroVideoOffset>1234567</GCamera:MicroVideoOffset>
 *       <GCamera:MicroVideoVersion>1</GCamera:MicroVideoVersion>
 *
 *     MicroVideoOffset = **从文件末尾往回数的字节数**，
 *     即 视频起始位置 = 文件总长度 - MicroVideoOffset
 *
 *   OPPO / ColorOS 的实况照片也遵循这个 Google Motion Photo 规范。
 *
 *   解析出来后，把这段 MP4 单独存成文件，就能用 MediaPlayer 正常播放。
 */
final class MotionPhoto {

    /** XMP 命名空间标记 */
    private static final String XMP_MOTION = "MotionPhoto";
    private static final String XMP_OFFSET = "MicroVideoOffset";
    private static final String XMP_CONTAINER_DIR = "Container:Directory";

    /** 只扫描前 256KB 找 XMP（元数据一定在前面） */
    private static final int SCAN_LIMIT = 256 * 1024;
    /** MP4 起始位置的合法性：不能太靠前（至少要有 JPEG 数据） */
    private static final int MIN_MP4_OFFSET = 1024;

    private MotionPhoto() {}

    /** 解析结果 */
    static final class Result {
        /** 抽取出的 MP4 文件（null 表示失败） */
        File video;
        /** 视频在源文件里的起始偏移 */
        long offset;
        /** 失败原因 */
        String error;

        boolean ok() { return video != null; }
    }

    /**
     * 判断一个文件是不是实况照片，如果是就抽出视频。
     *
     * @param src    源文件
     * @param cacheDir 抽取出的 MP4 存放目录
     * @return Result，video != null 表示成功
     */
    static Result extract(File src, File cacheDir) {
        Result r = new Result();
        if (src == null || !src.exists() || src.length() <= 0) {
            r.error = "文件不存在";
            return r;
        }

        // 先确认是 JPEG（实况照片一定是 JPEG 外壳）
        if (!isJpeg(src)) {
            r.error = "不是 JPEG，不是实况照片";
            return r;
        }

        long fileLen = src.length();
        long mp4Start = -1;

        // ---- 方式 1：XMP MicroVideoOffset（Google Motion Photo 规范）----
        String xmp = readXmpHead(src);
        if (xmp != null) {
            Long off = parseOffset(xmp);
            if (off != null && off > MIN_MP4_OFFSET && off < fileLen) {
                mp4Start = fileLen - off;
            }
        }

        // ---- 方式 2：尾部扫描找 ftyp（兜底）----
        if (mp4Start < 0) {
            mp4Start = scanForFtyp(src, fileLen);
        }

        if (mp4Start < 0 || mp4Start >= fileLen - 1024) {
            r.error = "没找到内嵌视频";
            return r;
        }

        r.offset = mp4Start;

        // ---- 抽出 MP4 ----
        File out = new File(cacheDir, "_motion_" + src.getName()
                + "_" + mp4Start + ".mp4");
        // 已经抽过且大小对得上，直接复用
        if (out.exists() && out.length() == fileLen - mp4Start) {
            r.video = out;
            return r;
        }

        RandomAccessFile in = null;
        FileOutputStream fos = null;
        try {
            in = new RandomAccessFile(src, "r");
            in.seek(mp4Start);
            fos = new FileOutputStream(out);
            byte[] buf = new byte[256 * 1024];
            int n;
            long copied = 0;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                copied += n;
            }
            fos.flush();
            try { fos.getFD().sync(); } catch (Throwable ignored) {}

            if (copied <= 1024) {
                r.error = "抽出的视频太小";
                out.delete();
                return r;
            }
            r.video = out;
            return r;

        } catch (Throwable t) {
            r.error = "抽取失败：" + t.getClass().getSimpleName();
            out.delete();
            return r;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (fos != null) fos.close(); } catch (Throwable ignored) {}
        }
    }

    /* ===================== 内部实现 ===================== */

    private static boolean isJpeg(File f) {
        RandomAccessFile r = null;
        try {
            r = new RandomAccessFile(f, "r");
            byte[] h = new byte[3];
            if (r.read(h) < 3) return false;
            return (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8
                    && (h[2] & 0xFF) == 0xFF;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) {}
        }
    }

    /** 读文件开头一段，转成字符串找 XMP */
    private static String readXmpHead(File f) {
        RandomAccessFile r = null;
        try {
            r = new RandomAccessFile(f, "r");
            int len = (int) Math.min(f.length(), SCAN_LIMIT);
            byte[] buf = new byte[len];
            int n = r.read(buf);
            if (n <= 0) return null;
            // XMP 是 ASCII，用 ISO-8859-1 保证字节不丢
            return new String(buf, 0, n, StandardCharsets.ISO_8859_1);
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) {}
        }
    }

    /** 从 XMP 文本里解析 MicroVideoOffset */
    private static Long parseOffset(String xmp) {
        // 没有 MotionPhoto 标记就不是实况照片
        if (!xmp.contains(XMP_MOTION) && !xmp.contains(XMP_CONTAINER_DIR)) {
            return null;
        }
        int idx = xmp.indexOf(XMP_OFFSET);
        if (idx < 0) return null;

        // 找属性值：MicroVideoOffset="12345" 或 >12345<
        int p = idx + XMP_OFFSET.length();
        int limit = Math.min(xmp.length(), p + 64);
        StringBuilder sb = new StringBuilder();
        boolean started = false;
        for (int i = p; i < limit; i++) {
            char ch = xmp.charAt(i);
            if (ch >= '0' && ch <= '9') {
                sb.append(ch);
                started = true;
            } else if (started) {
                break;
            }
        }
        if (sb.length() == 0) return null;
        try {
            return Long.parseLong(sb.toString());
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 兜底：从文件尾部往前扫，找 MP4 的 ftyp box。
     *
     * ftyp box 特征： [4字节长度][66 74 79 70 = "ftyp"][brand]
     * brand 常见：isom / mp41 / mp42 / heic / qt
     */
    private static long scanForFtyp(File f, long fileLen) {
        final int BACK = 4 * 1024 * 1024;   // 只在最后 4MB 里找
        long start = Math.max(MIN_MP4_OFFSET, fileLen - BACK);
        RandomAccessFile r = null;
        try {
            r = new RandomAccessFile(f, "r");
            r.seek(start);
            int len = (int) (fileLen - start);
            byte[] buf = new byte[len];
            int n = r.read(buf);
            if (n < 16) return -1;

            // 正向扫 "ftyp"，命中后回退 4 字节（box 长度）
            byte[] pat = {'f', 't', 'y', 'p'};
            for (int i = 4; i < n - 4; i++) {
                if (buf[i] == pat[0] && buf[i + 1] == pat[1]
                        && buf[i + 2] == pat[2] && buf[i + 3] == pat[3]) {
                    long boxStart = start + i - 4;
                    if (boxStart < MIN_MP4_OFFSET) continue;
                    // 校验 box 长度字段是否合理
                    int boxLen = ((buf[i - 4] & 0xFF) << 24)
                            | ((buf[i - 3] & 0xFF) << 16)
                            | ((buf[i - 2] & 0xFF) << 8)
                            | (buf[i - 1] & 0xFF);
                    if (boxLen >= 8 && boxLen <= 1024) {
                        return boxStart;
                    }
                }
            }
            return -1;

        } catch (Throwable t) {
            return -1;
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) {}
        }
    }
}