package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import com.jingxin.jingxinmusic.util.PerfProfile;

/**
 * 烟雾动态背景（严格移植 Cloudy fog shader → Canvas 绘制）
 *
 * 原版位置：internal/app/backdrop.go 的 fogSource 与 fogColors；
 * 节奏与包络走基类 BackdropViewBase（同原版 backdropCache.step）。
 *
 * 核心原理：
 * - p = pos / size.y * 2.4，五层 fbm 分形噪声（amp 从 0.5 起逐层 ×0.5，频率 ×2.03 加常数偏移）
 * - 两层 fbm 先把噪声扭曲（warp），再取第三层为雾体，扰动让雾翻滚而非平移
 * - 大团（bank，p×0.45）压在雾体之上，控制雾的聚散
 * - rise 只作用于 y，雾整体缓缓上升；纵向权重 m 让雾最浓在略高于中线处，向上与底部控件处变稀
 * - 深处色与雾色按 k = 云密度 × m × (0.85 + 0.35·Bass) 插值；低音加厚雾、提高云层阈值
 * - 一层以 (0.5, 0.42) 为中心的径向光晕，四周压暗
 * - 浮尘：按 size.y/22 分格，7% 的格子里一颗尘粒，随雾上浮、各自明灭
 * - 小画布只画雾体（1/8 分辨率，原版 CPU 路径的 div=8），浮尘另按视口原始像素单独画一层
 *   （原版星星层的同样做法）：小画布像素太粗，尘粒放大会糊成团、窗口小时被拉成条
 * - 调色板分日夜：夜间为原版暗调再压一档（deep v=0.234 / fog v=0.576）；白天同色相提亮
 */
public class FogBackdropView extends BackdropViewBase {

    // 浮尘：按视口原始像素单独画一层（同 Cloudy 星星层做法），不受小画布放大影响
    private static final int DUST_SPRITE = 24;
    private static final float DUST_SIGMA = 6f;
    private final Paint dustPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dustDst = new RectF();
    private Bitmap dustSprite;

    /** fbm 层数（低端机 4 层；最上一层振幅只剩 0.03，小画布放大后不可辨） */
    private final int octaves = PerfProfile.fbmOctaves();

    /** 径向光晕只跟像素位置有关：按小画布尺寸预生成一张系数表，逐像素改为查表 */
    private float[] glowLut;
    private int glowW, glowH;
    private boolean glowNight;

    private int deep, fog;

    public FogBackdropView(Context context, SpectrumView spectrum) {
        super(context, spectrum);
        deep = deepOf(dominant, night);
        fog = fogOf(dominant, night);
    }

    @Override
    protected int div() {
        return PerfProfile.fogDiv();
    }

    // ===== 取色（原版 fogColors；白天另做亮调）=====

    /** 深处色：夜间同原版压暗（色相不变，饱和钳 0.6~0.85，明度 0.234）；白天同色相提亮，明度 0.78 */
    public static int deepOf(int dominant, boolean night) {
        return fogShade(dominant, night, true);
    }

    /** 雾色：夜间同原版（饱和 ×0.6，明度 0.576）；白天近白，明度 0.97 */
    public static int fogOf(int dominant, boolean night) {
        return fogShade(dominant, night, false);
    }

    private static int fogShade(int dominant, boolean night, boolean deepSide) {
        float[] hs = dominant == 0 || dominant == -1 ? new float[]{0f, 0f} : hueSat(dominant);
        float h = hs[0], s = hs[1];
        // 灰封面保持灰（原版：s 小于 0.12 不抬饱和）
        if (s > 0.12f) s = Math.min(Math.max(s * 1.3f, 0.6f), 0.85f);
        // 夜间：原版配色上整体压暗一档半（deep 0.30→0.234、fog 0.72→0.576）
        if (night) return deepSide ? hsvColor(h, s, 0.234f) : hsvColor(h, s * 0.6f, 0.576f);
        // 白天：整体亮调 —— 深处是封面色相的浅渗，雾近白；黑键/黑字在上面才清晥
        return deepSide ? hsvColor(h, s * 0.55f, 0.78f) : hsvColor(h, s * 0.18f, 0.97f);
    }

    @Override
    protected boolean recomputeColors() {
        int nd = deepOf(dominant, night), nf = fogOf(dominant, night);
        if (nd == deep && nf == fog) return false;
        deep = nd;
        fog = nf;
        return true;
    }

    // ===== 雾体（逐像素，原版 fogSource）=====

