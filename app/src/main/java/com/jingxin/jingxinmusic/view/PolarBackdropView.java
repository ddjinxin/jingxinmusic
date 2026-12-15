package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

/**
 * 极光动态背景（移植 Cloudy auroraSource → Canvas 逐像素绘制）
 *
 * 原版位置：internal/app/backdrop_scenes.go 的 auroraSource（场景 id "aurora"，
 * 标签「极光」，stars 0.75、horizon 0.8、colors 走 sceneColors）；
 * 星层是同一个文件里的 starsOverSource（原版按视口原始尺寸另画一层）。
 * 节奏与包络走基类 BackdropViewBase（同原版 backdropCache.step）。
 *
 * 画面结构（uv.y 天 0.8 / 湖 0.2 分界，x 按长宽比展开）：
 * - 天空：深处色以 (0.6 + 0.75y²) 渐亮，地平线附近叠一层主色辉光，随低音增强
 * - 帷幕 curtain（远 n=1、近 n=0 两条，screen 叠加）：
 *   折皱 press = 1/(0.35 + |1 + 0.34cos w1 + 0.312cos w2|)，折向观者处透光更多；
 *   hem 是下缘曲线，exp 衰减决定光柱高度，hot 是下缘亮边，ray 是细光柱；
 *   surge 让光沿帷幕流动、beat 随低音跳、life 成段熄灭再亮；
 *   颜色按高度 A→B，下缘用 C 提亮
 * - 山脊：地平线上一条噪声曲线，压到深处色 ×0.4
 * - 湖面：按 depth 把天空倒影拉伸 2.3 倍重算一次，涟漪噪声扰动 x，
 *   越靠近越暗，另加一层涟漪高光
 * - 星层：三层稀疏星点（cell 44/96/230 DIP），地平线以下消隐，各自明灭
 *
 * 小画布 div=6：极光每像素约 10 次 noise（天空两条帷幕、湖面重算天空），
 * 与烟雾 div=8 的 20 次 noise 负载同级；细光柱的时间项降到原版 0.4 倍，
 * 避免小画布上跳点。星层按视口原始像素单独画（小画布放大后星点会糊成团）。
 *
 * 调色板跟随首页渐变主色相（与烟雾、双色光晕同一套规则）：
 * 夜间沿用原版比例（deep v0.13、A 满亮、B 色相 +28°、C 近白）；
 * 白天做亮色版——同色相明度反转，天空成浅天幕、帷幕转半透明光带、星层压到 0.35。
 */
public class PolarBackdropView extends BackdropViewBase {

    private static final int DIV = 6;
    /** 地平线（天空 80%，湖面 20%） */
    private static final float HORIZON = 0.8f;

    /** 星层亮度：原版 aurora 场景 stars=0.75 作用在三层密度上 */
    private static final float STAR_DENSE = 0.75f;

    private int deep, a, b, c;

    // 逐像素复用的临时色，避免每像素分配
    private final float[] cur = new float[3];
    private final float[] skyC = new float[3];

    // 星点贴图
    private static final int STAR_SPRITE = 24;
    private static final float STAR_SIGMA = 5.5f;
    private final Paint starPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF starDst = new RectF();
    private Bitmap starSprite;

    public PolarBackdropView(Context context, SpectrumView spectrum) {
        super(context, spectrum);
        recomputeColors();
    }

    @Override
    protected int div() {
        return DIV;
    }

    // ===== 取色（原版 sceneColors 的 aurora 分支）=====

    /** 深处色/页面底色：夜间同原版（色相不变，饱和钳 0.6~0.85，明度 0.13）；白天做浅天幕 */
    public static int deepOf(int dominant, boolean night) {
        float[] hs = hueSat(dominant == 0 || dominant == -1 ? 0xFF808080 : dominant);
        float s = clampSat(hs[1]);
        return night ? hsvColor(hs[0], s * 0.9f, 0.13f) : hsvColor(hs[0], s * 0.40f, 0.86f);
    }

    private static float clampSat(float s) {
        // 灰封面保持灰（原版 s < 0.12 不抬饱和）
        return s > 0.12f ? Math.min(Math.max(s * 1.3f, 0.6f), 0.85f) : s;
    }

