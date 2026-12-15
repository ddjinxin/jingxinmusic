package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

/**
 * 烟雾动态背景（严格移植 Cloudy fog shader → Canvas 绘制）
 *
 * 原版位置：internal/app/backdrop.go 的 fogSource 与 fogColors；
 * 节奏与包络原版：backdropCache.step（漂移缓入缓停）、silkSwell（低音起伏）。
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
 * - 30fps 帧链；暂停时漂移缓停、画布定格；宿主退后台即停帧
 * - 切歌封面色变化时旧画布 700ms 三次缓出淡出
 * - 调色板分日夜：夜间为原版暗调（deep v=0.3 / fog v=0.72）；白天同色相提亮
 *   （deep v=0.78 / fog v=0.97）并收弱暗角，黑色播放键与深色文字才清楚
 */
public class FogBackdropView extends View {

    private static final long FRAME_MS = 33;
    private static final long FADE_MS = 700;
    private static final int DIV = 8;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable frame = this::onFrame;

    // 浮尘：按视口原始像素单独画一层（同 Cloudy 星星层做法），不受小画布放大影响
    private static final int DUST_SPRITE = 24;
    private static final float DUST_SIGMA = 6f;
    private final Paint dustPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dustDst = new RectF();
    private Bitmap dustSprite;

    private final SpectrumView spectrum;
    private Bitmap canvas, before;
    private int[] px;
    private int cw, ch;
    private int deep, fog;
    private int dominant = -1;
    /** 日夜：决定调色板（夜间=Cloudy 暗调；白天=同色相提亮，黑键黑字才压得住） */
    private boolean night = true;
    private float drift, speed, bass;
    private boolean playing, hostResumed = true, animating;
    private long lastNs, fadeStart = -1;

    public FogBackdropView(Context context, SpectrumView spectrum) {
        super(context);
        this.spectrum = spectrum;
        deep = deepOf(dominant, night);
        fog = fogOf(dominant, night);
    }

    // ===== 取色（原版 fogColors；白天另做亮调）=====

    /** 深处色：夜间同原版（色相不变，饱和钳 0.6~0.85，明度 0.3）；白天同色相提亮，明度 0.80 */
    public static int deepOf(int dominant, boolean night) {
        return fogShade(dominant, night, true);
    }

    /** 雾色：夜间同原版（饱和 ×0.6，明度 0.72）；白天近白，明度 0.98 */
    public static int fogOf(int dominant, boolean night) {
        return fogShade(dominant, night, false);
    }

    private static int fogShade(int dominant, boolean night, boolean deepSide) {
        float r = 0, g = 0, b = 0;
        if (dominant != 0 && dominant != -1) {
            r = ((dominant >> 16) & 0xFF) / 255f;
            g = ((dominant >> 8) & 0xFF) / 255f;
            b = (dominant & 0xFF) / 255f;
        }
        float mx = Math.max(r, Math.max(g, b));
        float mn = Math.min(r, Math.min(g, b));
        float s = mx <= 0f ? 0f : (mx - mn) / mx;
        float d = mx - mn;
        float h;
        if (d == 0 || mx <= 0f) h = 0;
        else if (mx == r) h = mod6((g - b) / d) * 60f;
        else if (mx == g) h = ((b - r) / d + 2f) * 60f;
        else h = ((r - g) / d + 4f) * 60f;
        if (h < 0) h += 360f;
        // 灰封面保持灰（原版：s 小于 0.12 不抬饱和）
        if (s > 0.12f) s = Math.min(Math.max(s * 1.3f, 0.6f), 0.85f);
        // 夜间：原版配色上整体压暗一档半（deep 0.30→0.234、fog 0.72→0.576）
        if (night) return deepSide ? hsvColor(h, s, 0.234f) : hsvColor(h, s * 0.6f, 0.576f);
        // 白天：整体亮调 —— 深处是封面色相的浅渗，雾近白；黑键/黑字在上面才清晥
        return deepSide ? hsvColor(h, s * 0.55f, 0.78f) : hsvColor(h, s * 0.18f, 0.97f);
    }

    private static float mod6(float v) {
        float m = v - (float) Math.floor(v / 6f) * 6f;
        return m < 0 ? m + 6f : m;
    }

    private static int hsvColor(float h, float s, float v) {
        float c = v * s;
        float x = c * (1f - Math.abs(mod6(h / 60f) % 2f - 1f));
        float r = 0, g = 0, b = 0;
        if (h < 60) { r = c; g = x; }
        else if (h < 120) { r = x; g = c; }
        else if (h < 180) { g = c; b = x; }
        else if (h < 240) { g = x; b = c; }
        else if (h < 300) { r = x; b = c; }
        else { r = c; b = x; }
        float m = v - c;
        return 0xFF000000
                | (byte255(r + m) << 16) | (byte255(g + m) << 8) | byte255(b + m);
    }

