package com.baba.livewall;

import java.util.Arrays;

/**
 * PCM16 变速核心：相位声码器（Phase Vocoder），改速度、不改音调。
 *
 * ★ 为什么从 WSOLA 换成这个
 *   WSOLA 是"找相似波形片段拼接"。它拼得再准，本质仍是复制同一段波形，
 *   慢放时同一段被叠两三次，听感就是一层"重影/金属尾音"（用户反复反馈的杂音）。
 *   相位声码器不复制波形：它把每一帧分解成"频率 + 相位"，按时间轴重新推进相位，
 *   再合成回去。音调留在原处，内容是被拉长/压短的，不会出现同一段波形重复。
 *
 * ★ 相位锁定（Laroche-Dolson identity phase locking）
 *   纯相位声码器慢放会有"混响/失焦感"：每个频点的相位各自推进，帧与帧之间
 *   彼此的相对关系散了。这里以谱峰为中心，把峰附近频点的相位统一挂到峰上，
 *   保住帧内结构，慢放听起来才干净。
 *
 * ★ 结构
 *   输入 PCM → 加窗 → FFT → (幅度, 相位) → 相位推进 + 峰锁定 →
 *   重建谱 → IFFT → 加窗 → 重叠相加 → 输出
 *   分析步进 Ha = Hs × speed：speed 小就慢慢往前挪（拉长），大就跨过去（压短）。
 *
 * ★ 开销
 *   N=1024、Hs=256（5.8ms 一帧）。立体声每帧两次正变换 + 两次逆变换，
 *   44.1kHz 下约 170 帧/秒。比 WSOLA 重，但换音质是值得的（用户明确接受）。
 *
 * ★ 只在 speed != 1 时启用；1× 由 WavLoopPlayer 直通，零额外运算。
 * ★ 全程单线程：feed()/pull() 只在喂数据那根线程里调用。
 */
final class PcmSpeed {

    /** pull() 返回值：输入不够，调用方需要继续喂数据 */
    static final int NEED_INPUT = -1;

    private final int channels;
    /** FFT 长度 / 合成步进 / 半谱：1024 点 ≈ 23ms@44.1k、21ms@48k，两种采样率都合适 */
    private final int n;
    private final int hs;
    private final int half;

    private volatile float speed = 1f;

    // ---- 输入 ----
    private short[] in = new short[1 << 16];
    private int inLen = 0;
    private double readPos = 0;

    // ---- 窗与归一化 ----
    private final double[] win;
    /** 四重叠加的 Hann 平方和，IFFT 之后除以它才是原幅度 */
    private final double olaNorm;

    // ---- 每通道状态 ----
    /** 上一帧分析相位（原始，用于差分） */
    private final double[][] lastPhase;
    /** 累加的合成相位 */
    private final double[][] sumPhase;
    /** 重叠相加缓冲，长度 2N，[accHead, accHead+N) 是本帧要加的区间 */
    private final double[][] acc;
    private int accHead = 0;

    private boolean primed = false;

    // ---- 变换工作区（各通道顺序复用） ----
    private final double[] re;
    private final double[] im;
    private final double[] mag;
    private final double[] ph0;
    private final int[] rev;
    private final int[] peaks;

    /**
     * 三角函数查表：重建谱时每个频点都要 cos+sin，一秒钟几十万次，
     * Math.cos/sin 在手机上就是实打实的功耗。
     * 用 float 表 + 只存 cos（sin 用 cos(x-π/2) 借表），表从 256KB 压到 32KB，
     * 能整个装进 L2，省掉大量缓存 miss；float 的 1e-7 精度远低于听阈。
     */
    private static final int TAB = 8192;
    private static final float[] TAB_COS = new float[TAB];
    private static final float TAB_SCALE = (float) (TAB / (2 * Math.PI));

    static {
        for (int i = 0; i < TAB; i++) {
            TAB_COS[i] = (float) Math.cos(2 * Math.PI * i / TAB);
        }
    }

    private static double cosT(double rad) {
        return TAB_COS[((int) (rad * TAB_SCALE)) & (TAB - 1)];
    }

    private static double sinT(double rad) {
        return cosT(rad - 1.5707963267948966);
    }

    /** sampleRate 目前不影响 N（1024 对 44.1k / 48k 都合适），保留参数是为了调用方语义清楚 */
    PcmSpeed(int channels, int sampleRate) {
        this.channels = Math.max(1, channels);
        // 512 点实测复音谐波占比掉到 79~81%（1024 点是 85~97%），音质优先，维持 1024
        this.n = 1024;
        this.hs = n / 2;
        this.half = n / 2;

        // 50% 重叠 + sqrt-Hann：分析窗×合成窗 = Hann，两重叠加 Σw = 1，
        // 重建是精确的；帧率比 75% 重叠少一半，常驻播放的功耗直接减半
        win = new double[n];
        for (int i = 0; i < n; i++) {
            win[i] = Math.sqrt(0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));
        }
        olaNorm = 1.0;