    @Override
    protected boolean recomputeColors() {
        float[] hs = hueSat(dominant == 0 || dominant == -1 ? 0xFF808080 : dominant);
        float h = hs[0], s = clampSat(hs[1]);
        int nd = deepOf(dominant, night);
        int na, nb, nc;
        if (night) {
            na = hsvColor(h, s, 0.95f);
            nb = hsvColor(h + 28f, s * 0.6f, 0.85f);
            nc = hsvColor(h, s * 0.25f, 1f);
        } else {
            // 白天亮色版：帷幕转半透明光带，底色接近白
            na = hsvColor(h, s * 0.8f, 0.66f);
            nb = hsvColor(h + 28f, s * 0.45f, 0.74f);
            nc = hsvColor(h, s * 0.15f, 0.99f);
        }
        if (nd == deep && na == a && nb == b && nc == c) return false;
        deep = nd;
        a = na;
        b = nb;
        c = nc;
        return true;
    }

    // ===== 帷幕（原版 curtain）=====

    /** 一条帷幕在 (x, y) 处的光，n=1 为远、n=0 为近；早退：下缘以上 0.08 内无光 */
    private void curtain(float x, float y, float t, float n, float[] out) {
        final float xs = x * (1f + 0.6f * n) + n * 3.7f;
        final float w1 = xs * 1.7f + t * 0.15f + n * 2.1f;
        final float w2 = xs * 3.9f - t * 0.23f + n * 4.7f;
        final float u = xs + 0.2f * (float) Math.sin(w1) + 0.08f * (float) Math.sin(w2);
        final float press = 1f / (0.35f + Math.abs(1f + 0.34f * (float) Math.cos(w1)
                + 0.312f * (float) Math.cos(w2)));
        final float hem = 0.52f - 0.25f * n
                + 0.085f * (float) Math.sin(xs * 0.8f + t * 0.1f + n)
                + 0.05f * (float) Math.sin(u * 2.3f - t * 0.18f);
        final float d = hem - y;
        if (d < -0.08f) {
            out[0] = 0;
            out[1] = 0;
            out[2] = 0;
            return;
        }
        // 细噪声时间项降到原版 0.4 倍（0.3→0.12、0.45→0.18）：小画布像素粗，跑快了会跳点
        final float fine = 0.6f * noise(u * 13f, t * 0.12f + n * 7f)
                + 0.4f * noise(u * 31f + 4f, t * 0.18f);
        final float broad = noise(u * 4f + n * 11f, t * 0.16f);
        // 光沿帷幕流动，成段明灭，低音让 beat 段更亮
        final float surge = smoothstep(0.3f, 0.8f, noise(u * 0.8f - t * 0.3f, t * 0.06f + n * 3f));
        final float beat = smoothstep(0.35f, 0.75f, noise(u * 1.6f - t * 1.1f, n * 5f));
        final float life = 0.3f + 0.7f * smoothstep(0.28f, 0.62f,
                noise(xs * 0.45f + 3f + n * 9f, t * 0.045f));
        final float power = life * (0.55f + 0.7f * surge + 0.7f * bass * beat);
        // 有些光柱爬得比别的远得多
        final float reach = (0.3f + 1.3f * broad * broad) * (0.7f + 0.5f * surge + 0.4f * bass);
        final float up = Math.max(d, 0f);
        final float body = (float) Math.exp(-up * (2.7f + 2.6f * n) / reach);
        final float hot = (float) Math.exp(-up * 30f);
        final float ray = 0.3f + 0.7f * smoothstep(0.25f, 0.75f, 0.5f * broad + 0.5f * fine);
        final float v = smoothstep(-0.08f, 0.012f, d)
                * (body * ray + 0.3f * hot * (0.55f + 0.45f * fine))
                * press * power * (0.66f - 0.28f * n);
        final float k = smoothstep(0.02f * reach, 0.5f * reach, up);
        final float kc = 0.35f * hot;
        // 按高度 A→B，下缘混 C 提亮
        final float ar = a >> 16 & 0xFF, ag = a >> 8 & 0xFF, ab = a & 0xFF;
        final float br = b >> 16 & 0xFF, bg = b >> 8 & 0xFF, bb = b & 0xFF;
        final float cr = c >> 16 & 0xFF, cg = c >> 8 & 0xFF, cb = c & 0xFF;
        out[0] = lerp(lerp(ar, br, k), cr, kc) * v;
        out[1] = lerp(lerp(ag, bg, k), cg, kc) * v;
        out[2] = lerp(lerp(ab, bb, k), cb, kc) * v;
    }

