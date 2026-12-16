package com.jingxin.jingxinmusic.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;

import com.jingxin.jingxinmusic.util.PerfProfile;

/**
 * 可复用星层（原版 starsOverSource 的 sprite 移植）——星空与月夜共用。
 *
 * 三层星：近密小星（44 DIP 格）/ 中星（96 DIP）/ 亮星（200 DIP，核+光晕+十字星芒，
 * 星芒 Alpha 随亮度连续爬升、光晕随低音抬升）；蓝白→琥珀按各自 warm 取色，
 * 各自频率闪烁，极缓慢转动漂移；可选流星（每 19 秒一颗）。
 *
 * 半径为原版 DIP 基准的 ~1.55 倍等移动端放大适配（原版以 ~800 高的大桌面窗口
 * 为基准，等比映射到手机/车机屏后点星仅 ~2px）。
 *
 * 可配置：地平线（以下无星、附近渐少；星空场景 1.3=全屏无截断、月夜 0.27）、
 * 圆形遮蔽区（月亮光晕内无星、光晕圈上更少；星空无、月夜有）、密度倍率、
 * 亮星 C 色混合比例、白天减淡系数。
 */
final class StarField {

    // ===== 原版分层参数（单位 DIP，按视口高/800 折算成像素）=====
    private static final float CELL_NEAR = 44f, CELL_MID = 96f, CELL_FLARE = 200f;
    private static final float RAD_NEAR = 1.25f, RAD_MID = 1.7f;
    private static final float DENSE = 0.3f, DENSE_FLARE = 0.42f;
    private static final float TURN_X = 0.35f, TURN_Y = 0.09f; // DIP/s，天球极缓转动
    private static final float SHOOT_EVERY = 19f, SHOOT_LIFE = 1f;

    private static final int WARM_SLOTS = 6;
    private static final int POINT_SPRITE = 24;
    private static final int FLARE_SPRITE = 128;
    private static final float FLARE_HALF_DIP = 34f, HALO_HALF_DIP = 56f;
    /** 亮度低于此值不画（省 drawBitmap） */
    private static final int MIN_ALPHA = 4;

    /** 未发生变化的字段缓存（sprite 生成一次） */
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final RectF dst = new RectF();
    private final Paint shootPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Bitmap[] pointSprites, flareCore, flareSpike, haloSprites, headSpriteA;

    // ===== 可配置参数 =====

    /** 密度倍率：原版场景 stars 值（星空 1.0 / 月夜 1.0 / 极光 0.75）作用于三层格子命中率与亮星层 */
    private final float denseMul;
    /** 亮星色与 C 色混合比（原版 mix(starColor, C, 0.15)） */
    private final float cMix;
    /** 流星开关（星空 true / 月夜 false） */
    private final boolean shoot;

    /**
     * @param denseMul 三层密度倍率（0~1）
     * @param cMix     亮星与场景高亮色 C 的混合比（原版 0.15；0=纯星色）
     * @param shoot    是否画流星
     */
    StarField(float denseMul, float cMix, boolean shoot) {
        this.denseMul = denseMul;
        this.cMix = cMix;
        this.shoot = shoot;
    }

