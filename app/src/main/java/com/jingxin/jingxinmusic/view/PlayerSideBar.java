package com.jingxin.jingxinmusic.view;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.jingxin.jingxinmusic.R;
import com.jingxin.jingxinmusic.ui.PlaylistPopupUI;
import com.jingxin.jingxinmusic.util.ThemeColors;

/**
 * 侧边栏（全风格共用：经典/唱机/轮播/沉浸/拼贴/电台 × 横竖屏）
 *
 * 结构（替代原 PlayerTopBar 顶部横栏）：
 * 根据设置项 popup_direction（0 左 / 1 上 / 2 右）贴边展示：
 * 左：竖排贴左缘；上：横排贴顶水平居中；右：竖排贴右缘。
 * 按钮分组（隔断隔开）：
 * [返回] —— 隔断 —— [音效][歌词动效][歌词搜索][频谱][装扮]
 * - 每键为「图标 + 微标签」单元格；五键密集成组，键距 0.45×键径
 * - 电台态（setRadioMode）仅保留返回+音效两键（隔断隐藏），紧凑收纳
 * - 面板视觉：近贴屏缘胶囊（贴边侧两角直角，对面两角圆），昼夜底色 +
 *   封面主色渐变渗透 + 1px 高光描边；日夜切换原地换肤
 * - 按压反馈：默认透明，按下亮起动态主题强调色 LED 圆环+淡填充
 * - 显示/隐藏规则与旧顶栏完全一致：applyControlsHidden 驱动、点屏呼出、电台长按呼出
 * - 几何：面板高抱紧内容（各方向同规则）
 * - 日夜染色：夜间原图标（白色），白天染主题深色；标签/隔断同步换色
 */
public class PlayerSideBar extends LinearLayout {
    /** 按钮事件（页面只管视图，动作全部回调宿主） */
    public interface Listener {
        default void onBack() {}
        default void onEffect(View anchor) {}
        default void onLyricEffect() {}
        default void onLyricSearch(View anchor) {}
        default void onSpectrum(View anchor, boolean longPress) {}
        default void onOutfit() {}
    }

    /** 单键单元格：竖排 = 图标上/标签下；横排 = 图标左/标签右（setHorizontal 切换） */
    private static final class Cell extends LinearLayout {
        final ImageView icon;
        final TextView label;
        Cell(Context c) {
            super(c);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            icon = new ImageView(c, null, 0);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            addView(icon, new LayoutParams(0, 0));
            label = new TextView(c);
            label.setGravity(Gravity.CENTER);
            label.setSingleLine(true);
            label.setIncludeFontPadding(false);
            addView(label, new LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        }
        /** 排布方向切换（幂等）：横排时标签在图标右侧、行内垂直居中（间隙由几何层 labelGap 控制） */
        void setHorizontal(boolean horizontal) {
            setOrientation(horizontal ? HORIZONTAL : VERTICAL);
            setGravity(horizontal ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL);
            label.setLayoutParams(new LayoutParams(
                    horizontal ? LayoutParams.WRAP_CONTENT : LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));
        }
    }

    private final Cell cBack = new Cell(getContext());
    private final Cell cEffect = new Cell(getContext());
    private final Cell cLyricFx = new Cell(getContext());
    private final Cell cSearch = new Cell(getContext());
    private final Cell cSpectrum = new Cell(getContext());
    private final Cell cOutfit = new Cell(getContext());
    private ImageView btnBack() { return cBack.icon; }
    private ImageView btnEffect() { return cEffect.icon; }
    private ImageView btnLyricFx() { return cLyricFx.icon; }
    private ImageView btnSearch() { return cSearch.icon; }
    private ImageView btnSpectrum() { return cSpectrum.icon; }
    private ImageView btnOutfit() { return cOutfit.icon; }
    /** 1+5 分组隔断（返回键与功能键簇之间） */
    private final View divider = new View(getContext());

    private Listener listener;
    /** 电台态：动效/歌词搜索/装扮三键禁用（直播流无歌词/动效，装扮也不切拼贴固定态） */
    private boolean radioMode = false;
    /** 当前日夜态（面板换肤用；初始夜间，调用方 applyTheme 会立即覆盖） */
    private boolean night = true;
    /** 动画目标可见态（动画中真实 visibility 尚未落位，追踪防抖） */
    private int pendingVisibility = View.VISIBLE;
    /** 弹出方向（0 左 / 1 上 / 2 右）：几何/角型/滑入轴统一由它驱动；applyGeometry 时从设置现读 */
    private int dir = com.jingxin.jingxinmusic.ui.PlaylistPopupUI.DIR_LEFT;

