package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Canvas;

import com.jingxin.jingxinmusic.util.PerfProfile;

import java.util.Random;

/**
 * 月夜动态背景（严格移植 Cloudy moon 场景 → Canvas 绘制）
 *
 * 原版位置：internal/app/backdrop_moon.go 的 moonSource、backdropScenes 的 moon 条目
 * （horizon=0.32、moon=(0.6, 0.215, 0.028)、drops 节拍水滴）与 sceneTints；
 * 星点层复用 StarField（密度 1.0、地平线 0.27、月亮光晕遮蔽、无流星）。
 * 节奏与包络走基类 BackdropViewBase（同原版 backdropCache.step）。
 *
 * 画面三段：
 * - 天空（上 32%）：夜空低处偏月光色；月亮带三层外晕与月面“海”暗斑，被薄云条纹
 *   （veil fbm）遮掩；两道山影（远山半没雾里、近山剪影，轮廓为显式正弦——跨机器
 *   稳定）；山脚水面平雾。
 * - 水面（下 68%）：斜视透视（plane 投影，越近的波越大）；梯度噪声波纹三尺寸，
 *   两列车波交叉反向 + 阵风调制；按“画布像素高”自动 LOD（小画布/低端档自动砍
 *   细波）；倒影 = 抬头看天——月亮倒影在近处散成一条闪路。
 * - 节拍水滴（原版 beatState）：低音跳变超近期均值 + 2.4 倍残差即落一滴，8 滴循环，
 *   扩散圆环（cos×高斯包络）+ 溅起亮斑 + 环高光朝月一侧；久无节拍 2.4 秒自落一小滴。
 *
 * 性能结构（对齐极光的列缓存 / 湖面缓存路线）：
 * - 山影轮廓、月下亮带 under、path、雾的 x 分量等只跟列有关 → 逐列每帧一次；
 * - 水面倒影不重算天空：扩展天空缓存（up 0→~1.13，分段行距 0.012/0.03，双线性采样）
 *   ——极光湖面缓存同法，但月夜倒影要“抬头看”到画面外的天，故扩展；
 * - 波纹 turn 的 cos/sin、水滴圆环 cos、各处指数全部预生成 LUT；
 * - 波纹三级尺寸门控按画布像素高：低端小画布自动只留最粗一级，零成本降级；
 * - 天空可见区仍逐像素直算（山脊锐边 0.009 屏高不能过缓存）。
 *
 * 调色板：夜间原版（deep v=0.11、A v=0.8、B 色相+18°、C 近白）；白天亮色晨湖版
 * （水面浅蓝、月转淡白晨月）；灰封面兜底原版默认月光蓝 RGB(64,112,230)。
 */
public class MoonBackdropView extends BackdropViewBase {

    private static final float HORIZON = 0.32f;
    private static final float MOON_AT = 0.6f, MOON_UP = 0.105f, MOON_R = 0.028f;
    /** 水滴寿命（秒）与个数（原版 life/sceneDrops） */
    private static final float DROP_LIFE = 4.5f;
    private static final int DROPS = 8;
    /** 节拍检测参数（原版 beatGap/beatLull/beatMemory） */
    private static final float BEAT_GAP = 0.28f, BEAT_LULL = 2.4f, BEAT_MEM = 1.2f;
    /** 胶片颗粒强度（原版 grain：(hash-0.5)·0.008，约 ±2 个色阶） */
    private static final float GRAIN = 0.008f;

    /** 星层：密度 1.0、无流星、地平线 0.27（略高于水线 0.32，雾带内无星） */
    private final StarField stars = new StarField(1f, 0.15f, false);
    private static final float STAR_HORIZON = 0.27f;

    /** fbm 层数（低端机 4 层，同烟雾/极光/星空） */
    private final int octaves = PerfProfile.fbmOctaves();

    private int deepColor, colorA, colorB, colorC;

    /** 派生色（render 开头算一次，skyBase/水体共用）：mBC=mix(B,C,0.5)、face=mix(B,C,0.75)、mAB6=mix(A,B,0.6)、mAB5=mix(A,B,0.5)、mAC55=mix(A,C,0.55) */
    private float dR, dG, dB, aR, aG, aB, bR, bG, bB, cR, cG, cB;
    private float mBCr, mBCg, mBCb, faceR, faceG, faceB;
    private float mAB6r, mAB6g, mAB6b, mAB5r, mAB5g, mAB5b, mACr, mACg, mACb;

    // ===== 节拍水滴（原版 beatState/sceneDrop）=====

    private final Random rand = new Random();
    private float bWas, bWas2, bMean, bDev, bLast = -999f, lastT;
    private final float[] dropX = new float[DROPS], dropY = new float[DROPS],
            dropAt = new float[DROPS], dropHard = new float[DROPS];
    private int dropNext;
    /** 每帧快照：r/amp/落点平面投影/hard 系数（≤0 表示不活跃） */
    private final float[] drR = new float[DROPS], drAmp = new float[DROPS],
            drPX = new float[DROPS], drPZ = new float[DROPS], drHardK = new float[DROPS];
    private boolean dropsActive;