        lastPhase = new double[this.channels][half + 1];
        sumPhase = new double[this.channels][half + 1];
        // 3N：一帧累加最多写 accHead+N（accHead < N+Hs），搬移时还要临时越过 2N
        acc = new double[this.channels][n * 3];

        re = new double[n];
        im = new double[n];
        mag = new double[half + 1];
        ph0 = new double[half + 1];
        peaks = new int[half / 2];
        rev = new int[n];
        int bits = Integer.numberOfTrailingZeros(n);
        for (int i = 0; i < n; i++) {
            rev[i] = Integer.reverse(i) >>> (32 - bits);
        }
    }

    /** 帧长固定，换速度只影响分析步进：不用重建结构，只要接干净 */
    void setSpeed(float s) {
        float v = s;
        if (v < 0.2f) v = 0.2f;
        if (v > 2.5f) v = 2.5f;
        if (Math.abs(v - speed) < 0.0001f) return;
        speed = v;
        flush();
    }

    float speed() {
        return speed;
    }

    /** 循环回绕 / 换速：相位连续性和输入一起清，避免把两段内容接在一起 */
    void flush() {
        inLen = 0;
        readPos = 0;
        primed = false;
        accHead = 0;
        for (int c = 0; c < channels; c++) {
            Arrays.fill(lastPhase[c], 0);
            Arrays.fill(sumPhase[c], 0);
            Arrays.fill(acc[c], 0);
        }
    }

    /** 追加一块 interleaved PCM16 字节 */
    void feed(byte[] b, int len) {
        int samples = len / 2;
        samples -= samples % channels;   // 只收整帧，否则立体声左右错位
        if (samples <= 0) return;
        ensureCapacity(samples);

        for (int i = 0; i < samples; i++) {
            int lo = b[2 * i] & 0xff;
            int hi = b[2 * i + 1];
            in[inLen++] = (short) ((hi << 8) | lo);
        }
        compactIfNeeded();
    }

    /**
     * 生成一块输出（hs 个样本 / 通道）。
     *
     * @return 写入 out 的字节数；NEED_INPUT 表示输入还不够；0 表示这一帧只用来对相位
     */
    int pull(byte[] out) {
        int availFrames = inLen / channels;
        int base = (int) Math.floor(readPos);
        if (base < 0) base = 0;
        if (availFrames < base + n) return NEED_INPUT;

        float sp = speed;
        double ha = hs * (double) sp;
        double binScale = 2 * Math.PI / n;

        for (int c = 0; c < channels; c++) {
            int p = base * channels + c;
            for (int i = 0; i < n; i++) {
                re[i] = in[p + i * channels] * win[i];
                im[i] = 0;
            }
            fft(re, im, false);

            double[] lp = lastPhase[c];
            double[] sp2 = sumPhase[c];

            // ---- 幅度、相位、瞬时频率 ----
            for (int k = 0; k <= half; k++) {
                double rr = re[k];
                double ii = im[k];
                mag[k] = Math.sqrt(rr * rr + ii * ii);
                double ph = Math.atan2(ii, rr);
                ph0[k] = ph;
                // 相位差里减去"这一帧本来就该走的 2πk·Ha/N"，剩下的才是真实频率偏移
                double d = ph - lp[k] - binScale * k * ha;
                d -= 2 * Math.PI * Math.round(d / (2 * Math.PI));
                double omega = binScale * k + d / ha;
                sp2[k] += omega * hs;
                // 查表索引用 int，长时间播放相位会累积到很大；超出就折回 ±2π
                if (sp2[k] > 1e4 || sp2[k] < -1e4) {
                    sp2[k] -= Math.round(sp2[k] / (2 * Math.PI)) * (2 * Math.PI);
                }
                lp[k] = ph;
            }

            if (primed) {
                // ---- 相位锁定：以谱峰为中心，峰附近频点跟着峰的相位 ----
                int pc = 0;
                for (int k = 2; k < half - 1 && pc < peaks.length; k++) {
                    if (mag[k] > mag[k - 1] && mag[k] >= mag[k + 1] && mag[k] > 1e-9) {
                        peaks[pc++] = k;
                    }
                }
                int pi = 0;
                for (int k = 1; k <= half && pc > 0; k++) {
                    while (pi + 1 < pc && k > (peaks[pi] + peaks[pi + 1]) / 2) pi++;
                    if (k < peaks[0]) continue;   // 峰以下的低频不动，避免低频被拉歪
                    int pk = peaks[pi];
                    double ph = sp2[pk] + (ph0[k] - ph0[pk]);
                    re[k] = mag[k] * cosT(ph);
                    im[k] = mag[k] * sinT(ph);
                }
                // 低频段与没被覆盖的端点用推进后的相位
                for (int k = 0; k <= half; k++) {
                    if (pc > 0 && k >= peaks[0]) continue;
                    re[k] = mag[k] * cosT(sp2[k]);
                    im[k] = mag[k] * sinT(sp2[k]);
                }
            } else {
                for (int k = 0; k <= half; k++) {
                    re[k] = mag[k] * cosT(sp2[k]);
                    im[k] = mag[k] * sinT(sp2[k]);
                }
            }

            // ---- 共轭对称，逆变换回时域 ----
            im[0] = 0;
            im[half] = 0;
            for (int k = 1; k < half; k++) {
                re[n - k] = re[k];
                im[n - k] = -im[k];
            }
            fft(re, im, true);

            // ---- 加窗后重叠相加 ----
            double[] a = acc[c];
            for (int i = 0; i < n; i++) {
                a[accHead + i] += re[i] * win[i];
            }
        }

        int wrote;
        if (!primed) {
            // 第一帧只用来记相位，不输出（5.8ms），免得开头一段相位乱跳
            primed = true;
            wrote = 0;
        } else {
            wrote = channels * hs * 2;
            for (int c = 0; c < channels; c++) {
                double[] a = acc[c];
                for (int i = 0; i < hs; i++) {
                    double v = a[accHead + i] / olaNorm;
                    int x = (int) Math.round(v);
                    if (x > 32767) x = 32767;
                    else if (x < -32768) x = -32768;
                    int o = 2 * (i * channels + c);
                    out[o] = (byte) (x & 0xff);
                    out[o + 1] = (byte) ((x >> 8) & 0xff);
                }
            }
        }

        accHead += hs;
        if (accHead >= n) {
            // 左移一个整帧，尾部清零；每 4 帧才搬一次，不是每帧都 memmove
            for (int c = 0; c < channels; c++) {
                double[] a = acc[c];
                System.arraycopy(a, n, a, 0, accHead);
                Arrays.fill(a, accHead, accHead + n, 0);
            }
            accHead -= n;
        }

        readPos += ha;
        compactIfNeeded();
        return wrote;
    }

    /* ===================== FFT（radix-2，原地） ===================== */

    private void fft(double[] r, double[] i, boolean inverse) {
        for (int k = 0; k < n; k++) {
            int j = rev[k];
            if (j > k) {
                double t = r[k]; r[k] = r[j]; r[j] = t;
                t = i[k]; i[k] = i[j]; i[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = (inverse ? 2 : -2) * Math.PI / len;
            double wR = Math.cos(ang);
            double wI = Math.sin(ang);
            int halfLen = len >> 1;
            for (int start = 0; start < n; start += len) {
                double cR = 1, cI = 0;
                for (int k = 0; k < halfLen; k++) {
                    int a = start + k;
                    int b = a + halfLen;
                    double tR = r[b] * cR - i[b] * cI;
                    double tI = r[b] * cI + i[b] * cR;
                    r[b] = r[a] - tR;
                    i[b] = i[a] - tI;
                    r[a] += tR;
                    i[a] += tI;
                    double nR = cR * wR - cI * wI;
                    cI = cR * wI + cI * wR;
                    cR = nR;
                }
            }
        }
        if (inverse) {
            for (int k = 0; k < n; k++) {
                r[k] /= n;
                i[k] /= n;
            }
        }
    }

    /* ===================== 输入缓冲 ===================== */

    private void compactIfNeeded() {
        int keepFrom = (int) Math.floor(readPos) - n - hs;
        if (keepFrom < n * 8) return;
        compact(keepFrom);
    }

    private void ensureCapacity(int need) {
        if (inLen + need <= in.length) return;
        compactIfNeeded();
        if (inLen + need <= in.length) return;

        int limit = 1 << 20;
        int cap = in.length;
        while (cap < inLen + need && cap < limit) cap <<= 1;
        if (cap < inLen + need) {
            int dropFrames = (inLen + need - limit + channels - 1) / channels;
            if (dropFrames * channels > inLen) dropFrames = inLen / channels;
            compact(dropFrames);
            cap = Math.max(1 << 16, Math.min(limit, inLen + need));
        }
        in = Arrays.copyOf(in, cap);
    }

    /** 丢掉 [0, cutFrames) 的每通道样本；索引与 readPos 同步前移 */
    private void compact(int cutFrames) {
        if (cutFrames <= 0) return;
        int cut = cutFrames * channels;
        if (cut > inLen) cut = (inLen / channels) * channels;
        if (cut <= 0) return;
        System.arraycopy(in, cut, in, 0, inLen - cut);
        inLen -= cut;
        readPos -= (cut / channels);
        // 极端情况（缓冲到上限被强制腾位置）可能一次丢超过播放头，别让索引跑成负数
        if (readPos < 0) readPos = 0;
    }
}
