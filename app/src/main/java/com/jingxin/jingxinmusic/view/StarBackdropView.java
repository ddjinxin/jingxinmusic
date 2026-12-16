package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Canvas;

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
 * - onOverlay()：视口原始像素的星点层，实现复用 StarField（地平线 1.3 = 全屏
 *   无截断、无月亮遮蔽、有流星）
 *
 * 调色板：夜间用原版（deep v=0.09 极暗、银河带 A v=0.46 / B v=0.8，
 * 本身已比烟雾/极光暗，不再额外压暗）；白天整体亮晨调，星点减淡到 30%。
 * 灰封面兜底 Cloudy 原版默认夜空紫蓝 RGB(96,92,226)。
 */
public class StarBackdropView extends BackdropViewBase {

    /** 星点层：密度 1.0、无月亮遮蔽、有流星；地平线 1.3 表示无地平线截断（全屏星） */
    private final StarField stars = new StarField(1f, 0.15f, true);
    private static final float HORIZON = 1.3f;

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

    // ===== 星点层：复用 StarField（地平线 1.3 无截断、无月亮遮蔽、有流星）=====

    @Override
    protected void onOverlay(Canvas c) {
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        stars.draw(c, drift, bass, night, w, h, HORIZON, 0.5f, 0.5f, 0f, (float) w / h);
    }
}
