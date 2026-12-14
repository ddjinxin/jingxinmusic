package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;

/**
 * 封面倒影 View（原创实现）
 *
 * 把"垂直镜像 + 圆角 + 自上而下淡出"一次性烘焙成带 alpha 的小位图，onDraw 只做
 * 一次普通 drawBitmap，与原封面共享同一张源 Bitmap，不复制像素。
 *
 * 为什么预烘焙而不是 saveLayer + PorterDuff 实时合成（v1.0.9.9 的旧实现）：
 * Android 8.0/8.1（API 26/27）的硬件渲染器存在缺陷——当本 View 位于带 3D 变换
 * （画廊/轮播卡片的 rotationY）的容器内时，saveLayer 的裁剪被应用在错误的坐标
 * 空间：画廊左侧卡片（正侧转角）倒影被裁掉一部分、看起来与封面"角度不对称"，
 * 右侧卡片（负侧转角）倒影整块被裁掉完全不可见；API 29+ 重构后的 RenderNode
 * 无此问题。改为位图预烘焙后，实时绘制路径不含任何 xfermode/saveLayer/clipPath，
 * 各版本渲染路径一致（悬浮窗的倒影早已采用同款烘焙方案，8.1 车机验证可靠）。
 */
public class CoverReflectionView extends View {

    /** 顶部不透明度（贴近封面处接近原图，向下快速淡出） */
    private static final int FADE_TOP_ALPHA = 0xE6;
    private static final int FADE_MID_ALPHA = 0x5A;

    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** 烘焙用画笔（烘焙发生在软件位图画布上，xfermode 可靠） */
    private final Paint bakePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect srcRect = new Rect();
    private final RectF dstRect = new RectF();
    private final RectF clipRect = new RectF();
    private final Path clipPath = new Path();

    private Bitmap bitmap;
    /** 烘焙出的倒影位图（含渐变 alpha 与圆角），随源图/圆角/尺寸变化重建 */
    private Bitmap reflection;
    private float cornerRadius;

    public CoverReflectionView(Context context) {
        this(context, null);
    }

    public CoverReflectionView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public CoverReflectionView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
    }

    /** 设置倒影源图（与封面同一个 Bitmap） */
    public void setCover(@Nullable Bitmap bitmap) {
        if (this.bitmap == bitmap) return;
        this.bitmap = bitmap;
        reflection = null;
        invalidate();
    }

    /** 圆角半径 px，与封面圆角保持一致 */
    public void setCornerRadius(float px) {
        if (cornerRadius == px) return;
        cornerRadius = Math.max(0f, px);
        reflection = null;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        reflection = null;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Bitmap bmp = bitmap;
        int w = getWidth();
        int h = getHeight();
        if (bmp == null || bmp.isRecycled() || w <= 0 || h <= 0) return;
        if (reflection == null || reflection.isRecycled()
                || reflection.getWidth() != w || reflection.getHeight() != h) {
            reflection = bake(bmp, w, h);
            if (reflection == null) return;
        }
        canvas.drawBitmap(reflection, 0f, 0f, bitmapPaint);
    }

    /**
     * 烘焙倒影位图：软件位图画布上先圆角裁剪、再垂直镜像绘制、最后 DST_IN 渐变
     * 淡出，全部合成一次性写入 ARGB_8888 像素，绘制期零混合运算。
     */
    private Bitmap bake(Bitmap bmp, int w, int h) {
        float bw = bmp.getWidth();
        float bh = bmp.getHeight();
        if (bw <= 0 || bh <= 0) return null;

        // 与封面 ImageView 的 centerCrop 保持一致：按正方形显示区居中裁剪，
        // 倒影只取该显示区底部 h/w 的部分（即紧贴封面下缘的那一段）
        float scale = Math.max(w / bw, w / bh);
        float crop = w / scale;
        float left = (bw - crop) / 2f;
        float ratio = Math.min(1f, (float) h / w);
        float top = (bh - crop) / 2f + crop * (1f - ratio);
        srcRect.set((int) Math.floor(left), (int) Math.floor(top),
                (int) Math.ceil(left + crop), (int) Math.ceil(top + crop * ratio));
        if (srcRect.isEmpty()) return null;

        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        dstRect.set(0, 0, w, h);

        // 圆角（位图画布上的 clipPath 可靠，无硬件渲染缺陷）
        clipRect.set(0, 0, w, h);
        clipPath.reset();
        if (cornerRadius > 0) {
            clipPath.addRoundRect(clipRect, cornerRadius, cornerRadius, Path.Direction.CW);
        } else {
            clipPath.addRect(clipRect, Path.Direction.CW);
        }
        int save = c.save();
        c.clipPath(clipPath);

        // 垂直镜像：y' = h - y
        int flip = c.save();
        c.scale(1f, -1f, 0f, h / 2f);
        c.drawBitmap(bmp, srcRect, dstRect, bakePaint);
        c.restoreToCount(flip);

        // alpha 渐变遮罩：与位图已有像素做 DST_IN，得到向下淡出的倒影
        if (h > 0) {
            maskPaint.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{FADE_TOP_ALPHA << 24 | 0xFFFFFF, FADE_MID_ALPHA << 24 | 0xFFFFFF, 0x00FFFFFF},
                    new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP));
            c.drawRect(dstRect, maskPaint);
            maskPaint.setShader(null);
        }
        c.restoreToCount(save);
        return out;
    }
}