    private static int byte255(float v) {
        int i = (int) (v * 255f + 0.5f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    // ===== 对外控制 =====

    /** 设置首页渐变染色色（ThemeColors.getDominantColor；换色时旧画布淡出） */
    public void setDominant(int d) {
        if (d == dominant && deep != 0) {
            // 同色重申：仍按当前日夜重算一次（日夜可能在外部已切）
            applyColors();
            return;
        }
        dominant = d;
        applyColors();
        // 暂停态也要按新色重画一帧（原版换色即重绘，与是否在动无关）
        if (!animating) {
            if (playing && hostResumed) startAnim();
            else drawFrame();
        }
        invalidate();
    }

    /** 日夜切换：换调色板并重绘（白天提亮，夜间回 Cloudy 暗调） */
    public void setNight(boolean n) {
        if (night == n) return;
        night = n;
        setDominant(dominant);
    }

    private void applyColors() {
        int nd = deepOf(dominant, night), nf = fogOf(dominant, night);
        if (nd == deep && nf == fog) return;
        if (canvas != null) {
            if (before != null) before.recycle();
            before = Bitmap.createBitmap(canvas);
            fadeStart = System.currentTimeMillis();
        }
        deep = nd;
        fog = nf;
    }

    /** 播放状态：开播缓起，暂停时漂移自行缓停（原版 glides to a stop） */
    public void setPlaying(boolean p) {
        if (playing == p) return;
        playing = p;
        if (p) startAnim();
        else if (!animating) invalidate();
    }

    /** 宿主生命周期闸门（车机退后台挂起帧链，幂等）。
     *  乐酷悬浮态例外：Activity 被推后台、内容视图却挂在可见的覆盖窗口里，
     *  此时不能停帧；悬浮建立晚于 onStop（先开乐酷再进悬浮）也要能重新启帧 */
    public void setHostResumed(boolean resumed) {
        hostResumed = resumed;
        if (resumed || frameGate()) startAnim();
        else {
            stopAnim();
            bass = 0;
            speed = 0;
        }
    }

    /** 帧闸门：前台，或乐酷悬浮态（Activity 后台但视图在可见覆盖窗里） */
    private boolean frameGate() {
        return hostResumed || com.jingxin.jingxinmusic.floatwindow.LecoFloatManager
                .getInstance().isFloating();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // 视图被搬进悬浮覆盖窗/回到可见时主动补启帧链（setHostResumed 不会再来）
        if (visibility == VISIBLE) startAnim();
    }

    private void startAnim() {
        if (animating || !playing || !frameGate()) return;
        animating = true;
        lastNs = 0;
        handler.post(frame);
    }

    private void stopAnim() {
        animating = false;
        handler.removeCallbacks(frame);
    }

    // ===== 帧循环（原版 backdropCache.step + silkSwell）=====

    private void onFrame() {
        if (!animating) return;
        long now = System.nanoTime();
        float dt = lastNs == 0 ? 1f / 30 : (now - lastNs) / 1e9f;
        lastNs = now;
        if (dt > 0.2f) dt = 1f / 30;
        // 漂移缓入缓停
        float to = playing ? 1f : 0f;
        speed += (to - speed) * Math.min(1f, 2.5f * dt);
        if (Math.abs(to - speed) < 0.005f) speed = to;
        drift += speed * dt;
        // 低音起伏：上行 0.45s、回落 1.4s
        float raw = playing && spectrum != null ? spectrum.getBassLevel() : 0f;
        float tau = raw > bass ? 0.45f : 1.4f;
        bass += (raw - bass) * (1f - (float) Math.exp(-dt / tau));
        drawFrame();
        invalidate();
        if (speed > 0f || bass > 0.002f) handler.postDelayed(frame, FRAME_MS);
        else {
            animating = false;
            lastNs = 0;
            bass = 0;
        }
    }

    private void drawFrame() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        // 小画布宽按视口真实宽高比反推：避免取整后长宽缩放比不一致（竖屏/悬浮小窗被拉宽）
        int nh = Math.max(16, h / DIV);
        int nw = Math.max(16, Math.round(nh * (float) w / h));
        if (canvas == null || cw != nw || ch != nh) {
            if (canvas != null) canvas.recycle();
            if (before != null) before.recycle();
            before = null;
            fadeStart = -1;
            canvas = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888);
            px = new int[nw * nh];
            cw = nw;
            ch = nh;
        }
        renderNoise();
        canvas.setPixels(px, 0, cw, 0, 0, cw, ch);
    }

    // ===== 雾体（逐像素，原版 fogSource）=====