    /** 展开/收缩动画时长 */
    private static final long ANIM_DURATION_MS = 200L;
    /** 键距（占键径比例；功能键簇密集用） */
    private static final float GAP_RATIO = 0.45f;
    /** 分组隔断上下留白（占键径比例） */
    private static final float DIVIDER_SPACE_RATIO = 0.28f;
    /** 微标签字号（占键径比例） */
    private static final float LABEL_RATIO = 0.22f;

    /** 滑入动画起点：面板贴边轴尺寸 + 悬浮边距（从屏外滑入，图标无形变） */
    private int slideFrom = 0;
    /** 悬浮边距（近贴屏缘） */
    private int floatMargin = 0;

    private static final long FADE_DELAY_MS = 5000L;
    private static final float FADED_ALPHA = 0.1f;
    private static final long FADE_DURATION_MS = 300L;

    private final Handler fadeHandler = new Handler(Looper.getMainLooper());
    /** 静置淡出：仅当仍为可见目标态时执行（收缩中/已隐藏不淡） */
    private final Runnable fadeRunnable = () -> {
        if (getVisibility() != View.VISIBLE || pendingVisibility != View.VISIBLE) return;
        animate().alpha(FADED_ALPHA).setDuration(FADE_DURATION_MS).start();
    };

    public PlayerSideBar(Context context) { this(context, null); }

    public PlayerSideBar(Context context, AttributeSet attrs) { super(context, attrs); init(); }

    private void init() {
        // 方向在 applyGeometry 时才确定（依赖设置项），先按默认竖排；上方向时切横排重排子视图
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER); // 键整体在面板内水平+垂直居中

        // 1+5 分组：返回 / 隔断 / 音效~装扮五键簇（顺序同视觉：竖排自上而下、横排自左向右）
        addView(cBack, new LayoutParams(0, 0));
        addView(divider, new LayoutParams(0, 0));
        for (Cell c : new Cell[]{cEffect, cLyricFx, cSearch, cSpectrum, cOutfit}) {
            addView(c, new LayoutParams(0, 0));
        }

        for (ImageView b : buttons()) {
            b.setClickable(true);
            b.setFocusable(true);
            // setForeground 是 API 23+ 方法，Android 5.1（API 22）不存在会 NoSuchMethodError；
            // TV 焦点高亮仅大屏 TV 场景需要，低版本跳过
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                b.setForeground(getContext().getDrawable(R.drawable.tv_focus_round));
            }
        }
        cBack.label.setText("返回");
        cEffect.label.setText("音效");
        cLyricFx.label.setText("动效");
        cSearch.label.setText("搜索");
        cSpectrum.label.setText("频谱");
        cOutfit.label.setText("装扮");

        btnBack().setImageResource(R.drawable.ic_back);
        btnEffect().setImageResource(R.drawable.ic_effect);
        btnLyricFx().setImageResource(R.drawable.ic_lyric_fx);
        btnSearch().setImageResource(R.drawable.ic_lyric_search);
        btnSpectrum().setImageResource(R.drawable.ic_spectrum);
        btnOutfit().setImageResource(R.drawable.ic_outfit);

        btnBack().setOnClickListener(v -> { if (listener != null) listener.onBack(); });
        btnEffect().setOnClickListener(v -> { if (listener != null) listener.onEffect(btnEffect()); });
        btnLyricFx().setOnClickListener(v -> { if (listener != null && !radioMode) listener.onLyricEffect(); });
        btnSearch().setOnClickListener(v -> { if (listener != null && !radioMode) listener.onLyricSearch(btnSearch()); });
        btnSpectrum().setOnClickListener(v -> {
            if (listener != null) listener.onSpectrum(btnSpectrum(), false);
        });
        btnSpectrum().setOnLongClickListener(v -> {
            if (listener != null) listener.onSpectrum(btnSpectrum(), true);
            return true;
        });
        btnOutfit().setOnClickListener(v -> { if (listener != null && !radioMode) listener.onOutfit(); });

        // 微标签与格内空白同键：热区从「图标框」扩到「图标 + 标签 + 格内间隙」
        for (Cell c : cells()) wireCellTouch(c);