    @Override
    protected void render(int[] out, int w, int h, float t, float b) {
        final float rise = t * 0.1f;
        final float scale = 2.4f / h;
        final int dr = (deep >> 16) & 0xFF, dg = (deep >> 8) & 0xFF, db = deep & 0xFF;
        final int fr = (fog >> 16) & 0xFF, fg = (fog >> 8) & 0xFF, fb = fog & 0xFF;
        final float lo = 0.3f - 0.06f * b;
        // 常量区间的除法改预先取倒数
        final float invCloud = 1f / (0.78f - lo);
        final float invBank = 1f / 0.35f;
        ensureGlow(w, h);
        for (int y = 0; y < h; y++) {
            final float py = (y + 0.5f) * scale;
            final float uvy = (y + 0.5f) / h;
            // 纵向权重：略高于中线最浓，顶端与底部控件处变稀
            final float m = smoothstep(-0.1f, 0.4f, uvy) * (1f - 0.5f * smoothstep(0.65f, 1f, uvy));
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float pxx = (x + 0.5f) * scale;
                // 两层扭曲噪声
                final float qx = fbm(pxx, py + rise + t * 0.04f);
                final float qy = fbm(pxx + 5.2f - t * 0.05f, py + rise + 1.3f);
                final float f = fbm(pxx + 0.9f * qx, py + rise + 0.9f * qy);
                // 大团
                final float bank = fbm(pxx * 0.45f + 3.7f, py * 0.45f + rise * 0.6f);
                final float cloud = sstep(lo, invCloud, f) * (0.45f + 0.75f * sstep(0.3f, invBank, bank));
                final float k = Math.min(cloud * m * (0.85f + 0.35f * b), 1f);
                final float glow = glowLut[base + x];
                final float r = (dr + (fr - dr) * k) * glow;
                final float g = (dg + (fg - dg) * k) * glow;
                final float bl = (db + (fb - db) * k) * glow;
                out[base + x] = 0xFF000000 | (clampByte(r) << 16)
                        | (clampByte(g) << 8) | clampByte(bl);
            }
        }
    }

    /** 径向光晕（原式逐像素算 sqrt 与 smoothstep）：只跟归一化位置有关，按尺寸预生成 */
    private void ensureGlow(int w, int h) {
        if (glowLut != null && glowW == w && glowH == h && glowNight == night) return;
        if (glowLut == null || glowLut.length != w * h) glowLut = new float[w * h];
        glowW = w;
        glowH = h;
        glowNight = night;
        // 暗角强度分日夜：白天背景本来就亮，同样乘 0.55 会把四角压灰、黑键反而变浑
        final float glowBase = night ? 1.08f : 1.03f;
        final float glowAmt = night ? 0.45f : 0.16f;
        for (int y = 0; y < h; y++) {
            final float uvy = (y + 0.5f) / h;
            final float gy = (uvy - 0.42f) * 1.25f;
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float gx = (x + 0.5f) / w - 0.5f;
                final float gl = (float) Math.sqrt(gx * gx + gy * gy);
                glowLut[base + x] = glowBase - glowAmt * smoothstep(0.2f, 0.85f, gl);
            }
        }
    }

    /** smoothstep，除法换成乘预先取好的倒数（区间两端固定时等价） */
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

    // ===== 浮尘（视口原始像素层，原版星星层的同样做法）=====

    /** 尘粒贴图：一盘 exp(-d²) 衰减的光点，颜色取原版 vec3(0.75,0.82,1.0)，预乘 */
    private void ensureDustSprite() {
        if (dustSprite != null) return;
        int[] p = new int[DUST_SPRITE * DUST_SPRITE];
        float half = DUST_SPRITE / 2f;
        for (int y = 0; y < DUST_SPRITE; y++) {
            for (int x = 0; x < DUST_SPRITE; x++) {
                float dx = x + 0.5f - half, dy = y + 0.5f - half;
                int a = (int) (255 * Math.exp(-(dx * dx + dy * dy) / (DUST_SIGMA * DUST_SIGMA)) + 0.5f);
                if (a > 255) a = 255;
                p[y * DUST_SPRITE + x] = (a << 24) | ((int) (a * 0.75f) << 16)
                        | ((int) (a * 0.82f) << 8) | a;
            }
        }
        dustSprite = Bitmap.createBitmap(DUST_SPRITE, DUST_SPRITE, Bitmap.Config.ARGB_8888);
        dustSprite.setPixels(p, 0, DUST_SPRITE, 0, 0, DUST_SPRITE, DUST_SPRITE);
    }

    /** 尘埃：网格按 size.y/22 分格、7% 的格里一颗，随雾上浮、各自明灭。
     *  半径按视口像素算（cell × 0.05，下限 1.4px），窗口变小粒也小，不会被拉成条 */
    @Override
    protected void onOverlay(Canvas c) {
        ensureDustSprite();
        final int w = getWidth(), h = getHeight();
        final float cell = Math.max(h / 22f, 1f);
        final float sigma = Math.max(cell * 0.05f, 1.4f);
        final float half = sigma / DUST_SIGMA * DUST_SPRITE * 0.5f;
        final float t = drift;
        final float shift = t * cell * 0.9f;
        final float dustK = night ? 1f : 0.35f;
        final int iy0 = (int) Math.floor(shift / cell) - 2;
        final int iy1 = (int) Math.floor((shift + h) / cell) + 2;
        final int ix1 = (int) Math.ceil(w / cell) + 1;
        for (int iy = iy0; iy <= iy1; iy++) {
            for (int ix = 0; ix <= ix1; ix++) {
                final float hh = hash(ix + 3, iy + 7);
                if (hh <= 0.93f) continue;
                final float ax = hash(ix + 4, iy + 9) * 0.8f + 0.1f;
                final float ay = hash(ix + 11, iy + 13) * 0.8f + 0.1f;
                final float sx = (ix + ax) * cell;
                final float sy = (iy + ay) * cell - shift;
                if (sy < -half || sy > h + half) continue;
                final float uvy = sy / h;
                final float m = smoothstep(-0.1f, 0.4f, uvy) * (1f - 0.5f * smoothstep(0.65f, 1f, uvy));
                final float glint = 0.5f + 0.5f * (float) Math.sin(t * (1.5f + 2f * hh) + hh * 40f);
                int a = (int) (255 * glint * (0.25f + 0.3f * m) * dustK);
                if (a <= 3) continue;
                if (a > 255) a = 255;
                dustDst.set(sx - half, sy - half, sx + half, sy + half);
                dustPaint.setAlpha(a);
                c.drawBitmap(dustSprite, null, dustDst, dustPaint);
            }
        }
    }
}
