package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import com.jingxin.jingxinmusic.util.PerfProfile;

/**
 * 深海动态背景（移植 Cloudy deepSource → Canvas 逐像素 + 视口原始像素浮游颗粒叠加）
 *
 * 原版位置：internal/app/backdrop_scenes.go 的 deepSource（场景 id "deep"，标签「深海」，
 * stars 0、drops 无），调色走 sceneColors 的 deep 分支（deep v0.16 / A v0.75 /
 * B 色相 -12° v0.95 / C 近白）。节奏与包络走基类 BackdropViewBase（同原版 backdropCache.step）。
 *
 * 画面结构：
 * - 柔波：q = uv + 两个极慢正弦位移（0.012/0.008），水面整体缓慢起伏
 * - 水色：表层 mix(A·0.4, Deep·0.7)，随 q.y 渐暗，深处再压到 Deep·0.2
 * - 光柱：光源在画面外正上方（0.3·aspect, -1.2），三档噪声按角度 ang = rel.x/rel.y 叠出
 *   宽窄不一的绳状光束，smoothstep 阈值随低音下移（Bass 越强光柱越粗），reach 沿深度衰减，
 *   wisp 用 fbm 让光柱边缘飘动
 * - 水面微光：两层噪声相乘的高光，只出现在近水面（q.y<0.35）
 * - 浮游颗粒：三层（cell = 视口高/34、/20、/9），各自沉降速度与横向摆动，
 *   朝向光柱处更亮（lit = 0.25 + 1.3·light + 0.5·reach）——原版逐像素 snow()，
 *   这里按视口原始像素画 sprite（细颗粒在小画布放大后会糊成一片）
 * - 暗角 (0.45,0.3) · (1,1.1) 与胶片颗粒，同原版
 *
 * 性能结构：
 * - 柔波位移按行/列预生成（q.x 只跟 y 有关、q.y 只跟 x 有关）；
 * - 逐像素只剩三档角度噪声 + 一次 fbm（低端 4 层）+ 两次 exp，低端画布 div=10；
 * - 颗粒层只遍历格点，绘制前按需算一次 light，成本随颗粒数（约 300）而非像素数。
 *
 * 调色板跟随封面主色（与其它皮肤一致）；灰封面兜底原版场景海水色 RGB(24,120,210)。
 */
public class DeepBackdropView extends BackdropViewBase {

    /** 胶片颗粒（原版 grain，压暗部色带） */
    private static final float GRAIN = 0.008f;
    /** 浮游颗粒 sprite 半宽 = 3·rad（exp(-9) 已可忽略） */
    private static final float SPRITE_SPAN = 3f;

    // ===== 浮游颗粒三层（原版 snow 参数）=====
    private static final int LAYERS = 3;
    private static final float[] CELL_DIV = {34f, 20f, 9f};
    private static final float[] DENSE = {0.5f, 0.4f, 0.35f};
    private static final float[] RAD_K = {0.0016f, 0.0028f, 0.009f};
    private static final float[] SINK_K = {0.006f, 0.011f, 0.018f};
    private static final float[] DRIFT_MUL = {1f, 1.6f, 2.4f};
    private static final float[] WEIGHT = {0.22f, 0.36f, 0.1f};
    private static final int[] SEED = {3, 7, 11};

    private int deepColor, colorA, colorB, colorC;
    private float dR, dG, dB, aR, aG, aB, bR, bG, bB, cR, cG, cB;
    private float mBCr, mBCg, mBCb;

    // ===== 每帧行/列预生成 =====
    private float[] rowWobX;   // q.x 的竖向位移（0.012·sin(t·0.21 + y·3)）
    private float[] colWobY;   // q.y 的横向位移（0.008·sin(t·0.17 + x·2.6)）
    private int wobW, wobH;

    // ===== 暗角 LUT =====
    private float[] glowLut;
    private int glowW, glowH;
    private boolean glowNight;

    // ===== 颗粒 sprite（C 色染色，换色重生成）=====
    private static final int SPRITE = 32;
    private final Paint snowPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF snowDst = new RectF();
    private Bitmap snowSprite;
    private int snowTint;
    /** 光柱亮度三件套（light/reach/shaft）复用缓冲 */
    private final float[] lt = new float[3];

    public DeepBackdropView(Context context, SpectrumView spectrum) {
        super(context, spectrum);
        recomputeColors();
    }

    @Override
    protected int div() {
        return PerfProfile.deepDiv();
    }

    // ===== 取色（原版 deep 分支；灰封面兜底场景海水色）=====

