package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;

import com.jingxin.jingxinmusic.util.PerfProfile;

/**
 * 星空动态背景（严格移植 Cloudy stars 场景 → Canvas 绘制）
 *
 * 原版位置：internal/app/backdrop_scenes.go 的 starsSource（天空底色）与
 * starsOverSource（星点层）、backdropScenes 的 stars 条目与 sceneTints；节奏与
 * 包络走基类 BackdropViewBase（同原版 backdropCache.step）。
 *
 * 两层合成（同原版半尺寸画布 + 全尺寸星点层的分工）：
 * - render()：小画布天空底色——夜空基调低处偏亮，斜跨天空的银河气体带（warp-fbm，
 *   结构同烟雾但漂移更慢、云更薄更暗），低音加厚云带；四角径向暗角走预生成查表
 * - onOverlay()：视口原始像素的星点层（原版星星层 shader 的 sprite 移植，
 *   同浮尘层做法）——三层星（近密小星 / 中星 / 亮星带光晕与十字星芒），
 *   蓝白→琥珀按各自 warm 取色，各自频率闪烁，极缓慢转动漂移；
 *   每 19 秒一颗流星，1 秒生命，指数拖尾
 *
 * 星点层为无状态 hash 网格：每颗星位置/亮度/色温由格子坐标哈希静态决定
 * （视口变化时帧内现算即可，无需建表缓存），每帧只有闪烁 sin 与平移。
 *
 * 调色板：夜间用原版（deep v=0.09 极暗、银河带 A v=0.46 / B v=0.8，
 * 本身已比烟雾/极光暗，不再额外压暗）；白天整体亮晨调，星点减淡到 30%。
 * 灰封面兜底 Cloudy 原版默认夜空紫蓝 RGB(96,92,226)。
 */
public class StarBackdropView extends BackdropViewBase {

    // ===== 原版分层参数（starsOverSource：layer/flare，单位为“DIP”，按视口高/800 折算成像素）=====
    /** 近层：密、小；中层：疏、大（近层权重 0.75）。
     *  半径为原版 DIP 基准（0.8/1.1）的 ~1.55 倍：原版以 ~800 高的大桌面窗口为基准，
     *  等比映射到手机/车机屏后点星仅 ~2px，观感偏小；亮星格子 230→200 提高窄屏大星数量 */
    private static final float CELL_NEAR = 44f, CELL_MID = 96f, CELL_FLARE = 200f;
    private static final float RAD_NEAR = 1.25f, RAD_MID = 1.7f;
    private static final float DENSE = 0.3f, DENSE_FLARE = 0.42f;
    private static final float TURN_X = 0.35f, TURN_Y = 0.09f; // DIP/s，天球极缓转动
    /** 流星：每 19 秒一颗、1 秒生命周期（原版 Shoot 分支） */
    private static final float SHOOT_EVERY = 19f, SHOOT_LIFE = 1f;

    /** 色温档：蓝白 → 琥珀，预生成各档 sprite */
    private static final int WARM_SLOTS = 6;
    /** 星点 sprite 尺寸（归一半径 1 映射到 sprite 半宽） */
    private static final int POINT_SPRITE = 24;
    /** 亮星 sprite：半幅 34 DIP（核 σ~1.9 DIP + 星芒 ~28 DIP，为原版 24 DIP 的 ~1.4 倍 —
     *  原版桌面大窗下核、芒在手机上映射后偏小）；光晕 sprite 半幅 56 DIP。分辨率 128 保核清晰 */
    private static final int FLARE_SPRITE = 128;
    private static final float FLARE_HALF_DIP = 34f, HALO_HALF_DIP = 56f;

    private final Paint starPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final RectF dst = new RectF();
    /** 亮度低于此值不画（省 drawBitmap） */
    private static final int MIN_ALPHA = 4;

    /** fbm 层数（低端机 4 层，同烟雾/极光） */
    private final int octaves = PerfProfile.fbmOctaves();

