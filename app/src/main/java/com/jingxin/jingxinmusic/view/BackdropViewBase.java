package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import com.jingxin.jingxinmusic.util.PerfProfile;

/**
 * 动态背景基类：帧链、漂移缓入缓停、低音包络、切色淡出、宿主闸门与日夜状态。
 *
 * 烟雾（FogBackdropView）与极光（PolarBackdropView）只实现各自的渲染核：
 * - div()：小画布分频（原版 CPU 路径 div=8，GPU 路径 div=2）
 * - render()：逐像素把一帧写进小画布
 * - onOverlay()：视口原始像素叠加层（浮尘 / 星层），小画布像素太粗画不了
 * - recomputeColors()：主色或日夜变化时重算色板
 *
 * 帧链与节奏同原版 internal/app/backdrop.go 的 backdropCache.step：
 * 30fps（低端机 20fps）、固定时基排帧、speed += (to-speed)·min(1, 2.5dt)；
 * 低音上行 0.45s、回落 1.4s 双时间常数包络（近似原版 level.step 的缓动）。
 */
public abstract class BackdropViewBase extends View {

    private static final long FADE_MS = 700;

    /** 0~255 分量换算（乘法代替逐像素除法） */
    protected static final float INV255 = 1f / 255f;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable frame = this::onFrame;

    /** 低音源（播放页喂 SpectrumView；效果页无频谱时为包装包络的适配器，可为 null） */
    protected final BassSource spectrum;
    protected Bitmap canvas, before;
    protected int[] px;
    protected int cw, ch;

    /** 首页渐变主色（ThemeColors.getDominantColor），-1 表示未取到 */
    protected int dominant = -1;
    /** 日夜：决定调色板（夜间按原版暗调；白天各自做亮色版） */
    protected boolean night = true;
    protected float drift, speed, bass;
    protected boolean playing, hostResumed = true, animating;

    private long lastNs, nextNs, fadeStart = -1;
    private final long frameNs;

    protected BackdropViewBase(Context context, BassSource spectrum) {
        super(context);
        this.spectrum = spectrum;
        PerfProfile.init(context);
        frameNs = PerfProfile.frameMs() * 1_000_000L;
    }

    /** 小画布分频：画布高 = 视口高 / div */
    protected abstract int div();

    /** 逐像素渲染一帧：把 RGB 写进 px（ARGB 不透明） */
    protected abstract void render(int[] px, int w, int h, float t, float bass);

    /** 视口原始像素叠加层（默认无） */
    protected void onOverlay(Canvas c) {
    }

    /** 主色/日夜变化后重算色板；返回 true 表示颜色真的变了（需淡出旧画布） */
    protected abstract boolean recomputeColors();

    // ===== 对外控制 =====

    /** 设置首页渐变染色色（ThemeColors.getDominantColor；换色时旧画布淡出） */
    public final void setDominant(int d) {
        boolean sameInput = (d == dominant);
        dominant = d;
        boolean changed = recomputeColors();
        if (!changed && sameInput) return;
        if (changed) fadeOld();
        // 暂停态也要按新色重画一帧（原版换色即重绘，与是否在动无关）
        if (!animating) {
            if (playing && hostResumed) startAnim();
            else drawFrame();
        }
        invalidate();
    }

    /** 日夜切换：换调色板并重绘 */
    public final void setNight(boolean n) {
        if (night == n) return;
        night = n;
        setDominant(dominant);
    }

    /** 播放状态：开播缓起，暂停时漂移自行缓停（原版 glides to a stop） */
    public final void setPlaying(boolean p) {
        if (playing == p) return;
        playing = p;
        if (p) startAnim();
        else if (!animating) invalidate();
    }

    /** 宿主生命周期闸门（退后台挂起帧链，幂等）。
     *  乐酷悬浮态例外：Activity 被推后台、内容视图却挂在可见的覆盖窗口里，
     *  此时不能停帧；悬浮建立晚于 onStop（先开乐酷再进悬浮）也要能重新启帧 */
    public final void setHostResumed(boolean resumed) {
        hostResumed = resumed;
        if (resumed || frameGate()) startAnim();
        else {
            stopAnim();
            bass = 0;
            speed = 0;
        }
    }