    // ===== 逐列缓存（每帧一次）=====

    private float[] colFar, colNigh, colMistN, colUnder, colPath, colLitDirX, colLitLen;
    private int colW;
    private float colAspect;

    // ===== 扩展天空缓存（水面倒影双线性采样；up 0→~1.13）=====

    /** 近段跨度（雾/山脊细节区）：0.24；行距高端 0.008、低端 0.012，远段 0.03 */
    private static final float NEAR_SPAN = 0.24f, FAR_STEP = 0.03f;
    private static final int ROWS_B = 30;
    private final float nearStep;
    private final int rowsA, rows;
    private float[] skyBuf;
    private int skyW;

    /** 四角暗角 LUT */
    private float[] glowLut;
    private int glowW, glowH;
    private boolean glowNight;

    // ===== 静态 LUT =====

    /** 波纹梯度噪声 turn 的 cos/sin：hash 格点角 ×2π（256×256 回绕；时间坐标线性增长，
     *  模式约 14 分钟重复一次，不可感知） */
    private static final float[] TURN_COS = new float[256 * 256];
    private static final float[] TURN_SIN = new float[256 * 256];
    /** 水滴圆环 cos(u·150)：包络内 u∈[-0.218,0.146] → arg∈(-34,34) rad */
    private static final int RING_N = 16384;
    private static final float RING_SPAN = 68f;
    private static final float[] RING_COS = new float[RING_N];
    /** 各处指数查表（负指数截尾到可忽略） */
    private static final float[] EXP7 = new float[1024];    // exp(-d·7.5)，d≤0.9
    private static final float[] EXP24 = new float[1024];   // exp(-d·24)，d≤0.44
    private static final float[] EXP330 = new float[1024];  // exp(-q·330)，q=d²≤0.28
    private static final float[] EXPMIST = new float[512];  // exp(-|up|·27)，|up|≤0.35
    private static final float[] EXP9 = new float[1024];    // exp(-below·9)，below≤0.68

    static {
        for (int y = 0; y < 256; y++) {
            for (int x = 0; x < 256; x++) {
                float a = hash(x, y) * 6.2831853f;
                TURN_COS[(y << 8) | x] = (float) Math.cos(a);
                TURN_SIN[(y << 8) | x] = (float) Math.sin(a);
            }
        }
        for (int i = 0; i < RING_N; i++) {
            RING_COS[i] = (float) Math.cos((i / (float) RING_N - 0.5f) * RING_SPAN);
        }
        for (int i = 0; i < 1024; i++) {
            EXP7[i] = (float) Math.exp(-7.5f * i / 1143f);
            EXP24[i] = (float) Math.exp(-24f * i / 2322f);
            EXP330[i] = (float) Math.exp(-330f * i / 3640f);
            EXP9[i] = (float) Math.exp(-9f * i / 1506f);
        }
        for (int i = 0; i < 512; i++) {
            EXPMIST[i] = (float) Math.exp(-27f * i / 1462f);
        }
    }

    public MoonBackdropView(Context context, SpectrumView spectrum) {
        super(context, spectrum);
        // 近段行距：高端 0.008（山脊/云倒影更锐），低端车机保持 0.012 控成本
        nearStep = PerfProfile.lowEnd() ? 0.012f : 0.008f;
        rowsA = Math.round(NEAR_SPAN / nearStep);
        rows = rowsA + ROWS_B;
        recomputeColors();
    }

    @Override
    protected int div() {
        return PerfProfile.moonDiv();
    }

    // ===== 取色（原版 moon 场景 colors；灰封面兜底月光蓝）=====

    /** 深处色/页面底色：夜间同原版 v=0.11；白天浅晨湖 */
    public static int deepOf(int dominant, boolean night) {
        float[] hs = palette(dominant);
        return night
                ? hsvColor(hs[0], hs[1] * 0.9f, 0.11f)
                : hsvColor(hs[0], hs[1] * 0.35f, 0.90f);
    }

    /** 有效色相/饱和：正常封面走原版抬升（×1.3 钳 0.6~0.85），灰封面兜底月光蓝 */
    private static float[] palette(int dominant) {
        if (dominant == 0 || dominant == -1) return new float[]{222.7f, 0.72f};
        float[] hs = hueSat(dominant);
        if (hs[1] <= 0.12f) return new float[]{222.7f, 0.72f};
        return new float[]{hs[0], Math.min(Math.max(hs[1] * 1.3f, 0.6f), 0.85f)};
    }