    private void renderNoise() {
        final float t = drift, b = Math.min(bass, 1f);
        final float rise = t * 0.1f;
        final float scale = 2.4f / ch;
        final int dr = (deep >> 16) & 0xFF, dg = (deep >> 8) & 0xFF, db = deep & 0xFF;
        final int fr = (fog >> 16) & 0xFF, fg = (fog >> 8) & 0xFF, fb = fog & 0xFF;
        final float lo = 0.3f - 0.06f * b;
        // 暗角强度分日夜：白天背景本来就亮，同样乘 0.55 会把四角压灰、黑键反而变浑
        final float glowBase = night ? 1.08f : 1.03f;
        final float glowAmt = night ? 0.45f : 0.16f;
        for (int y = 0; y < ch; y++) {
            final float py = (y + 0.5f) * scale;
            final float uvy = (y + 0.5f) / ch;
            // 纵向权重：略高于中线最浓，顶端与底部控件处变稀
            final float m = smoothstep(-0.1f, 0.4f, uvy) * (1f - 0.5f * smoothstep(0.65f, 1f, uvy));
            final float gy = (uvy - 0.42f) * 1.25f;
            final int base = y * cw;
            for (int x = 0; x < cw; x++) {
                final float pxx = (x + 0.5f) * scale;
                // 两层扭曲噪声
                final float qx = fbm(pxx, py + rise + t * 0.04f);
                final float qy = fbm(pxx + 5.2f - t * 0.05f, py + rise + 1.3f);
                final float f = fbm(pxx + 0.9f * qx, py + rise + 0.9f * qy);
                // 大团
                final float bank = fbm(pxx * 0.45f + 3.7f, py * 0.45f + rise * 0.6f);
                final float cloud = smoothstep(lo, 0.78f, f)
                        * (0.45f + 0.75f * smoothstep(0.3f, 0.65f, bank));
                final float k = Math.min(cloud * m * (0.85f + 0.35f * b), 1f);
                float r = dr + (fr - dr) * k;
                float g = dg + (fg - dg) * k;
                float bl = db + (fb - db) * k;
                // 径向光晕，四周压暗
                final float gx = (x + 0.5f) / cw - 0.5f;
                final float gl = (float) Math.sqrt(gx * gx + gy * gy);
                final float glow = glowBase - glowAmt * smoothstep(0.2f, 0.85f, gl);
                r *= glow;
                g *= glow;
                bl *= glow;
                px[base + x] = 0xFF000000 | (byte255(r / 255f) << 16)
                        | (byte255(g / 255f) << 8) | byte255(bl / 255f);
            }
        }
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
    private void drawDust(Canvas c) {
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

    // ===== 噪声（原版 hash / noise / fbm）=====

    private static float hash(int x, int y) {
        int h = x * 374761393 + y * 668265263;
        h ^= h >>> 13;
        h *= 1274126177;
        h ^= h >>> 16;
        return (h & 0x7fffffff) / 2147483648f;
    }

    private static float noise(float x, float y) {
        int xi = (int) Math.floor(x), yi = (int) Math.floor(y);
        float fx = x - xi, fy = y - yi;
        float u = fx * fx * (3 - 2 * fx), v = fy * fy * (3 - 2 * fy);
        float a = hash(xi, yi), b2 = hash(xi + 1, yi), c = hash(xi, yi + 1), d = hash(xi + 1, yi + 1);
        return lerp(lerp(a, b2, u), lerp(c, d, u), v);
    }

    private static float fbm(float x, float y) {
        float v = 0, amp = 0.5f;
        for (int i = 0; i < 5; i++) {
            v += amp * noise(x, y);
            x = x * 2.03f + 1.7f;
            y = y * 2.03f + 9.2f;
            amp *= 0.5f;
        }
        return v;
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smoothstep(float a, float b, float v) {
        if (v <= a) return 0;
        if (v >= b) return 1;
        float t = (v - a) / (b - a);
        return t * t * (3 - 2 * t);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (canvas == null || this.canvas == null) return;
        // 小画布放大 blit 到整个 View（原版 ImageRegion 平滑缩放同义）
        Rect dst = new Rect(0, 0, getWidth(), getHeight());
        if (before != null && fadeStart > 0) {
            long ms = System.currentTimeMillis() - fadeStart;
            if (ms >= FADE_MS) {
                before.recycle();
                before = null;
                fadeStart = -1;
            } else {
                float k = 1f - (float) Math.pow(1f - ms / (float) FADE_MS, 3);
                paint.setAlpha((int) (255 * k));
                canvas.drawBitmap(before, null, dst, paint);
                paint.setAlpha(255);
            }
        }
        canvas.drawBitmap(this.canvas, null, dst, paint);
        // 浮尘单独一层（视口原始像素）：小画布放大后尘粒会糊成团/拉成条
        drawDust(canvas);
    }
}