    /** 深处色/页面底色：夜间同原版 v0.16；白天浅海 */
    public static int deepOf(int dominant, boolean night) {
        float[] hs = palette(dominant);
        return night
                ? hsvColor(hs[0], hs[1], 0.16f)
                : hsvColor(hs[0], hs[1] * 0.5f, 0.62f);
    }

    /** 有效色相/饱和：原版抬升（×1.3 钳 0.6~0.85），灰封面用场景自带海水色 RGB(24,120,210) */
    private static float[] palette(int dominant) {
        if (dominant == 0 || dominant == -1) return new float[]{209f, 0.85f};
        float[] hs = hueSat(dominant);
        if (hs[1] <= 0.12f) return new float[]{209f, 0.85f};
        return new float[]{hs[0], Math.min(Math.max(hs[1] * 1.3f, 0.6f), 0.85f)};
    }

    @Override
    protected boolean recomputeColors() {
        float[] hs = palette(dominant);
        float h = hs[0], s = hs[1];
        int nd = deepOf(dominant, night);
        int na, nb, nc;
        if (night) {
            // 原版：A= hsv(h, s, 0.75)，B= hsv(h-12, s·0.55, 0.95)，C= hsv(h, s·0.22, 1)
            na = hsvColor(h, s, 0.75f);
            nb = hsvColor(turnHue(h, -12f), s * 0.55f, 0.95f);
            nc = hsvColor(h, s * 0.22f, 1f);
        } else {
            // 白天浅海：水色提亮、光柱转近白
            na = hsvColor(h, s * 0.55f, 0.94f);
            nb = hsvColor(turnHue(h, -12f), s * 0.4f, 0.98f);
            nc = hsvColor(h, s * 0.12f, 1f);
        }
        boolean changed = nd != deepColor || na != colorA || nb != colorB || nc != colorC;
        if (!changed) return false;
        deepColor = nd;
        colorA = na;
        colorB = nb;
        colorC = nc;
        return true;
    }