    @Override
    protected boolean recomputeColors() {
        float[] hs = palette(dominant);
        float h = hs[0], s = hs[1];
        int nd = deepOf(dominant, night);
        int na, nb, nc;
        if (night) {
            // 原版：A= hsv(h, s, 0.8) 月光，B= hsv(h+18, s*0.6, 0.9)，C= hsv(h, s*0.2, 1) 高光
            na = hsvColor(h, s, 0.8f);
            nb = hsvColor(h + 18f, s * 0.6f, 0.9f);
            nc = hsvColor(h, s * 0.2f, 1f);
        } else {
            // 白天晨湖：淡白晨月、浅蓝水面
            na = hsvColor(h, s * 0.45f, 0.83f);
            nb = hsvColor(h + 18f, s * 0.25f, 0.95f);
            nc = hsvColor(h, s * 0.1f, 1f);
        }
        if (nd == deepColor && na == colorA && nb == colorB && nc == colorC) return false;
        deepColor = nd;
        colorA = na;
        colorB = nb;
        colorC = nc;
        return true;
    }

    /** 每帧开头填充派生色（归一化 0~1） */
    private void deriveColors() {
        dR = (deepColor >> 16 & 0xFF) * INV255;
        dG = (deepColor >> 8 & 0xFF) * INV255;
        dB = (deepColor & 0xFF) * INV255;
        aR = (colorA >> 16 & 0xFF) * INV255;
        aG = (colorA >> 8 & 0xFF) * INV255;
        aB = (colorA & 0xFF) * INV255;
        bR = (colorB >> 16 & 0xFF) * INV255;
        bG = (colorB >> 8 & 0xFF) * INV255;
        bB = (colorB & 0xFF) * INV255;
        cR = (colorC >> 16 & 0xFF) * INV255;
        cG = (colorC >> 8 & 0xFF) * INV255;
        cB = (colorC & 0xFF) * INV255;
        mBCr = bR + (cR - bR) * 0.5f;
        mBCg = bG + (cG - bG) * 0.5f;
        mBCb = bB + (cB - bB) * 0.5f;
        faceR = bR + (cR - bR) * 0.75f;
        faceG = bG + (cG - bG) * 0.75f;
        faceB = bB + (cB - bB) * 0.75f;
        mAB6r = aR + (bR - aR) * 0.6f;
        mAB6g = aG + (bG - aG) * 0.6f;
        mAB6b = aB + (bB - aB) * 0.6f;
        mAB5r = aR + (bR - aR) * 0.5f;
        mAB5g = aG + (bG - aG) * 0.5f;
        mAB5b = aB + (bB - aB) * 0.5f;
        mACr = aR + (cR - aR) * 0.55f;
        mACg = aG + (cG - aG) * 0.55f;
        mACb = aB + (cB - aB) * 0.55f;
    }

    // ===== 节拍水滴（原版 beatState.step / fall）=====

    private void beatStep(float t) {
        float dt = lastT == 0f ? 1f / 30f : t - lastT;
        lastT = t;
        if (dt < 0f || dt > 0.2f) dt = 1f / 30f;
        // 原始低音（引擎前段 bin 均值，无柱高映射/平滑），对齐原版 lv[:6] 直通
        float low = playing && spectrum != null ? spectrum.getRawLowLevel() : 0f;
        if (low > 1f) low = 1f;
        float leap = Math.max(low - Math.min(bWas, bWas2), 0f);
        bWas2 = bWas;
        bWas = low;
        float need = bMean + 2.4f * bDev + 0.02f;
        float k = Math.min(1f, dt / BEAT_MEM);
        bMean += (leap - bMean) * k;
        bDev += (Math.abs(leap - bMean) - bDev) * k;
        if (!playing) return;
        float since = t - bLast;
        if (since >= BEAT_GAP && leap > need) {
            fall(t, Math.min(1f, 0.45f + 5f * (leap - need)));
        } else if (since >= BEAT_LULL) {
            fall(t, 0.4f);
        }
    }

    private void fall(float t, float hard) {
        bLast = t;
        dropX[dropNext] = 0.06f + 0.88f * rand.nextFloat();
        dropY[dropNext] = rand.nextFloat();
        dropAt[dropNext] = t;
        dropHard[dropNext] = hard;
        dropNext = (dropNext + 1) % DROPS;
    }

    /** 每帧快照水滴（r/amp/平面投影/hard 系数），避免水区逐像素重复计算 */
    private void snapshotDrops(float t, float aspect) {
        dropsActive = false;
        for (int i = 0; i < DROPS; i++) {
            final float hard = dropHard[i];
            final float age = t - dropAt[i];
            if (hard <= 0f || age <= 0f || age >= DROP_LIFE) {
                drAmp[i] = 0f;
                drHardK[i] = 0f;
                continue;
            }
            final float r = 0.012f + 0.058f * age;
            final float left = 1f - age / DROP_LIFE;
            drR[i] = r;
            drAmp[i] = hard * smoothstep(0f, 0.15f, age)
                    * (float) Math.pow(left, 1.3f) / (1f + 3f * r);
            final float pz = 1f / (0.5f + 0.46f * dropY[i] - HORIZON + 0.2f);
            drPX[i] = (dropX[i] - 0.5f) * aspect * pz * 0.45f;
            drPZ[i] = pz;
            drHardK[i] = hard * (1f - smoothstep(0f, 0.32f, age));
            dropsActive = true;
        }
    }