    /** 光叠加（原版 screen）：永不越过白，已经亮处加得轻。入参/出参都是 0~255 分量 */
    private static void screen(float[] cc, float[] light) {
        for (int i = 0; i < 3; i++) {
            final float base = cc[i] / 255f;
            final float l = Math.min(light[i] / 255f, 1f);
            cc[i] = (1f - (1f - base) * (1f - l)) * 255f;
        }
    }

    /** 天空在 (x, y) 处的颜色，含两条帷幕与山脊 */
    private void sky(float x, float y, float t, float[] out) {
        final float dr = deep >> 16 & 0xFF, dg = deep >> 8 & 0xFF, db = deep & 0xFF;
        final float ar = a >> 16 & 0xFF, ag = a >> 8 & 0xFF, ab = a & 0xFF;
        // 夜越深越亮，地平线附近被极光照亮
        final float base = 0.6f + 0.75f * y * y;
        final float glow = 0.07f * smoothstep(0.4f, HORIZON, y) * (0.7f + 0.6f * bass);
        out[0] = dr * base + ar * glow;
        out[1] = dg * base + ag * glow;
        out[2] = db * base + ab * glow;
        curtain(x, y, t, 1f, cur);
        screen(out, cur);
        curtain(x, y, t, 0f, cur);
        screen(out, cur);
        // 山脊：地平线上一条噪声曲线，压到深处色 0.4
        final float hill = HORIZON - 0.003f
                - 0.02f * noise(x * 1.4f + 3f, 1f)
                - 0.007f * noise(x * 5f, 7f);
        final float hk = smoothstep(0f, 0.005f, y - hill);
        out[0] = lerp(out[0], dr * 0.4f, hk);
        out[1] = lerp(out[1], dg * 0.4f, hk);
        out[2] = lerp(out[2], db * 0.4f, hk);
    }

    // ===== 逐像素（原版 Fragment）=====

    @Override
    protected void render(int[] out, int w, int h, float t, float b) {
        final float aspect = (float) w / h;
        final float invW = 1f / w, invH = 1f / h;
        final float dr = (deep >> 16 & 0xFF) * 0.06f;
        final float dg = (deep >> 8 & 0xFF) * 0.06f;
        final float db = (deep & 0xFF) * 0.06f;
        final float ar = a >> 16 & 0xFF, ag = a >> 8 & 0xFF, ab = a & 0xFF;
        for (int y = 0; y < h; y++) {
            final float uy = (y + 0.5f) * invH;
            final int row = y * w;
            if (uy < HORIZON) {
                for (int x = 0; x < w; x++) {
                    sky((x + 0.5f) * invW * aspect, uy, t, skyC);
                    rowSet(out, row + x, skyC[0], skyC[1], skyC[2]);
                }
            } else {
                // 湖面：天空倒影，越近拉伸越大、越暗，涟漪扰动
                final float depth = (uy - HORIZON) / (1f - HORIZON);
                final float dim = 0.85f - 0.35f * depth;
                for (int x = 0; x < w; x++) {
                    final float sx = (x + 0.5f) * invW * aspect;
                    final float wob = noise(sx * 16f, uy * 90f - t * 0.5f) - 0.5f;
                    sky(sx + 0.01f * wob * depth,
                            HORIZON - (uy - HORIZON) * 2.3f - 0.035f * wob * (0.3f + depth), t, skyC);
                    float r = skyC[0] * dim + dr;
                    float g = skyC[1] * dim + dg;
                    float bl = skyC[2] * dim + db;
                    // 光落在涟漪上
                    final float rip = 0.05f * smoothstep(0.7f, 0.9f,
                            noise(sx * 9f, uy * 160f + t * 0.4f)) * (1f - depth);
                    r += ar * rip;
                    g += ag * rip;
                    bl += ab * rip;
                    rowSet(out, row + x, r, g, bl);
                }
            }
        }
    }