    /** 四角暗角 LUT（只跟归一化位置与日夜有关）：同烟雾 glowLut 做法 */
    private float[] glowLut;
    private int glowW, glowH;
    private boolean glowNight;

    /** 深处色（夜空基调）、银河带两色 */
    private int deep, bandA, bandB;

    public StarBackdropView(Context context, SpectrumView spectrum) {
        super(context, spectrum);
        recomputeColors();
    }

    @Override
    protected int div() {
        return PerfProfile.starDiv();
    }

    // ===== 取色（原版 stars 场景 colors + sceneColors 饱和抬升；灰封面兜底原版默认紫蓝）=====

    /** 夜空深处色：页面底色/侧栏同源色也从这里取 */
    public static int deepOf(int dominant, boolean night) {
        float[] hs = palette(dominant);
        return night
                ? hsvColor(hs[0], hs[1] * 0.85f, 0.09f)
                : hsvColor(hs[0], hs[1] * 0.40f, 0.86f);
    }

    /** 有效色相/饱和：正常封面走原版抬升（×1.3 钳 0.6~0.85），灰封面兜底夜空紫蓝 */
    private static float[] palette(int dominant) {
        if (dominant == 0 || dominant == -1) return new float[]{232.4f, 0.59f};
        float[] hs = hueSat(dominant);
        if (hs[1] <= 0.12f) return new float[]{232.4f, 0.59f};
        return new float[]{hs[0], Math.min(Math.max(hs[1] * 1.3f, 0.6f), 0.85f)};
    }

    @Override
    protected boolean recomputeColors() {
        float[] hs = palette(dominant);
        float h = hs[0], s = hs[1];
        int nd = deepOf(dominant, night);
        int na, nb;
        if (night) {
            // 原版：A= hsv(h, s*0.75, 0.46) 银河带主体，B= hsv(h, s*0.45, 0.8) 带内亮渲
            na = hsvColor(h, s * 0.75f, 0.46f);
            nb = hsvColor(h, s * 0.45f, 0.80f);
        } else {
            // 白天：亮晨调——银河带是浅色薄雾，带内亮渲近白
            na = hsvColor(h, s * 0.35f, 0.97f);
            nb = hsvColor(h, s * 0.25f, 1.00f);
        }
        if (nd == deep && na == bandA && nb == bandB) return false;
        deep = nd;
        bandA = na;
        bandB = nb;
        return true;
    }

    // ===== 天空底色（逐像素，原版 starsSource）=====