    // ===== 逐列缓存（原版 sky() 中只跟 x 有关的量）=====

    private void buildColumns(int w, float aspect, float t) {
        if (colW != w || colAspect != aspect) {
            colW = w;
            colAspect = aspect;
            colFar = new float[w];
            colNigh = new float[w];
            colMistN = new float[w];
            colUnder = new float[w];
            colPath = new float[w];
            colLitDirX = new float[w];
            colLitLen = new float[w];
        }
        final float mx = MOON_AT * aspect;
        final float invW = 1f / w;
        for (int i = 0; i < w; i++) {
            final float x = (i + 0.5f) * invW * aspect;
            final float dxm = x - mx;
            final float dxm2 = dxm * dxm;
            colUnder[i] = 1f / (1f + dxm2 * 5f);
            // 远山轮廓（显式正弦，跨机器稳定）；月下的豁口更亮
            final float farUp = 0.02f + 0.1f * (0.5f * peak(x * 1.3f + 0.4f)
                    + 0.32f * peak(x * 2.9f + 2.0f)
                    + 0.18f * (0.5f + 0.5f * (float) Math.sin(x * 7.1f + 1.0f)));
            colFar[i] = farUp * (1f - 0.5f * (float) Math.exp(-dxm2 * 7f));
            colNigh[i] = 0.006f + 0.055f * (0.6f * peak(x * 2.3f + 5.0f)
                    + 0.4f * (0.5f + 0.5f * (float) Math.sin(x * 5.9f + 1.3f)))
                    * (0.3f + 0.7f * (0.5f + 0.5f * (float) Math.sin(x * 1.1f + 3.6f)));
            colMistN[i] = noise(x * 2.2f + t * 0.02f, 1.7f);
            colPath[i] = 1f / (1f + dxm2 * 7f);
            colLitDirX[i] = (mx - x) * 0.7f;
            colLitLen[i] = (float) Math.sqrt(colLitDirX[i] * colLitDirX[i] + 1f);
        }
    }

    /** 原版 peak：一行山峰轮廓，鞍部 0 到峰 1 */
    private static float peak(float x) {
        return 1f - Math.abs((float) Math.sin(x));
    }

    // ===== 天空基色（原版 sky() 的 base 部分）=====

    /** rgb[0..2] 为颜色，rgb[3] 回传 veil（月盘遮蔽系数用）
     *  baseK 为行常量 0.42+exp(-max(up,0)·3.4)（调用方按行算好传入） */
    private void skyBase(float[] rgb, float x, float up, float baseK, float t,
                         float bassK, float mx, int i) {
        float r = dR * baseK, g = dG * baseK, b = dB * baseK;
        final float dxm = x - mx;
        final float dy = up - MOON_UP;
        final float d = (float) Math.sqrt(dxm * dxm + dy * dy);
        // 薄云条纹（veil）
        final float veil = smoothstep(0.4f, 0.82f, fbm(x * 1.9f + t * 0.012f + 3.1f, up * 9f + 0.7f));
        // 月光在空气中：远、近、贴脸、云中
        final float d2 = d * d;
        final float wide = 1f / (1f + d2 * 10f);
        final int idx7 = (int) (d * 1143f);
        final float near = idx7 >= 1024 ? 0f : EXP7[idx7];
        final float kW = wide * (0.24f + 0.1f * bassK);
        r += aR * kW;
        g += aG * kW;
        b += aB * kW;
        final float kN = near * (0.26f + 0.12f * bassK);
        r += mAB6r * kN;
        g += mAB6g * kN;
        b += mAB6b * kN;
        final int idx24 = (int) (d * 2322f);
        if (idx24 < 1024) {
            final float kF = 0.2f * EXP24[idx24];
            r += mBCr * kF;
            g += mBCg * kF;
            b += mBCb * kF;
        }
        final float kV = veil * (0.025f + 0.2f * near + 0.09f * wide);
        r += mAB5r * kV;
        g += mAB5g * kV;
        b += mAB5b * kV;
        // 远山：半没雾中
        final float kh = smoothstep(0f, 0.009f, colFar[i] - up) * 0.85f;
        if (kh > 0f) {
            final float kA = 0.02f + 0.07f * colUnder[i];
            final float tr = dR * 0.52f + aR * kA;
            final float tg = dG * 0.52f + aG * kA;
            final float tb = dB * 0.52f + aB * kA;
            r += (tr - r) * kh;
            g += (tg - g) * kh;
            b += (tb - b) * kh;
        }
        // 近山：纯剪影
        final float kn = smoothstep(0f, 0.007f, colNigh[i] - up) * 0.94f;
        if (kn > 0f) {
            final float kA = 0.02f * colUnder[i];
            final float tr = dR * 0.3f + aR * kA;
            final float tg = dG * 0.3f + aG * kA;
            final float tb = dB * 0.3f + aB * kA;
            r += (tr - r) * kn;
            g += (tg - g) * kn;
            b += (tb - b) * kn;
        }
        // 山脚平雾
        final float au = up < 0f ? -up : up;
        if (au < 0.35f) {
            final int mi = (int) (au * 1462f);
            if (mi < 512) {
                final float km = 0.78f * EXPMIST[mi] * (0.55f + 0.45f * colMistN[i]);
                if (km > 0.0005f) {
                    final float kB = 0.13f + 0.27f * colUnder[i];
                    final float tr = dR * 0.75f + aR * 0.05f + bR * kB;
                    final float tg = dG * 0.75f + aG * 0.05f + bG * kB;
                    final float tb = dB * 0.75f + aB * 0.05f + bB * kB;
                    r += (tr - r) * km;
                    g += (tg - g) * km;
                    b += (tb - b) * km;
                }
            }
        }
        rgb[0] = r;
        rgb[1] = g;
        rgb[2] = b;
        rgb[3] = veil;
    }

