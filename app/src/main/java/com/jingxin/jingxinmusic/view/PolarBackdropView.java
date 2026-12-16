package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import com.jingxin.jingxinmusic.util.PerfProfile;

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
 * 性能结构（公式与逐像素重算完全等价，只是把能提到列上的都提到列上）：
 * - 帷幕除纵向 exp 衰减外所有量都只跟 x 有关（xs/w1/w2/press/hem/u/fine/broad/
 *   surge/beat/life/power/reach/ray），每帧按列算一次；
 * - 逐像素只剩 d = hem - y 与两个衰减，衰减按列乘固定比例逐行递推
 *   （exp(-up·k) 在 y 方向等比，逐行乘 exp(-step·k) 等价，省掉每像素两次 exp）；
 * - 天空行结果缓存一份（归一化 rgb），湖面倒影双线性采样它，不再整段重算天空；
 * - 整条链路在 0~1 归一化域里算，终点只做一次 ×255，省掉逐像素 ÷255。
 *
 * 调色板跟随首页渐变主色相（与烟雾、双色光晕同一套规则）：
 * 夜间沿用原版比例（deep v0.13、A 满亮、B 色相 +28°、C 近白）；
 * 白天做亮色版——同色相明度反转，天空成浅天幕、帷幕转半透明光带、星层压到 0.35。
 */
public class PolarBackdropView extends BackdropViewBase {

    /** 地平线（天空 80%，湖面 20%） */
    private static final float HORIZON = 0.8f;

    /** 星层亮度：原版 aurora 场景 stars=0.75 作用在三层密度上 */
    private static final float STAR_DENSE = 0.75f;

    private int deepColor, colorA, colorB, colorC;

    // ===== 逐列不变量（每帧重算一次；下标 0 = 远帷幕 n=1，1 = 近帷幕 n=0）=====
    private float[][] colHem, colVsc, colRay, colHotK, colReachLo, colReachHi,
            colBody, colBodyRatio, colHot;
    private float[] hillX;
    private int colW;
    private float colAspect;
    private float hotRatio;