    /** 空闲时预生成 sprite（可在初始化时后台调用，避免首帧卡顿；不调用也会首帧惰性生成） */
    void ensureSprites() {
        if (pointSprites != null) return;
        pointSprites = new Bitmap[WARM_SLOTS];
        flareCore = new Bitmap[WARM_SLOTS];
        flareSpike = new Bitmap[WARM_SLOTS];
        haloSprites = new Bitmap[WARM_SLOTS];
        headSpriteA = new Bitmap[1];
        for (int i = 0; i < WARM_SLOTS; i++) {
            float[] c = warmColor(i / (float) (WARM_SLOTS - 1));
            // 星点 sprite：exp(-d²·1.4)
            int[] p = new int[POINT_SPRITE * POINT_SPRITE];
            float half = POINT_SPRITE / 2f;
            for (int y = 0; y < POINT_SPRITE; y++) {
                for (int x = 0; x < POINT_SPRITE; x++) {
                    float u = (x + 0.5f - half) / half, v = (y + 0.5f - half) / half;
                    int a = (int) (255 * Math.exp(-(u * u + v * v) * 1.4f) + 0.5f);
                    if (a > 255) a = 255;
                    p[y * POINT_SPRITE + x] = (a << 24)
                            | (BackdropViewBase.clampByte(a * c[0]) << 16)
                            | (BackdropViewBase.clampByte(a * c[1]) << 8)
                            | BackdropViewBase.clampByte(a * c[2]);
                }
            }
            pointSprites[i] = bitmap(p, POINT_SPRITE);

            // 亮星：核 / 十字星芒两张（映射 ±FLARE_HALF_DIP；C 色以 0.15 混入近似）
            float[] cc = new float[]{BackdropViewBase.lerp(c[0], 1f, cMix),
                    BackdropViewBase.lerp(c[1], 1f, cMix),
                    BackdropViewBase.lerp(c[2], 1f, cMix)};
            p = new int[FLARE_SPRITE * FLARE_SPRITE];
            float fh = FLARE_SPRITE / 2f;
            for (int y = 0; y < FLARE_SPRITE; y++) {
                float dy = (y + 0.5f - fh) / fh * FLARE_HALF_DIP;
                for (int x = 0; x < FLARE_SPRITE; x++) {
                    float dx = (x + 0.5f - fh) / fh * FLARE_HALF_DIP;
                    flarePixel(p, FLARE_SPRITE, x, y, dx, dy, 1f, 0f, cc);
                }
            }
            flareCore[i] = bitmap(p, FLARE_SPRITE);
            for (int y = 0; y < FLARE_SPRITE; y++) {
                float dy = (y + 0.5f - fh) / fh * FLARE_HALF_DIP;
                for (int x = 0; x < FLARE_SPRITE; x++) {
                    float dx = (x + 0.5f - fh) / fh * FLARE_HALF_DIP;
                    flarePixel(p, FLARE_SPRITE, x, y, dx, dy, 0f, 1f, cc);
                }
            }
            flareSpike[i] = bitmap(p, FLARE_SPRITE);

            // 光晕 sprite：exp(-d·0.22)
            p = new int[FLARE_SPRITE * FLARE_SPRITE];
            for (int y = 0; y < FLARE_SPRITE; y++) {
                float dy = (y + 0.5f - fh) / fh * HALO_HALF_DIP;
                for (int x = 0; x < FLARE_SPRITE; x++) {
                    float dx = (x + 0.5f - fh) / fh * HALO_HALF_DIP;
                    int a = (int) (255 * Math.exp(-Math.sqrt(dx * dx + dy * dy) * 0.22f) + 0.5f);
                    if (a > 255) a = 255;
                    p[y * FLARE_SPRITE + x] = (a << 24)
                            | (BackdropViewBase.clampByte(a * cc[0]) << 16)
                            | (BackdropViewBase.clampByte(a * cc[1]) << 8)
                            | BackdropViewBase.clampByte(a * cc[2]);
                }
            }
            haloSprites[i] = bitmap(p, FLARE_SPRITE);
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
                        | (BackdropViewBase.clampByte(a * 0.88f) << 16)
                        | (BackdropViewBase.clampByte(a * 0.94f) << 8) | a;
            }
        }
        headSpriteA[0] = bitmap(p, POINT_SPRITE);
    }

    // ------------------------------------------------------------------
    // 说明：原版亮星色 mix(starColor, C, 0.15) 中的 C 色差异小（各场景都是近白高光），
    // 生成时以 0.15 混白近似；如需精确 C 色可在构造后调用前重生成 sprite。

    /** 画整层星（在视口原始像素 Canvas 上；调用方保证 w/h > 0）。
     *  horizon：以下无星、附近渐少（星空 1.3 = 无截断）；
     *  moonX/moonY/moonMaskR：月亮光晕遮蔽（归一化坐标；moonMaskR≤0 关闭），dist 按原版 aspect 校正 */
    void draw(Canvas c, float t, float bass, boolean night, int w, int h,
              float horizon, float moonX, float moonY, float moonMaskR, float aspect) {
        ensureSprites();
        final float scale = h / 800f;
        final float dayK = night ? 1f : 0.3f;
        drawFlare(c, w, h, scale, t, dayK, Math.min(bass, 1f), horizon, moonX, moonY, moonMaskR, aspect);
        drawLayer(c, w, h, scale, t, dayK, CELL_MID, 1.3f, RAD_MID, 1f, 5, horizon, moonX, moonY, moonMaskR, aspect);
        drawLayer(c, w, h, scale, t, dayK, CELL_NEAR, 1f, RAD_NEAR, 0.75f, 1, horizon, moonX, moonY, moonMaskR, aspect);
        if (shoot) drawShooting(c, w, h, scale, t, dayK);
    }

    // ===== 内部 =====

    /** 原版 starColor(warm)：蓝白 (0.76,0.85,1) → 琥珀 (1,0.9,0.76) */
    private static float[] warmColor(float warm) {
        float k = BackdropViewBase.smoothstep(0.35f, 0.95f, warm);
        return new float[]{0.76f + 0.24f * k, 0.85f + 0.05f * k, 1f - 0.24f * k};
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
                | (BackdropViewBase.clampByte(a * c[0]) << 16)
                | (BackdropViewBase.clampByte(a * c[1]) << 8)
                | BackdropViewBase.clampByte(a * c[2]);
    }

    private Bitmap bitmap(int[] p, int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        b.setPixels(p, 0, size, 0, 0, size, size);
        return b;
    }

    /** 地平线高度衰减 + 月亮遮蔽的乘子（原版 Fragment 中的两段 smoothstep；月亮距离按 aspect 校正） */
    private float heightMask(float sx, float sy, int w, int h,
                             float horizon, float moonX, float moonY, float moonMaskR, float aspect) {
        final float uvy = sy / h;
        float m = (1f - BackdropViewBase.smoothstep(horizon - Math.min(0.25f, horizon * 0.4f), horizon - 0.02f, uvy))
                * (1f - 0.3f * uvy);
        if (moonMaskR > 0f) {
            final float dx = (sx / w - moonX) * aspect;
            final float dy = sy / h - moonY;
            m *= BackdropViewBase.smoothstep(moonMaskR * 0.2f, moonMaskR, (float) Math.hypot(dx, dy));
        }
        return m;
    }

    /** 画一层网格星 */
    private void drawLayer(Canvas c, int w, int h, float scale, float t, float dayK,
                           float cellDip, float turnMul, float radDip, float amp, int seed,
                           float horizon, float moonX, float moonY, float moonMaskR, float aspect) {
        final float cell = cellDip * scale;
        if (cell < 2f) return;
        final float dense = DENSE * denseMul;
        final float turnX = TURN_X * turnMul * scale * t;
        final float turnY = TURN_Y * turnMul * scale * t;
        final int iy0 = Math.max(0, (int) Math.floor(turnY / cell) - 1);
        final int iy1 = (int) Math.floor((h + turnY) / cell) + 1;
        final int ix1 = (int) Math.floor((w + turnX) / cell) + 1;
        final int seedY = Math.round(seed * 1.7f);
        for (int iy = iy0; iy <= iy1; iy++) {
            for (int ix = 0; ix <= ix1; ix++) {
                final float h0 = BackdropViewBase.hash(ix + seed, iy + seedY);
                if (h0 > dense) continue;
                final float atx = BackdropViewBase.hash(ix + seed + 13, iy + seedY + 29) * 0.7f + 0.15f;
                final float aty = BackdropViewBase.hash(ix + seed + 81, iy + seedY + 43) * 0.7f + 0.15f;
                final float sx = (ix + atx) * cell - turnX;
                final float sy = (iy + aty) * cell - turnY;
                if (sy < -cell || sy > h + cell) continue;
                final float bright = BackdropViewBase.hash(ix + seed + 57, iy + seedY + 9);
                final float warm = BackdropViewBase.hash(ix + seed + 22, iy + seedY + 61);
                final float glint = 0.72f + 0.28f * (float) Math.sin(t * (0.5f + 1.6f * bright) + h0 * 90f);
                final int a = (int) (255 * (0.25f + 0.75f * bright * bright) * glint * amp * dayK
                        * heightMask(sx, sy, w, h, horizon, moonX, moonY, moonMaskR, aspect));
                if (a <= MIN_ALPHA) continue;
                float rad = radDip * scale * (0.75f + 0.5f * bright);
                if (rad < 1.2f) rad = 1.2f;
                paint.setAlpha(a > 255 ? 255 : a);
                dst.set(sx - rad, sy - rad, sx + rad, sy + rad);
                c.drawBitmap(pointSprites[(int) (warm * WARM_SLOTS) % WARM_SLOTS], null, dst, paint);
            }
        }
    }

    /** 亮星层 */
    private void drawFlare(Canvas c, int w, int h, float scale, float t, float dayK, float bass,
                           float horizon, float moonX, float moonY, float moonMaskR, float aspect) {
        final float cell = CELL_FLARE * scale;
        if (cell < 8f) return;
        final float dense = DENSE_FLARE * Math.min(denseMul, 1f);
        final float turnX = TURN_X * 1.6f * scale * t;
        final float turnY = TURN_Y * 1.6f * scale * t;
        final int iy0 = Math.max(0, (int) Math.floor(turnY / cell) - 1);
        final int iy1 = (int) Math.floor((h + turnY) / cell) + 1;
        final int ix1 = (int) Math.floor((w + turnX) / cell) + 1;
        for (int iy = iy0; iy <= iy1; iy++) {
            for (int ix = 0; ix <= ix1; ix++) {
                final float h0 = BackdropViewBase.hash(ix + 9, iy + 15);
                if (h0 > dense) continue;
                final float atx = BackdropViewBase.hash(ix + 22, iy + 44) * 0.6f + 0.2f;
                final float aty = BackdropViewBase.hash(ix + 90, iy + 58) * 0.6f + 0.2f;
                final float sx = (ix + atx) * cell - turnX;
                final float sy = (iy + aty) * cell - turnY;
                if (sy < -cell || sy > h + cell) continue;
                final float bright = BackdropViewBase.hash(ix + 66, iy + 18);
                final float warm = BackdropViewBase.hash(ix + 31, iy + 70);
                final float glint = 0.8f + 0.2f * (float) Math.sin(t * (0.4f + 1.1f * bright) + h0 * 90f);
                final float base = (0.6f + 0.4f * bright) * glint * dayK
                        * heightMask(sx, sy, w, h, horizon, moonX, moonY, moonMaskR, aspect);
                int a = (int) (255 * base);
                if (a <= MIN_ALPHA) continue;
                if (a > 255) a = 255;
                final int slot = (int) (warm * WARM_SLOTS) % WARM_SLOTS;
                int ah = (int) (255 * base * (0.1f + 0.08f * bass));
                if (ah > MIN_ALPHA) {
                    if (ah > 255) ah = 255;
                    float hh = HALO_HALF_DIP * scale;
                    paint.setAlpha(ah);
                    dst.set(sx - hh, sy - hh, sx + hh, sy + hh);
                    c.drawBitmap(haloSprites[slot], null, dst, paint);
                }
                float fh = FLARE_HALF_DIP * scale;
                paint.setAlpha(a);
                dst.set(sx - fh, sy - fh, sx + fh, sy + fh);
                c.drawBitmap(flareCore[slot], null, dst, paint);
                int as = (int) (a * BackdropViewBase.smoothstep(0.45f, 0.9f, bright));
                if (as > MIN_ALPHA) {
                    paint.setAlpha(as > 255 ? 255 : as);
                    c.drawBitmap(flareSpike[slot], null, dst, paint);
                }
            }
        }
    }

    /** 流星（原版 Shoot 分支） */
    private void drawShooting(Canvas c, int w, int h, float scale, float t, float dayK) {
        int every = (int) Math.floor(t / SHOOT_EVERY);
        float ph = t - every * SHOOT_EVERY;
        if (ph >= SHOOT_LIFE || ph < 0f) return;
        float side = BackdropViewBase.hash(every, 11) > 0.5f ? 1f : -1f;
        float dx = side * (0.8f + 0.4f * BackdropViewBase.hash(every, 7));
        float dy = 0.3f + 0.3f * BackdropViewBase.hash(every, 9);
        float inv = 1f / (float) Math.sqrt(dx * dx + dy * dy);
        dx *= inv;
        dy *= inv;
        float fromX = (0.5f - side * (0.1f + 0.25f * BackdropViewBase.hash(every, 15))) * w;
        float fromY = (0.06f + 0.3f * BackdropViewBase.hash(every, 35)) * h;
        float headX = fromX + dx * ph * 0.5f * h;
        float headY = fromY + dy * ph * 0.5f * h;
        float show = BackdropViewBase.smoothstep(0f, 0.12f, ph)
                * (1f - BackdropViewBase.smoothstep(0.55f, 1f, ph));
        if (show <= 0.01f) return;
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
            float hr = 3f * scale;
            if (hr < 2.5f) hr = 2.5f;
            int af = (int) (255 * show * dayK);
            if (af > 255) af = 255;
            paint.setAlpha(af);
            dst.set(headX - hr, headY - hr, headX + hr, headY + hr);
            c.drawBitmap(headSpriteA[0], null, dst, paint);
        }
    }
}