        applyPanelBackground();
        applyPressFeedback();
    }

    private ImageView[] buttons() {
        return new ImageView[]{btnBack(), btnEffect(), btnLyricFx(), btnSearch(), btnSpectrum(), btnOutfit()};
    }

    private Cell[] cells() {
        return new Cell[]{cBack, cEffect, cLyricFx, cSearch, cSpectrum, cOutfit};
    }

    /**
     * 单元格热区：标签与格内空白一律转发到对应图标（点击/长按同键，动作仍由图标既有回调决定），
     * 并在按下时同步点亮图标的 LED 按压环，使整格视觉反馈一致。
     */
    private void wireCellTouch(final Cell c) {
        OnClickListener forward = v -> c.icon.performClick();
        OnLongClickListener forwardLong = v -> c.icon.performLongClick();
        OnTouchListener pressSync = (v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    c.icon.setPressed(true);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    c.icon.setPressed(false);
                    break;
                default:
                    break;
            }
            return false;
        };
        for (View v : new View[]{c, c.label}) {
            v.setOnClickListener(forward);
            v.setOnLongClickListener(forwardLong);
            v.setOnTouchListener(pressSync);
        }
    }

    public void setListener(Listener l) { this.listener = l; }

    /** 电台态：直播流无歌词/频谱/装扮，隐藏四键与隔断，仅留返回+音效 */
    public void setRadioMode(boolean radio) {
        this.radioMode = radio;
        int vis = radio ? View.GONE : View.VISIBLE;
        cLyricFx.setVisibility(vis);
        cSearch.setVisibility(vis);
        cSpectrum.setVisibility(vis);
        cOutfit.setVisibility(vis);
        divider.setVisibility(radio ? View.GONE : View.VISIBLE);
    }

    /** 面板底：贴屏缘胶囊（贴边侧两角直角、对侧两角圆；昼夜 80% 底 + 1px 高光描边 + 封面主色渐变 60% 渗透） */
    private void applyPanelBackground() {
        float density = getResources().getDisplayMetrics().density;
        float r = 16 * density;
        float[] radii = com.jingxin.jingxinmusic.ui.PlaylistPopupUI.cornerRadii(dir, r);
        GradientDrawable base = new GradientDrawable();
        base.setCornerRadii(radii);
        base.setColor(night ? 0xCC101010 : 0xCCF2F2F0);
        base.setStroke(Math.max(1, (int) (density * 0.75f)), night ? 0x26FFFFFF : 0x15000000);
        int dominant = ThemeColors.getDominantColor();
        GradientDrawable grad = (dominant != -1)
                ? ThemeColors.bgGradientDynamic(night, dominant)
                : ThemeColors.bgGradient(night);
        grad.setCornerRadii(radii);
        grad.setAlpha(153);
        setBackground(new LayerDrawable(new android.graphics.drawable.Drawable[]{base, grad}));
    }

    /** 按压 LED 反馈：默认透明，按下亮起动态主题强调色圆环+淡填充（随主题即时换色） */
    private void applyPressFeedback() {
        float density = getResources().getDisplayMetrics().density;
        int accent = (PlaylistPopupUI.titleColor(night) & 0x00FFFFFF);
        GradientDrawable press = new GradientDrawable();
        press.setShape(GradientDrawable.OVAL);
        press.setColor(accent | 0x1F000000);
        press.setStroke(Math.max(1, (int) (density * 2f)), accent | 0xCC000000);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, press);
        bg.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        for (ImageView b : buttons()) b.setBackground(bg);
    }

    /** 日夜染色：夜间清滤镜（白色原图），白天染主题深色；面板底/按压环/标签/隔断同步换肤 */
    public void applyTheme(boolean night, int dayColor) {
        this.night = night;
        applyPanelBackground();
        applyPressFeedback();
        for (ImageView b : buttons()) {
            if (night) b.clearColorFilter();
            else b.setColorFilter(dayColor, PorterDuff.Mode.SRC_IN);
        }
        int labelColor = night ? 0xB3FFFFFF : (0xB3000000 | (dayColor & 0x00FFFFFF));
        for (Cell c : new Cell[]{cBack, cEffect, cLyricFx, cSearch, cSpectrum, cOutfit}) {
            c.label.setTextColor(labelColor);
        }
        divider.setBackgroundColor(night ? 0x33FFFFFF : 0x33000000);
    }

    /**
     * 侧栏几何：1+5 分组，按弹出方向（设置 popup_direction）排布。
     * 左/右：竖排贴左/右缘、垂直居中；上：横排贴顶、水平居中。
     * 键框宽 = 图标框；竖排单元格高 = 键框 + 微标签（标签在下）；
     * 横排单元格宽 = 键框 + 微标签（标签在右）。面板贴屏缘侧两角直角、对侧两角圆。
     */
    public void applyGeometry(int width, int height, boolean landscape,
                              float density, int systemTopInset) {
        // 方向现读设置（设置页切换后重进播放页即生效；同方向重复应用无副作用）
        dir = com.jingxin.jingxinmusic.ui.PlaylistPopupUI.popupDirection(getContext());
        boolean horizontal = (dir == com.jingxin.jingxinmusic.ui.PlaylistPopupUI.DIR_TOP);
        // 排布方向切换（只在方向变化时重排，避免每次几何都 setOrientation 触发重测）
        if (horizontal != (getOrientation() == HORIZONTAL)) {
            setOrientation(horizontal ? HORIZONTAL : VERTICAL);
        }

        float rBack = (height < 700) ? 0.048f : (height <= 1200) ? 0.055f : 0.060f;
        float rBackTop = landscape ? rBack + 0.005f : rBack;
        float aspectFactor = 1f + Math.max(0f, (width / (float) height - 1.78f) / 3f);
        // 六键统一尺寸 = 返回键尺寸（1.3 倍基准；竖屏收至 0.73，横屏收至 0.9；横排顶栏再收 0.9 防过宽）
        int size = (int) (height * rBackTop * aspectFactor * 1.3f
                * (landscape ? 0.9f : 0.73f) * (horizontal ? 0.9f : 1f));
        int pad = (int) (density * 8);

        // 统一节奏：全键同内边距；装扮图形视觉偏满，内边距略增
        int padding = (int) (size * 0.11f);
        int outfitPadding = (int) (size * 0.15f);
        // 微标签：字号随键径缩放（竖排在键框下方 / 横排在键框右侧）
        int labelSize = Math.max((int) (size * LABEL_RATIO), (int) (9 * density));
        int labelGap = (int) (size * 0.05f);

        int gap = (int) (size * GAP_RATIO);
        int divSpace = (int) (size * DIVIDER_SPACE_RATIO);
        int divDim = Math.max(1, (int) (density * 1.2f)); // 隔断粗细
        floatMargin = (int) (density * 3);

        // 单元格几何与标签跟随方向：竖排 = 键框上/标签下；横排 = 键框左/标签右
        int cellH = size + labelGap + labelSize;                     // 竖排单元格高
        int cellW = 0;                                               // 横排单元格宽（逐格按实际文字宽度精确算）
        if (horizontal) {
            android.text.TextPaint tp = new android.text.TextPaint();
            tp.setTextSize(labelSize);
            int widest = 0;
            for (Cell c : new Cell[]{cBack, cEffect, cLyricFx, cSearch, cSpectrum, cOutfit}) {
                widest = Math.max(widest, (int) android.text.Layout.getDesiredWidth(c.label.getText(), tp));
            }
            cellW = size + labelGap + widest;                        // 键框 + 间隙 + 实际最宽文字
        }
        for (Cell c : new Cell[]{cBack, cEffect, cLyricFx, cSearch, cSpectrum, cOutfit}) {
            c.setHorizontal(horizontal);
            LayoutParams cp = (LayoutParams) c.getLayoutParams();
            cp.width = horizontal ? cellW : size;
            cp.height = horizontal ? size : cellH;
            cp.gravity = horizontal ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL;
            cp.weight = 0;
            if (horizontal) {
                cp.leftMargin = 0;
                cp.rightMargin = gap;
                cp.topMargin = 0;
                cp.bottomMargin = 0;
            } else {
                cp.topMargin = 0;
                cp.bottomMargin = gap;
                cp.leftMargin = 0;
                cp.rightMargin = 0;
            }
            c.setLayoutParams(cp);
            LayoutParams ip = (LayoutParams) c.icon.getLayoutParams();
            ip.width = size;
            ip.height = size;
            c.icon.setLayoutParams(ip);
            c.label.setTextSize(TypedValue.COMPLEX_UNIT_PX, labelSize);
            int pAll = (c == cOutfit) ? outfitPadding : padding;
            c.icon.setPadding(pAll, pAll, pAll, pAll);
        }
        // 返回格尾隙：电台态无隔断，直接用键距；普通态用隔断留白（竖排底隙 / 横排右隙）
        LayoutParams bp = (LayoutParams) cBack.getLayoutParams();
        if (horizontal) {
            bp.rightMargin = radioMode ? gap : divSpace;
            bp.bottomMargin = 0;
        } else {
            bp.bottomMargin = radioMode ? gap : divSpace;
            bp.rightMargin = 0;
        }
        cBack.setLayoutParams(bp);
        // 隔断：竖排横线（宽占键径 70%）居中；横排竖线（高占键径 70%）居中
        LayoutParams dp = (LayoutParams) divider.getLayoutParams();
        if (horizontal) {
            dp.width = divDim;
            dp.height = (int) (size * 0.7f);
            dp.gravity = Gravity.CENTER_VERTICAL;
            dp.rightMargin = divSpace;
            dp.bottomMargin = 0;
        } else {
            dp.width = (int) (size * 0.7f);
            dp.height = divDim;
            dp.gravity = Gravity.CENTER_HORIZONTAL;
            dp.bottomMargin = divSpace;
            dp.rightMargin = 0;
        }
        divider.setLayoutParams(dp);
        // 功能簇五键：末键无尾隙
        LayoutParams op = (LayoutParams) cOutfit.getLayoutParams();
        if (horizontal) op.rightMargin = 0;
        else op.bottomMargin = 0;
        cOutfit.setLayoutParams(op);

        // 面板尺寸：竖排宽 = 键框+边距、高 = 六格+隔断（含双侧留白）+功能簇四间隙；横排对调
        int panelW;
        int panelH;
        if (radioMode) {
            // 电台态两键无隔断同公式紧凑
            if (horizontal) {
                panelW = pad * 2 + cellW * 2 + gap;
                panelH = size + pad * 2;
            } else {
                panelW = size + pad * 2;
                panelH = pad * 2 + cellH * 2 + gap;
            }
            LayoutParams ep = (LayoutParams) cEffect.getLayoutParams();
            if (horizontal) {
                ep.rightMargin = 0;
                ep.bottomMargin = 0;
            } else {
                ep.bottomMargin = 0;
                ep.rightMargin = 0;
            }
            cEffect.setLayoutParams(ep);
        } else {
            if (horizontal) {
                panelW = pad * 2 + cellW * 6 + divSpace * 2 + divDim + gap * 4;
                panelH = size + pad * 2;
            } else {
                panelW = size + pad * 2;
                panelH = pad * 2 + cellH * 6 + divSpace * 2 + divDim + gap * 4;
            }
            LayoutParams ep = (LayoutParams) cEffect.getLayoutParams();
            if (horizontal) {
                ep.rightMargin = gap;
                ep.bottomMargin = 0;
            } else {
                ep.bottomMargin = gap;
                ep.rightMargin = 0;
            }
            cEffect.setLayoutParams(ep);
        }
        // 滑入起点：竖排沿 X 轴（左负/右正），上方向沿 Y 轴（负）
        if (dir == com.jingxin.jingxinmusic.ui.PlaylistPopupUI.DIR_RIGHT) {
            slideFrom = panelW + floatMargin;
        } else if (horizontal) {
            slideFrom = -(panelH + floatMargin);
        } else {
            slideFrom = -(panelW + floatMargin);
        }

        setPadding(pad, pad, pad, pad);
        FrameLayout.LayoutParams lp = getLayoutParams() instanceof FrameLayout.LayoutParams
                ? (FrameLayout.LayoutParams) getLayoutParams()
                : new FrameLayout.LayoutParams(0, 0);
        lp.width = panelW;
        lp.height = panelH;
        // 贴边对齐：左 = START+左缘边距 / 上 = TOP+水平居中（顶用状态栏下移见 topMargin）/ 右 = END+右缘边距
        if (dir == com.jingxin.jingxinmusic.ui.PlaylistPopupUI.DIR_TOP) {
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            // 顶边距与左方向左边距完全一致（沉浸式内容延伸到屏顶，不再叠加状态栏 inset）
            lp.topMargin = floatMargin;
            lp.leftMargin = 0;
            lp.rightMargin = 0;
            lp.bottomMargin = 0;
        } else if (dir == com.jingxin.jingxinmusic.ui.PlaylistPopupUI.DIR_RIGHT) {
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.rightMargin = floatMargin;
            lp.leftMargin = 0;
            lp.topMargin = 0;
            lp.bottomMargin = 0;
        } else {
            lp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
            lp.leftMargin = floatMargin;
            lp.topMargin = 0;
            lp.bottomMargin = 0;
            lp.rightMargin = 0;
        }
        setLayoutParams(lp);
    }

    /** 封面主色变化后刷新面板渐变（主色在双色广播同帧更新，调用方 post 到下一帧） */
    public void refreshBackground() {
        applyPanelBackground();
    }

    // ===== 展开动画：屏外水平滑入 / 滑出（覆写 setVisible 全路径生效） =====

    /** 立即隐藏（无收缩动画）：进入播放页默认收起侧栏，避免入场瞬间看到侧栏 */
    public void hideImmediately() {
        fadeHandler.removeCallbacks(fadeRunnable);
        animate().cancel();
        resetTransform();
        pendingVisibility = View.GONE;
        super.setVisibility(View.GONE);
    }

    /** 排定静置淡出计时（展开动画落地后调用） */
    private void scheduleFade() {
        fadeHandler.removeCallbacks(fadeRunnable);
        fadeHandler.postDelayed(fadeRunnable, FADE_DELAY_MS);
    }

    /** 恢复实显并重新计时：点屏/点面板时调用（淡到 10% 后再交互即还原） */
    public void restoreAlpha() {
        fadeHandler.removeCallbacks(fadeRunnable);
        if (getVisibility() != View.VISIBLE) return;
        if (getAlpha() < 1f) {
            animate().cancel();
            resetTransform();
        }
        scheduleFade();
    }

    @Override
    protected void onDetachedFromWindow() {
        fadeHandler.removeCallbacks(fadeRunnable);
        super.onDetachedFromWindow();
    }

    /** 变换复位（动画取消/结束时把属性归位，避免停在半途；两轴都清） */
    private void resetTransform() {
        setTranslationX(0f);
        setTranslationY(0f);
        setAlpha(1f);
    }

    @Override
    public void setVisibility(int visibility) {
        // 未挂窗口（XML inflate 初始态等）不做动画直接置位
        if (visibility == View.INVISIBLE || !isAttachedToWindow()) {
            animate().cancel();
            resetTransform();
            pendingVisibility = visibility;
            super.setVisibility(visibility);
            return;
        }
        // 已处于目标态且无进行中的过渡：直接置位（可见态下重申则恢复淡出透明度）
        if (getVisibility() == visibility && pendingVisibility == visibility) {
            if (visibility == View.VISIBLE) restoreAlpha();
            super.setVisibility(visibility);
            return;
        }
        pendingVisibility = visibility;
        animate().cancel();
        resetTransform();
        boolean vertical = (dir == com.jingxin.jingxinmusic.ui.PlaylistPopupUI.DIR_TOP);
        if (visibility == View.VISIBLE) {
            // 展开：从屏外整体滑入（贴边轴向，图标无形变）+ 淡显
            if (vertical) setTranslationY(slideFrom);
            else setTranslationX(slideFrom);
            setAlpha(0f);
            super.setVisibility(View.VISIBLE);
            animate().translationX(0f).translationY(0f).alpha(1f).setDuration(ANIM_DURATION_MS)
                    .withEndAction(() -> {
                        resetTransform();
                        scheduleFade(); // 展开后静置 5 秒淡到 10%
                    });
        } else {
            // 收缩：整体滑出屏外+淡隐后落位 GONE；若本就不可见则直接置位
            fadeHandler.removeCallbacks(fadeRunnable);
            if (getVisibility() != View.VISIBLE) {
                super.setVisibility(visibility);
                return;
            }
            if (vertical) animate().translationY(slideFrom).alpha(0f).setDuration(ANIM_DURATION_MS)
                    .withEndAction(() -> {
                        resetTransform();
                        // 期间若又请求显示，pendingVisibility 已变，不落位隐藏
                        if (pendingVisibility == visibility) super.setVisibility(visibility);
                    });
            else animate().translationX(slideFrom).alpha(0f).setDuration(ANIM_DURATION_MS)
                    .withEndAction(() -> {
                        resetTransform();
                        if (pendingVisibility == visibility) super.setVisibility(visibility);
                    });
        }
    }
}