    // 天空行缓存（rgb 交错，归一化 0~1），供湖面倒影采样
    private float[] skyBuf;
    private int skyW, skyRows;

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
        return PerfProfile.polarDiv();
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
        if (nd == deepColor && na == colorA && nb == colorB && nc == colorC) return false;
        deepColor = nd;
        colorA = na;
        colorB = nb;
        colorC = nc;
        return true;
    }

    // ===== 逐列不变量 =====

    /** 列缓存按宽度与长宽比分配；山脊只跟 x 有关且不含时间，随尺寸缓存一次 */
    private void ensureColumns(int w, float aspect) {
        if (colW == w && colAspect == aspect) return;
        colW = w;
        colAspect = aspect;
        colHem = alloc(w);
        colVsc = alloc(w);
        colRay = alloc(w);
        colHotK = alloc(w);
        colReachLo = alloc(w);
        colReachHi = alloc(w);
        colBody = alloc(w);
        colBodyRatio = alloc(w);
        colHot = alloc(w);
        hillX = new float[w];
        final float invW = 1f / w;
        for (int x = 0; x < w; x++) {
            final float ux = (x + 0.5f) * invW * aspect;
            hillX[x] = HORIZON - 0.003f
                    - 0.02f * noise(ux * 1.4f + 3f, 1f)
                    - 0.007f * noise(ux * 5f, 7f);
        }
    }

    private static float[][] alloc(int w) {
        return new float[][]{new float[w], new float[w]};
    }

    /** 每帧按列重算帷幕的列不变量，并摆好纵向衰减的起始值与比例 */
    private void buildColumns(int w, float aspect, float t, float bassK, float stepY) {
        final float invW = 1f / w;
        final float y0 = 0.5f * stepY;
        for (int i = 0; i < 2; i++) {
            final float n = i == 0 ? 1f : 0f;   // 0=远帷幕，1=近帷幕
            final float[] hem = colHem[i], vsc = colVsc[i], ray = colRay[i], hk = colHotK[i];
            final float[] rlo = colReachLo[i], rhi = colReachHi[i];
            final float[] bd = colBody[i], br = colBodyRatio[i], ht = colHot[i];
            for (int x = 0; x < w; x++) {
                final float ux = (x + 0.5f) * invW * aspect;
                final float xs = ux * (1f + 0.6f * n) + n * 3.7f;
                final float w1 = xs * 1.7f + t * 0.15f + n * 2.1f;
                final float w2 = xs * 3.9f - t * 0.23f + n * 4.7f;
                final float u = xs + 0.2f * (float) Math.sin(w1) + 0.08f * (float) Math.sin(w2);
                final float press = 1f / (0.35f + Math.abs(1f + 0.34f * (float) Math.cos(w1)
                        + 0.312f * (float) Math.cos(w2)));
                final float hemV = 0.52f - 0.25f * n
                        + 0.085f * (float) Math.sin(xs * 0.8f + t * 0.1f + n)
                        + 0.05f * (float) Math.sin(u * 2.3f - t * 0.18f);
                // 细噪声时间项降到原版 0.4 倍（0.3→0.12、0.45→0.18）：小画布像素粗，跑快了会跳点
                final float fine = 0.6f * noise(u * 13f, t * 0.12f + n * 7f)
                        + 0.4f * noise(u * 31f + 4f, t * 0.18f);
                final float broad = noise(u * 4f + n * 11f, t * 0.16f);
                // 光沿帷幕流动，成段明灭，低音让 beat 段更亮
                final float surge = smoothstep(0.3f, 0.8f, noise(u * 0.8f - t * 0.3f, t * 0.06f + n * 3f));
                final float beat = smoothstep(0.35f, 0.75f, noise(u * 1.6f - t * 1.1f, n * 5f));
                final float life = 0.3f + 0.7f * smoothstep(0.28f, 0.62f,
                        noise(xs * 0.45f + 3f + n * 9f, t * 0.045f));
                final float power = life * (0.55f + 0.7f * surge + 0.7f * bassK * beat);
                // 有些光柱爬得比别的远得多
                final float reach = (0.3f + 1.3f * broad * broad) * (0.7f + 0.5f * surge + 0.4f * bassK);
                final float inv = (2.7f + 2.6f * n) / reach;
                final float up0 = Math.max(hemV - y0, 0f);
                hem[x] = hemV;
                vsc[x] = press * power * (0.66f - 0.28f * n);
                ray[x] = 0.3f + 0.7f * smoothstep(0.25f, 0.75f, 0.5f * broad + 0.5f * fine);
                hk[x] = 0.3f * (0.55f + 0.45f * fine);
                rlo[x] = 0.02f * reach;
                rhi[x] = 0.5f * reach;
                bd[x] = (float) Math.exp(-up0 * inv);
                br[x] = (float) Math.exp(stepY * inv);
                ht[x] = (float) Math.exp(-up0 * 30f);
            }
        }
        // 下缘亮边的衰减比例与列无关
        hotRatio = (float) Math.exp(stepY * 30f);
    }

    // ===== 逐像素 =====

    @Override
    protected void render(int[] out, int w, int h, float t, float bassK) {
        final float aspect = (float) w / h;
        final float invW = 1f / w, invH = 1f / h;
        ensureColumns(w, aspect);
        // 天空行数：与原版逐行判 uy < HORIZON 完全一致
        int skyRowsL = 0;
        while ((skyRowsL + 0.5f) * invH < HORIZON) skyRowsL++;
        final int rowsSky = Math.max(1, skyRowsL);
        ensureSkyBuf(w, rowsSky);
        buildColumns(w, aspect, t, bassK, invH);

        final float dr01 = (deepColor >> 16 & 0xFF) * INV255;
        final float dg01 = (deepColor >> 8 & 0xFF) * INV255;
        final float db01 = (deepColor & 0xFF) * INV255;
        final float aR = (colorA >> 16 & 0xFF) * INV255, aG = (colorA >> 8 & 0xFF) * INV255,
                aB = (colorA & 0xFF) * INV255;
        final float bR = (colorB >> 16 & 0xFF) * INV255, bG = (colorB >> 8 & 0xFF) * INV255,
                bB = (colorB & 0xFF) * INV255;
        final float cR = (colorC >> 16 & 0xFF) * INV255, cG = (colorC >> 8 & 0xFF) * INV255,
                cB = (colorC & 0xFF) * INV255;
        final float dabR = bR - aR, dabG = bG - aG, dabB = bB - aB;
        // 山脊压到的深处色 ×0.4、湖面加的一层深处色 ×0.06
        final float hillR = dr01 * 0.4f, hillG = dg01 * 0.4f, hillB = db01 * 0.4f;
        final float addR = dr01 * 0.06f, addG = dg01 * 0.06f, addB = db01 * 0.06f;
        // 两条帷幕的列数组
        final float[] hem0 = colHem[0], hem1 = colHem[1];
        final float[] vsc0 = colVsc[0], vsc1 = colVsc[1];
        final float[] ray0 = colRay[0], ray1 = colRay[1];
        final float[] hk0 = colHotK[0], hk1 = colHotK[1];
        final float[] lo0 = colReachLo[0], lo1 = colReachLo[1];
        final float[] hi0 = colReachHi[0], hi1 = colReachHi[1];
        final float[] bd0 = colBody[0], bd1 = colBody[1];
        final float[] br0 = colBodyRatio[0], br1 = colBodyRatio[1];
        final float[] ht0 = colHot[0], ht1 = colHot[1];
        final float[] hill = hillX;

        // ---- 天空 ----
        for (int y = 0; y < rowsSky; y++) {
            final float uy = (y + 0.5f) * invH;
            // 夜越深越亮，地平线附近被极光照亮（逐行常量）
            final float baseK = 0.6f + 0.75f * uy * uy;
            final float glowK = 0.07f * smoothstep(0.4f, HORIZON, uy) * (0.7f + 0.6f * bassK);
            final float sR = dr01 * baseK + aR * glowK;
            final float sG = dg01 * baseK + aG * glowK;
            final float sB = db01 * baseK + aB * glowK;
            final int row = y * w;
            final int srow = row * 3;
            for (int x = 0; x < w; x++) {
                float oR = sR, oG = sG, oB = sB;
                // 远帷幕（n=1）
                float d = hem0[x] - uy;
                if (d >= -0.08f) {
                    final float ho = ht0[x];
                    final float up = d > 0f ? d : 0f;
                    final float v = ss(d, -0.08f, 1f / 0.092f)
                            * (bd0[x] * ray0[x] + hk0[x] * ho) * vsc0[x];
                    if (v > 0f) {
                        final float kk = smoothstep(lo0[x], hi0[x], up);
                        final float kc = 0.35f * ho;
                        final float tr = aR + dabR * kk, tg = aG + dabG * kk, tb = aB + dabB * kk;
                        float lr = (tr + (cR - tr) * kc) * v;
                        float lg = (tg + (cG - tg) * kc) * v;
                        float lb = (tb + (cB - tb) * kc) * v;
                        if (lr > 1f) lr = 1f;
                        if (lg > 1f) lg = 1f;
                        if (lb > 1f) lb = 1f;
                        // 原版 screen：永不越过白，已经亮处加得轻
                        oR += lr - oR * lr;
                        oG += lg - oG * lg;
                        oB += lb - oB * lb;
                    }
                }
                // 近帷幕（n=0）
                d = hem1[x] - uy;
                if (d >= -0.08f) {
                    final float ho = ht1[x];
                    final float up = d > 0f ? d : 0f;
                    final float v = ss(d, -0.08f, 1f / 0.092f)
                            * (bd1[x] * ray1[x] + hk1[x] * ho) * vsc1[x];
                    if (v > 0f) {
                        final float kk = smoothstep(lo1[x], hi1[x], up);
                        final float kc = 0.35f * ho;
                        final float tr = aR + dabR * kk, tg = aG + dabG * kk, tb = aB + dabB * kk;
                        float lr = (tr + (cR - tr) * kc) * v;
                        float lg = (tg + (cG - tg) * kc) * v;
                        float lb = (tb + (cB - tb) * kc) * v;
                        if (lr > 1f) lr = 1f;
                        if (lg > 1f) lg = 1f;
                        if (lb > 1f) lb = 1f;
                        oR += lr - oR * lr;
                        oG += lg - oG * lg;
                        oB += lb - oB * lb;
                    }
                }
                // 山脊：地平线上一条噪声曲线，压到深处色 ×0.4
                final float kh = ss(uy - hill[x], 0f, 200f);
                oR += (hillR - oR) * kh;
                oG += (hillG - oG) * kh;
                oB += (hillB - oB) * kh;
                final int so = srow + x * 3;
                skyBuf[so] = oR;
                skyBuf[so + 1] = oG;
                skyBuf[so + 2] = oB;
                out[row + x] = 0xFF000000 | (clampByte(oR * 255f) << 16)
                        | (clampByte(oG * 255f) << 8) | clampByte(oB * 255f);
            }
            // 逐行递推纵向衰减（up 随 y 下降而变小，所以行间是等比放大，封顶 1）
            for (int x = 0; x < w; x++) {
                if ((bd0[x] *= br0[x]) > 1f) bd0[x] = 1f;
                if ((bd1[x] *= br1[x]) > 1f) bd1[x] = 1f;
                if ((ht0[x] *= hotRatio) > 1f) ht0[x] = 1f;
                if ((ht1[x] *= hotRatio) > 1f) ht1[x] = 1f;
            }
        }

        // ---- 湖面：天空倒影，越近拉伸越大、越暗，涟漪扰动 ----
        for (int y = rowsSky; y < h; y++) {
            final float uy = (y + 0.5f) * invH;
            final float depth = (uy - HORIZON) / (1f - HORIZON);
            final float dim = 0.85f - 0.35f * depth;
            final int row = y * w;
            for (int x = 0; x < w; x++) {
                final float sx = (x + 0.5f) * invW * aspect;
                final float wob = noise(sx * 16f, uy * 90f - t * 0.5f) - 0.5f;
                final float sx2 = sx + 0.01f * wob * depth;
                final float sy2 = HORIZON - (uy - HORIZON) * 2.3f - 0.035f * wob * (0.3f + depth);
                // 天空缓存双线性采样
                final float cxf = sx2 / aspect * w - 0.5f;
                final float ryf = sy2 * h - 0.5f;
                int x0 = (int) cxf;
                if (x0 < 0) x0 = 0;
                else if (x0 > w - 1) x0 = w - 1;
                int y0 = (int) ryf;
                if (y0 < 0) y0 = 0;
                else if (y0 > rowsSky - 1) y0 = rowsSky - 1;
                final int x1 = x0 + 1 < w ? x0 + 1 : x0;
                final int y1 = y0 + 1 < rowsSky ? y0 + 1 : y0;
                float fx = cxf - x0;
                if (fx < 0f) fx = 0f;
                else if (fx > 1f) fx = 1f;
                float fy = ryf - y0;
                if (fy < 0f) fy = 0f;
                else if (fy > 1f) fy = 1f;
                final int i00 = (y0 * w + x0) * 3, i10 = (y0 * w + x1) * 3;
                final int i01 = (y1 * w + x0) * 3, i11 = (y1 * w + x1) * 3;
                final float w00 = (1f - fx) * (1f - fy), w10 = fx * (1f - fy);
                final float w01 = (1f - fx) * fy, w11 = fx * fy;
                final float sr = skyBuf[i00] * w00 + skyBuf[i10] * w10
                        + skyBuf[i01] * w01 + skyBuf[i11] * w11;
                final float sg = skyBuf[i00 + 1] * w00 + skyBuf[i10 + 1] * w10
                        + skyBuf[i01 + 1] * w01 + skyBuf[i11 + 1] * w11;
                final float sb = skyBuf[i00 + 2] * w00 + skyBuf[i10 + 2] * w10
                        + skyBuf[i01 + 2] * w01 + skyBuf[i11 + 2] * w11;
                float r = sr * dim + addR;
                float g = sg * dim + addG;
                float bl = sb * dim + addB;
                // 光落在涟漪上
                final float rip = 0.05f * smoothstep(0.7f, 0.9f,
                        noise(sx * 9f, uy * 160f + t * 0.4f)) * (1f - depth);
                r += aR * rip;
                g += aG * rip;
                bl += aB * rip;
                out[row + x] = 0xFF000000 | (clampByte(r * 255f) << 16)
                        | (clampByte(g * 255f) << 8) | clampByte(bl * 255f);
            }
        }
    }

    /** smoothstep，区间一端固定时用预先取好的倒数（等价于 (v-a)/(b-a)） */
    private static float ss(float v, float a, float inv) {
        if (v <= a) return 0f;
        final float t = (v - a) * inv;
        if (t >= 1f) return 1f;
        return t * t * (3f - 2f * t);
    }

    private void ensureSkyBuf(int w, int rows) {
        if (skyBuf != null && skyW == w && skyRows == rows) return;
        skyBuf = new float[w * rows * 3];
        skyW = w;
        skyRows = rows;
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