    // ===== 扩展天空缓存 =====

    private void buildSkyCache(int w, float aspect, float t, float bassK, float mx) {
        if (skyW != w || skyBuf == null) {
            skyW = w;
            skyBuf = new float[w * rows * 3];
        }
        final float[] rgb = new float[4];
        final float invW = 1f / w;
        for (int j = 0; j < rows; j++) {
            final float up = j < rowsA
                    ? (j + 0.5f) * nearStep
                    : NEAR_SPAN + (j - rowsA + 0.5f) * FAR_STEP;
            final float baseK = 0.42f + (float) Math.exp(-up * 3.4f);
            final int base = j * w * 3;
            for (int i = 0; i < w; i++) {
                final float x = (i + 0.5f) * invW * aspect;
                skyBase(rgb, x, up, baseK, t, bassK, mx, i);
                final int o = base + i * 3;
                skyBuf[o] = rgb[0];
                skyBuf[o + 1] = rgb[1];
                skyBuf[o + 2] = rgb[2];
            }
        }
    }

    /** up → 缓存行坐标（双线性用） */
    private float upToRow(float up) {
        float rf = up < NEAR_SPAN
                ? up / nearStep - 0.5f
                : rowsA + (up - NEAR_SPAN) / FAR_STEP - 0.5f;
        if (rf < 0f) rf = 0f;
        else if (rf > rows - 1) rf = rows - 1;
        return rf;
    }

    // ===== 波纹（原版 wave/swell；turn 走 LUT）=====

    /** 梯度噪声波纹（原版 wave：斜率场，四角同旋向） */
    private static float wave(float px, float py) {
        int xi = (int) px;
        if (px < 0f && px != xi) xi--;
        int yi = (int) py;
        if (py < 0f && py != yi) yi--;
        final float fx = px - xi, fy = py - yi;
        final float ux = fx * fx * fx * (fx * (fx * 6f - 15f) + 10f);
        final float uy = fy * fy * fy * (fy * (fy * 6f - 15f) + 10f);
        final float a = TURN_COS[((yi & 255) << 8) | (xi & 255)] * fx
                + TURN_SIN[((yi & 255) << 8) | (xi & 255)] * fy;
        final float b = TURN_COS[((yi & 255) << 8) | ((xi + 1) & 255)] * (fx - 1f)
                + TURN_SIN[((yi & 255) << 8) | ((xi + 1) & 255)] * fy;
        final float c = TURN_COS[((yi + 1 & 255) << 8) | (xi & 255)] * fx
                + TURN_SIN[((yi + 1 & 255) << 8) | (xi & 255)] * (fy - 1f);
        final float d = TURN_COS[((yi + 1 & 255) << 8) | ((xi + 1) & 255)] * (fx - 1f)
                + TURN_SIN[((yi + 1 & 255) << 8) | ((xi + 1) & 255)] * (fy - 1f);
        final float ab = a + (b - a) * ux;
        final float cd = c + (d - c) * ux;
        return ab + (cd - ab) * uy;
    }

    // ===== 渲染 =====