    /** 0~255 分量裁进字节（注意不是基类的 byte255：那个接收 0~1 归一值） */
    private static int clamp255(float v) {
        int i = (int) (v + 0.5f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    private static void rowSet(int[] out, int i, float r, float g, float b) {
        out[i] = 0xFF000000 | (clamp255(r) << 16) | (clamp255(g) << 8) | clamp255(b);
    }

    // ===== 星层（原版 starsOverSource 的 aurora 参数，视口原始像素）=====

    /** 星点贴图：一盘 exp 衰减的蓝白光点（原版星色在蓝白与琥珀之间，取偏蓝的基色） */
    private void ensureStarSprite() {
        if (starSprite != null) return;
        int[] p = new int[STAR_SPRITE * STAR_SPRITE];
        float half = STAR_SPRITE / 2f;
        for (int y = 0; y < STAR_SPRITE; y++) {
            for (int x = 0; x < STAR_SPRITE; x++) {
                float dx = x + 0.5f - half, dy = y + 0.5f - half;
                float e = (float) Math.exp(-(dx * dx + dy * dy) / (STAR_SIGMA * STAR_SIGMA));
                int al = (int) (255 * e + 0.5f);
                if (al > 255) al = 255;
                p[y * STAR_SPRITE + x] = (al << 24) | ((int) (al * 0.84f) << 16)
                        | ((int) (al * 0.89f) << 8) | al;
            }
        }
        starSprite = Bitmap.createBitmap(STAR_SPRITE, STAR_SPRITE, Bitmap.Config.ARGB_8888);
        starSprite.setPixels(p, 0, STAR_SPRITE, 0, 0, STAR_SPRITE, STAR_SPRITE);
    }

    @Override
    protected void onOverlay(Canvas cv) {
        ensureStarSprite();
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        final float dpi = getResources().getDisplayMetrics().density;
        final float t = drift;
        // 星层：远（cell 44）/中（96）/亮星（230），密度乘 STAR_DENSE，地平线以下消隐
        float k = night ? 1f : 0.35f;
        drawStarLayer(cv, 44f * dpi, 1, 0.30f * STAR_DENSE, 0.8f * dpi, 0.8f, t * 0.35f, t * 0.09f, k);
        drawStarLayer(cv, 96f * dpi, 5, 0.30f * STAR_DENSE, 1.1f * dpi, 1.0f, t * 0.455f, t * 0.117f, k);
        drawStarLayer(cv, 230f * dpi, 9, 0.42f * STAR_DENSE, 1.9f * dpi, 1.3f, t * 0.56f, t * 0.144f, k);
    }

    /** 一层星：网格 cell 像素一格至多一颗，dense 比例的格子有星 */
    private void drawStarLayer(Canvas cv, float cell, int seed, float dense, float rad,
                               float brightK, float turnX, float turnY, float k) {
        final int w = getWidth(), h = getHeight();
        final float horizonY = h * HORIZON;
        final int cols = (int) Math.ceil(w / cell) + 2;
        final int rows = (int) Math.ceil(horizonY / cell) + 2;
        final float t = drift;
        for (int iy = 0; iy <= rows; iy++) {
            for (int ix = 0; ix <= cols; ix++) {
                final float hh = hash(ix * 3 + seed, iy * 7 + seed);
                if (hh > dense) continue;
                final float ax = hash(ix * 5 + seed + 1, iy * 11 + seed + 2) * 0.7f + 0.15f;
                final float ay = hash(ix * 13 + seed + 8, iy * 17 + seed + 4) * 0.7f + 0.15f;
                final float bright = hash(ix * 19 + seed + 5, iy * 23 + seed + 9);
                final float sx = (ix + ax) * cell - turnX;
                final float sy = (iy + ay) * cell - turnY;
                if (sx < -cell || sx > w + cell || sy < -cell || sy > horizonY) continue;
                // 地平线附近渐少，越低越淡
                final float uvy = sy / h;
                final float mask = (1f - smoothstep(HORIZON - 0.25f, HORIZON - 0.02f, uvy))
                        * (1f - 0.3f * uvy);
                final float glint = 0.72f + 0.28f * (float) Math.sin(t * (0.5f + 1.6f * bright) + hh * 90f);
                final float light = (0.25f + 0.75f * bright * bright) * glint * mask * brightK;
                int al = (int) (255 * light * k);
                if (al <= 4) continue;
                if (al > 255) al = 255;
                final float r = rad * (0.75f + 0.5f * bright) * 2.2f;
                starDst.set(sx - r, sy - r, sx + r, sy + r);
                starPaint.setAlpha(al);
                cv.drawBitmap(starSprite, null, starDst, starPaint);
            }
        }
    }
}