    /** 帧闸门：自身真可见（含祖先可见、已挂窗）＋ 前台或乐酷悬浮态。
     *  四实例里同时只有一个真正上屏，其余（另一套皮肤、另一方向）必须停帧，
     *  否则会在不可见的 Bitmap 上白算满一帧。 */
    private boolean frameGate() {
        return isShown() && (hostResumed || com.jingxin.jingxinmusic.floatwindow.LecoFloatManager
                .getInstance().isFloating());
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // 视图被搬进悬浮覆盖窗/回到可见时主动补启帧链（setHostResumed 不会再来）
        if (visibility == VISIBLE && playing) startAnim();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        // 可上屏才启帧；被藏起（换皮肤/换方向）立刻停
        if (visibility == VISIBLE) {
            if (playing) startAnim();
        } else {
            stopAnim();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (playing) startAnim();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopAnim();
    }

    private void startAnim() {
        if (animating || !playing || !frameGate()) return;
        animating = true;
        lastNs = 0;
        nextNs = System.nanoTime();
        handler.post(frame);
    }

    private void stopAnim() {
        animating = false;
        handler.removeCallbacks(frame);
    }

    // ===== 帧循环（原版 backdropCache.step）=====

    private void onFrame() {
        if (!animating) return;
        long now = System.nanoTime();
        float dt = lastNs == 0 ? frameNs / 1e9f : (now - lastNs) / 1e9f;
        lastNs = now;
        if (dt > 0.2f) dt = frameNs / 1e9f;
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
        if (speed > 0f || bass > 0.002f) {
            // 固定时基排帧：渲染耗时不再累加到间隔上（旧写法实际是 33ms + 渲染耗时，越慢越掉）
            nextNs += frameNs;
            long delay = (nextNs - System.nanoTime()) / 1_000_000L;
            if (delay < 0) {
                nextNs = System.nanoTime();
                delay = 0;
            }
            handler.postDelayed(frame, delay);
        } else {
            animating = false;
            lastNs = 0;
            bass = 0;
        }
    }

    private void drawFrame() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        // 小画布宽按视口真实宽高比反推：避免取整后长宽缩放比不一致（竖屏/悬浮小窗被拉宽）
        int nh = Math.max(16, h / div());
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
        render(px, cw, ch, drift, Math.min(bass, 1f));
        canvas.setPixels(px, 0, cw, 0, 0, cw, ch);
    }

    /** 换色：旧画布留一份，700ms 期间垫底，新画布淡入盖过 */
    private void fadeOld() {
        if (canvas == null) return;
        if (before != null) before.recycle();
        before = Bitmap.createBitmap(canvas);
        fadeStart = System.currentTimeMillis();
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
                // 旧画布全显垫底，新画布按缓入 alpha 淡入盖上去
                //（原实现把 alpha 加在垫底的旧画布上，又被不透明新画布盖住，过渡不可见）
                canvas.drawBitmap(before, null, dst, paint);
                float k = 1f - (float) Math.pow(1f - ms / (float) FADE_MS, 3);
                paint.setAlpha((int) (255 * k));
                canvas.drawBitmap(this.canvas, null, dst, paint);
                paint.setAlpha(255);
                onOverlay(canvas);
                return;
            }
        }
        canvas.drawBitmap(this.canvas, null, dst, paint);
        onOverlay(canvas);
    }

    // ===== 取色工具（原版 hsv / hsvColor）=====

    /** 色相（0~360）与饱和（0~1） */
    protected static float[] hueSat(int color) {
        float r = ((color >> 16) & 0xFF) / 255f;
        float g = ((color >> 8) & 0xFF) / 255f;
        float b = (color & 0xFF) / 255f;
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
        return new float[]{h, s};
    }

    protected static float mod6(float v) {
        float m = v - (float) Math.floor(v / 6f) * 6f;
        return m < 0 ? m + 6f : m;
    }

    protected static int hsvColor(float h, float s, float v) {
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

    protected static int byte255(float v) {
        int i = (int) (v * 255f + 0.5f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    /** 已经是 0~255 的分量裁进字节（省掉逐像素 ÷255） */
    protected static int clampByte(float v255) {
        int i = (int) (v255 + 0.5f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    // ===== 噪声（原版 hash / noise / fbm）=====

    /** 噪声格点查表：256×256 预生成（原式每个格点现算两三次乘法）。
     *  坐标范围远小于 256（烟雾最大 ~65、极光最大 ~240），不会出现可见重复。 */
    private static final float[] HASH = new float[256 * 256];

    static {
        for (int y = 0; y < 256; y++) {
            for (int x = 0; x < 256; x++) {
                int h = x * 374761393 + y * 668265263;
                h ^= h >>> 13;
                h *= 1274126177;
                h ^= h >>> 16;
                HASH[(y << 8) | x] = (h & 0x7fffffff) / 2147483648f;
            }
        }
    }

    protected static float hash(int x, int y) {
        return HASH[((y & 255) << 8) | (x & 255)];
    }

    protected static float noise(float x, float y) {
        // 快地板：坐标均非负，截断＋负数回退等价于 Math.floor，省掉每像素一次库调用
        int xi = (int) x;
        if (x < 0f && x != xi) xi--;
        int yi = (int) y;
        if (y < 0f && y != yi) yi--;
        float fx = x - xi, fy = y - yi;
        float u = fx * fx * (3 - 2 * fx), v = fy * fy * (3 - 2 * fy);
        float a = hash(xi, yi), b2 = hash(xi + 1, yi), c = hash(xi, yi + 1), d = hash(xi + 1, yi + 1);
        return lerp(lerp(a, b2, u), lerp(c, d, u), v);
    }

    protected static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    protected static float smoothstep(float a, float b, float v) {
        if (v <= a) return 0;
        if (v >= b) return 1;
        float t = (v - a) / (b - a);
        return t * t * (3 - 2 * t);
    }
}