    /** 色相环内偏移（原版 turnHue） */
    private static float turnHue(float h, float d) {
        h += d;
        while (h < 0f) h += 360f;
        while (h >= 360f) h -= 360f;
        return h;
    }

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
        mBCr = bR + (cR - bR) * 0.35f;
        mBCg = bG + (cG - bG) * 0.35f;
        mBCb = bB + (cB - bB) * 0.35f;
        if (snowSprite == null || snowTint != colorC) {
            snowTint = colorC;
            buildSnowSprite();
        }
    }

    // ===== 浮游颗粒 sprite =====

    /** 径向 exp(-d²)（d 以 rad 为单位）的白色颗粒，RGB 取 C 色 */
    private void buildSnowSprite() {
        int[] p = new int[SPRITE * SPRITE];
        float half = SPRITE / 2f;
        for (int y = 0; y < SPRITE; y++) {
            float v = (y + 0.5f - half) / half * SPRITE_SPAN;
            for (int x = 0; x < SPRITE; x++) {
                float u = (x + 0.5f - half) / half * SPRITE_SPAN;
                int a = (int) (255 * Math.exp(-(u * u + v * v)) + 0.5f);
                if (a > 255) a = 255;
                p[y * SPRITE + x] = (a << 24)
                        | (clampByte(a * cR) << 16)
                        | (clampByte(a * cG) << 8)
                        | clampByte(a * cB);
            }
        }
        if (snowSprite != null) snowSprite.recycle();
        snowSprite = Bitmap.createBitmap(SPRITE, SPRITE, Bitmap.Config.ARGB_8888);
        snowSprite.setPixels(p, 0, SPRITE, 0, 0, SPRITE, SPRITE);
    }

    // ===== 柔波位移表 =====

    private void buildWobble(int w, int h, float t) {
        if (rowWobX == null || wobH != h) {
            wobH = h;
            rowWobX = new float[h];
        }
        if (colWobY == null || wobW != w) {
            wobW = w;
            colWobY = new float[w];
        }
        final float invH = 1f / h, invW = 1f / w;
        for (int y = 0; y < h; y++) {
            rowWobX[y] = 0.012f * (float) Math.sin(t * 0.21f + (y + 0.5f) * invH * 3f);
        }
        for (int x = 0; x < w; x++) {
            colWobY[x] = 0.008f * (float) Math.sin(t * 0.17f + (x + 0.5f) * invW * 2.6f);
        }
    }

    // ===== 光柱亮度（逐像素与颗粒共用）=====

    /** light 与 reach 打包进 out[0]/out[1]（避免每像素分配） */
    private void lightAt(float qx, float qy, float aspect, float t,
                         float shaftLo, float reachK, float[] out) {
        final float relX = qx * aspect - 0.3f * aspect;
        final float relY = qy + 1.2f;
        final float ang = relX / relY;
        final float dist = (float) Math.sqrt(relX * relX + relY * relY);
        float n1 = noise(ang * 13f + t * 0.05f, t * 0.07f);
        float n2 = noise(ang * 34f - t * 0.08f, t * 0.11f + 4f);
        float n3 = noise(ang * 5.5f + 9f, t * 0.04f);
        float shaft = smoothstep(shaftLo, 0.85f, 0.5f * n1 + 0.25f * n2 + 0.35f * n3);
        float reach = (float) Math.exp(-qy * reachK);
        float wisp = 0.65f + 0.35f * fbm(ang * 10f, dist * 2f - t * 0.05f);
        out[0] = shaft * reach * wisp;
        out[1] = reach;
        out[2] = shaft;
    }

    // ===== 渲染 =====

    @Override
    protected void render(int[] px, int w, int h, float t, float bass) {
        final float aspect = (float) w / h;
        final float bassK = Math.min(bass, 1f);
        deriveColors();
        buildWobble(w, h, t);
        ensureGlow(w, h);

        final float invW = 1f / w, invH = 1f / h;
        // 水色分层强度：夜间沿用原版比例，白天整体提亮
        final float baseA = night ? 0.4f : 0.55f;
        final float baseD = night ? 0.7f : 0.8f;
        final float farD = night ? 0.2f : 0.45f;
        final float shaftLo = 0.42f - 0.08f * bassK;
        final float reachK = 2.1f - 0.5f * bassK;
        final float shaftK = 0.3f + 0.3f * bassK;
        final float glowK = (night ? 0.16f : 0.1f) * (0.8f + 0.4f * bassK);

        for (int y = 0; y < h; y++) {
            final float uvy = (y + 0.5f) * invH;
            final float rowWob = rowWobX[y];
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float uvx = (x + 0.5f) * invW;
                final float qx = uvx + rowWob;
                final float qy = uvy + colWobY[x];
                // 水色
                final float s1 = smoothstep(0f, 0.6f, qy);
                final float s2 = smoothstep(0.45f, 1.05f, qy);
                float r = aR * baseA + (dR * baseD - aR * baseA) * s1;
                float g = aG * baseA + (dG * baseD - aG * baseA) * s1;
                float b = aB * baseA + (dB * baseD - aB * baseA) * s1;
                final float fd = dR * farD, fg = dG * farD, fb = dB * farD;
                r += (fd - r) * s2;
                g += (fg - g) * s2;
                b += (fb - b) * s2;
                // 光柱
                lightAt(qx, qy, aspect, t, shaftLo, reachK, lt);
                final float light = lt[0];
                final float reach = lt[1];
                final float lk = light * shaftK;
                r += mBCr * lk;
                g += mBCg * lk;
                b += mBCb * lk;
                // 表层主色辉光
                final float glow = glowK * (float) Math.exp(-qy * 3.2f);
                r += aR * glow;
                g += aG * glow;
                b += aB * glow;
                // 水面微光
                if (qy < 0.35f) {
                    final float ca = noise(qx * aspect * 9f + t * 0.3f, qy * 5f + t * 0.12f)
                            * noise(qx * aspect * 7f - t * 0.22f, qy * 6f + t * 0.1f);
                    final float shim = smoothstep(0.3f, 0.6f, ca) * 0.1f
                            * (1f - smoothstep(0f, 0.35f, qy));
                    r += cR * shim;
                    g += cG * shim;
                    b += cB * shim;
                }
                // 暗角 + 颗粒
                final float glowF = glowLut[base + x];
                final float gr = (hash(x + 71, y + 33) - 0.5f) * GRAIN;
                px[base + x] = 0xFF000000
                        | (clampByte((r * glowF + gr) * 255f) << 16)
                        | (clampByte((g * glowF + gr) * 255f) << 8)
                        | clampByte((b * glowF + gr) * 255f);
            }
        }
    }

    /** 四角暗角 LUT（原式 length((uv-(0.45,0.3))·(1,1.1))，1.05-0.4·smoothstep(0.3,1.0,g)） */
    private void ensureGlow(int w, int h) {
        if (glowLut != null && glowW == w && glowH == h && glowNight == night) return;
        if (glowLut == null || glowLut.length != w * h) glowLut = new float[w * h];
        glowW = w;
        glowH = h;
        glowNight = night;
        final float glowBase = night ? 1.05f : 1.03f;
        final float glowAmt = night ? 0.4f : 0.16f;
        for (int y = 0; y < h; y++) {
            final float gy = ((y + 0.5f) / h - 0.3f) * 1.1f;
            final int base = y * w;
            for (int x = 0; x < w; x++) {
                final float gx = (x + 0.5f) / w - 0.45f;
                final float gl = (float) Math.sqrt(gx * gx + gy * gy);
                glowLut[base + x] = glowBase - glowAmt * smoothstep(0.3f, 1.0f, gl);
            }
        }
    }

    private float fbm(float x, float y) {
        float v = 0, amp = 0.5f;
        for (int i = 0, n = PerfProfile.fbmOctaves(); i < n; i++) {
            v += amp * noise(x, y);
            x = x * 2.03f + 1.7f;
            y = y * 2.03f + 9.2f;
            amp *= 0.5f;
        }
        return v;
    }

    // ===== 浮游颗粒（视口原始像素叠加层，原版 snow 三层）=====

    @Override
    protected void onOverlay(Canvas c) {
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || snowSprite == null) return;
        final float t = drift;
        final float bassK = Math.min(bass, 1f);
        final float aspect = (float) w / h;
        final float shaftLo = 0.42f - 0.08f * bassK;
        final float reachK = 2.1f - 0.5f * bassK;
        final float dayK = night ? 1f : 0.35f;
        final float denseMul = PerfProfile.lowEnd() ? 0.7f : 1f;
        final float drift0 = h * 0.02f * (float) Math.sin(t * 0.13f);

        for (int li = 0; li < LAYERS; li++) {
            final float cell = h / CELL_DIV[li];
            if (cell < 4f) continue;
            final float dense = DENSE[li] * denseMul;
            final float rad = Math.max(h * RAD_K[li], 0.7f);
            final float half = rad * SPRITE_SPAN;
            final float offX = drift0 * DRIFT_MUL[li];
            final float offY = -t * h * SINK_K[li];
            final int seed = SEED[li], seedY = Math.round(seed * 1.7f);

            final float spx0 = (0f + offX) / cell, spx1 = (w + offX) / cell;
            final float spy0 = (0f + offY) / cell, spy1 = (h + offY) / cell;
            final int ix0 = (int) Math.floor(spx0) - 1, ix1 = (int) Math.floor(spx1) + 1;
            final int iy0 = (int) Math.floor(spy0) - 1, iy1 = (int) Math.floor(spy1) + 1;

            for (int iy = iy0; iy <= iy1; iy++) {
                for (int ix = ix0; ix <= ix1; ix++) {
                    final float h0 = hash(ix + seed, iy + seedY);
                    if (h0 > dense) continue;
                    // 颗粒在格内的位置 + 各自的慢摆（原版 snow 的 at 抖动）
                    float atx = hash(ix + seed + 13, iy + seedY + 29) * 0.6f + 0.2f;
                    float aty = hash(ix + seed + 81, iy + seedY + 43) * 0.6f + 0.2f;
                    atx += 0.1f * (float) Math.sin(t * (0.3f + h0) + h0 * 40f);
                    aty += 0.1f * (float) Math.cos(t * (0.25f + 0.5f * h0) + h0 * 17f);
                    final float sx = (ix + atx) * cell - offX;
                    final float sy = (iy + aty) * cell - offY;
                    if (sx < -half || sx > w + half || sy < -half || sy > h + half) continue;
                    // 光柱处的颗粒更亮（原版 lit）；颗粒位置先回到未扰动的 uv 再算柔波
                    final float uvx = sx / w, uvy = sy / h;
                    final float qx = uvx + 0.012f * (float) Math.sin(t * 0.21f + uvy * 3f);
                    final float qy = uvy + 0.008f * (float) Math.sin(t * 0.17f + uvx * 2.6f);
                    lightAt(qx, qy, aspect, t, shaftLo, reachK, lt);
                    final float lit = 0.25f + 1.3f * lt[0] + 0.5f * lt[1];
                    float a = 255f * (0.4f + 0.6f * hash(ix + seed + 57, iy + seedY + 9))
                            * lit * WEIGHT[li] * dayK;
                    if (a < 3f) continue;
                    if (a > 255f) a = 255f;
                    snowPaint.setAlpha((int) a);
                    snowDst.set(sx - half, sy - half, sx + half, sy + half);
                    c.drawBitmap(snowSprite, null, snowDst, snowPaint);
                }
            }
        }
    }
}