    @Override
    protected void render(int[] out, int w, int h, float t, float b) {
        final float scale = 2.0f / h;
        final int dr = (deep >> 16) & 0xFF, dg = (deep >> 8) & 0xFF, db = deep & 0xFF;
        final int ar = (bandA >> 16) & 0xFF, ag = (bandA >> 8) & 0xFF, ab = bandA & 0xFF;
        final int br = (bandB >> 16) & 0xFF, bg = (bandB >> 8) & 0xFF, bb = bandB & 0xFF;
        // rise = (t*0.018, -t*0.012)；q 两坐标的 y 漂移合并后极小（-0.002t / +0.01t）
        final float rx = t * 0.018f, ry = -t * 0.012f;
        final float lo = 0.34f - 0.05f * b;
        final float invCloud = 1f / (0.86f - lo);
        final float invBank = 1f / 0.35f;
        final float kMax = 0.5f + 0.3f * b;
        ensureGlow(w, h);
        for (int y = 0; y < h; y++) {
            final float py = (y + 0.5f) * scale;
            final float uvy = (y + 0.5f) / h;
            final float riseY = py + ry;
            // 夜空基调：低处偏亮
            final float deepKr = (0.8f + 0.45f * uvy);
            // 银河带纵向权重行的常量部分
            final float acrossY = (uvy - 0.46f - 0.18f) * 2f;
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float pxx = (x + 0.5f) * scale;
                final float uvx = (x + 0.5f) / w;
                // 两层扭曲噪声（原版 q 向量；x 向偏移逐层不同步）
                final float qx = fbm(pxx + rx, riseY + t * 0.01f);
                final float qy = fbm(pxx + rx + 5.2f - t * 0.012f, riseY + 1.3f);
                final float f = fbm(pxx + rx + 0.9f * qx, riseY + 0.9f * qy);
                // 大团
                final float bank = fbm(pxx * 0.45f + rx * 0.6f + 3.7f, py * 0.45f + ry * 0.6f);
                // 银河带：斜跨天空的高斯带（across 含 uv.x 斜率）
                final float across = acrossY + (uvx - 0.5f) * 0.72f;
                final float m = 0.3f + 0.7f * (float) Math.exp(-across * across);
                float cloud = sstep(lo, invCloud, f) * (0.3f + 0.8f * sstep(0.3f, invBank, bank)) * m;
                if (cloud > 1f) cloud = 1f;
                final float k = Math.min(cloud * kMax, 1f);
                final float cS = cloud * cloud * 0.12f;
                final float glow = glowLut[base + x];
                final float r = (dr * deepKr + (ar - dr * deepKr) * k + br * cS) * glow;
                final float g = (dg * deepKr + (ag - dg * deepKr) * k + bg * cS) * glow;
                final float bl = (db * deepKr + (ab - db * deepKr) * k + bb * cS) * glow;
                out[base + x] = 0xFF000000 | (clampByte(r) << 16)
                        | (clampByte(g) << 8) | clampByte(bl);
            }
        }
    }

    /** 径向暗角 LUT（原式 length((uv-(0.5,0.45))·(1,1.2))，1.06-0.4·smoothstep(0.25,0.95,g)）：
     *  夜间按原版；白天暗角收弱（同烟雾白天做法，亮底上强暗角会显脏） */
    private void ensureGlow(int w, int h) {
        if (glowLut != null && glowW == w && glowH == h && glowNight == night) return;
        if (glowLut == null || glowLut.length != w * h) glowLut = new float[w * h];
        glowW = w;
        glowH = h;
        glowNight = night;
        final float glowBase = night ? 1.06f : 1.03f;
        final float glowAmt = night ? 0.4f : 0.16f;
        for (int y = 0; y < h; y++) {
            final float gy = ((y + 0.5f) / h - 0.45f) * 1.2f;
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float gx = (x + 0.5f) / w - 0.5f;
                final float gl = (float) Math.sqrt(gx * gx + gy * gy);
                glowLut[base + x] = glowBase - glowAmt * smoothstep(0.25f, 0.95f, gl);
            }
        }
    }

    private static float sstep(float a, float inv, float v) {
        if (v <= a) return 0f;
        final float t = (v - a) * inv;
        if (t >= 1f) return 1f;
        return t * t * (3f - 2f * t);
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

    // ===== 星点层（视口原始像素，原版 starsOverSource 的 sprite 移植）=====

    private Bitmap[] pointSprites;   // 依色温档
    private Bitmap[] flareCore;      // 亮星核（依色温档）
    private Bitmap[] flareSpike;     // 十字星芒单独一张（依色温档，Alpha 随亮度连续爬升）
    private Bitmap[] haloSprites;    // 光晕（依色温档）
    private Bitmap headSprite;       // 流星头
    /** 流星拖尾专用笔（避免 reset 污染 sprite 共享画笔的滤镜标志） */
    private final Paint shootPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 原版 starColor(warm)：蓝白 (0.76,0.85,1) → 琥珀 (1,0.9,0.76)，smoothstep(0.35,0.95) 插值 */
    private static float[] warmColor(float warm) {
        float k = smoothstep(0.35f, 0.95f, warm);
        return new float[]{lerp(0.76f, 1f, k), lerp(0.85f, 0.9f, k), lerp(1f, 0.76f, k)};
    }

    private void ensureSprites() {
        if (pointSprites != null) return;
        pointSprites = new Bitmap[WARM_SLOTS];
        flareCore = new Bitmap[WARM_SLOTS];
        flareSpike = new Bitmap[WARM_SLOTS];
        haloSprites = new Bitmap[WARM_SLOTS];
        for (int i = 0; i < WARM_SLOTS; i++) {
            float[] c = warmColor(i / (float) (WARM_SLOTS - 1));
            // 星点 sprite：exp(-d²·1.4)，d 为归一化半径（blit 半宽 = 有效半径）
            int[] p = new int[POINT_SPRITE * POINT_SPRITE];
            float half = POINT_SPRITE / 2f;
            for (int y = 0; y < POINT_SPRITE; y++) {
                for (int x = 0; x < POINT_SPRITE; x++) {
                    float u = (x + 0.5f - half) / half, v = (y + 0.5f - half) / half;
                    int a = (int) (255 * Math.exp(-(u * u + v * v) * 1.4f) + 0.5f);
                    if (a > 255) a = 255;
                    p[y * POINT_SPRITE + x] = (a << 24)
                            | (clampByte(a * c[0]) << 16) | (clampByte(a * c[1]) << 8) | clampByte(a * c[2]);
                }
            }
            pointSprites[i] = Bitmap.createBitmap(POINT_SPRITE, POINT_SPRITE, Bitmap.Config.ARGB_8888);
            pointSprites[i].setPixels(p, 0, POINT_SPRITE, 0, 0, POINT_SPRITE, POINT_SPRITE);

            // 亮星 sprite 两张：核 exp(-d²·0.55) 与十字星芒 0.28·cross，映射 ±FLARE_HALF_DIP
            p = new int[FLARE_SPRITE * FLARE_SPRITE];
            float fh = FLARE_SPRITE / 2f;
            for (int y = 0; y < FLARE_SPRITE; y++) {
                float dy = (y + 0.5f - fh) / fh * FLARE_HALF_DIP;
                for (int x = 0; x < FLARE_SPRITE; x++) {
                    float dx = (x + 0.5f - fh) / fh * FLARE_HALF_DIP;
                    flarePixel(p, FLARE_SPRITE, x, y, dx, dy, 1f, 0f, c);
                }
            }
            flareCore[i] = flareBitmap(p);
            for (int y = 0; y < FLARE_SPRITE; y++) {
                float dy = (y + 0.5f - fh) / fh * FLARE_HALF_DIP;
                for (int x = 0; x < FLARE_SPRITE; x++) {
                    float dx = (x + 0.5f - fh) / fh * FLARE_HALF_DIP;
                    flarePixel(p, FLARE_SPRITE, x, y, dx, dy, 0f, 1f, c);
                }
            }
            flareSpike[i] = flareBitmap(p);

            // 光晕 sprite：exp(-d·0.22)（低音抬升其Alpha，blit 半宽 = HALO_HALF_DIP）
            p = new int[FLARE_SPRITE * FLARE_SPRITE];
            for (int y = 0; y < FLARE_SPRITE; y++) {
                float dy = (y + 0.5f - fh) / fh * HALO_HALF_DIP;
                for (int x = 0; x < FLARE_SPRITE; x++) {
                    float dx = (x + 0.5f - fh) / fh * HALO_HALF_DIP;
                    int a = (int) (255 * Math.exp(-Math.sqrt(dx * dx + dy * dy) * 0.22f) + 0.5f);
                    if (a > 255) a = 255;
                    p[y * FLARE_SPRITE + x] = (a << 24)
                            | (clampByte(a * c[0]) << 16) | (clampByte(a * c[1]) << 8) | clampByte(a * c[2]);
                }
            }
            haloSprites[i] = Bitmap.createBitmap(FLARE_SPRITE, FLARE_SPRITE, Bitmap.Config.ARGB_8888);
            haloSprites[i].setPixels(p, 0, FLARE_SPRITE, 0, 0, FLARE_SPRITE, FLARE_SPRITE);
        }
        // 流星头：色 (0.88,0.94,1)，exp(-r²·0.35)
        int[] p = new int[POINT_SPRITE * POINT_SPRITE];
        float half = POINT_SPRITE / 2f;
        for (int y = 0; y < POINT_SPRITE; y++) {
            for (int x = 0; x < POINT_SPRITE; x++) {
                float u = (x + 0.5f - half) / half * 2f, v = (y + 0.5f - half) / half * 2f;
                int a = (int) (255 * Math.exp(-(u * u + v * v) * 0.35f) + 0.5f);
                if (a > 255) a = 255;
                p[y * POINT_SPRITE + x] = (a << 24)
                        | (clampByte(a * 0.88f) << 16) | (clampByte(a * 0.94f) << 8) | a;
            }
        }
        headSprite = Bitmap.createBitmap(POINT_SPRITE, POINT_SPRITE, Bitmap.Config.ARGB_8888);
        headSprite.setPixels(p, 0, POINT_SPRITE, 0, 0, POINT_SPRITE, POINT_SPRITE);
    }

    /** 亮星 sprite 单像素：coreK·核 exp(-d²·0.55) + spikeK·0.28·十字星芒
     *  （exp(-|dx|·0.16)·exp(-dy²·1.1) 对称两项），核与星芒分两张贴图、画时各自控制 Alpha */
    private static void flarePixel(int[] p, int size, int x, int y, float dx, float dy,
                                   float coreK, float spikeK, float[] c) {
        float v = coreK * (float) Math.exp(-(dx * dx + dy * dy) * 0.55f);
        if (spikeK > 0f) {
            v += spikeK * 0.28f * ((float) Math.exp(-Math.abs(dx) * 0.16f) * (float) Math.exp(-dy * dy * 1.1f)
                    + (float) Math.exp(-Math.abs(dy) * 0.16f) * (float) Math.exp(-dx * dx * 1.1f));
        }
        int a = (int) (255 * v + 0.5f);
        if (a > 255) a = 255;
        p[y * size + x] = (a << 24)
                | (clampByte(a * c[0]) << 16) | (clampByte(a * c[1]) << 8) | clampByte(a * c[2]);
    }

    /** ensureSprites 内部：像素数组转 Bitmap */
    private static Bitmap flareBitmap(int[] p) {
        Bitmap b = Bitmap.createBitmap(FLARE_SPRITE, FLARE_SPRITE, Bitmap.Config.ARGB_8888);
        b.setPixels(p, 0, FLARE_SPRITE, 0, 0, FLARE_SPRITE, FLARE_SPRITE);
        return b;
    }

    /** 画一层网格星（原版 layer()：每格至多一颗、按格哈希决定有无/位置/亮度/色温/闪烁） */    private void drawLayer(Canvas c, int w, int h, float scale, float t, float dayK,
                           float cellDip, float turnMul, float radDip, float amp, int seed) {
        final float cell = cellDip * scale;
        if (cell < 2f) return;
        final float turnX = TURN_X * turnMul * scale * t;
        final float turnY = TURN_Y * turnMul * scale * t;
        final int iy0 = Math.max(0, (int) Math.floor(turnY / cell) - 1);
        final int iy1 = (int) Math.floor((h + turnY) / cell) + 1;
        final int ix1 = (int) Math.floor((w + turnX) / cell) + 1;
        final int seedY = Math.round(seed * 1.7f);
        for (int iy = iy0; iy <= iy1; iy++) {
            for (int ix = 0; ix <= ix1; ix++) {
                final float h0 = hash(ix + seed, iy + seedY);
                if (h0 > DENSE) continue;
                final float atx = hash(ix + seed + 13, iy + seedY + 29) * 0.7f + 0.15f;
                final float aty = hash(ix + seed + 81, iy + seedY + 43) * 0.7f + 0.15f;
                final float sx = (ix + atx) * cell - turnX;
                final float sy = (iy + aty) * cell - turnY;
                if (sy < -cell || sy > h + cell) continue;
                final float bright = hash(ix + seed + 57, iy + seedY + 9);
                final float warm = hash(ix + seed + 22, iy + seedY + 61);
                // 闪烁：各自频率正弦
                final float glint = 0.72f + 0.28f * (float) Math.sin(t * (0.5f + 1.6f * bright) + h0 * 90f);
                // 高度衰减：低空少（(1-0.3·uv.y)；原版 horizon=1.3 高于画面，无地平线截断）
                final int a = (int) (255 * (0.25f + 0.75f * bright * bright) * glint * amp
                        * (1f - 0.3f * sy / h) * dayK);
                if (a <= MIN_ALPHA) continue;
                float rad = radDip * scale * (0.75f + 0.5f * bright);
                if (rad < 1.2f) rad = 1.2f;
                starPaint.setAlpha(a > 255 ? 255 : a);
                dst.set(sx - rad, sy - rad, sx + rad, sy + rad);
                c.drawBitmap(pointSprites[(int) (warm * WARM_SLOTS) % WARM_SLOTS], null, dst, starPaint);
            }
        }
    }

    /** 亮星层（原版 flare()：核+光晕+十字星芒，光晕随低音抬升），密度 0.42、格子 230 DIP */
    private void drawFlare(Canvas c, int w, int h, float scale, float t, float dayK, float bass) {
        final float cell = CELL_FLARE * scale;
        if (cell < 8f) return;
        final float turnX = TURN_X * 1.6f * scale * t;
        final float turnY = TURN_Y * 1.6f * scale * t;
        final int iy0 = Math.max(0, (int) Math.floor(turnY / cell) - 1);
        final int iy1 = (int) Math.floor((h + turnY) / cell) + 1;
        final int ix1 = (int) Math.floor((w + turnX) / cell) + 1;
        for (int iy = iy0; iy <= iy1; iy++) {
            for (int ix = 0; ix <= ix1; ix++) {
                final float h0 = hash(ix + 9, iy + 15);
                if (h0 > DENSE_FLARE) continue;
                final float atx = hash(ix + 22, iy + 44) * 0.6f + 0.2f;
                final float aty = hash(ix + 90, iy + 58) * 0.6f + 0.2f;
                final float sx = (ix + atx) * cell - turnX;
                final float sy = (iy + aty) * cell - turnY;
                if (sy < -cell || sy > h + cell) continue;
                final float bright = hash(ix + 66, iy + 18);
                final float warm = hash(ix + 31, iy + 70);
                final float glint = 0.8f + 0.2f * (float) Math.sin(t * (0.4f + 1.1f * bright) + h0 * 90f);
                final float base = (0.6f + 0.4f * bright) * glint * (1f - 0.3f * sy / h) * dayK;
                int a = (int) (255 * base);
                if (a <= MIN_ALPHA) continue;
                if (a > 255) a = 255;
                final int slot = (int) (warm * WARM_SLOTS) % WARM_SLOTS;
                // 光晕：Alpha 随低音抬升（原版 (0.1+0.08·Bass)·整体）
                int ah = (int) (255 * base * (0.1f + 0.08f * bass));
                if (ah > MIN_ALPHA) {
                    if (ah > 255) ah = 255;
                    float hh = HALO_HALF_DIP * scale;
                    starPaint.setAlpha(ah);
                    dst.set(sx - hh, sy - hh, sx + hh, sy + hh);
                    c.drawBitmap(haloSprites[slot], null, dst, starPaint);
                }
                float fh = FLARE_HALF_DIP * scale;
                starPaint.setAlpha(a);
                dst.set(sx - fh, sy - fh, sx + fh, sy + fh);
                // 核：所有亮星都有
                c.drawBitmap(flareCore[slot], null, dst, starPaint);
                // 十字星芒：随亮度连续爬升（原版 0.28·cross·smoothstep(0.45,0.9,bright)）——
                // 最亮的清晰光针、中亮的淡短芒、普通的无芒
                int as = (int) (a * smoothstep(0.45f, 0.9f, bright));
                if (as > MIN_ALPHA) {
                    starPaint.setAlpha(as > 255 ? 255 : as);
                    c.drawBitmap(flareSpike[slot], null, dst, starPaint);
                }
            }
        }
    }

    /** 流星（原版 Shoot 分支：每 19 秒一颗、1 秒生命，方向起点由帧序号哈希，指数拖尾） */
    private void drawShooting(Canvas c, int w, int h, float scale, float t, float dayK) {
        int every = (int) Math.floor(t / SHOOT_EVERY);
        float ph = t - every * SHOOT_EVERY;
        if (ph >= SHOOT_LIFE || ph < 0f) return;
        float side = hash(every, 11) > 0.5f ? 1f : -1f;
        float dx = side * (0.8f + 0.4f * hash(every, 7));
        float dy = 0.3f + 0.3f * hash(every, 9);
        float inv = 1f / (float) Math.sqrt(dx * dx + dy * dy);
        dx *= inv;
        dy *= inv;
        float fromX = (0.5f - side * (0.1f + 0.25f * hash(every, 15))) * w;
        float fromY = (0.06f + 0.3f * hash(every, 35)) * h;
        float headX = fromX + dx * ph * 0.5f * h;
        float headY = fromY + dy * ph * 0.5f * h;
        float show = smoothstep(0f, 0.12f, ph) * (1f - smoothstep(0.55f, 1f, ph));
        if (show <= 0.01f) return;
        // 拖尾：沿反方向指数衰减（原版 exp(-behind/(0.09·h))），头亮尾透明
        float tailX = headX - dx * 0.4f * h;
        float tailY = headY - dy * 0.4f * h;
        int a = (int) (255 * 0.6f * show * dayK);
        if (a > 0) {
            if (a > 255) a = 255;
            shootPaint.setStyle(Paint.Style.STROKE);
            shootPaint.setStrokeWidth(Math.max(2f * scale, 1.5f));
            shootPaint.setStrokeCap(Paint.Cap.ROUND);
            shootPaint.setShader(new LinearGradient(headX, headY, tailX, tailY,
                    (a << 24) | 0xE0F0FF, 0, Shader.TileMode.CLAMP));
            c.drawLine(headX, headY, tailX, tailY, shootPaint);
            shootPaint.setShader(null);
            // 头部亮斑
            float hr = 3f * scale;
            if (hr < 2.5f) hr = 2.5f;
            int af = (int) (255 * show * dayK);
            if (af > 255) af = 255;
            starPaint.setAlpha(af);
            dst.set(headX - hr, headY - hr, headX + hr, headY + hr);
            c.drawBitmap(headSprite, null, dst, starPaint);
        }
    }

    @Override
    protected void onOverlay(Canvas c) {
        ensureSprites();
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        // 原版 shader 以 800 DIP 高的窗口为基准，常量按视口高等比折算
        final float scale = h / 800f;
        final float t = drift;
        final float bass = Math.min(this.bass, 1f);
        // 白天星点整体减淡到 30%（装饰感），夜间全亮
        final float dayK = night ? 1f : 0.3f;
        drawFlare(c, w, h, scale, t, dayK, bass);
        drawLayer(c, w, h, scale, t, dayK, CELL_MID, 1.3f, RAD_MID, 1f, 5);
        drawLayer(c, w, h, scale, t, dayK, CELL_NEAR, 1f, RAD_NEAR, 0.75f, 1);
        drawShooting(c, w, h, scale, t, dayK);
    }
}