    @Override
    protected void render(int[] out, int w, int h, float t, float bass) {
        final float aspect = (float) w / h;
        final float mx = MOON_AT * aspect;
        final float bassK = Math.min(bass, 1f);
        deriveColors();
        beatStep(t);
        buildColumns(w, aspect, t);
        snapshotDrops(t, aspect);
        ensureGlow(w, h);
        buildSkyCache(w, aspect, t, bassK, mx);

        // 天空可见区行数
        int skyRows = 0;
        while ((skyRows + 0.5f) / h < HORIZON) skyRows++;
        skyRows = Math.max(1, Math.min(skyRows, h - 1));

        final float invW = 1f / w, invH = 1f / h;
        final float[] rgb = new float[4];
        final float invR2 = 1f / (MOON_R * MOON_R);

        // ---- 天空：逐像素直算（山脊锐边不过缓存），含月盘与月面海斑 ----
        for (int y = 0; y < skyRows; y++) {
            final float up = HORIZON - (y + 0.5f) * invH;
            final float baseK = 0.42f + (float) Math.exp(-Math.max(up, 0f) * 3.4f);
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float sx = (x + 0.5f) * invW * aspect;
                skyBase(rgb, sx, up, baseK, t, bassK, mx, x);
                float r = rgb[0], g = rgb[1], b = rgb[2];
                final float dxm = sx - mx;
                final float dy = up - MOON_UP;
                final float d = (float) Math.sqrt(dxm * dxm + dy * dy);
                // 月盘（soft=0：可见面），边缘软、背离月心渐暗、月面海斑
                final float disc = 1f - smoothstep(MOON_R - 0.008f, MOON_R + 0.005f, d);
                if (disc > 0f) {
                    final float seas = noise(dxm * 42f + 4.3f, dy * 42f + 1.9f)
                            + 0.5f * noise(dxm * 95f + 1.1f, dy * 95f + 7.7f) - 0.75f;
                    final float kFace = 0.93f - 0.16f * d * d * invR2 + 0.13f * seas;
                    final float kAround = 1.12f + 0.13f * seas;
                    float tr = faceR * kFace, tg = faceG * kFace, tb = faceB * kFace;
                    final float er = r * kAround, eg = g * kAround, eb = b * kAround;
                    if (tr < er) tr = er;
                    if (tg < eg) tg = eg;
                    if (tb < eb) tb = eb;
                    if (tr > 1f) tr = 1f;
                    if (tg > 1f) tg = 1f;
                    if (tb > 1f) tb = 1f;
                    final float kd = disc * (0.97f - 0.3f * rgb[3]);
                    r += (tr - r) * kd;
                    g += (tg - g) * kd;
                    b += (tb - b) * kd;
                }
                final float glow = glowLut[base + x];
                // 胶片颗粒（原版 grain(pos)）：扰暗部渐变，防色带
                final float gr = (hash(x + 71, y + 33) - 0.5f) * GRAIN;
                out[base + x] = 0xFF000000
                        | (clampByte((r * glow + gr) * 255f) << 16)
                        | (clampByte((g * glow + gr) * 255f) << 8)
                        | clampByte((b * glow + gr) * 255f);
            }
        }

        // ---- 水面：倒影采样 + 波纹 + 节拍水滴 ----
        // 原版波纹三级门控按窗口物理像素高算（0.085·size.y/z²）——小画布像素大，
        // 直接传画布高会把各级波全关掉（只剩画面底部一点点波），水面死平、
        // 月亮倒影成整圆镜子；改传窗口等效像素高（画布高×div），各级波按原版位置激活，
        // 小画布放大后的下采样自然抹掉最细的细节（相当于免费降一档）
        final float pxH = h * div();
        // 波频缩放：波纹频率/漂移速度同除 div（波长×div）——原版按 ~1600px 窗口设计，
        // 小画布上最细级竖向波长仅 1~2 像素，会混叠成模糊灰雾；缩放后每级波至少
        // 3~4 画布像素可绘，屏幕上的波纹尺寸/活动区域（门控按窗口像素）/闪烁节奏仍与原版一致
        final float wf = 1f / div();
        final float gain = 0.78f + 0.34f * bassK;
        for (int y = skyRows; y < h; y++) {
            final float uvy = (y + 0.5f) * invH;
            final float below = uvy - HORIZON;
            final float depth = below / (1f - HORIZON);
            // 行常量：透视 z、三级波纹门控、水滴环门控
            final float z = 1f / (uvy - HORIZON + 0.2f);
            final float z2 = z * z;
            final float f1 = smoothstep(1.5f, 4.5f, 0.085f * pxH / z2);
            final float f2 = smoothstep(1.5f, 4.5f, 0.039f * pxH / z2);
            final float f3 = smoothstep(1.5f, 4.5f, 0.019f * pxH / z2);
            final float ringRowK = smoothstep(1.5f, 4.0f, 0.042f * pxH / z2);
            final boolean w1 = f1 > 0.004f, w2 = f2 > 0.004f, w3 = f3 > 0.004f;
            final boolean hasWave = w1 || w2 || w3;
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float sx = (x + 0.5f) * invW * aspect;
                // 平面投影与两向旋转（波列车）
                final float plX = (sx - 0.5f * aspect) * z * 0.45f;
                float tiltX = 0f, tiltY = 0f;
                if (hasWave) {
                    final float pax = 0.906f * plX + 0.423f * z;
                    final float pay = -0.423f * plX + 0.906f * z;
                    final float pbx = 0.94f * plX - 0.342f * z;
                    final float pby = 0.342f * plX + 0.94f * z;
                    // across：横浪（三级各一条；频率与漂移按 wf 缩放）
                    float across = 0f;
                    if (w1) across += 1.5f * f1 * wave(pbx * 7f * wf + 71f + t * 0.09f * wf, pby * 17f * wf + t * 0.2f * wf);
                    if (w2) across += 1.0f * f2 * wave(pax * 15f * wf + 53f - t * 0.12f * wf, pay * 40f * wf - t * 0.4f * wf);
                    if (w3) across += 0.6f * f3 * wave(pbx * 31f * wf + 23f + t * 0.2f * wf, pby * 83f * wf + t * 0.6f * wf);
                    // away：纵浪（三级各两条，两列车波交叉反向；频率与漂移按 wf 缩放）
                    float away = 0f;
                    if (w1) {
                        away += 1.3f * f1 * (wave(pax * 6.2f * wf + t * 0.1f * wf, pay * 20f * wf + t * 0.3f * wf)
                                + wave(pbx * 5.4f * wf + 40f - t * 0.08f * wf, pby * 23f * wf - t * 0.26f * wf));
                    }
                    if (w2) {
                        away += 0.8f * f2 * (wave(pbx * 14f * wf + t * 0.16f * wf, pby * 44f * wf + t * 0.5f * wf)
                                + wave(pax * 12f * wf + 17f - t * 0.13f * wf, pay * 51f * wf - t * 0.44f * wf));
                    }
                    if (w3) {
                        away += 0.5f * f3 * (wave(pax * 30f * wf + t * 0.2f * wf, pay * 90f * wf + t * 0.8f * wf)
                                + wave(pbx * 27f * wf + 9f - t * 0.2f * wf, pby * 101f * wf - t * 0.7f * wf));
                    }
                    final float gust = 0.55f + 0.9f * noise(plX * 2.6f + t * 0.05f, z * 1.1f + 3f);
                    tiltX = across * gust * gain;
                    tiltY = away * gust * gain;
                }
                // 水滴圆环与溅斑（ring 已含行门控；tilt 用 ring·2，环高光 lit 用 ring 本体）
                float ringX = 0f, ringY = 0f, splash = 0f;
                if (dropsActive) {
                    for (int di = 0; di < DROPS; di++) {
                        if (drAmp[di] <= 0f && drHardK[di] <= 0f) continue;
                        final float ox = plX - drPX[di];
                        final float oz = z - drPZ[di];
                        final float dd = (float) Math.sqrt(ox * ox + oz * oz);
                        if (dd < 1e-4f) continue;
                        final float u = dd - drR[di];
                        if (u > -0.218f && u < 0.146f && drAmp[di] > 0f && ringRowK > 0.004f) {
                            final float k = (u + 0.036f) / 0.052f;
                            int ci = (int) ((u * 150f + 34f) * (RING_N / RING_SPAN));
                            if (ci < 0) ci = 0;
                            else if (ci >= RING_N) ci = RING_N - 1;
                            final float rv = RING_COS[ci]
                                    * (float) Math.exp(-k * k) * drAmp[di] * ringRowK;
                            if (rv != 0f) {
                                ringX += ox / dd * rv;
                                ringY += oz / dd * rv;
                            }
                        }
                        if (drHardK[di] > 0f) {
                            final float sq = dd * dd * 7000f;
                            if (sq < 25f) {
                                splash += (float) Math.exp(-sq) * drHardK[di];
                            }
                        }
                    }
                }
                // 倒影：抬头看天（扩展缓存双线性采样）+ 倒影月亮（一团光，soft）
                final float upr = Math.max(below * (1f + tiltY + ringY * 2f), 0.002f);
                final float xsr = sx + (tiltX + ringX * 2f) * (0.012f + 0.24f * below);
                float cxf = xsr / aspect * w - 0.5f;
                if (cxf < 0f) cxf = 0f;
                else if (cxf > w - 1) cxf = w - 1;
                final float ryf = upToRow(upr);
                int x0 = (int) cxf;
                int y0 = (int) ryf;
                if (y0 > rows - 2) y0 = rows - 2;
                if (y0 < 0) y0 = 0;
                float fx = cxf - x0;
                if (fx < 0f) fx = 0f;
                float fy = ryf - y0;
                if (fy < 0f) fy = 0f;
                final int x1 = x0 + 1 < w ? x0 + 1 : x0;
                final int i00 = (y0 * w + x0) * 3, i10 = (y0 * w + x1) * 3;
                final int i01 = i00 + w * 3, i11 = i10 + w * 3;
                final float w00 = (1f - fx) * (1f - fy), w10 = fx * (1f - fy);
                final float w01 = (1f - fx) * fy, w11 = fx * fy;
                float r = skyBuf[i00] * w00 + skyBuf[i10] * w10 + skyBuf[i01] * w01 + skyBuf[i11] * w11;
                float g = skyBuf[i00 + 1] * w00 + skyBuf[i10 + 1] * w10 + skyBuf[i01 + 1] * w01 + skyBuf[i11 + 1] * w11;
                float b = skyBuf[i00 + 2] * w00 + skyBuf[i10 + 2] * w10 + skyBuf[i01 + 2] * w01 + skyBuf[i11 + 2] * w11;
                // 倒影的月亮：soft=1 只剩光晕
                final float ddx = xsr - mx;
                final float ddy = upr - MOON_UP;
                final int mi330 = (int) ((ddx * ddx + ddy * ddy) * 3640f);
                if (mi330 < 1024) {
                    final float kg = 0.8f * EXP330[mi330];
                    r += faceR * kg;
                    g += faceG * kg;
                    b += faceB * kg;
                }
                // 越近越暗看进水里，粼光保持
                final float mc = Math.max(r, Math.max(g, b));
                final float hot = smoothstep(0.38f, 0.72f, mc);
                final float dim = (0.88f - 0.46f * depth) + (0.96f - 0.88f + 0.46f * depth) * hot;
                r *= dim;
                g *= dim;
                b *= dim;
                r += dR * 0.04f;
                g += dG * 0.04f;
                b += dB * 0.04f;
                // 远水的雾（fbm 缓慢漂移）
                final int ei9 = (int) (below * 1506f);
                if (ei9 < 1024 && EXP9[ei9] > 0.003f) {
                    final float mist = 0.07f * EXP9[ei9] * (0.4f + 0.9f
                            * fbm(sx * 1.6f + t * 0.016f + 1.3f, below * 14f + 6.1f));
                    r += mAB6r * mist;
                    g += mAB6g * mist;
                    b += mAB6b * mist;
                }
                // 水滴环高光：朝月一侧亮、背侧暗（lit 用 ring 本体，非 ring·2）
                if (ringX != 0f || ringY != 0f) {
                    final float lit = (ringX * colLitDirX[x] + ringY) / colLitLen[x];
                    if (lit > 0f) {
                        final float kl = lit * (0.5f + 0.9f * colPath[x]);
                        r += mACr * kl;
                        g += mACg * kl;
                        b += mACb * kl;
                    } else if (lit < 0f) {
                        final float km = 1f + 0.45f * lit; // lit 为负：1-0.45·|lit|
                        r *= km;
                        g *= km;
                        b *= km;
                    }
                }
                if (splash > 0f) {
                    if (splash > 1f) splash = 1f;
                    r += cR * 0.45f * splash;
                    g += cG * 0.45f * splash;
                    b += cB * 0.45f * splash;
                }
                final float glow = glowLut[base + x];
                // 胶片颗粒（原版 grain(pos)）：扰暗部渐变，防色带
                final float gr = (hash(x + 71, y + 33) - 0.5f) * GRAIN;
                out[base + x] = 0xFF000000
                        | (clampByte((r * glow + gr) * 255f) << 16)
                        | (clampByte((g * glow + gr) * 255f) << 8)
                        | clampByte((b * glow + gr) * 255f);
            }
        }
    }

    /** 四角暗角 LUT（原式 length((uv-(0.56,0.36))·(1,1.15))，1.05-0.4·smoothstep(0.3,1.0,g)） */
    private void ensureGlow(int w, int h) {
        if (glowLut != null && glowW == w && glowH == h && glowNight == night) return;
        if (glowLut == null || glowLut.length != w * h) glowLut = new float[w * h];
        glowW = w;
        glowH = h;
        glowNight = night;
        final float glowBase = night ? 1.05f : 1.03f;
        final float glowAmt = night ? 0.4f : 0.16f;
        for (int y = 0; y < h; y++) {
            final float gy = ((y + 0.5f) / h - 0.36f) * 1.15f;
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float gx = (x + 0.5f) / w - 0.56f;
                final float gl = (float) Math.sqrt(gx * gx + gy * gy);
                glowLut[base + x] = glowBase - glowAmt * smoothstep(0.3f, 1.0f, gl);
            }
        }
    }

    private float fbm(float x, float y) {
        float v = 0, amp = 0.5f;
        for (int i = 0; i < octaves; i++) {
            v += amp * noise(x, y);
            x = x * 2.03f + 1.7f;
            y = y * 2.03f + 9.2f;
            amp *= 0.5f;
        }
        return v;
    }

    // ===== 星点层：复用 StarField（地平线 0.27、月亮光晕遮蔽、无流星）=====

    @Override
    protected void onOverlay(Canvas c) {
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        stars.draw(c, drift, bass, night, w, h, STAR_HORIZON,
                MOON_AT, HORIZON - MOON_UP, MOON_R * 5f, (float) w / h);
    }
}
