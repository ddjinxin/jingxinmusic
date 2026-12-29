package com.jingxin.jingxinmusic.fragment;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Lifecycle;

import com.jingxin.jingxinmusic.R;
import com.jingxin.jingxinmusic.model.Song;
import com.jingxin.jingxinmusic.player.SpectrumEngine;
import com.jingxin.jingxinmusic.scene.CoverSceneHelper;
import com.jingxin.jingxinmusic.util.CompatUtil;
import com.jingxin.jingxinmusic.HostActivity;
import com.jingxin.jingxinmusic.service.MusicPlayerService;
import com.jingxin.jingxinmusic.service.MusicPlayerService.MusicPlayerBinder;
import com.jingxin.jingxinmusic.util.FavoriteManager;
import com.jingxin.jingxinmusic.util.HistoryManager;
import com.jingxin.jingxinmusic.util.KrcParser;
import com.jingxin.jingxinmusic.util.LyricFetcher;
import com.jingxin.jingxinmusic.util.MusicScanner;
import com.jingxin.jingxinmusic.util.CoverColorExtractor;
import com.jingxin.jingxinmusic.util.ThemeColors;
import com.jingxin.jingxinmusic.ui.PlaylistPopupUI;
import com.jingxin.jingxinmusic.view.LyricView;
import com.jingxin.jingxinmusic.view.SpectrumView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;


/**
 * 播放页面 Fragment
 * 旋转封面 + 歌词 + 频谱 + 进度条 + 控制按钮
 */
public class PlayerFragment extends BaseFloatFragment {

    private static final String TAG = "PlayerFragment";
    private static final int PROGRESS_UPDATE_INTERVAL = 200;

    // ===== 控制栏自动隐藏（精简模式） =====
    private boolean controlsHidden = false;      // 当前控制栏是否隐藏
    private boolean controlsHideEnabled = false; // 播放中且配置不为"不隐藏"才启用（暂停/未开始不启用）

    /** 读取自动隐藏延时配置（秒），-1=不隐藏 */
    private int getControlsHideDelayMs() {
        int sec = com.jingxin.jingxinmusic.fragment.SettingsFragment.getAutoHideControlsSeconds(requireContext());
        return sec <= 0 ? -1 : sec * 1000;
    }

    private Song song;
    private int position;
    private List<Song> allSongs;
    private String playlistMode = "all"; // "all" 或 "favorites"
    private boolean resumePlay = false; // 从 mini 播放条跳转，不重新播放
    private long resumePosition = 0; // 自动恢复时的播放进度（毫秒），仅首次 playSong 使用

    private View mRootView;

    // UI
    private LyricView lyricView;
    private SpectrumView spectrumView;
    
    private android.widget.PopupWindow effectPickerPopup; // 音效选择浮窗
    private android.widget.PopupWindow stylePickerPopup; // 播放风格选择浮窗（装扮键）
    private android.widget.PopupWindow lyricEffectPickerPopup; // 歌词动效选择浮窗（星空/流光/时计）
    private com.jingxin.jingxinmusic.ui.PlaylistPopupUI.Panel activePanel; // 播放页当前弹窗句柄（歌单/顶栏五窗共用，供日夜换肤）
    private android.widget.PopupWindow playbackPopup; // 历史键统一浮窗（顶部 Tab：当前播放 / 播放历史）
    private static final String KEY_LYRIC_EFFECT_MODE = "lyric_effect_mode"; // 0=星空 1=流光 2=时计 ... 7=镜台 8=随机档
    /** 歌词动效名（下标=lyric_effect_mode 存值） */
    private static final String[] LYRIC_EFFECT_NAMES = {"星空", "流光", "时计", "心象", "倾诉", "云阶", "浮名", "镜台"};
    /** 歌词动效枚举映射（与 LYRIC_EFFECT_NAMES 下标一致；随机档不在此列） */
    private static final com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect[] LYRIC_EFFECTS = {
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.STARFIELD,
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.GLOW,
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.PENDELO,
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.CADENZA,
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.TILT,
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.PARTITA,
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.FUME,
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect.DIORAMA,
    };
    /** 随机档：lyric_effect_mode 记号值；有效果页激活时每次切歌换一档动效 */
    private static final int LYRIC_EFFECT_MODE_RANDOM = 8;
    private final java.util.Random lyricEffectRandom = new java.util.Random();

    // 低频能量包络（时计摆轮驱动；FFT 回调里累积，主线程读取）
    private volatile float bassEnergySmoothed;
    private long bassLastUpdateMs;
    private static final long BASS_STALE_MS = 600L; // 停更后衰减到 0

    // 封面缓存：切歌时保持旧封面，避免「默认封面→真实封面」闪烁
    private boolean hasCoverLoaded = false; // 是否已有封面加载过

    // 白天模式渐变遮罩（浅绿→白）

    // 主题
    private boolean isNightMode = true;  // 默认夜间模式
    // 数据中枢（组件化第2步）：播放页状态单一数据源，广播/手动操作同步写入，组件订阅消费
    private final com.jingxin.jingxinmusic.player.PlayerStateHub stateHub =
            com.jingxin.jingxinmusic.player.PlayerStateHub.get();

    /** 烟雾/极光/星空/月夜/深海背景下的五风格页（经典/沉浸/唱机/轮播/画廊）固定夜间渲染 */
    private boolean forcedNightBySkin() {
        if (bgSkinMode != SettingsFragment.BG_SKIN_FOG
                && bgSkinMode != SettingsFragment.BG_SKIN_POLAR
                && bgSkinMode != SettingsFragment.BG_SKIN_STAR
                && bgSkinMode != SettingsFragment.BG_SKIN_MOON
                && bgSkinMode != SettingsFragment.BG_SKIN_DEEP) return false;
        int style = effectiveCoverStyle();
        return style == COVER_STYLE_CLASSIC_V2 || style == COVER_STYLE_IMMERSIVE_V2
                || style == COVER_STYLE_RECORD_V2 || style == COVER_STYLE_CAROUSEL_V2
                || style == COVER_STYLE_GALLERY_V2;
    }

    /** 播放页实际渲染夜态：固定夜间皮肤时无视系统日夜，恒为夜间 */
    private boolean visualNight() { return forcedNightBySkin() || isNightMode; }

    /** 日夜变更统一入口：写中枢 + 同步本地字段（所有 Set isNightMode 的地方必须改走此项） */
    private void setNightModeSynced(boolean night) {
        if (isNightMode == night) {
            stateHub.setNightMode(visualNight()); // 固定夜间态下中枢仍需同步（幂等写）
            return;
        }
        isNightMode = night;
        stateHub.setNightMode(visualNight());
    }
    private boolean isFavorite = false;  // 当前歌曲是否已收藏
    private boolean biliDownloadEnabled = true; // B站离线保存进行中置 false（下载键禁用）

    // 封面风格：0=经典, 1=沉浸, 2=唱片机
    private static final int COVER_STYLE_CLASSIC = 0;
    private static final int COVER_STYLE_CLASSIC_V2 = 4; // 第5风格：新经典（自持实例页）
    private static final int COVER_STYLE_IMMERSIVE_V2 = 5; // 第6风格：沉浸 V2（自持实例页）
    private static final int COVER_STYLE_RECORD_V2 = 6; // 第7风格：唱片机 V2（自持实例页）
    private static final int COVER_STYLE_CAROUSEL_V2 = 7; // 第8风格：轮播 V2（自持实例页）
    private static final int COVER_STYLE_COLLAGE_V2 = 8; // 第9风格：拼贴 V2（自研织块墙）
    private static final int COVER_STYLE_RADIO_V2 = 9;   // 电台专用：星空收音机页（动态分流，非用户可选风格）
    private static final int COVER_STYLE_GALLERY_V2 = 10; // 第10风格：画廊（3D 封面画廊）
    private static final int COVER_STYLE_RANDOM = 11;     // 随机档：prefs 记号值，实际风格存 randomizedStyle
    /** V2 风格名（下标=风格值-4，供风格弹窗与切换 Toast 共用） */
    private static final String[] STYLE_V2_NAMES = {"经典", "沉浸", "唱机", "轮播", "拼贴", "画廊"};
    /** V2 风格值映射（弹窗下标 → 实际风格值；电台 9 不参与用户选择，跳过） */
    private static final int[] STYLE_V2_VALUES = {
            COVER_STYLE_CLASSIC_V2, COVER_STYLE_IMMERSIVE_V2,
            COVER_STYLE_RECORD_V2, COVER_STYLE_CAROUSEL_V2,
            COVER_STYLE_COLLAGE_V2, COVER_STYLE_GALLERY_V2
    };
    /** 风格值 → 风格名（Toast 用） */
    private static String styleNameOf(int style) {
        for (int i = 0; i < STYLE_V2_VALUES.length; i++) {
            if (STYLE_V2_VALUES[i] == style) return STYLE_V2_NAMES[i];
        }
        return STYLE_V2_NAMES[0];
    }

    /**
     * 风格值规范化：旧 prefs 值 0~3 映射到 V2 新风格（4~8），越界回落新经典（幂等）。
     */
    private static int normalizeCoverStyle(int style) {
        if (style < COVER_STYLE_CLASSIC_V2) return style + COVER_STYLE_CLASSIC_V2;
        return style > COVER_STYLE_GALLERY_V2 ? COVER_STYLE_CLASSIC_V2 : style;
    }

    /**
     * 读 prefs 播放风格：随机档记号原样保留（首档抽定一次），其余规范化。
     * 随机档不能用 normalizeCoverStyle（会被当越界回落经典）。
     */
    private int readSavedCoverStyle(Context ctx) {
        int saved = ctx.getSharedPreferences("theme", Context.MODE_PRIVATE)
                .getInt("cover_style", COVER_STYLE_CLASSIC);
        if (saved != COVER_STYLE_RANDOM) return normalizeCoverStyle(saved);
        if (randomizedStyle < COVER_STYLE_CLASSIC_V2) {
            randomizedStyle = pickRandomStyle(-1); // 冷启动首档随机，此后每次切歌重抽
        }
        return COVER_STYLE_RANDOM;
    }

    /** 随机抽一档用户风格（排除 exclude，避免抽到当前画面；exclude<=0 不排除） */
    private int pickRandomStyle(int exclude) {
        int n = 0;
        for (int v : STYLE_V2_VALUES) if (v != exclude) n++;
        int pick = styleRandom.nextInt(n);
        for (int v : STYLE_V2_VALUES) {
            if (v == exclude) continue;
            if (pick-- == 0) return v;
        }
        return STYLE_V2_VALUES[0];
    }

    private int coverStyle = COVER_STYLE_CLASSIC;
    /** 随机档下实际生效的风格（coverStyle==RANDOM 时有意义；<CLASSIC_V2 视为未初始化） */
    private int randomizedStyle;
    private final java.util.Random styleRandom = new java.util.Random();
    private int bgSkinMode = 0; // 0=默认模式, 1=双色光晕
    // 背景皮肤控制器（组件化第3步）：背景渲染收口，updateThemeUI 委托分发
    private int lastAuroraCoverColor = 0; // 光晕模式最近一次封面提取色（用于日夜切换重新映射歌词色）
    private volatile int coverColorToken = 0; // 封面取色竞态防护token，每次setCoverBitmap递增
    // （旧共享唱臂 tonearmView 已随旧四风格页下线：V2 唱机页自持唱臂，此链全删）
    private android.widget.PopupWindow spectrumPickerPopup; // 频谱选择浮窗
    private android.widget.PopupWindow lyricSearchPopup; // 歌词搜索浮窗

    // 横屏模式
    private boolean isLandscapeMode = false; // 宽>高*1.2 时为横屏
    private com.jingxin.jingxinmusic.view.CoverBorderGradientDrawable coverBorderGradient; // 横屏沉浸封面边缘渐变

    // 播放场景：四风格各持一个 StagePage 实例（组件化第5/6步）
    private CoverSceneHelper sceneHelper;
    /** insets 原始顶部值（未折算，供 onResume 重算避让策略用） */
    private int lastRawTopInset = -1;
    /** insets 原始底部值（导航栏/底置状态栏，未折算） */
    private int lastRawBottomInset = -1;
    private com.jingxin.jingxinmusic.stage.ClassicPageV2 classicV2Page; // 经典
    private com.jingxin.jingxinmusic.stage.ImmersivePageV2 immersiveV2Page; // 沉浸
    private com.jingxin.jingxinmusic.stage.RecordPageV2 recordV2Page; // 唱机
    private com.jingxin.jingxinmusic.stage.CarouselPageV2 carouselV2Page; // 轮播
    private com.jingxin.jingxinmusic.stage.CollagePageV2 collageV2Page;
    private com.jingxin.jingxinmusic.stage.RadioPageV2 radioV2Page; // 电台
    private com.jingxin.jingxinmusic.stage.GalleryPageV2 galleryV2Page; // 画廊
    private com.jingxin.jingxinmusic.stage.StagePage currentScene;
    /** currentScene 本次进入时的方向形态（横竖切换时 layout 前需 exit→enter 重建，等价旧架构两 Scene 实例） */
    private boolean enteredAsLandscape = false;

    // 播放服务
    private MusicPlayerBinder playerBinder;
    private boolean bound = false;
    /** 歌词效果页管理器（顶栏歌词动效键进入·单击退出，星空等纯展示效果层） */
    private com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager lyricEffectManager;
    /** 启动直达歌词动效标记（args 只消费一次）：歌单就绪后自动进入上次记忆的效果 */
    private boolean pendingAutoEnterLyricEffect = false;
    private final Handler uiHandler = new Handler();
    private boolean userSeeking = false;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    // 广播接收器：监听歌曲切换和播放状态
    private BroadcastReceiver songChangedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (MusicPlayerService.ACTION_ARTIST_RESOLVED.equals(action)) {
                // 播放时歌手兑底完成：修正本页显示副本（本页歌对象是广播副本，Service 侧实例已修好）
                String path = intent.getStringExtra(MusicPlayerService.EXTRA_SONG_PATH);
                if (song != null && song.filePath != null && song.filePath.equals(path)) {
                    song.artist = intent.getStringExtra(MusicPlayerService.EXTRA_SONG_ARTIST);
                    String resolvedTitle = intent.getStringExtra(MusicPlayerService.EXTRA_SONG_TITLE);
                    if (resolvedTitle != null && !resolvedTitle.isEmpty()) song.title = resolvedTitle;
                    song.displayName = song.artist + " - " + song.title;
                    stateHub.setSong(song); // 轻刷新标题栏/舞台组件文本（不触发频谱/歌词重建）
                }
                return;
            }
            if (MusicPlayerService.ACTION_SONG_CHANGED.equals(action)) {
                    // 切歌了，更新所有 UI
                Song newSong = Song.fromIntent(intent);
                position = intent.getIntExtra(MusicPlayerService.EXTRA_SONG_INDEX, 0);
                stateHub.setSong(newSong); // 数据中枢同步（组件化第2步）

                // 切歌在「电台↔普通」间翻转时重排页面
                //（进入电台→星空收音机页，离开电台→恢复用户所选风格）
                boolean wasRadio = song != null && song.sourceType == Song.SOURCE_RADIO;
                song = newSong;
                boolean nowRadio = newSong.sourceType == Song.SOURCE_RADIO;
                if (wasRadio != nowRadio) {
                    switchScene();
                }
                // 三随机档 Toast 合并：同一次切歌的随机换风格/换皮肤/换动效收成一条
                //（如「随机 · 沉浸 · 星空 · 流光」），单开一档时仍为「随机 · 沉浸」
                StringBuilder rndToast = new StringBuilder();
                // 随机档：普通歌曲每次切歌重抽一档风格（电台页不抽；离开电台这一跳也换新）。
                // 频谱/背景/封面全部走与手动切换同一条生效路径，规则一致
                if (coverStyle == COVER_STYLE_RANDOM && !nowRadio) {
                    randomizedStyle = pickRandomStyle(randomizedStyle);
                    applyCoverStyleChange(false); // 封面由下方切歌流程统一重载
                    rndToast.append("随机 · ").append(styleNameOf(randomizedStyle));
                }
                // 背景皮肤随机档：每次切歌随机换一种动态皮肤（五种，排除当前）。
                // 生效链与设置页返回路径一致：字段+helper+Hub 同步，视觉由下方切歌流程的
                // loadCover → onCoverArrived → applyBackgroundState 按新 bgSkinMode 分发
                if (SettingsFragment.getSavedBgSkin(requireContext()) == SettingsFragment.BG_SKIN_RANDOM) {
                    int nextBg = SettingsFragment.pickRandomBgSkin(bgSkinMode);
                    SettingsFragment.setRandomBgSkinRoll(requireContext(), nextBg);
                    bgSkinMode = nextBg;
                    sceneHelper.bgSkinMode = nextBg;
                    stateHub.setBgSkinMode(nextBg); // 值必变化（排除当前），Hub 通知 V2 页同步皮肤字段
                    stateHub.setNightMode(visualNight()); // 与 onResume 皮肤切换段一致
                    updateThemeUI();
                    if (rndToast.length() > 0) rndToast.append(" · ");
                    else rndToast.append("随机 · ");
                    rndToast.append(SettingsFragment.bgSkinName(requireContext()));
                }
                // 歌词动效随机档：效果页激活时每次切歌换一档动效（与随机播放风格同规则，避免与当前画面重复）
                if (lyricEffectManager != null && lyricEffectManager.isActive() && isLyricEffectRandomMode()) {
                    com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect next =
                            pickRandomLyricEffect(lyricEffectManager.getCurrentEffect());
                    if (lyricEffectManager.swapEffect(next)) {
                        if (rndToast.length() > 0) rndToast.append(" · ");
                        else rndToast.append("随机 · ");
                        rndToast.append(lyricEffectNameOf(next));
                    }
                }
                if (rndToast.length() > 0) {
                    android.widget.Toast.makeText(requireContext(), rndToast.toString(),
                            android.widget.Toast.LENGTH_SHORT).show();
                }
                // Hub 封面/歌词快照失效（新歌数据到达前，独立页不读到旧歌缓存）
                stateHub.invalidateCoverAndLyric();
                loadCover();
                fetchLyrics();
                checkFavoriteStatus();
                updateDownloadButtonVisibility();
                saveLastPlayed();
            // CarouselV2/CollageV2/RadioV2 切歌后列表同步（activePage 已建则同步，未建则待 enter 时拉取）
            com.jingxin.jingxinmusic.stage.StagePage cp = activePage();
            if (cp instanceof com.jingxin.jingxinmusic.stage.CarouselPageV2) {
                ((com.jingxin.jingxinmusic.stage.CarouselPageV2) cp).syncPlaylistPosition();
            } else if (cp instanceof com.jingxin.jingxinmusic.stage.CollagePageV2) {
                ((com.jingxin.jingxinmusic.stage.CollagePageV2) cp).syncQueueData();
            } else if (cp instanceof com.jingxin.jingxinmusic.stage.RadioPageV2) {
                ((com.jingxin.jingxinmusic.stage.RadioPageV2) cp).syncQueueData();
            } else if (cp instanceof com.jingxin.jingxinmusic.stage.GalleryPageV2) {
                ((com.jingxin.jingxinmusic.stage.GalleryPageV2) cp).syncPlaylistPosition();
            }
                // 切歌时重置自动隐藏计时（新歌重新计算5秒窗口）。
                // 不强制 showControls：控制区/左侧六键面板已隐藏时保持隐藏，
                // 否则每切一首歌左侧面板都会展开动画"弹"一次（用户反馈反复出现）；唤出仍由点屏机制负责
                if (controlsHideEnabled) resetControlsHideTimer();
                // 切歌续跑频谱（sessionId 可能变化，如 ExoPlayer 重建或 MediaPlayer 兜底）
                // 只 start：session 变了引擎自己比对并错峰重建。不能先 release —— 每首歌都
                // 重建 Visualizer 等于每首歌踩一次 8.1 采集线程 release UAF（CFI SIGABRT）
                if (com.jingxin.jingxinmusic.floatwindow.LecoFloatManager.getInstance().isFloating() || (isSpectrumStartable() && bound && playerBinder != null)) {
                    startSpectrumWithPermission();
                }
            } else if (MusicPlayerService.ACTION_PLAY_STATE_CHANGED.equals(action)) {
                // 连续播放失败：服务停止自动切歌，向用户说明原因
                if (intent.getBooleanExtra("play_error", false)) {
                    String msg = intent.getStringExtra("error_message");
                    android.widget.Toast.makeText(requireContext(),
                            msg != null ? msg : "连续播放失败，请检查网络或音乐文件",
                            android.widget.Toast.LENGTH_SHORT).show();
                    // 云盘会话失效：直接弹出对应扫码页，不必让用户再进设置找登录入口
                    com.jingxin.jingxinmusic.ui.CloudAuthPrompt
                            .open(PlayerFragment.this, intent.getStringExtra("auth_source"));
                    return;
                }
                boolean playing = intent.getBooleanExtra(MusicPlayerService.EXTRA_IS_PLAYING, false);
                // 自动隐藏判定用「走带活跃」而非 isPlaying：切歌/缓冲瞬间 isPlaying=false，
                // 不能当成暂停，否则自动连播每首歌都会把控制栏和左侧侧栏强制呼出一次
                boolean active = intent.getBooleanExtra(MusicPlayerService.EXTRA_PLAYBACK_ACTIVE, playing);
                stateHub.setPlaying(playing); // 数据中枢同步
                updatePlayPauseButton(playing);
                updateControlsAutoHideState(active);
            } else if (MusicPlayerService.ACTION_PLAY_ORDER_CHANGED.equals(action)) {
                int order = intent.getIntExtra(MusicPlayerService.EXTRA_PLAY_ORDER, 0);
                stateHub.setPlayOrder(order); // 数据中枢同步
                updatePlayOrderIcon(order);
            } else if (MusicPlayerService.ACTION_THEME_CHANGED.equals(action)) {
                // 高德导航日夜模式切换：只要高德广播状态与当前不同就跟随，
                // 不依赖 amapTriggered 标记（用户手动切主题只是临时设置，高德广播始终可接管）
                boolean amapNight = intent.getBooleanExtra(MusicPlayerService.EXTRA_IS_NIGHT, isNightMode);
                if (amapNight != isNightMode) {
                    // 高德触发的，直接同步
                    setNightModeSynced(amapNight);
                    if (lyricView != null) {
                        lyricView.setThemeMode(visualNight() ?
                                com.jingxin.jingxinmusic.view.LyricView.ThemeMode.NIGHT :
                                com.jingxin.jingxinmusic.view.LyricView.ThemeMode.DAY);
                    }
                        // 双色光晕模式：亮度图后重新映射歌词高亮色（固定用深色）
                        if (isDynamicSkinActive() && lyricView != null && lastAuroraCoverColor != 0) {
                            int lyricColor = CoverColorExtractor.getLyricHighlightColor(lastAuroraCoverColor, false);
                            lyricView.setHighlightColor(lyricColor);
                        }
                        updateThemeUI();
                }
            } else if ("com.jingxin.jingxinmusic.FLOAT_LAYOUT_REFRESH".equals(action)) {
                // 乐酷悬浮进入：按悬浮区域尺寸刷新布局
                if (!isActivityGone()) {
                    int w = getLayoutWidth();
                    int h = getAvailableScreenHeight();
                    detectAndApplyLandscapeMode();
                    applyLayoutMode();
                    sceneLayout(w, h);
                    updateThemeUI();
                    updateLayoutForMode(lyricView.getDisplayMode());
                    lyricView.post(lyricView::refreshTextSize);
                }
            } else if ("com.jingxin.jingxinmusic.SPECTRUM_RESTART".equals(action)) {
                // 乐酷悬浮进入/退出时，重建频谱
                if (com.jingxin.jingxinmusic.floatwindow.LecoFloatManager.getInstance().isFloating() || isSpectrumStartable()) {
                    // 可见 → 引擎幂等续跑（已在跑无感），未跑则补启
                    startSpectrumWithPermission();
                } else {
                    // 不可见 → 让出采集器，MiniFloatService 接管
                    stopSpectrum();
                }
            }
        }
    };

    private ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            playerBinder = (MusicPlayerBinder) service;
            bound = true;

            // 读缓存或扫描歌曲列表（不触发 triggerMediaScan）
            executor.execute(() -> {
                // 同步播放模式图标（进程重启后服务已恢复持久化值，但不广播，需主动读取）
                int order = playerBinder.getPlayOrder();
                uiHandler.post(() -> {
                    // 服务绑定完成：初始状态灌入数据中枢（歌/播放态/模式，组件订阅方自动刷新）
                    stateHub.setSong(playerBinder.getCurrentSong());
                    stateHub.setPlaying(playerBinder.isPlaying());
                    stateHub.setPlayOrder(order);
                    updatePlayOrderIcon(order);
                });
                allSongs = MusicScanner.loadCache(requireContext());
                if (allSongs == null || allSongs.isEmpty()) {
                    allSongs = MusicScanner.scanMusic(requireContext());
                }
                 uiHandler.post(() -> {
                     // 迟到守卫：任务排队期间本实例可能已被替换/离开（用户返回目录又点了新歌，
                     // 新实例会接管恢复）。旧实例若继续执行，会拿过期的 position 翻新队列
                     // 播出错歌（实测：点第5首播出了第3首），直接放弃。
                     if (!isAdded() || isActivityGone()) {
                         return;
                     }
                     if (bound && playerBinder != null && allSongs != null) {
                        // 同步队列上下文给 Service：无 UI 播放（乐酷/后台/车键切歌）时
                        // Service 靠它保存 last_played，防记忆残留旧会话（如旧 B 站歌）
                        playerBinder.setPlaylistContext(playlistMode,
                                "folder".equals(playlistMode) && getArguments() != null
                                        ? getArguments().getStringArrayList("folder_song_paths") : null);
                         if (resumePlay && playerBinder.isPlaying()) {
                            // 从 mini 播放条跳转，音乐已在后台播放，只更新 UI
                            startSpectrumWithPermission();
                            // 通过 Scene 同步播放状态（唱片机同步唱臂等）
                            currentScene.onServiceResumed(true);
                            // 已在后台播放：启用控制栏自动隐藏
                            updateControlsAutoHideState(true);
                        } else if ("folder".equals(playlistMode)) {
                            // 目录模式：播放队列 = 该目录歌曲
                            List<String> folderPaths = getArguments() != null ? getArguments().getStringArrayList("folder_song_paths") : null;
                            if (folderPaths != null && !folderPaths.isEmpty()) {
                                List<Song> folderSongs = new ArrayList<>();
                                for (String path : folderPaths) {
                                    for (Song s : allSongs) {
                                        if (s.filePath != null && s.filePath.equals(path)) {
                                            folderSongs.add(s);
                                            break;
                                        }
                                    }
                                }
                                if (!folderSongs.isEmpty()) {
                                    playerBinder.setPlaylist(folderSongs);
                                    // position 重算：autoResume 恢复时 position 来自全库定位
                                    // （跨队列错用会让 currentIndex 指向别的歌：封面墙展开卡
                                    // 与实际播放不符——华为实测日志实锤），按歌在目录队列内找回位置
                                    if (song != null) {
                                        int folderPos = -1;
                                        for (int i = 0; i < folderSongs.size(); i++) {
                                            Song f = folderSongs.get(i);
                                            if (f == song || (f.id != 0 && f.id == song.id)) {
                                                folderPos = i;
                                                break;
                                            }
                                        }
                                        if (folderPos >= 0) position = folderPos;
                                    }
                                    playSong();
                                } else {
                                    playerBinder.setPlaylist(allSongs);
                                    playSong();
                                }
                            } else {
                                playerBinder.setPlaylist(allSongs);
                                playSong();
                            }
                        } else if ("favorites".equals(playlistMode)) {
                            // 收藏模式：播放队列 = 收藏歌曲
                            File favDir = com.jingxin.jingxinmusic.util.FavoriteManager.getFavoriteDir(requireContext());
                            List<Song> favSongs = FavoriteManager.loadFavorites(favDir);
                            if (!favSongs.isEmpty()) {
                                playerBinder.setPlaylist(favSongs);
                                // 从收藏列表中找到匹配歌曲的位置
                                int favPos = 0;
                                for (int i = 0; i < favSongs.size(); i++) {
                                    if (favSongs.get(i).filePath != null &&
                                            favSongs.get(i).filePath.equals(song.filePath)) {
                                        favPos = i;
                                        break;
                                    }
                                }
                                position = favPos;
                                playSong();
                            } else {
                                playerBinder.setPlaylist(allSongs);
                                playSong();
                            }
                         } else if ("webdav".equals(playlistMode) || "bili".equals(playlistMode) || "radio".equals(playlistMode) || "playlist".equals(playlistMode) || (getArguments() != null && getArguments().getBoolean("from_webdav", false))) {
                            // WebDAV/B站/电台模式：从SharedPreferences恢复播放列表
                            List<Song> savedSongs = loadWebDavPlaylist();
                            if (!savedSongs.isEmpty()) {
                                playerBinder.setPlaylist(savedSongs);
                                // position优先从"position"取（正常浏览点击），"song_index"是自动恢复时的备选
                                int savedIndex = getArguments() != null ? getArguments().getInt("song_index", -1) : -1;
                                if (position >= 0 && position < savedSongs.size()) {
                                    // 从"position"已取到有效值，直接用
                                } else if (savedIndex >= 0 && savedIndex < savedSongs.size()) {
                                    // 自动恢复场景
                                    position = savedIndex;
                                } else {
                                    position = 0;
                                }
                                // 用播放列表中完整字段的歌曲替代可能缺失字段的song
                                song = savedSongs.get(position);
                                playSong();
                            } else {
                                // 降级：单曲播放
                                playerBinder.setPlaylist(java.util.Collections.singletonList(song));
                                position = 0;
                                playSong();
                            }
                        } else {
                            playerBinder.setPlaylist(allSongs);
                            playSong();
                        }
                        // 列表就绪后：若当前为轮播/拼贴/电台页，全量灌入
                        com.jingxin.jingxinmusic.stage.StagePage cp2 = activePage();
                        if (cp2 instanceof com.jingxin.jingxinmusic.stage.CarouselPageV2) {
                            ((com.jingxin.jingxinmusic.stage.CarouselPageV2) cp2).syncPlaylistPosition();
                        } else if (cp2 instanceof com.jingxin.jingxinmusic.stage.CollagePageV2) {
                            ((com.jingxin.jingxinmusic.stage.CollagePageV2) cp2).syncQueueData();
                        } else if (cp2 instanceof com.jingxin.jingxinmusic.stage.RadioPageV2) {
                            ((com.jingxin.jingxinmusic.stage.RadioPageV2) cp2).syncQueueData();
                        } else if (cp2 instanceof com.jingxin.jingxinmusic.stage.GalleryPageV2) {
                            ((com.jingxin.jingxinmusic.stage.GalleryPageV2) cp2).syncPlaylistPosition();
                        }
                        // 启动直达歌词动效：歌单就绪后进入上次记忆的效果（仅冷启动首次，消费即失效）
                        if (pendingAutoEnterLyricEffect) {
                            pendingAutoEnterLyricEffect = false;
                            enterRememberedLyricEffect();
                        }
                    }
                });
            });
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            playerBinder = null;
            bound = false;
        }
    };

    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            if (bound && playerBinder != null && !userSeeking) {
                int currentPosition = playerBinder.getCurrentPosition();
                int duration = playerBinder.getDuration();
                if (duration > 0) {
                    // 数据中枢：进度唯一写入点，ProgressPanel/歌词等订阅方各自消费
                    // （旧 lyricView 直调已删：V2 页四实例均订阅 ProgressObserver）
                    stateHub.setProgress(currentPosition, duration);
                }
            }
            uiHandler.postDelayed(this, PROGRESS_UPDATE_INTERVAL);
        }
    };

    // ===== 控制栏自动隐藏（精简模式）实现 =====

    /** 重置自动隐藏计时器：每次触摸/播放/切歌后重算延时窗口 */
    private void resetControlsHideTimer() {
        uiHandler.removeCallbacks(controlsHideRunnable);
        int delay = getControlsHideDelayMs();
        // 配置为"不隐藏"(-1)则禁用
        if (delay < 0) {
            controlsHideEnabled = false;
            showControls(false);
            return;
        }
        // 仅播放中启用（暂停/未开始保持常显）
        if (controlsHideEnabled && !controlsHidden) {
            uiHandler.postDelayed(controlsHideRunnable, delay);
        }
    }

    /** 停止并清除自动隐藏计时 */
    private void stopControlsHideTimer() {
        uiHandler.removeCallbacks(controlsHideRunnable);
    }

    private final Runnable controlsHideRunnable = new Runnable() {
        @Override
        public void run() {
            if (controlsHideEnabled && !controlsHidden) {
                hideControls();
            }
        }
    };

    /** 隐藏控制栏（精简模式）：旧共享实例已 GONE（info_panel 收纳），仅驱动 V2 页 */
    private void hideControls() {
        if (controlsHidden) return;
        controlsHidden = true;
        syncPagesControlsHidden(true);
    }

    /** 恢复控制栏，可选重置隐藏计时 */
    private void showControls(boolean resetTimer) {
        if (!controlsHidden) {
            if (resetTimer) resetControlsHideTimer();
            return;
        }
        controlsHidden = false;
        syncPagesControlsHidden(false);
        if (resetTimer) resetControlsHideTimer();
    }

    /** 控制条隐藏态同步到全部已建页（仅活跃页可见，其余页同步后状态一致，进入时立即应用） */
    private void syncPagesControlsHidden(boolean hidden) {
        if (classicV2Page != null) classicV2Page.setControlsHiddenFromHost(hidden);
        if (recordV2Page != null) recordV2Page.setControlsHiddenFromHost(hidden);
        if (carouselV2Page != null) carouselV2Page.setControlsHiddenFromHost(hidden);
        if (immersiveV2Page != null) immersiveV2Page.setControlsHiddenFromHost(hidden);
        if (galleryV2Page != null) galleryV2Page.setControlsHiddenFromHost(hidden);
    }

    /** 根据播放状态更新自动隐藏开关：播放中启用，暂停/停止禁用并强制显示 */
    private void updateControlsAutoHideState(boolean playing) {
        if (playing) {
            if (!controlsHideEnabled) {
                controlsHideEnabled = true;
                // 开始播放：先显示控制栏并重置5秒计时
                showControls(false);
                resetControlsHideTimer();
            }
        } else {
            // 暂停/停止：禁用自动隐藏并强制恢复控制栏
            controlsHideEnabled = false;
            stopControlsHideTimer();
            showControls(false);
        }
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 获取传入的歌曲信息
        Bundle args = getArguments();
        if (args != null) {
            Intent temp = new Intent();
            temp.putExtras(args);
            song = Song.fromIntent(temp);
            position = args.getInt("position", 0);
            playlistMode = args.getString("playlist_mode");
            if (playlistMode == null) playlistMode = "all";
            resumePlay = args.getBoolean("resume_play", false);
            resumePosition = args.getLong("resume_position", 0L);
            pendingAutoEnterLyricEffect = args.getBoolean("auto_enter_lyric_effect", false);
        }
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.activity_player, container, false);
        mRootView = view;

        // 初始化视图
          // 歌名+歌手组件
        // 过渡期兼容：Scene 布局手术仍直接访问文本 View
        // 歌词数据泵：detached 实例（fetchLyrics/搜索回填写入点 → Hub 广播到 V2 页；
        // 旧 lyric_view 节点已删，V2 页各持显示实例）
        lyricView = new LyricView(requireContext());
        // 频谱真值锚：detached 实例（不挂视图树，仅承载 prefs 样式读写与采集参数；
        // 旧 spectrum_view 节点已删，V2 页各持显示实例）
        spectrumView = new SpectrumView(requireContext());
        // 进度组件（SeekBar+双时间，事件经 Listener 上抛）
        // 底部控制条组件（内部含7键：播放/上一首/下一首/模式/历史/收藏/下载）

        // 初始化 CoverScene 策略
        initCoverScene();

        // 全局布局回调重算顶部避让：沉浸切换/旋转/悬浮导致窗口挪位时，
        // onResume 同步测量会读到旧窗口位置（getLocationOnScreen 竞态），布局完成后重测即真值
        mRootView.getViewTreeObserver().addOnGlobalLayoutListener(this::refreshTopAvoidance);

        // 延迟检测横屏模式（等视图布局完成）
        // 用根布局 onLayoutChange（root_layout）监听尺寸变化自动切换横竖屏布局。
        // 注意不能挂 android.R.id.content：Fragment inflate 出的 view 里永远找不到它
        // （旧代码挂在这里的监听从未生效过），方向变化兜底依赖下方 rootFrameLayout 的
        // onLayoutChange + HostActivity 配置变化时的 FLOAT_LAYOUT_REFRESH 广播
        isLandscapeMode = false;

        // 在根 FrameLayout 上监听尺寸变化（车机调整应用宽度时触发）
        android.widget.FrameLayout rootFrameLayout = view.findViewById(R.id.root_layout);

        // 歌词效果页体系：顶栏歌词动效键进入（全风格）、单击退出、无按键纯展示
        lyricEffectManager = new com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager(
                com.jingxin.jingxinmusic.player.PlayerStateHub.get(),
                rootFrameLayout,
                new com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.SongProvider() {
                    @Override
                    public java.util.List<com.jingxin.jingxinmusic.model.Song> getPlaylist() {
                        return (bound && playerBinder != null) ? playerBinder.getPlaylist() : null;
                    }

                    @Override
                    public int getCurrentIndex() {
                        return (bound && playerBinder != null) ? playerBinder.getCurrentIndex() : -1;
                    }
                },
                () -> lyricView != null ? lyricView.getCurrentHighlightColor() : 0,
                new com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.PlayerController() {
                    @Override public void playPrevious() { PlayerFragment.this.playPrevious(); }
                    @Override public void togglePlayPause() { PlayerFragment.this.togglePlayPause(); }
                    @Override public void playNext() { PlayerFragment.this.playNext(); }
                    @Override public void playSongAt(int delta) { PlayerFragment.this.playSongAt(delta); }
                });
        // 效果页退出回调：皮肤背景恢复帧链；拼贴页恢复卡内频谱（detach 时刻）
        lyricEffectManager.setOnDetachListener(() -> {
            com.jingxin.jingxinmusic.stage.StagePage cp = activePage();
            if (cp != null) cp.setBackdropSuspended(false);
            if (cp instanceof com.jingxin.jingxinmusic.stage.CollagePageV2) {
                ((com.jingxin.jingxinmusic.stage.CollagePageV2) cp).setEffectPageActive(false);
            }
        });
        // 低频能量源（时计摆轮；无频谱时返 0，机芯恒速）
        lyricEffectManager.setBassEnergyProvider(() -> {
            if (System.currentTimeMillis() - bassLastUpdateMs > BASS_STALE_MS) return 0f;
            return bassEnergySmoothed;
        });

        if (rootFrameLayout != null) {
            rootFrameLayout.addOnLayoutChangeListener(
                    (View v, int left, int top, int right, int bottom,
                     int oldLeft, int oldTop, int oldRight, int oldBottom) -> {
                        if (isActivityGone()) return;
                        int newWidth = right - left;
                        int newHeight = bottom - top;
                        int oldWidth = oldRight - oldLeft;
                        int oldHeight = oldBottom - oldTop;
                        // 宽或高任一变化都重排（原条件只看宽：乐酷画中画纯调高度时
                        // 全部程序化布局公式按旧高度跑，封面顶距/控制条底距/字号全错位）
                        if (newWidth > 0 && (newWidth != oldWidth || newHeight != oldHeight)) {
                            // 横竖屏切换时关闭频谱选择弹窗
                            if (spectrumPickerPopup != null && spectrumPickerPopup.isShowing()) {
                                spectrumPickerPopup.dismiss();
                            }
                            if (effectPickerPopup != null && effectPickerPopup.isShowing()) {
                                effectPickerPopup.dismiss();
                            }
                            if (stylePickerPopup != null && stylePickerPopup.isShowing()) {
                                stylePickerPopup.dismiss();
                            }
                            // 重新检测横竖屏并应用完整布局
                            detectAndApplyLandscapeMode();
                            applyLayoutMode();
                            // 始终重新layout，更新频谱位置（圆环模式需要跟随封面中心）
                            int w = getLayoutWidth();
                            int h = getAvailableScreenHeight();
                            sceneLayout(w, h);
                            updateThemeUI();
                            updateLayoutForMode(lyricView.getDisplayMode());
                            // 兕底：Scene.layout() 设置了 LyricView 新 LayoutParams，
                            // 但 onSizeChanged 在下一帧才触发，存在时序窗口。
                            // post 一次 refreshTextSize 确保字号立即重算+重绘。
                             lyricView.post(lyricView::refreshTextSize);
                         }
                     });
         }

        // 首次必须应用竖屏布局（设置封面占位等）——通过 scene layout
        syncSceneState();
        sceneLayout(getLayoutWidth(), getAvailableScreenHeight());

        // 读取主题状态并同步所有 UI
        Context ctx = requireContext();
        isNightMode = ctx.getSharedPreferences("theme", Context.MODE_PRIVATE).getBoolean("isNight", true);
        coverStyle = readSavedCoverStyle(ctx);
        bgSkinMode = SettingsFragment.getBgSkin(ctx);
        stateHub.setBgSkinMode(bgSkinMode); // 必须在读取 bgSkinMode 之后写中枢（此前写在读取前，恒写 0=默认皮肤）
        stateHub.setNightMode(visualNight()); // 固定夜间皮肤：中枢夜态按 visualNight 收敛（须在读到 bgSkinMode/coverStyle 后）
        sceneHelper.bgSkinMode = bgSkinMode; // 同步到 helper，确保 enter() 能正确判断
        sceneHelper.coverStyle = coverStyle;
        // 在初始化场景前先检测横竖屏（OnGlobalLayoutListener是异步的，会太晚）
        detectAndApplyLandscapeMode();
        ThemeColors.init(ctx);
        ThemeColors.restoreDominant(ctx); // 冷启动恢复持久化主色（与首页同步）
        updateThemeUI();
        lyricView.setThemeMode(isNightMode
                ? com.jingxin.jingxinmusic.view.LyricView.ThemeMode.NIGHT
                : com.jingxin.jingxinmusic.view.LyricView.ThemeMode.DAY);

        // 封面风格初始化：统一走 switchScene（currentScene 已在 onCreateView 由
        // initCurrentSceneHolder 建立+enter；此处按保存风格切换，保存=新经典时无需动作）
        syncSceneState();
        switchScene();

        // 显示歌曲信息
        updateDownloadButtonVisibility();


        // 控制按钮：事件已在 ControlBar.Listener 中统一接入（controlBar.setListener）

        // 歌词区域：单击切换模式（V2 页内自管联动；Fragment 仅同步旧共享实例显示模式）

        // 注册广播接收器（监听切歌和播放状态）
            IntentFilter filter = new IntentFilter();
            filter.addAction(MusicPlayerService.ACTION_SONG_CHANGED);
            filter.addAction(MusicPlayerService.ACTION_ARTIST_RESOLVED);
            filter.addAction(MusicPlayerService.ACTION_PLAY_STATE_CHANGED);
            filter.addAction(MusicPlayerService.ACTION_PLAY_ORDER_CHANGED);
            filter.addAction(MusicPlayerService.ACTION_THEME_CHANGED);
            filter.addAction("com.jingxin.jingxinmusic.SPECTRUM_RESTART");
            filter.addAction("com.jingxin.jingxinmusic.FLOAT_LAYOUT_REFRESH");
        CompatUtil.safeRegisterReceiver(requireContext(), songChangedReceiver, filter);

        // 绑定播放服务
        Intent serviceIntent = new Intent(requireContext(), MusicPlayerService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            requireContext().startForegroundService(serviceIntent);
        } else {
            requireContext().startService(serviceIntent);
        }
        requireContext().bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE);

        // 加载封面
        loadCover();

        // 检查收藏状态
        checkFavoriteStatus();

        // 加载歌词
        fetchLyrics();

        // 开始进度更新
        uiHandler.post(progressRunnable);


        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        // 播放页沉浸：背景/封面顶到状态栏（沉浸透明），按钮避让由 StatusBarAvoid 公式自动接管
        if (getActivity() instanceof HostActivity) {
            ((HostActivity) getActivity()).setStatusBarImmersive(true);
        }
        // 窗口状态可能已变：立即重算一次；沉浸切换后的窗口挪位由全局布局回调兜底
        refreshTopAvoidance();
        // 设置页可能改过歌词字号档位：五个风格页统一重算一次（无歌词页空桩）
        for (com.jingxin.jingxinmusic.stage.StagePage p : new com.jingxin.jingxinmusic.stage.StagePage[]{
                classicV2Page, immersiveV2Page, recordV2Page, carouselV2Page, galleryV2Page}) {
            if (p != null) p.refreshLyricSizes();
        }
        // 从设置页返回时重读背景皮肤和封面风格，切换即时生效
        int savedBgSkin = SettingsFragment.getBgSkin(requireContext());
        int savedCoverStyle = readSavedCoverStyle(requireContext());
        boolean skinOrStyleChanged = savedBgSkin != bgSkinMode || savedCoverStyle != coverStyle;
        if (skinOrStyleChanged) {
            bgSkinMode = savedBgSkin;
            coverStyle = savedCoverStyle;
            sceneHelper.bgSkinMode = bgSkinMode;
            sceneHelper.coverStyle = coverStyle;
            stateHub.setBgSkinMode(bgSkinMode); // Hub 同步（V2 自持页订阅皮肤通道）
            stateHub.setNightMode(visualNight()); // 皮肤/风格切换会改变固定夜间档，收敛中枢夜态
            updateThemeUI();
            // 不在「双色光晕+非沉浸」组合时，恢复自定义歌词高亮色
            if (!(isDynamicSkinActive()) && lyricView != null) {
                lyricView.restoreHighlightColor();
            }
            loadCover();
        }
        // 从列表页返回时同步主题（列表页可能切换了日夜模式）
        boolean savedNight = requireContext().getSharedPreferences("theme", Context.MODE_PRIVATE).getBoolean("isNight", true);
        if (savedNight != isNightMode) {
            setNightModeSynced(savedNight);
            updateThemeUI();
            lyricView.setThemeMode(visualNight()
                    ? com.jingxin.jingxinmusic.view.LyricView.ThemeMode.NIGHT
                    : com.jingxin.jingxinmusic.view.LyricView.ThemeMode.DAY);
            // 双色光晕模式：日夜切换后重新映射歌词高亮色（固定用深色）
            if (isDynamicSkinActive() && lyricView != null && lastAuroraCoverColor != 0) {
                int lyricColor = CoverColorExtractor.getLyricHighlightColor(lastAuroraCoverColor, false);
                lyricView.setHighlightColor(lyricColor);
            }
        }
        // 频谱开关：关闭时隐藏频谱View并停止，开启时恢复
        boolean spectrumEnabled = SettingsFragment.isSpectrumEnabled(requireContext());
        if (!spectrumEnabled) {
            stopSpectrum();
        } else {
            // RECORD_AUDIO 弹窗被首启悬浮窗设置页吞掉（发起时非 resumed，系统不给结果回调）：
            // 回前台发现结果未落且仍未授权 → 补弹；被吞不占配额，用户真拒绝才停
            if (spectrumPermOutstanding && androidx.core.content.ContextCompat
                    .checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                spectrumPermOutstanding = false; // 请求成功发起会重新置位；被吞则下次 onResume 再补
                requestSpectrumMicPermission();
            }
            if (bound && playerBinder != null && playerBinder.isPlaying()) {
                startSpectrumWithPermission();
            }
        }
        spectrumProbeRetries = 0; // 回前台重置接力计数，允许新一轮探测
    }

    @Override
    public void onPause() {
        super.onPause();
        // 不在 onPause 停频谱：分屏/车机系统会频繁触发 onPause/onResume 循环
    }

    @Override
    public void onStop() {
        super.onStop();
        // 不在 onStop 停频谱：车机系统会疯狂循环 onResume/onStop（间隔 20-50ms），每次停掉重建导致频谱闪一下就消失
        // 频谱只由以下场景停止：跨端抢占（SpectrumEngine 引擎内同步仲裁）、切歌重建、用户关开关、onDestroyView
        // 但 aurora 帧链必须挂起：车机 ROM 退后台不下发窗口隐藏，isShown 仍 true，止损不触发，
        // 后台空转 28Hz（MEK-MX8Q 日志实锤）；闸门幂等且无视觉副作用，快速循环无害
        setStagePagesHostResumed(false);
    }

    @Override
    public void onStart() {
        super.onStart();
        setStagePagesHostResumed(true);
    }

    /** 前后台闸门分发给四场景页（页内转发给 aurora 竖/横双实例，未装页空桩） */
    private void setStagePagesHostResumed(boolean resumed) {
        com.jingxin.jingxinmusic.stage.StagePage[] pages =
                {classicV2Page, immersiveV2Page, recordV2Page, carouselV2Page, galleryV2Page};
        for (com.jingxin.jingxinmusic.stage.StagePage p : pages) {
            if (p != null) p.setHostResumed(resumed);
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 横竖屏切换时关闭频谱选择弹窗
        if (spectrumPickerPopup != null && spectrumPickerPopup.isShowing()) {
            spectrumPickerPopup.dismiss();
        }
        if (effectPickerPopup != null && effectPickerPopup.isShowing()) {
            effectPickerPopup.dismiss();
        }
        if (stylePickerPopup != null && stylePickerPopup.isShowing()) {
            stylePickerPopup.dismiss();
        }
        if (lyricEffectPickerPopup != null && lyricEffectPickerPopup.isShowing()) {
            lyricEffectPickerPopup.dismiss();
        }
        if (lyricSearchPopup != null && lyricSearchPopup.isShowing()) {
            lyricSearchPopup.dismiss();
        }
        if (playbackPopup != null && playbackPopup.isShowing()) {
            playbackPopup.dismiss();
        }
        // 延迟一帧再检测，确保 DisplayMetrics 已更新
        uiHandler.post(() -> {
            boolean wasLandscape = isLandscapeMode;
            detectAndApplyLandscapeMode();
            if (wasLandscape != isLandscapeMode) {
                applyLayoutMode();
                updateThemeUI();
                updateLayoutForMode(lyricView.getDisplayMode());
            }
        });
    }

    private boolean isActivityGone() {
        Activity a = getActivity();
        return a == null || a.isFinishing() || a.isDestroyed();
    }

    private void runOnUi(Runnable r) {
        Activity a = getActivity();
        if (a != null) a.runOnUiThread(r);
    }

    private void playSong() {
        if (bound && playerBinder != null && song != null) {
            // 确保 position 与实际 playlist 匹配（position 可能来自 allSongs 索引，
            // 但 setPlaylist 设置的播放列表可能更小，如 folder/收藏模式）
            List<Song> playlist = playerBinder.getPlaylist();
            if (playlist != null && position >= playlist.size()) {
                // 在新播放列表中查找当前歌曲的实际位置
                int realPos = -1;
                for (int i = 0; i < playlist.size(); i++) {
                    Song s = playlist.get(i);
                    if ((s.filePath != null && s.filePath.equals(song.filePath)) ||
                        (s.contentUri != null && s.contentUri.equals(song.contentUri))) {
                        realPos = i;
                        break;
                    }
                }
                position = realPos >= 0 ? realPos : 0;
            }
            // 恢复播放进度：仅首次调用时设置，之后清零避免切歌误 seek
            if (resumePosition > 0 && playerBinder != null) {
                playerBinder.setPendingSeekPosition(resumePosition);
                resumePosition = 0;
            }
            playerBinder.playSong(song, position);
            startSpectrumWithPermission();
            saveLastPlayed();
            // 开始播放：启用控制栏自动隐藏
            updateControlsAutoHideState(true);
        }
    }

    /**
     * 轮播模式点击侧边封面切歌
     */
    /**
     * 从轮播模式切歌，参数为偏移量（delta）
     * delta=-1=上一曲, +1=下一曲, -2/+2跳两首
     */
    private void playSongAt(int delta) {
        if (bound && playerBinder != null) {
            int curIdx = playerBinder.getCurrentIndex();
            java.util.List<Song> playlist = playerBinder.getPlaylist();
            if (playlist != null && !playlist.isEmpty()) {
                // 列表首尾循环：轮播卡片越过列表末端/首端时回到另一头（与卡片显示一致）
                int size = playlist.size();
                int newIdx = ((curIdx + delta) % size + size) % size;
                Song newSong = playlist.get(newIdx);
                // 同步 allSongs 中的 position
                if (allSongs != null) {
                    int allPos = allSongs.indexOf(newSong);
                    if (allPos >= 0) position = allPos;
                }
                song = newSong;
                playerBinder.playSongAtPosition(newIdx);
                    startSpectrumWithPermission();
                loadCover();
                fetchLyrics();
                checkFavoriteStatus();
                updateDownloadButtonVisibility();
                saveLastPlayed();
                // 切歌：启用自动隐藏并重置计时
                updateControlsAutoHideState(true);
            }
        }
    }

    /**
     * 拼贴墙点卡绝对定位播放（队列真实索引）
     * 不直接 binder.playSongAtPosition：走 playSongAt 同链路（allSongs position 同步/频谱/歌词/收藏全刷新）
     */
    private void playSongAtPosition(int queueIndex) {
        if (bound && playerBinder != null) {
            java.util.List<Song> pl = playerBinder.getPlaylist();
            if (pl != null && queueIndex >= 0 && queueIndex < pl.size()) {
                playSongAt(queueIndex - playerBinder.getCurrentIndex());
                // 乐观置播放态：服务 prepare→onIsPlayingChanged→广播回 Hub 有半拍延迟，
                // 点卡瞬间墙上就该亮起播放图形（广播到达后自然校正）
                stateHub.setPlaying(true);
            }
        }
    }

    /**
     * 初始 currentScene 持有者：新经典 V2 adapter，并立即 enter 保证 install
     * （首个 onLayoutChange 前页面必须就绪，否则页面字段全 null）。
     */
    /** 页面首次挂载到宿主（旧 StagePageAdapter.enter 的懒安装拆平后改由 Fragment 在建页时触发） */
    private void installV2Page(com.jingxin.jingxinmusic.stage.StagePage page) {
        page.install(android.view.LayoutInflater.from(requireContext()), (android.view.ViewGroup) sceneHelper.rootLayout);
    }

    /**
     * 场景布局统一入口：方向变化时先重入（旧架构横竖是两个 Scene 实例，合并单实例后
     * 不重入则页面停留在旧方向形态：沉浸横→竖封面不重铺/渐变层残留等）
     */
    private void sceneLayout(int width, int height) {
        if (currentScene != null && enteredAsLandscape != isLandscapeMode) {
            currentScene.exit();
            enteredAsLandscape = isLandscapeMode;
            currentScene.enter();
        }
        if (currentScene != null) currentScene.layout(width, height);
    }

    private void initCurrentSceneHolder() {
        currentScene = ensurePage(COVER_STYLE_CLASSIC_V2);
        syncSceneState();
        enteredAsLandscape = isLandscapeMode;
        currentScene.enter();
        currentScene.onStyleEnter();
    }

    /**
     * 频谱可启动判断：Fragment 生命周期至少 STARTED
     * 用 STARTED 而非 RESUMED：乐酷分屏下 Activity 长时间 paused 但窗口可见可交互，
     * onServiceConnected 异步回调落在 paused 窗口时 isResumed 守卫会吞掉频谱启动
     * （fragment 1.5.4 无 isStarted()，用 Lifecycle 状态等价判断）
     */
    private boolean isSpectrumStartable() {
        return getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED);
    }

    /**
     * 频谱数据分发
     */
    private void feedSpectrumData(float[] magnitudes, float maxMag) {
        com.jingxin.jingxinmusic.stage.StagePage p = activePage();
        if (p != null) p.feedSpectrumData(magnitudes, maxMag);
    }

    /**
     * 当前风格对应的活跃页（未建返回 null）。
     * 不用 currentScene：onCreateView 早期 coverStyle 已读 prefs 但 switchScene 未跑，
     * currentScene 仍是经典页，此时不应喂新风格页。
     */
    private com.jingxin.jingxinmusic.stage.StagePage activePage() {
        switch (effectiveCoverStyle()) {
            case COVER_STYLE_IMMERSIVE_V2:  return immersiveV2Page;
            case COVER_STYLE_RECORD_V2:     return recordV2Page;
            case COVER_STYLE_CAROUSEL_V2:   return carouselV2Page;
            case COVER_STYLE_COLLAGE_V2:   return collageV2Page;
            case COVER_STYLE_RADIO_V2:     return radioV2Page;
            case COVER_STYLE_GALLERY_V2: return galleryV2Page;
            case COVER_STYLE_CLASSIC_V2:
            default:                        return classicV2Page;
        }
    }

    private void startSpectrumWithPermission() {
        if (!SettingsFragment.isSpectrumEnabled(requireContext())) return;
        // 引擎 request 幂等（同 owner 同 session 不重建，session 变化自动重建），防重入
        // 乐酷悬浮模式或 Fragment started 时才启动频谱
        // 注意用 isStarted 而非 isResumed：乐酷分屏下 Activity 长时间 paused 但窗口可见可交互，
        // onServiceConnected 异步回调落在 paused 窗口时 isResumed 守卫会吞掉频谱启动
        if (!com.jingxin.jingxinmusic.floatwindow.LecoFloatManager.getInstance().isFloating() && !isSpectrumStartable()) {
            // 极早期竞态保险网：延迟重试补启动，防止频谱被吞
            scheduleSpectrumResumeRetry();
            return;
        }
        // Visualizer 只需要 MODIFY_AUDIO_SETTINGS（安装即授予），不需要 RECORD_AUDIO
        // 先直接尝试 Visualizer，失败后再请求 RECORD_AUDIO 降级到 AudioRecord
        startSpectrum();
    }

    /**
     * 频谱启动竞态保险网：onServiceConnected 等异步回调落在 Fragment 未 started 时，
     * 延迟重试补启动（最多 5 次 × 200ms），onDestroyView 清理
     */
    private void scheduleSpectrumResumeRetry() {
        if (spectrumResumeRetryCount >= SPECTRUM_RESUME_MAX_RETRIES) {
            return;
        }
        spectrumResumeRetryCount++;
        uiHandler.removeCallbacks(spectrumResumeRetryRunnable);
        uiHandler.postDelayed(spectrumResumeRetryRunnable, SPECTRUM_RESUME_RETRY_INTERVAL_MS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 100) {
            spectrumPermOutstanding = false; // 结果已落：不再补弹
            uiHandler.removeCallbacks(spectrumPermPollRunnable);
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // 授权落地：完整重启引擎（release+request），等价重启进程时引擎得到的重建机会。
                // 直接 request 幂等跳过（同 owner 已在跑），mic 线程读到零数据的问题无法自愈
                stopSpectrum();
                startSpectrum();
            } else {
                // 用户明确拒绝：不再自动骚扰；重装/去系统设置手动开可恢复
                spectrumPermDenied = true;
            }
        }
    }

    private void togglePlayPause() {
        if (bound && playerBinder != null) {
            playerBinder.togglePlayPause();
            updatePlayPauseButton(playerBinder.isPlaying());
            updateControlsAutoHideState(playerBinder.isPlaying());
        }
    }

    private void playPrevious() {
        if (bound && playerBinder != null) {
            playerBinder.playPrevious();
            resetControlsHideTimer();
        }
    }

    private void playNext() {
        if (bound && playerBinder != null) {
            playerBinder.playNext();
            resetControlsHideTimer();
        }
    }

    // ==================== 长按切文件夹（本地全库） ====================

    /** 取路径的直接父目录（顶层文件返回 "/"） */
    private static String parentDirOf(String path) {
        int i = path.lastIndexOf('/');
        return i > 0 ? path.substring(0, i) : "/";
    }

    /** 取路径末段名称（Toast 显示用） */
    private static String lastSegment(String path) {
        int i = path.lastIndexOf('/');
        return (i >= 0 && i < path.length() - 1) ? path.substring(i + 1) : path;
    }

    /**
     * 长按上一首/下一首：本地全库文件夹间切换。
     * 以当前歌的直接父目录在「全库所有含歌目录（按完整路径排序）」中的位置为基准，
     * 跳到相邻文件夹（首尾循环）并播其第一首（失效文件顺延，最多试 3 首）。
     * 播放队列同步切为该文件夹（folder 模式，上下文同步服务端与本页 args，防重启恢复错位）。
     * 非本地歌 / 只有一个文件夹 / 定位失败时降级为普通上一首/下一首。
     */
    private void switchFolder(int direction) {
        if (!bound || playerBinder == null) return;
        Song cur = playerBinder.getCurrentSong();
        if (cur == null || cur.filePath == null || !cur.filePath.startsWith("/")
                || allSongs == null || allSongs.isEmpty()) {
            if (direction > 0) playNext(); else playPrevious();
            return;
        }
        // 全库按直接父目录分组（TreeMap 完整路径排序：跨歌手/层级循环，顺序稳定）
        java.util.TreeMap<String, List<Song>> dirs = new java.util.TreeMap<>();
        for (Song s : allSongs) {
            if (s.filePath == null || !s.filePath.startsWith("/")) continue;
            String d = parentDirOf(s.filePath);
            List<Song> l = dirs.get(d);
            if (l == null) { l = new ArrayList<>(); dirs.put(d, l); }
            l.add(s);
        }
        if (dirs.size() <= 1) {
            if (direction > 0) playNext(); else playPrevious();
            return;
        }
        List<String> dirList = new ArrayList<>(dirs.keySet());
        int curIdx = dirList.indexOf(parentDirOf(cur.filePath));
        if (curIdx < 0) { // 当前歌目录不在库中（缓存陈旧）：降级普通切歌
            if (direction > 0) playNext(); else playPrevious();
            return;
        }
        int size = dirList.size();
        int targetIdx = ((curIdx + direction) % size + size) % size;
        String targetDir = dirList.get(targetIdx);
        List<Song> folderSongs = dirs.get(targetDir);
        // 第一首失效顺延，最多试 3 首（只 stat 3 次，不批量校验全库）
        Song pick = null;
        int pickIdx = -1;
        for (int i = 0; i < folderSongs.size() && i < 3; i++) {
            Song s = folderSongs.get(i);
            if (new java.io.File(s.filePath).exists()) { pick = s; pickIdx = i; break; }
        }
        if (pick == null) {
            android.widget.Toast.makeText(requireContext(), "目标文件夹没有可播放的歌曲", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        // 队列与上下文同步切为该文件夹（folder 模式）
        ArrayList<String> paths = new ArrayList<>();
        for (Song s : folderSongs) paths.add(s.filePath);
        playerBinder.setPlaylistContext("folder", paths);
        playerBinder.setPlaylist(folderSongs);
        if (getArguments() != null) {
            getArguments().putStringArrayList("folder_song_paths", paths);
        }
        playlistMode = "folder";
        song = pick;
        position = pickIdx;
        playerBinder.playSongAtPosition(pickIdx);
        startSpectrumWithPermission();
        loadCover();
        fetchLyrics();
        checkFavoriteStatus();
        updateDownloadButtonVisibility();
        saveLastPlayed();
        updateControlsAutoHideState(true);
        android.widget.Toast.makeText(requireContext(), "已切换到 " + lastSegment(targetDir), android.widget.Toast.LENGTH_SHORT).show();
    }

    /**
     * 切换播放顺序：顺序 → 随机 → 单曲循环
     */
    private void togglePlayOrder() {
        if (bound && playerBinder != null) {
            int current = playerBinder.getPlayOrder();
            int next = (current + 1) % 3;
            playerBinder.setPlayOrder(next);
            updatePlayOrderIcon(next);
            String[] names = {"顺序播放", "随机播放", "单曲循环"};
            android.widget.Toast.makeText(requireContext(), names[next], android.widget.Toast.LENGTH_SHORT).show();
            resetControlsHideTimer();
        }
    }

    private void updatePlayOrderIcon(int order) {
    }

    /**
     * 切换收藏状态
     */
    private void toggleFavorite() {
        if (song == null) return;
        resetControlsHideTimer();
        // 电台走专属收藏夹（radio_favorites），不与歌曲收藏混存
        //（防主收藏Tab把台名当歌名搜出错误封面）
        boolean radio = song.sourceType == Song.SOURCE_RADIO;
        File favDir = radio
                ? com.jingxin.jingxinmusic.util.RadioFavoriteManager.getRadioFavDir(requireContext())
                : com.jingxin.jingxinmusic.util.FavoriteManager.getFavoriteDir(requireContext());

        if (isFavorite) {
            FavoriteManager.removeFavorite(favDir, song);
            // 电台历史遗留：修复前误存进歌曲收藏夹的条目一并清除
            //（removeFavorite 无匹配时为空操作，安全）
            if (radio) {
                FavoriteManager.removeFavorite(
                        com.jingxin.jingxinmusic.util.FavoriteManager.getFavoriteDir(requireContext()), song);
            }
            isFavorite = false;
            notifyActivePageControlExtras();
            android.widget.Toast.makeText(requireContext(), "取消收藏", android.widget.Toast.LENGTH_SHORT).show();
        } else {
            FavoriteManager.addFavorite(favDir, song);
            isFavorite = true;
            notifyActivePageControlExtras();
            android.widget.Toast.makeText(requireContext(), "已收藏", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 检查当前歌曲是否已收藏
     */
    private void checkFavoriteStatus() {
        if (song == null) return;
        boolean radio = song.sourceType == Song.SOURCE_RADIO;
        if (radio) {
            // 电台：专属收藏夹 + 历史遗留误存的歌曲收藏夹都算已收藏（取消时双清）
            isFavorite = FavoriteManager.isFavorite(
                            com.jingxin.jingxinmusic.util.RadioFavoriteManager.getRadioFavDir(requireContext()),
                            song)
                    || FavoriteManager.isFavorite(
                            com.jingxin.jingxinmusic.util.FavoriteManager.getFavoriteDir(requireContext()),
                            song);
        } else {
            isFavorite = FavoriteManager.isFavorite(
                    com.jingxin.jingxinmusic.util.FavoriteManager.getFavoriteDir(requireContext()),
                    song);
        }
        notifyActivePageControlExtras();
    }

    /**
     * 保存B站歌曲到本地（离线保存）
     */
    private void saveBiliOffline() {
        if (song == null) return;

        // 只对B站音源显示下载按钮，点击时校验
        if (song.sourceType != Song.SOURCE_BILI &&
                !(song.filePath != null && song.filePath.startsWith("bili://"))) {
            android.widget.Toast.makeText(requireContext(), "仅支持B站音源离线保存",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        // 检查是否已保存
        if (com.jingxin.jingxinmusic.util.BiliOfflineSaver.isSaved(requireContext(), song)) {
            android.widget.Toast.makeText(requireContext(), "已保存过，无需重复保存",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        // 禁用按钮防止重复点击
        biliDownloadEnabled = false;
        notifyActivePageControlExtras();
        android.widget.Toast.makeText(requireContext(), "开始离线保存...",
                android.widget.Toast.LENGTH_SHORT).show();

        com.jingxin.jingxinmusic.util.BiliOfflineSaver.saveAsync(requireContext(), song,
                new com.jingxin.jingxinmusic.util.BiliOfflineSaver.SaveCallback() {
                    @Override
                    public void onSuccess(java.io.File m4aFile) {
                        runOnUi(() -> {
                            biliDownloadEnabled = true; notifyActivePageControlExtras();
                            android.widget.Toast.makeText(requireContext(),
                                    "已保存到 Download/music/",
                                    android.widget.Toast.LENGTH_SHORT).show();
                        });
                    }

                    @Override
                    public void onSkipped(String reason) {
                        runOnUi(() -> {
                            biliDownloadEnabled = true; notifyActivePageControlExtras();
                            android.widget.Toast.makeText(requireContext(),
                                    reason, android.widget.Toast.LENGTH_SHORT).show();
                        });
                    }

                    @Override
                    public void onFailed(String error) {
                        runOnUi(() -> {
                            biliDownloadEnabled = true; notifyActivePageControlExtras();
                            android.widget.Toast.makeText(requireContext(),
                                    "保存失败: " + error,
                                    android.widget.Toast.LENGTH_SHORT).show();
                        });
                    }

                    @Override
                    public void onProgress(int percent) {
                        // 暂不显示进度
                    }
                });
    }

    /**
     * 更新下载按钮可见性：仅B站音源显示
     */
    private void updateDownloadButtonVisibility() {
        notifyActivePageControlExtras(); // V2 页经 actions.isBiliSong() 自行判显隐
    }

    /**
     * 根据歌词模式更新布局——使用 CoverScene 策略
     */
    private void updateLayoutForMode(com.jingxin.jingxinmusic.view.LyricView.DisplayMode mode) {
        syncSceneState();
        boolean isFull = mode == com.jingxin.jingxinmusic.view.LyricView.DisplayMode.FULL;
        currentScene.onLyricModeChanged(isFull);
    }

    /**
     * 获取窗口实际可用高度
     * 优先用根 FrameLayout 的实际测量高度，避免雷电/MuMu 模拟器 getDisplayMetrics() 返回全屏高度
     * 首次布局时 View 可能为0，回退到 getDisplayMetrics()
     */
    private int getAvailableScreenHeight() {
        return sceneHelper != null ? sceneHelper.getAvailableScreenHeight() : getResources().getDisplayMetrics().heightPixels;
    }

    /**
     * 初始化 CoverScene 策略框架
     */
    private void initCoverScene() {
        android.widget.FrameLayout rootLayout = mRootView.findViewById(R.id.root_layout);
        sceneHelper = new CoverSceneHelper(
                rootLayout, spectrumView,
                getResources().getDisplayMetrics().density);
        sceneHelper.bgSkinMode = bgSkinMode;
        sceneHelper.coverStyle = coverStyle;

        // 初始场景：新经典 V2（首建+立即 enter，保证首个 onLayoutChange 前页面已 install——
        // 上次 5a 教训：只赋值不 enter，switchScene 遇 target==currentScene 不进入，
        // V2 页面未 install → 频谱未建立/歌词字段 null → onLyricModeChanged NPE 崩溃）
        initCurrentSceneHolder();

        // 监听系统窗口 insets，获取状态栏/导航栏实际高度（车机全屏时为0）
        // 存入 sceneHelper 的已是折叠后的有效避让值（普通手机窗口系统已垫下 → 0，见 StatusBarAvoid）
        rootLayout.setOnApplyWindowInsetsListener((v, insets) -> {
            int topInset, bottomInset;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                // API 30+：使用新 API，Android 16 edge-to-edge 模式下更可靠
                topInset = insets.getInsets(android.view.WindowInsets.Type.systemBars()).top;
                bottomInset = insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom;
            } else {
                // API 21-29：使用兼容 API
                topInset = insets.getSystemWindowInsetTop();
                bottomInset = insets.getSystemWindowInsetBottom();
            }
            lastRawTopInset = topInset;
            lastRawBottomInset = bottomInset;
            int effectiveTop = com.jingxin.jingxinmusic.util.StatusBarAvoid.effectiveTopInset(v, topInset);
            int effectiveBottom = com.jingxin.jingxinmusic.util.StatusBarAvoid.effectiveBottomInset(v, bottomInset);
            if (sceneHelper.systemTopInset != effectiveTop
                    || sceneHelper.systemBottomInset != effectiveBottom) {
                sceneHelper.systemTopInset = effectiveTop;
                sceneHelper.systemBottomInset = effectiveBottom;
                // 根布局尺寸未必变化（仅窗口位置变了），onLayoutChange 不触发，
                // 必须主动重排让顶栏/底栏避让生效；post 避开 insets 分发过程中的布局递归
                v.post(() -> {
                    if (isActivityGone()) return;
                    sceneLayout(getLayoutWidth(), getAvailableScreenHeight());
                });
            }
            return insets;
        });
    }

    /**
     * 系统栏避让重算（onResume 与全局布局回调共用）：
     * 主动从 rootWindowInsets 拉取原始 inset，不依赖回调是否触发过（部分 ROM
     * 非 edge-to-edge 窗口 insets 事件被上层消费，lastRawTopInset 停在 -1）；
     * 沉浸切换时窗口从 y=65 挪到 y=0 有布局延迟，onResume 同步测getLocationOnScreen
     * 会读到旧值，全局布局回调在窗口挪位完成后重测，竞态消除。
     */
    private void refreshTopAvoidance() {
        if (isActivityGone() || sceneHelper == null || mRootView == null) return;
        int rawTop = lastRawTopInset;
        int rawBottom = lastRawBottomInset;
        try {
            android.view.WindowInsets wi =
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M
                            ? mRootView.getRootWindowInsets() : null;
            if (wi != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    rawTop = wi.getInsets(android.view.WindowInsets.Type.systemBars()).top;
                    rawBottom = wi.getInsets(android.view.WindowInsets.Type.systemBars()).bottom;
                } else {
                    rawTop = wi.getSystemWindowInsetTop();
                    rawBottom = wi.getSystemWindowInsetBottom();
                }
            }
        } catch (Exception ignored) {}
        if (rawTop >= 0 && rawTop != lastRawTopInset) lastRawTopInset = rawTop;
        if (rawBottom >= 0 && rawBottom != lastRawBottomInset) lastRawBottomInset = rawBottom;
        boolean changed = false;
        if (rawTop >= 0) {
            int effectiveTop = com.jingxin.jingxinmusic.util.StatusBarAvoid.effectiveTopInset(mRootView, rawTop);
            if (sceneHelper.systemTopInset != effectiveTop) {
                sceneHelper.systemTopInset = effectiveTop;
                changed = true;
            }
        }
        if (rawBottom >= 0) {
            int effectiveBottom = com.jingxin.jingxinmusic.util.StatusBarAvoid.effectiveBottomInset(mRootView, rawBottom);
            if (sceneHelper.systemBottomInset != effectiveBottom) {
                sceneHelper.systemBottomInset = effectiveBottom;
                changed = true;
            }
        }
        if (changed) sceneLayout(getLayoutWidth(), getAvailableScreenHeight());
    }

    /**
     * 风格页工厂：懒建+装机+初始化 actions。
     * 唯一建页入口（switchScene/initCurrentSceneHolder 共用）；
     * 新增风格只需补一个 case。
     */
    private com.jingxin.jingxinmusic.stage.StagePage ensurePage(int style) {
        switch (style) {
            case COVER_STYLE_IMMERSIVE_V2:
                if (immersiveV2Page == null) {
                    com.jingxin.jingxinmusic.stage.ImmersivePageV2 p =
                            new com.jingxin.jingxinmusic.stage.ImmersivePageV2(sceneHelper);
                    p.setActions(buildV2Actions());
                    immersiveV2Page = p;
                    installV2Page(p);
                }
                return immersiveV2Page;
            case COVER_STYLE_RECORD_V2:
                if (recordV2Page == null) {
                    com.jingxin.jingxinmusic.stage.RecordPageV2 p =
                            new com.jingxin.jingxinmusic.stage.RecordPageV2(sceneHelper);
                    p.setActions(buildV2Actions());
                    recordV2Page = p;
                    installV2Page(p);
                }
                return recordV2Page;
            case COVER_STYLE_CAROUSEL_V2:
                if (carouselV2Page == null) {
                    com.jingxin.jingxinmusic.stage.CarouselPageV2 p =
                            new com.jingxin.jingxinmusic.stage.CarouselPageV2(sceneHelper);
                    p.setActions(buildCarouselV2Actions()); // 轮播专属 actions（列表桥）
                    carouselV2Page = p;
                    installV2Page(p);
                }
                return carouselV2Page;
            case COVER_STYLE_COLLAGE_V2:
                if (collageV2Page == null) {
                    com.jingxin.jingxinmusic.stage.CollagePageV2 p =
                            new com.jingxin.jingxinmusic.stage.CollagePageV2(sceneHelper);
                    p.setActions(buildCarouselV2Actions()); // 拼贴复用轮播 actions（列表桥同构）
                    collageV2Page = p;
                    installV2Page(p);
                }
                return collageV2Page;
            case COVER_STYLE_RADIO_V2:
                if (radioV2Page == null) {
                    com.jingxin.jingxinmusic.stage.RadioPageV2 p =
                            new com.jingxin.jingxinmusic.stage.RadioPageV2(sceneHelper);
                    p.setActions(buildCarouselV2Actions()); // 电台页复用轮播 actions（列表桥同构）
                    radioV2Page = p;
                    installV2Page(p);
                }
                return radioV2Page;
            case COVER_STYLE_GALLERY_V2:
                if (galleryV2Page == null) {
                    com.jingxin.jingxinmusic.stage.GalleryPageV2 p =
                            new com.jingxin.jingxinmusic.stage.GalleryPageV2(sceneHelper);
                    p.setActions(buildGalleryV2Actions()); // 画廊专属 actions（列表桥）
                    galleryV2Page = p;
                    installV2Page(p);
                }
                return galleryV2Page;
            case COVER_STYLE_CLASSIC_V2:
            default: // 异常 prefs 值也回落新经典（旧四风格已下线）
                if (classicV2Page == null) {
                    com.jingxin.jingxinmusic.stage.ClassicPageV2 p =
                            new com.jingxin.jingxinmusic.stage.ClassicPageV2(sceneHelper);
                    p.setActions(buildV2Actions());
                    classicV2Page = p;
                    installV2Page(p);
                }
                return classicV2Page;
        }
    }

    /**
     * 根据当前 isLandscapeMode 和 coverStyle 切换到正确的 Scene
     * @return 是否发生了 Scene 切换
     */
    private boolean switchScene() {
        int style = effectiveCoverStyle();
        com.jingxin.jingxinmusic.stage.StagePage target = ensurePage(style);
        if (target != currentScene) {
            currentScene.onStyleExit();
            currentScene.exit();
            currentScene = target;
            // 进入沉浸模式（含V2）：不支持全屏歌词，若当前为全屏则降级为多行
            if (style == COVER_STYLE_IMMERSIVE_V2 && lyricView != null
                    && lyricView.getDisplayMode() == com.jingxin.jingxinmusic.view.LyricView.DisplayMode.FULL) {
                lyricView.setDisplayMode(com.jingxin.jingxinmusic.view.LyricView.DisplayMode.MULTI_LINE);
            }
            currentScene.enter();
            enteredAsLandscape = isLandscapeMode;
            currentScene.onStyleEnter();
            return true;
        }
        return false;
    }

    /**
     * 当前应展示的封面风格：电台走专用星空收音机页，漂浮收音机即选台器
     *（用户偏好仍保存在 coverStyle/prefs，离开电台自动恢复）。
     */
    private int effectiveCoverStyle() {
        if (song != null && song.sourceType == Song.SOURCE_RADIO) return COVER_STYLE_RADIO_V2;
        return coverStyle == COVER_STYLE_RANDOM ? randomizedStyle : coverStyle;
    }

    /**
     * 同步 sceneHelper 状态（在调用 scene 方法前调用）
     */
    private void syncSceneState() {
        sceneHelper.isNightMode = visualNight();
        sceneHelper.isPlaying = bound && playerBinder != null && playerBinder.isPlaying();
        sceneHelper.isLandscapeMode = isLandscapeMode;
        sceneHelper.playerBinder = playerBinder;
        sceneHelper.executor = executor;
        sceneHelper.bgSkinMode = bgSkinMode;
        sceneHelper.coverStyle = coverStyle;
        // 双向同步：helper可能由scene创建了实例，不能被activity的null覆盖
        if (coverBorderGradient != null) {
            sceneHelper.coverBorderGradient = coverBorderGradient;
        } else if (sceneHelper.coverBorderGradient != null) {
            coverBorderGradient = sceneHelper.coverBorderGradient;
        }
        // 背景皮肤上下文同步（组件化第3步）
    }

     /**
       * 检测并应用横屏布局模式
       * 触发条件：实际宽度 > 高度 * 1.1
      * 横屏布局：左65%信息区 + 右35%封面区
      */
    private void detectAndApplyLandscapeMode() {
        int width = getLayoutWidth();
        int height = getAvailableScreenHeight();
        boolean newLandscape = (width > height * 1.1f);
        isLandscapeMode = newLandscape;
    }

    /**
     * 应用当前布局模式（横屏/竖屏）——使用 CoverScene 策略
     */
    private void applyLayoutMode() {
        syncSceneState();
        switchScene();
        int width = getLayoutWidth();
        int height = getAvailableScreenHeight();
        sceneLayout(width, height);
        // 切换后需要重新加载封面的模式
        if (currentScene.needsReloadCover()) {
            loadCover();
        }
    }

    /**
     * 获取根 FrameLayout 的实际宽度，首次布局时可能为0则回退到 screenWidth
     */
    private int getLayoutWidth() {
        return sceneHelper != null ? sceneHelper.getLayoutWidth() : getResources().getDisplayMetrics().widthPixels;
    }

    private void updatePlayPauseButton(boolean isPlaying) {
        if (isPlaying) {
            currentScene.onPlayingStateChanged(true);
            // 恢复播放时重启频谱数据采集（暂停期间 Visualizer 可能已失效）
            if (SettingsFragment.isSpectrumEnabled(requireContext())) {
                startSpectrumWithPermission();
            }
        } else {
            currentScene.onPlayingStateChanged(false);
        }
    }

    /**
     * 在线获取歌词
     */
    private void fetchLyrics() {
        if (song == null || lyricView == null) return;
        lyricView.clearLyric();

        // 电台：直播流没有歌词——不搜索（防台名误匹配到无关歌词），并清空 V2 页上一首遗留歌词
        if (song.sourceType == Song.SOURCE_RADIO) {
            stateHub.clearLyricData();
            return;
        }

        String title = Song.cleanSongTitle(song.title, song.artist);
        String artist = song.artist;
        if ("<unknown>".equals(artist)) artist = "";

        // 防串台守卫（与 loadCover 对齐）：慢网在线重试（3次×3s）期间切歌，
        // 旧歌线程晚归不得覆盖新歌歌词（覆盖后无广播纠正，会一直显示错的）
        final com.jingxin.jingxinmusic.model.Song reqSong = song;

        File lyricsDir = new File(requireContext().getExternalFilesDir(null), "lyrics");

        LyricFetcher.loadLyric(title, artist, song.filePath, lyricsDir, new LyricFetcher.LyricCallback() {
            @Override
            public void onLyricFetched(KrcParser.LyricData lyricData) {
                if (isActivityGone() || reqSong != song) return;
                if (lyricData != null && lyricData.lines != null && !lyricData.lines.isEmpty()) {
                    // Hub 歌词通道广播（独立页订阅；同一 LyricData 对象引用转发，零重复解析）
                    stateHub.setLyricData(lyricData); // 广播 V2 页（双写旧实例已删）
                } else {
                }
            }

            @Override
            public void onError(String errorMessage) {
            }
        }, requireContext(), song.title, SettingsFragment.isLocalLyricPriority(requireContext()));
    }

    /**
     * 加载封面：先本地文件，没有则在线获取并保存
     */
    private void notifyMetadataUpdate() {
        Intent intent = new Intent(requireContext(), com.jingxin.jingxinmusic.service.MusicPlayerService.class);
        intent.setAction(com.jingxin.jingxinmusic.service.MusicPlayerService.ACTION_UPDATE_METADATA);
        requireContext().startService(intent);
    }

    private void loadCover() {
        // 切歌时保持旧封面，避免闪烁——只有首次进入（无旧封面）才设默认封面
        if (!hasCoverLoaded) {
            applyDefaultCoverBlur();
        }

        boolean preferLocal = SettingsFragment.isLocalCoverPriority(requireContext());
        // 封面请求尺寸跟随屏幕宽度（横屏沉浸右封面≈屏高）：600~1080 自适应，小屏不白占内存
        int coverReq = Math.max(600, Math.min(1080,
                getResources().getDisplayMetrics().widthPixels));
        // 低分缓存升级会二次回填：晚到的回调若已切歌必须丢弃（防旧封面盖新歌）
        final com.jingxin.jingxinmusic.model.Song reqSong = song;
        com.jingxin.jingxinmusic.util.CoverLoader.load(requireContext(), song, coverReq, coverReq,
                true, preferLocal, executor, new com.jingxin.jingxinmusic.util.CoverLoader.CoverCallback() {
            @Override
            public void onCoverLoaded(Bitmap bitmap) {
                if (isActivityGone() || reqSong != song) return;
                setCoverBitmap(bitmap);
            }

            @Override
            public void onCoverFailed() {
                if (isActivityGone() || reqSong != song) return;
                // 所有封面来源都失败，用默认封面图标生成模糊背景
                applyDefaultCoverBlur();
            }
        });
    }

    /**
     * 将默认耳机封面(ic_music_icon，与首页目录页同款)转为Bitmap并设置模糊背景
     * 确保无在线封面时播放页面也有模糊背景效果
     */
    private void applyDefaultCoverBlur() {
        if (isActivityGone()) return;
        executor.execute(() -> {
            try {
                Drawable drawable = ContextCompat.getDrawable(requireContext(), R.drawable.ic_music_icon);
                if (drawable == null) return;
                // 矢量图需要指定尺寸转为Bitmap
                int size = 256;
                Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                drawable.setBounds(0, 0, size, size);
                drawable.draw(canvas);
                if (!isActivityGone()) {
                    uiHandler.post(() -> setCoverBitmap(bitmap, true));
                }
            } catch (Exception e) {
                Log.w(TAG, "默认封面模糊背景生成失败", e);
            }
        });
    }

    private void setCoverBitmap(Bitmap bitmap) {
        setCoverBitmap(bitmap, false);
    }

    /** @param placeholder true=默认占位图（品牌图标），不交给轮播卡片墙，避免低清图被放大 */
    private void setCoverBitmap(Bitmap bitmap, boolean placeholder) {
        if (bitmap == null || isActivityGone()) return;
        hasCoverLoaded = true;
        syncSceneState();
        currentScene.setCover(bitmap);
        // 轮播卡片墙：当前曲先显示播放器封面，免等磁盘缓存解码（缓存仍由页面 adapter 自管）
        if (!placeholder && carouselV2Page != null && song != null) {
            carouselV2Page.offerPlayerCover(song, bitmap);
        }
        if (!placeholder && galleryV2Page != null && song != null) {
            galleryV2Page.offerPlayerCover(song, bitmap);
        }
        // Hub 封面通道广播（独立页订阅；旧页直调路径不变，双轨互不影响）
        stateHub.setCover(bitmap);
        // 通知 Service 更新 MediaSession metadata（含封面）
        notifyMetadataUpdate();
        // 双色提取（无条件执行：双色广播给独立页随时可切光晕；旧路径仅光晕激活时消费）
        // 占位图（品牌耳机图标）例外：其取色不代表任何歌曲，双色/背景主色保持上一首，
        // 避免无封面歌先闪兜底色再等真封面（封面位图与取色仍交给需显示占位的场景）
        if (!placeholder) {
            final int token = ++coverColorToken; // 每次取色递增token，回调时校验防竞态
            executor.execute(() -> {
                try {
                    CoverColorExtractor.ColorPair colors = CoverColorExtractor.extract(bitmap);
                    // 背景皮肤链：同封面连续取色（仅 H/S），独立存储，不污染首页渐变主色
                    final int backdropDom = CoverColorExtractor.extractBackdrop(bitmap);
                    // token不匹配说明期间已切歌，丢弃本次结果
                    if (token != coverColorToken) return;
                    // 按封面第二色色相映射出歌词高亮色（固定用深色，不分日夜）
                    int lyricColor = CoverColorExtractor.getLyricHighlightColor(colors.bottom, false);
                    lastAuroraCoverColor = colors.bottom;
                    if (!isActivityGone()) {
                        uiHandler.post(() -> {
                            // 主线程再次校验token，确保最终应用的是最新歌曲的颜色
                            if (token != coverColorToken) return;
                            // 背景皮肤主色先行写入（广播同步链路，观察者同帧即读新值）
                            ThemeColors.setBackdropDominant(backdropDom);
                            // Hub 双色通道广播（独立页光晕/歌词高亮消费）
                            stateHub.setCoverColors(colors.top, colors.bottom);
                            // 同步静态主色（首页 DynamicBgView 渐变依赖）：
                            // 光晕变色不写 ThemeColors 会导致返回首页后仍显示旧封面渐变色
                            ThemeColors.setRawDominantColor(colors.bottom);
                            ThemeColors.setDominantColor(com.jingxin.jingxinmusic.util.MagicColor.mapColor(
                                    colors.bottom, !isNightMode));
                            // 频谱颜色跟随封面双色（双色光晕模式下，竖条/圆点/波浪线/圆环生效）
                            // 二次校验模式：异步取色期间用户可能已退出光晕，clearTint后不可再注入
                            // 再次检查当前仍为光晕+非沉浸模式，防止异步期间用户切换了模式
                            if (lyricView != null && isDynamicSkinActive()) {
                                lyricView.setHighlightColor(lyricColor);
                            }
                        });
                    }
                } catch (Exception e) {
                    Log.w(TAG, "封面取色失败", e);
                }
            });
        }
    }

    /** 历史键单击：统一「当前播放 / 播放历史」弹窗（标题即顶部 Tab）；已展示则收起 */
    private void togglePlaybackPanel() {
        if (togglePopupClose(playbackPopup)) return;
        showPlaybackPanel(0);
    }

    /**
     * 统一弹窗：顶部 Tab 切换「当前播放列表 / 播放历史」，沿用公共规格
     * （贴左垂直居中 / 80% 屏高内滚动 / 日夜原地换肤）。Tab 切换按该页内容重建同位置弹窗。
     * 大列表走 ListView 行复用（showRecyclerList）：队列几千首时打开成本 O(可见行数)，
     * 不再全量构建 + 多遍 measure 卡主线程（旧实现长队列点开约卡 150~400ms）。
     */
    private void showPlaybackPanel(int tab) {
        hidePopupOnNewPanel();

        Context ctx = requireContext();
        float sf = PlaylistPopupUI.scale(ctx);
        android.widget.LinearLayout container = PlaylistPopupUI.containerWithHeader(ctx,
                PlaylistPopupUI.tabBar(ctx, new String[]{"当前播放", "播放历史"}, tab, sf, isNightMode,
                        this::showPlaybackPanel), sf, isNightMode);
        List<PlaylistPopupUI.RowSpec> rows = new ArrayList<>();
        playbackPopup = new android.widget.PopupWindow();

        if (tab == 0) {
            // 当前播放列表：当前曲选中描边，单击切歌
            List<Song> queue = (bound && playerBinder != null) ? playerBinder.getPlaylist() : null;
            if (queue == null || queue.isEmpty()) {
                rows.add(new PlaylistPopupUI.RowSpec("当前无播放列表",
                        PlaylistPopupUI.STATE_DISABLED, null));
            } else {
                int currentIdx = playerBinder.getCurrentIndex();
                for (int i = 0; i < queue.size(); i++) {
                    final int idx = i;
                    Song s = queue.get(i);
                    String name = (s.artist != null && !s.artist.isEmpty() && !"<unknown>".equals(s.artist))
                            ? s.artist + " - " + s.title : s.title;
                    rows.add(new PlaylistPopupUI.RowSpec(name,
                            i == currentIdx ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL,
                            v -> {
                                playbackPopup.dismiss();
                                playSongAtPosition(idx);
                            }));
                }
            }
        } else {
            // 播放历史：单击以历史顺序为队列播放；文件小，直接读盘保证切页即出内容
            File historyDir = new File(requireContext().getExternalFilesDir(null), "history");
            List<HistoryManager.HistoryItem> history = HistoryManager.loadHistory(historyDir);
            if (history.isEmpty()) {
                rows.add(new PlaylistPopupUI.RowSpec("暂无播放记录",
                        PlaylistPopupUI.STATE_DISABLED, null));
            } else {
                for (HistoryManager.HistoryItem item : history) {
                    rows.add(new PlaylistPopupUI.RowSpec(item.getDisplayName(),
                            PlaylistPopupUI.STATE_NORMAL, v -> {
                                playbackPopup.dismiss();
                                song = item.song;
                                loadCover();
                                fetchLyrics();
                                if (bound && playerBinder != null) {
                                    List<Song> historySongs = new ArrayList<>();
                                    for (HistoryManager.HistoryItem h : history) historySongs.add(h.song);
                                    playerBinder.setPlaylist(historySongs);
                                    playerBinder.playSong(item.song, history.indexOf(item));
                                    startSpectrumWithPermission();
                                }
                            }));
                }
                // 清空历史置底；清空后留在历史 Tab 显示空态
                rows.add(new PlaylistPopupUI.RowSpec("清空历史", PlaylistPopupUI.STATE_NORMAL, v -> {
                    HistoryManager.clearHistory(historyDir);
                    showPlaybackPanel(1);
                }));
            }
        }

        int viewH = getAvailableScreenHeight();
        if (viewH <= 0) viewH = getResources().getDisplayMetrics().heightPixels;
        activePanel = PlaylistPopupUI.showRecyclerList(ctx, mRootView, playbackPopup, container, rows,
                sf, isNightMode, (int) (viewH * 0.80f));
    }

    /**
     * 循环切换封面风格：经典 → 沉浸 → 唱片机 → 轮播 → 经典
     */
    /** 第8风格（轮播V2）动作桥：新经典桥 + 播放列表三方法（引用型数据走桥不走Hub） */
    private com.jingxin.jingxinmusic.stage.CarouselPageV2.Actions buildCarouselV2Actions() {
        com.jingxin.jingxinmusic.stage.StagePage.Actions base = buildV2Actions();
        return new com.jingxin.jingxinmusic.stage.CarouselPageV2.Actions() {
            @Override public void togglePlayPause() { base.togglePlayPause(); }
            @Override public void playPrevious() { base.playPrevious(); }
            @Override public void playNext() { base.playNext(); }
            @Override public void playPreviousFolder() { base.playPreviousFolder(); }
            @Override public void playNextFolder() { base.playNextFolder(); }
            @Override public void togglePlayOrder() { base.togglePlayOrder(); }
            @Override public void showHistoryDialog() { base.showHistoryDialog(); }
            @Override public void toggleFavorite() { base.toggleFavorite(); }
            @Override public void saveBiliOffline() { base.saveBiliOffline(); }
            @Override public void showSpectrumPicker(View anchor) { base.showSpectrumPicker(anchor); }
            @Override public void showEffectPickerPopup(View anchor) { base.showEffectPickerPopup(anchor); }
            @Override public void showLyricSearchPopup(View anchor) { base.showLyricSearchPopup(anchor); }
            @Override public void openLyricEffect() { base.openLyricEffect(); }
            @Override public boolean isFavorite() { return base.isFavorite(); }
            @Override public boolean isBiliSong() { return base.isBiliSong(); }
            @Override public boolean isBiliDownloadEnabled() { return base.isBiliDownloadEnabled(); }
            @Override public void exitPlayerPage() { base.exitPlayerPage(); }
            @Override public void switchOutfitStyle() { base.switchOutfitStyle(); }
            @Override public void onSeekStart() { base.onSeekStart(); }
            @Override public void onSeekTo(int positionMs) { base.onSeekTo(positionMs); }
            @Override public void onSeekStop() { base.onSeekStop(); }
            @Override public boolean isControlsHidden() { return base.isControlsHidden(); }
            @Override public void onV2ControlsTouched() { base.onV2ControlsTouched(); }
            @Override public void addToPlaylist() { base.addToPlaylist(); }
            @Override public void playSongAtPosition(int queueIndex) { base.playSongAtPosition(queueIndex); }
            @Override public void openLyricEffectRemembered() { base.openLyricEffectRemembered(); }
            @Override public java.util.List<Song> getPlaylist() {
                return (bound && playerBinder != null) ? playerBinder.getPlaylist() : null;
            }
            @Override public int getCurrentIndex() {
                return (bound && playerBinder != null) ? playerBinder.getCurrentIndex() : 0;
            }
            @Override public void playSongAt(int delta) { PlayerFragment.this.playSongAt(delta); }
        };
    }

    /** 第10风格（画廊V2）动作桥：新经典桥 + 播放列表三方法（引用型数据走桥不走Hub） */
    private com.jingxin.jingxinmusic.stage.GalleryPageV2.Actions buildGalleryV2Actions() {
        com.jingxin.jingxinmusic.stage.StagePage.Actions base = buildV2Actions();
        return new com.jingxin.jingxinmusic.stage.GalleryPageV2.Actions() {
            @Override public void togglePlayPause() { base.togglePlayPause(); }
            @Override public void playPrevious() { base.playPrevious(); }
            @Override public void playNext() { base.playNext(); }
            @Override public void playPreviousFolder() { base.playPreviousFolder(); }
            @Override public void playNextFolder() { base.playNextFolder(); }
            @Override public void togglePlayOrder() { base.togglePlayOrder(); }
            @Override public void showHistoryDialog() { base.showHistoryDialog(); }
            @Override public void toggleFavorite() { base.toggleFavorite(); }
            @Override public void saveBiliOffline() { base.saveBiliOffline(); }
            @Override public void showSpectrumPicker(View anchor) { base.showSpectrumPicker(anchor); }
            @Override public void showEffectPickerPopup(View anchor) { base.showEffectPickerPopup(anchor); }
            @Override public void showLyricSearchPopup(View anchor) { base.showLyricSearchPopup(anchor); }
            @Override public void openLyricEffect() { base.openLyricEffect(); }
            @Override public boolean isFavorite() { return base.isFavorite(); }
            @Override public boolean isBiliSong() { return base.isBiliSong(); }
            @Override public boolean isBiliDownloadEnabled() { return base.isBiliDownloadEnabled(); }
            @Override public void exitPlayerPage() { base.exitPlayerPage(); }
            @Override public void switchOutfitStyle() { base.switchOutfitStyle(); }
            @Override public void onSeekStart() { base.onSeekStart(); }
            @Override public void onSeekTo(int positionMs) { base.onSeekTo(positionMs); }
            @Override public void onSeekStop() { base.onSeekStop(); }
            @Override public boolean isControlsHidden() { return base.isControlsHidden(); }
            @Override public void onV2ControlsTouched() { base.onV2ControlsTouched(); }
            @Override public void addToPlaylist() { base.addToPlaylist(); }
            @Override public void playSongAtPosition(int queueIndex) { base.playSongAtPosition(queueIndex); }
            @Override public void openLyricEffectRemembered() { base.openLyricEffectRemembered(); }
            @Override public java.util.List<Song> getPlaylist() {
                return (bound && playerBinder != null) ? playerBinder.getPlaylist() : null;
            }
            @Override public int getCurrentIndex() {
                return (bound && playerBinder != null) ? playerBinder.getCurrentIndex() : 0;
            }
            @Override public void playSongAt(int delta) { PlayerFragment.this.playSongAt(delta); }
        };
    }

    /** 第5风格（新经典V2）的动作桥：数据与播放逻辑共享，视图独立 */
    private com.jingxin.jingxinmusic.stage.StagePage.Actions buildV2Actions() {
        return new com.jingxin.jingxinmusic.stage.StagePage.Actions() {
            @Override public void togglePlayPause() { PlayerFragment.this.togglePlayPause(); }
            @Override public void playPrevious() { PlayerFragment.this.playPrevious(); }
            @Override public void playNext() { PlayerFragment.this.playNext(); }
            @Override public void playPreviousFolder() { PlayerFragment.this.switchFolder(-1); }
            @Override public void playNextFolder() { PlayerFragment.this.switchFolder(1); }
            @Override public void togglePlayOrder() { PlayerFragment.this.togglePlayOrder(); }
            @Override public void showHistoryDialog() { PlayerFragment.this.togglePlaybackPanel(); }
            @Override public void toggleFavorite() { PlayerFragment.this.toggleFavorite(); }
            @Override public void saveBiliOffline() { PlayerFragment.this.saveBiliOffline(); }
            @Override public void showSpectrumPicker(View anchor) { PlayerFragment.this.showSpectrumPicker(); }
            @Override public void showEffectPickerPopup(View anchor) { PlayerFragment.this.showEffectPickerPopup(); }
            @Override public void showLyricSearchPopup(View anchor) { PlayerFragment.this.showLyricSearchPopup(); }
            @Override public void openLyricEffect() {
                PlayerFragment.this.showLyricEffectPicker();
            }
            @Override public void openLyricEffectRemembered() {
                PlayerFragment.this.enterRememberedLyricEffect();
            }
            @Override public boolean isFavorite() { return PlayerFragment.this.isFavorite; }
            @Override public boolean isBiliSong() { return song != null && song.sourceType == Song.SOURCE_BILI; }
            @Override public boolean isBiliDownloadEnabled() { return biliDownloadEnabled; }
            @Override public void exitPlayerPage() {
                stopSpectrum();
                // 正常态直接出栈：不绕 Activity.onBackPressed，避免悬浮判断把“出栈”
                // 变成“replace 首页 + 栈里留着播放页记录”（回全屏再按返回会翻回播放页）
                androidx.fragment.app.FragmentManager fm = getParentFragmentManager();
                if (!com.jingxin.jingxinmusic.floatwindow.LecoFloatManager.getInstance().isFloating()
                        && fm.getBackStackEntryCount() > 0) {
                    fm.popBackStack();
                } else {
                    requireActivity().onBackPressed();
                }
            }
            @Override public void switchOutfitStyle() { PlayerFragment.this.showStylePicker(); }
            @Override public void playSongAtPosition(int queueIndex) {
                // 拼贴墙点卡绝对定位播放：内部换 delta 走 playSongAt 链（列表桥/spectrum/歌词/收藏全刷新）
                PlayerFragment.this.playSongAtPosition(queueIndex);
            }
            @Override public void onSeekStart() {
                stopControlsHideTimer(); // 拖动中暂停自动隐藏
                userSeeking = true;
            }
            @Override public void onSeekTo(int positionMs) {
                if (bound && playerBinder != null) playerBinder.seekTo(positionMs);
                stateHub.setProgress(positionMs, stateHub.getDurationMs());
            }
            @Override public void onSeekStop() {
                userSeeking = false;
                if (controlsHideEnabled) {
                    showControls(false);
                    resetControlsHideTimer();
                }
            }
            @Override public boolean isControlsHidden() { return PlayerFragment.this.controlsHidden; }
            @Override public void onV2ControlsTouched() {
                // V2 内交互：等价旧页触摸活动（重置自动隐藏计时窗口）
                if (controlsHideEnabled) {
                    showControls(false);
                    resetControlsHideTimer();
                }
            }
            @Override public void addToPlaylist() { PlayerFragment.this.showAddToPlaylistPopup(); }
        };
    }

    /** 收藏态/B站下载键态变化 → 通知当前活跃页刷新控制条附加态 */
    private void notifyActivePageControlExtras() {
        com.jingxin.jingxinmusic.stage.StagePage p = activePage();
        if (p != null) p.notifyControlExtrasChanged();
    }

    /**
     * 弹出播放风格选择浮窗（装扮键由循环切换改造）：样式与音效/动效弹窗一致——
     * 贴左垂直居中、左直角右圆角深底、当前风格青色发光高亮，点击即切
     */
    /**
     * 弹窗 toggle 守卫（死窗自愈）。
     * 返回 true = 弹窗真实可见（isShowing 且内容仍挂在窗口上）→ 本次点击语义为"收起"，调用方 return。
     * 返回 false = 无弹窗，或窗已被外部杀死（车机熄屏/系统弹窗夺焦后 isShowing 可能滞留 true
     * 而画面已消失）→ 已代为 dismiss 清理，调用方继续走全新创建+展示，点击立即恢复生效。
     * 隐患背景：车机上弹窗窗体被系统移除后 isShowing 不清零，旧守卫会把点击吞成
     * 无效果的 dismiss（一次事件可同时废掉全部顶栏弹窗按钮，重进页面重建 Fragment 才恢复）。
     */
    private boolean togglePopupClose(android.widget.PopupWindow popup) {
        if (popup != null && popup.isShowing()) {
            boolean alive = popup.getContentView() != null && popup.getContentView().isAttachedToWindow();
            try { popup.dismiss(); } catch (Exception ignored) {}
            return alive;
        }
        return false;
    }

    /** 播放页弹窗统一出口：公共构件装配 + 按设置方向弹出（贴边/gravity/角型/横铺统一）+ 记录句柄供日夜换肤 */
    private PlaylistPopupUI.Panel showPlayerListPanel(android.widget.PopupWindow popup, Context ctx,
                                                      android.widget.LinearLayout container,
                                                      android.widget.LinearLayout list, float sf) {
        int viewH = getAvailableScreenHeight();
        if (viewH <= 0) viewH = getResources().getDisplayMetrics().heightPixels;
        activePanel = PlaylistPopupUI.showListPanel(ctx, mRootView, popup, container, list, sf,
                isNightMode, (int) (viewH * 0.80f), PlaylistPopupUI.popupDirection(ctx));
        return activePanel;
    }

    private void showStylePicker() {
        if (togglePopupClose(stylePickerPopup)) return;

        Context ctx = requireContext();
        boolean randomMode = coverStyle == COVER_STYLE_RANDOM;
        int raw = 0; // 旧风格异常态归位经典
        if (!randomMode) {
            for (int i = 0; i < STYLE_V2_VALUES.length; i++) {
                if (coverStyle == STYLE_V2_VALUES[i]) { raw = i; break; }
            }
        }
        final int current = raw;
        float sf = PlaylistPopupUI.scale(ctx);
        int accent = PlaylistPopupUI.titleColor(isNightMode);

        android.widget.LinearLayout container = PlaylistPopupUI.container(ctx, "播放风格", sf, isNightMode, accent);
        android.widget.LinearLayout list = new android.widget.LinearLayout(ctx);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        for (int i = 0; i < STYLE_V2_NAMES.length; i++) {
            final int pick = i;
            list.addView(PlaylistPopupUI.item(ctx, STYLE_V2_NAMES[i], sf, isNightMode,
                    !randomMode && i == current ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL,
                    accent, v -> {
                        stylePickerPopup.dismiss();
                        if (randomMode || pick != current) switchToCoverStyle(STYLE_V2_VALUES[pick]);
                    }));
        }
        // 随机档：每次切歌自动换一档风格，列尾独立一项
        list.addView(PlaylistPopupUI.item(ctx, "随机", sf, isNightMode,
                randomMode ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL,
                accent, v -> {
                    stylePickerPopup.dismiss();
                    if (!randomMode) switchToRandomCoverStyle();
                }));
        PlaylistPopupUI.equalize(list);
        stylePickerPopup = new android.widget.PopupWindow();
        activePanel = showPlayerListPanel(stylePickerPopup, ctx, container, list, sf);
    }

    /** 切换到指定播放风格（风格弹窗收口：持久化 + 场景重排 + 频谱环类归位） */
    private void switchToCoverStyle(int style) {
        coverStyle = style;
        requireContext().getSharedPreferences("theme", Context.MODE_PRIVATE).edit().putInt("cover_style", coverStyle).apply();
        applyCoverStyleChange(true);
        // Toast 由各入口自弹（切歌重抽路径并入随机合并 Toast，不再单独弹）
        android.widget.Toast.makeText(requireContext(), styleNameOf(style),
                android.widget.Toast.LENGTH_SHORT).show();
    }

    /** 启用随机档：prefs 只存记号值，立即抽一档生效（排除当前画面档） */
    private void switchToRandomCoverStyle() {
        int prev = effectiveCoverStyle();
        coverStyle = COVER_STYLE_RANDOM;
        requireContext().getSharedPreferences("theme", Context.MODE_PRIVATE).edit().putInt("cover_style", COVER_STYLE_RANDOM).apply();
        randomizedStyle = pickRandomStyle(prev);
        applyCoverStyleChange(true);
        android.widget.Toast.makeText(requireContext(), "随机 · " + styleNameOf(randomizedStyle),
                android.widget.Toast.LENGTH_SHORT).show();
    }

    /**
     * 风格生效公共段（手动选择/随机启用/切歌重抽共用）：
     * 场景重排 + 频谱环类归位 + 背景联动，频谱规则与手工切换完全一致。
     * reloadCover=false 时封面由调用方统一重载（切歌流程后续已 loadCover）。
     */
    private void applyCoverStyleChange(boolean reloadCover) {
        // 目标风格不适配环类频谱时（轮播无圆形封面可挂）：真值直接归位第一个频谱（竖条）。
        // 写 prefs + 全实例同步：不适配的风格内显示竖条；切回唱机看到的也是竖条（明确状态），
        // 用户再选环即可。不用降级跳档（跳到哪档不可控→"样式自己变"），不静默压制
        // （环/底实例判定链会回置→"频谱消失"）。
        syncSceneState();
        if (switchScene()) {
            int nowStyle = spectrumView.getCurrentStyle();
            if (com.jingxin.jingxinmusic.view.SpectrumView.isOverlayStyle(nowStyle)
                    && !currentScene.shouldShowSpectrumButton(nowStyle)) {
                spectrumView.setStyle(com.jingxin.jingxinmusic.view.SpectrumView.STYLE_BAR);
                com.jingxin.jingxinmusic.stage.StagePage ap = activePage();
                if (ap != null) ap.applySpectrumStyle(com.jingxin.jingxinmusic.view.SpectrumView.STYLE_BAR);
                // 样式变更影响布局（环→条），重排版
                sceneLayout(getLayoutWidth(), getAvailableScreenHeight());
            }
        }
        updateThemeUI(); // 切换封面风格后更新背景（光晕/遮罩等）
        // 切换封面风格后，若不在「双色光晕+非沉浸」组合则恢复自定义歌词高亮色
        if (!(isDynamicSkinActive()) && lyricView != null) {
            lyricView.restoreHighlightColor();
        }
        sceneLayout(getLayoutWidth(), getAvailableScreenHeight());

        // 重新加载封面
        if (reloadCover) loadCover();
    }

    /**
     * 弹出频谱选择浮窗（公共模板：单列；圆环类在沉浸模式下禁用灰显）
     */
    private void showSpectrumPicker() {
        if (togglePopupClose(spectrumPickerPopup)) return;

        String[] names = com.jingxin.jingxinmusic.view.SpectrumView.STYLE_NAMES;
        int currentStyle = spectrumView.getCurrentStyle(); // 真值=prefs（实例构造即恢复）
        Context ctx = requireContext();
        float sf = PlaylistPopupUI.scale(ctx);
        int accent = PlaylistPopupUI.titleColor(isNightMode);

        // 展示顺序：渐变柱状置顶（主推样式），其余按常量原序；
        // 仅影响弹窗排列，样式常量值与 prefs 持久化语义不变（老存档不受影响）
        final int[] displayOrder = new int[names.length];
        displayOrder[0] = com.jingxin.jingxinmusic.view.SpectrumView.STYLE_GRADIENT;
        for (int i = 0, j = 1; i < names.length; i++) {
            if (i != com.jingxin.jingxinmusic.view.SpectrumView.STYLE_GRADIENT) {
                displayOrder[j++] = i;
            }
        }

        android.widget.LinearLayout container = PlaylistPopupUI.container(ctx, "频谱选择", sf, isNightMode, accent);
        android.widget.LinearLayout list = new android.widget.LinearLayout(ctx);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        for (int k = 0; k < displayOrder.length; k++) {
            final int style = displayOrder[k];
            // 沉浸模式下圆环类灰色不可选
            final boolean disabled = !currentScene.shouldShowSpectrumButton(style);
            list.addView(PlaylistPopupUI.item(ctx, names[style], sf, isNightMode,
                    disabled ? PlaylistPopupUI.STATE_DISABLED
                             : (style == currentStyle ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL),
                    accent, v -> {
                if (disabled) return;
                boolean wasRing = spectrumView.isCoverOverlayMode();
                spectrumView.setStyle(style); // setStyle 写 prefs 持久化（真值唯一来源）
                // 样式同步到当前活跃页自持实例（sceneLayout 会重新收敛可见性）
                com.jingxin.jingxinmusic.stage.StagePage ap = activePage();
                if (ap != null) ap.applySpectrumStyle(style);
                boolean isRing = spectrumView.isCoverOverlayMode();
                if (wasRing != isRing) {
                    int w = getLayoutWidth();
                    int h = getAvailableScreenHeight();
                    sceneLayout(w, h);
                }
                spectrumPickerPopup.dismiss();
            }));
        }
        PlaylistPopupUI.equalize(list);
        spectrumPickerPopup = new android.widget.PopupWindow();
        activePanel = showPlayerListPanel(spectrumPickerPopup, ctx, container, list, sf);
    }

    /**
     * 弹出音效预设选择浮窗（公共模板：单列、青色发光选中）
     */
    private void showEffectPickerPopup() {
        if (togglePopupClose(effectPickerPopup)) return;

        String[] names = com.jingxin.jingxinmusic.util.AudioEffectManager.PRESET_NAMES;
        Context ctx = requireContext();
        int currentPreset = SettingsFragment.getAudioEffectPreset(requireContext());
        float sf = PlaylistPopupUI.scale(ctx);
        int accent = PlaylistPopupUI.titleColor(isNightMode);

        android.widget.LinearLayout container = PlaylistPopupUI.container(ctx, "音效选择", sf, isNightMode, accent);
        android.widget.LinearLayout list = new android.widget.LinearLayout(ctx);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        for (int i = 0; i < names.length; i++) {
            final int preset = i;
            list.addView(PlaylistPopupUI.item(ctx, names[i], sf, isNightMode,
                    i == currentPreset ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL,
                    accent, v -> {
                if (preset == currentPreset) {
                    effectPickerPopup.dismiss();
                    return;
                }
                // SP 持久化（与设置页同一 key，两处入口互通）
                ctx.getSharedPreferences(SettingsFragment.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putInt(SettingsFragment.KEY_AUDIO_EFFECT_PRESET, preset).apply();
                // startService 通知 Service 立即应用（无需重启播放）
                android.content.Intent intent = new android.content.Intent(
                        MusicPlayerService.ACTION_EFFECT_PRESET_CHANGED);
                intent.setClass(ctx, MusicPlayerService.class);
                intent.putExtra(MusicPlayerService.EXTRA_EFFECT_PRESET, preset);
                try {
                    ctx.startService(intent);
                } catch (Exception ignored) {}
                effectPickerPopup.dismiss();
                android.widget.Toast.makeText(ctx, names[preset], android.widget.Toast.LENGTH_SHORT).show();
            }));
        }
        PlaylistPopupUI.equalize(list);
        effectPickerPopup = new android.widget.PopupWindow();
        activePanel = showPlayerListPanel(effectPickerPopup, ctx, container, list, sf);
    }

    /**
     * 启动直达歌词动效：读取上次记忆的效果索引（lyric_effect_mode）直接进入。
     * 仅歌单就绪后调用一次；已在效果页（isActive）防御跳过。
     */
    private void enterRememberedLyricEffect() {
        if (lyricEffectManager == null || lyricEffectManager.isActive()) return;
        int mode = readLyricEffectMode();
        com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect target =
                mode == LYRIC_EFFECT_MODE_RANDOM ? pickRandomLyricEffect(null) : LYRIC_EFFECTS[mode];
        attachLyricEffect(target);
    }

    /**
     * 进入效果页公共段（选择弹窗/记忆直入共用）：拼贴页频谱隐藏 + 皮肤背景停帧 + attach
     */
    private void attachLyricEffect(com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect effect) {
        // 拼贴页：动效页全屏沉浸，卡内频谱隐藏
        com.jingxin.jingxinmusic.stage.StagePage cp = activePage();
        if (cp instanceof com.jingxin.jingxinmusic.stage.CollagePageV2) {
            ((com.jingxin.jingxinmusic.stage.CollagePageV2) cp).setEffectPageActive(true);
        }
        // 效果页全屏遮挡：底层皮肤背景先停帧（遮挡不改变 isShown，不停仍会 30fps 白算）
        if (cp != null) cp.setBackdropSuspended(true);
        lyricEffectManager.attach(effect);
    }

    /** 读档：随机档原样保留，其余越界归位星空 */
    private int readLyricEffectMode() {
        int mode = requireContext().getSharedPreferences(SettingsFragment.PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_LYRIC_EFFECT_MODE, 0);
        if (mode == LYRIC_EFFECT_MODE_RANDOM) return mode;
        return (mode < 0 || mode >= LYRIC_EFFECTS.length) ? 0 : mode;
    }

    private boolean isLyricEffectRandomMode() {
        return readLyricEffectMode() == LYRIC_EFFECT_MODE_RANDOM;
    }

    /** 随机抽一档动效（exclude 非空时避免与当前画面重复；首次进入传 null） */
    private com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect pickRandomLyricEffect(
            com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect exclude) {
        int n = 0;
        for (com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect e : LYRIC_EFFECTS) {
            if (e != exclude) n++;
        }
        int pick = lyricEffectRandom.nextInt(n);
        for (com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect e : LYRIC_EFFECTS) {
            if (e == exclude) continue;
            if (pick-- == 0) return e;
        }
        return LYRIC_EFFECTS[0];
    }

    /** 动效枚举 → 名（随机档 Toast 用） */
    private static String lyricEffectNameOf(com.jingxin.jingxinmusic.lyriceffect.LyricEffectManager.Effect e) {
        for (int i = 0; i < LYRIC_EFFECTS.length; i++) {
            if (LYRIC_EFFECTS[i] == e) return LYRIC_EFFECT_NAMES[i];
        }
        return LYRIC_EFFECT_NAMES[0];
    }

        /**
     * 弹出歌词动效选择浮窗：星空 / 流光（样式与音效弹窗一致：贴左垂直居中、青色发光选中）
     */
    private void showLyricEffectPicker() {
        if (togglePopupClose(lyricEffectPickerPopup)) return;
        if (lyricEffectManager == null || lyricEffectManager.isActive()) return;

        Context ctx = requireContext();
        int mode = readLyricEffectMode();
        final boolean randomMode = mode == LYRIC_EFFECT_MODE_RANDOM;
        final int current = randomMode ? -1 : mode;
        float sf = PlaylistPopupUI.scale(ctx);
        int accent = PlaylistPopupUI.titleColor(isNightMode);

        android.widget.LinearLayout container = PlaylistPopupUI.container(ctx, "歌词动效", sf, isNightMode, accent);
        android.widget.LinearLayout list = new android.widget.LinearLayout(ctx);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        for (int i = 0; i < LYRIC_EFFECT_NAMES.length; i++) {
            final int pick = i;
            list.addView(PlaylistPopupUI.item(ctx, LYRIC_EFFECT_NAMES[i], sf, isNightMode,
                    i == current ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL,
                    accent, v -> {
                lyricEffectPickerPopup.dismiss();
                if (lyricEffectManager != null && !lyricEffectManager.isActive()) {
                    ctx.getSharedPreferences(SettingsFragment.PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().putInt(KEY_LYRIC_EFFECT_MODE, pick).apply();
                    attachLyricEffect(LYRIC_EFFECTS[pick]);
                }
            }));
        }
        // 随机档：效果页激活时每次切歌自动换一档动效，列尾独立一项
        list.addView(PlaylistPopupUI.item(ctx, "随机", sf, isNightMode,
                randomMode ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL,
                accent, v -> {
            lyricEffectPickerPopup.dismiss();
            if (lyricEffectManager != null && !lyricEffectManager.isActive()) {
                ctx.getSharedPreferences(SettingsFragment.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putInt(KEY_LYRIC_EFFECT_MODE, LYRIC_EFFECT_MODE_RANDOM).apply();
                attachLyricEffect(pickRandomLyricEffect(null));
            }
        }));
        PlaylistPopupUI.equalize(list);
        lyricEffectPickerPopup = new android.widget.PopupWindow();
        activePanel = showPlayerListPanel(lyricEffectPickerPopup, ctx, container, list, sf);
    }

    /**
     * 弹出歌词搜索浮窗（公共弹窗规格：加载态 → 候选列表 → 点击下载；宽度随内容变化）
     */
    private void showLyricSearchPopup() {
        if (togglePopupClose(lyricSearchPopup)) return;
        if (song == null) {
            android.widget.Toast.makeText(requireContext(), "无歌曲信息", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        float density = getResources().getDisplayMetrics().density;
        Context ctx = requireContext();
        int viewH = getAvailableScreenHeight();
        if (viewH <= 0) viewH = getResources().getDisplayMetrics().heightPixels;
        final int screenH = viewH;
        float sf = PlaylistPopupUI.scale(ctx);
        int accent = PlaylistPopupUI.titleColor(isNightMode);
        String cleanTitle = Song.cleanSongTitle(song.title, song.artist);
        String titleText = "搜索「" + (cleanTitle.length() > 12 ? cleanTitle.substring(0, 12) + "…" : cleanTitle) + "」歌词";

        android.widget.LinearLayout container = PlaylistPopupUI.container(ctx, titleText, sf, isNightMode, accent);

        // 加载提示
        android.widget.ProgressBar loading = new android.widget.ProgressBar(ctx);
        android.widget.LinearLayout loadingRow = new android.widget.LinearLayout(ctx);
        loadingRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        loadingRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.TextView loadingText = new android.widget.TextView(ctx);
        loadingText.setText("搜索中…");
        loadingText.setTextColor(PlaylistPopupUI.normalTextColor(isNightMode));
        loadingText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 14 * density * sf);
        loadingText.setPadding((int) (8 * density * sf), 0, 0, 0);
        loadingRow.addView(loading);
        loadingRow.addView(loadingText);
        android.widget.LinearLayout.LayoutParams loadingLp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        loadingLp.gravity = android.view.Gravity.CENTER;
        loadingRow.setLayoutParams(loadingLp);
        container.addView(loadingRow);

        // 候选列表：ScrollView + 等宽圆角选项（异步填充）
        android.widget.ScrollView scroll = new android.widget.ScrollView(ctx);
        scroll.setFillViewport(false);
        scroll.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        android.widget.LinearLayout listContainer = new android.widget.LinearLayout(ctx);
        listContainer.setOrientation(android.widget.LinearLayout.VERTICAL);
        scroll.addView(listContainer, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT));
        container.addView(scroll, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

        // 空结果提示
        android.widget.TextView emptyText = new android.widget.TextView(ctx);
        emptyText.setText("未找到歌词候选");
        emptyText.setTextColor(PlaylistPopupUI.normalTextColor(isNightMode));
        emptyText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 14 * density * sf);
        emptyText.setGravity(android.view.Gravity.CENTER);
        emptyText.setPadding(0, (int) (16 * density * sf), 0, (int) (16 * density * sf));
        emptyText.setVisibility(android.view.View.GONE);
        container.addView(emptyText);

        // 弹窗：与顶栏其余弹窗同规格（贴左垂直居中）；初始宽取标题，候选到达后随内容更新
        lyricSearchPopup = new android.widget.PopupWindow();
        lyricSearchPopup.setContentView(container);
        lyricSearchPopup.setWidth(PlaylistPopupUI.panelWidth(ctx, container, null, sf));
        lyricSearchPopup.setHeight(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lyricSearchPopup.setFocusable(true);
        lyricSearchPopup.setOutsideTouchable(true);
        if (Build.VERSION.SDK_INT <= 22) {
            lyricSearchPopup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        }
        lyricSearchPopup.setElevation(8 * density * sf);
        // 与侧栏方向同步（设置项 popup_direction）：位置与角型跟随
        int popupDir = PlaylistPopupUI.popupDirection(ctx);
        container.setBackground(PlaylistPopupUI.background(density, sf, isNightMode, popupDir));
        PlaylistPopupUI.showPopupSafe(lyricSearchPopup, mRootView,
                PlaylistPopupUI.popupGravity(popupDir), 0, 0);
        activePanel = PlaylistPopupUI.panel(lyricSearchPopup, container, sf, density, isNightMode, popupDir);

        // 异步搜索（传入当前歌曲时长用于排序，优先用ExoPlayer真实时长）
        final String searchTitle = cleanTitle;
        final float scaleFactor = sf;
        final int maxListW = PlaylistPopupUI.maxItemWidth(ctx, sf);
        long realDuration = 0;
        if (bound && playerBinder != null) {
            int dur = playerBinder.getDuration();
            if (dur > 0) realDuration = dur;
        }
        if (realDuration == 0 && song != null) realDuration = song.duration;
        final long songDuration = realDuration;
        new Thread(() -> {
            java.util.List<LyricFetcher.LyricCandidate> candidates =
                    LyricFetcher.searchLyricCandidates(searchTitle, songDuration);
            uiHandler.post(() -> {
                if (lyricSearchPopup == null || !lyricSearchPopup.isShowing()) return;

                container.removeView(loadingRow);
                if (candidates.isEmpty()) {
                    emptyText.setVisibility(android.view.View.VISIBLE);
                    scroll.setVisibility(android.view.View.GONE);
                    return;
                }
                scroll.setVisibility(android.view.View.VISIBLE);

                // 找到时长最接近的候选索引（已排序，第一项即最接近）
                long bestDiff = Long.MAX_VALUE;
                int bestIdx = -1;
                if (songDuration > 0) {
                    for (int i = 0; i < candidates.size(); i++) {
                        long dur = candidates.get(i).durationMs;
                        if (dur > 0) {
                            bestDiff = Math.abs(dur - songDuration);
                            bestIdx = i;
                            break;
                        }
                    }
                }

                for (int idx = 0; idx < candidates.size(); idx++) {
                    final LyricFetcher.LyricCandidate cand = candidates.get(idx);
                    String displayName = cand.title;
                    if (cand.artist != null && !cand.artist.isEmpty()) {
                        displayName += " - " + cand.artist;
                    }
                    String sourceTag = "kugou".equals(cand.source) ? "酷狗" : "网易云";
                    String durationStr = "";
                    if (cand.durationMs > 0) {
                        int totalSec = (int) (cand.durationMs / 1000);
                        durationStr = String.format("%d:%02d", totalSec / 60, totalSec % 60);
                    }
                    boolean isBestMatch = (idx == bestIdx && bestDiff < 5000);
                    String suffix = "  [" + sourceTag + "]";
                    if (!durationStr.isEmpty()) suffix += "  " + durationStr;
                    if (isBestMatch) suffix += "  ★";

                    android.widget.TextView item = PlaylistPopupUI.item(ctx, displayName + suffix,
                            scaleFactor, isNightMode,
                            isBestMatch ? PlaylistPopupUI.STATE_SELECTED : PlaylistPopupUI.STATE_NORMAL,
                            accent, v -> {
                                lyricSearchPopup.dismiss();
                                android.widget.Toast.makeText(requireContext(),
                                        "下载歌词中…", android.widget.Toast.LENGTH_SHORT).show();

                                File lyricsDir = new File(requireContext().getExternalFilesDir(null), "lyrics");
                                LyricFetcher.downloadLyricByCandidate(cand, lyricsDir, song.title,
                                    new LyricFetcher.LyricCallback() {
                                        @Override
                                        public void onLyricFetched(KrcParser.LyricData lyricData) {
                                            uiHandler.post(() -> {
                                                if (lyricData != null && lyricData.lines != null
                                                        && !lyricData.lines.isEmpty()) {
                                                    // Hub 歌词通道广播（歌词搜索下载成功路径）
                                                    stateHub.setLyricData(lyricData);
                                                    if (lyricView != null) {
                                                        lyricView.setLyricData(lyricData);
                                                    }
                                                    android.widget.Toast.makeText(requireContext(),
                                                            "歌词已更新", android.widget.Toast.LENGTH_SHORT).show();
                                                }
                                            });
                                        }
                                        @Override
                                        public void onError(String errorMessage) {
                                            uiHandler.post(() ->
                                                android.widget.Toast.makeText(requireContext(),
                                                        "歌词下载失败: " + errorMessage,
                                                        android.widget.Toast.LENGTH_SHORT).show());
                                        }
                                    }, requireContext());
                            });
                    item.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    listContainer.addView(item);
                }

                // 宽度随内容变化：候选到达后重新量宽；超出限高则列表滚动
                PlaylistPopupUI.equalize(listContainer, maxListW);
                listContainer.measure(android.view.View.MeasureSpec.UNSPECIFIED,
                        android.view.View.MeasureSpec.UNSPECIFIED);
                int maxScrollH = (int) (screenH * 0.55f);
                int listH = listContainer.getMeasuredHeight();
                android.widget.LinearLayout.LayoutParams sLp =
                        (android.widget.LinearLayout.LayoutParams) scroll.getLayoutParams();
                sLp.height = listH > maxScrollH ? maxScrollH : android.widget.LinearLayout.LayoutParams.WRAP_CONTENT;
                scroll.setLayoutParams(sLp);
                int width = PlaylistPopupUI.panelWidth(ctx, container, listContainer, scaleFactor);
                lyricSearchPopup.update(width, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            });
        }, "LyricSearch").start();
    }

    /**
     * 长按页面空白区域：添加到歌单（弹窗为公共构件，规格同首页歌单弹窗）
     * 可交互控件（封面/按钮/歌词/进度条）仍优先自己的触控，不影响现有页面交互。
     */
    private void showAddToPlaylistPopup() {
        if (song == null || song.title == null || song.title.isEmpty()) {
            android.widget.Toast.makeText(requireContext(), "无歌曲信息",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (activePanel != null && activePanel.isShowing()) return;
        activePanel = com.jingxin.jingxinmusic.ui.PlaylistPopupUI.showAdd(
                requireContext(), mRootView, song, isNightMode,
                () -> showCreatePlaylistDialog(song));
    }

    /** 「新建歌单并加入」：输入卡（创建后自动加入当前歌曲） */
    private void showCreatePlaylistDialog(Song initialSong) {
        activePanel = com.jingxin.jingxinmusic.ui.PlaylistPopupUI.showCreate(
                requireContext(), mRootView, initialSong, isNightMode, null);
    }

    /** 新面板打开前关闭既有顶栏/播放列表弹窗（保持同一时刻仅一个弹窗） */
    private void hidePopupOnNewPanel() {
        android.widget.PopupWindow[] olds = {stylePickerPopup, spectrumPickerPopup, effectPickerPopup,
                lyricEffectPickerPopup, lyricSearchPopup, playbackPopup};
        for (android.widget.PopupWindow pw : olds) {
            if (pw != null && pw.isShowing()) pw.dismiss();
        }
    }

    /**
     * 动态皮肤（双色光晕/烟雾/极光）是否生效（所有封面模式均生效，包括沉浸模式）
     */
    private boolean isDynamicSkinActive() {
        return bgSkinMode != 0;
    }

    private void updateThemeUI() {
        // 同步日夜模式到 sceneHelper（固定夜间皮肤时恒为夜间）
        if (sceneHelper != null) sceneHelper.isNightMode = visualNight();
        // 歌单弹窗显示中：跟随日夜自动切换原地换肤
        if (activePanel != null && activePanel.isShowing()) {
            activePanel.refreshTheme(isNightMode);
        }
    }


    /**
     * 保存当前播放歌曲信息到 SharedPreferences，下次启动时自动恢复
     * 同时保存播放队列模式，恢复时能继续在原队列（全部/收藏/目录）中播放
     */
    private void saveLastPlayed() {
        if (song == null) return;
        android.content.SharedPreferences.Editor editor = requireContext().getSharedPreferences("last_played", Context.MODE_PRIVATE).edit();
        song.saveToPrefs(editor);
        Bundle args = getArguments();
        String biliNavUrl = args != null ? args.getString("bili_nav_url", "") : "";
        editor.putInt("position", position)
                .putBoolean(com.jingxin.jingxinmusic.model.Song.KEY_HAS_LAST, true)
                .putString("playlist_mode", playlistMode != null ? playlistMode : "all")
                // B站导航上下文：返回时恢复到歌曲所在的列表页面
                .putString("bili_nav_url", biliNavUrl != null ? biliNavUrl : "");
        // 目录模式：保存该目录下所有歌曲路径
        if ("folder".equals(playlistMode)) {
            List<String> folderPaths = args != null ? args.getStringArrayList("folder_song_paths") : null;
            if (folderPaths != null && !folderPaths.isEmpty()) {
                editor.putStringSet("folder_song_paths", new java.util.HashSet<>(folderPaths));
            }
            // 清旧 B站/WebDAV 标记：恢复分派 from_webdav 优先级高，
            // 残留会把 folder 劫持到 B 站队列（上次播放记忆错乱的实锤根因）
            editor.remove("from_webdav");
        } else if ("webdav".equals(playlistMode) || "bili".equals(playlistMode) || "radio".equals(playlistMode) || "playlist".equals(playlistMode)) {
            // WebDAV/B站/电台/歌单模式：保存标记，播放列表已在webdav_playlist SharedPreferences中
            editor.putBoolean("from_webdav", true);
        } else {
            // 其他模式清除旧数据
            editor.remove("folder_song_paths");
            editor.remove("from_webdav");
        }
        editor.apply();
    }

    /**
     * 频谱：统一经 SpectrumEngine 采集（Visualizer 主案 / AudioRecord 麦克风降级），
     * 采集/重试/双缓冲/跨端抢占仲裁全部在引擎内完成
     */
    // 频谱启动竞态保险网：Fragment 未 started 时延迟重试（乐酷时序竞态）
    private static final int SPECTRUM_RESUME_MAX_RETRIES = 5;
    private static final long SPECTRUM_RESUME_RETRY_INTERVAL_MS = 200;
    private int spectrumResumeRetryCount = 0;
    /** 用户已明确拒绝 RECORD_AUDIO：不再自动弹（去系统设置手动开启可恢复） */
    private boolean spectrumPermDenied = false;
    /** 已发起 RECORD_AUDIO 请求但结果未回调（弹窗可能被后台状态吞掉），onResume 据此补弹 */
    private boolean spectrumPermOutstanding = false;
    /**
     * 补弹不占配额：弹窗被后台吞掉（outstanding 未清）不算拒绝，回前台继续补，
     * 直至结果落地；只有用户真拒绝才置 spectrumPermDenied 永久停弹。
     * 「被吞次数」与「拒绝」混计数曾是首启弹窗死因（配额静默耗尽后再不弹）。
     */
    private final Runnable spectrumResumeRetryRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isAdded()) return;
            startSpectrumWithPermission();
        }
    };

    /** 引擎帧消费：低频包络（时计摆轮，仅播放流）+ 当前舞台页分发 */
    private final SpectrumEngine.FrameSink engineSink = new SpectrumEngine.FrameSink() {
        @Override
        public int getBarCount() {
            return spectrumView != null ? spectrumView.getBarInputCount() : 0;
        }

        @Override
        public void onSpectrumFrame(float[] magnitudes, float maxMag, int source) {
            // 低频包络（时计摆轮）：前 4 频段幅值均值，不依赖频谱开关，仅播放流（麦克风降级不喂）
            if (source == SpectrumEngine.SOURCE_PLAYBACK && magnitudes.length >= 4) {
                float bassSum = 0;
                for (int i = 0; i < 4; i++) bassSum += magnitudes[i];
                // 归一到 0~1（byte 幅度上限 ~127*sqrt2≈180，取 /60 软钳）
                float b = Math.min(1f, (bassSum / 4) / 60f);
                float prev = bassEnergySmoothed;
                // 快起慢落包络（attack 0.35 / release 0.15 每 20ms 采样近似）
                bassEnergySmoothed = b > prev ? prev + (b - prev) * 0.45f : prev + (b - prev) * 0.18f;
                bassLastUpdateMs = System.currentTimeMillis();
            }
            if (mRootView != null) {
                mRootView.post(() -> feedSpectrumData(magnitudes, maxMag));
            }
        }
    };

    /** 引擎 RETRYING 接力探测：B站等网络源起播时 session 未就绪/构造重试中，
     * 引擎内部超时降级产生的 NEED_MIC_PERMISSION 没有其他接收者（内部重试返回值丢弃），
     * 调用方须在引擎重试周期后（待 engine 构造重试结束）再探一次接住它发起授权弹窗。
     * 配额只算"探测轮次"，不算即时触发：建页瞬间 onResume/onServiceConnected/页面恢复
     * 会连发多次 start，若即时触发也扣配额（曾经就是这样），6 次突发在 90ms 内把 5 次配额
     * 烧光 → engine 异步构造失败后无探测接力 → NEED_MIC 永不送达 → 首播不弹授权窗、频谱不出。
     */
    private static final int SPECTRUM_PROBE_MAX_RETRIES = 6;
    private static final long SPECTRUM_PROBE_INTERVAL_MS = 1000;
    private int spectrumProbeRetries = 0;
    /** 当前 start 是否由探测轮次发起（决定是否消耗配额） */
    private boolean spectrumProbeInFlight = false;
    private final Runnable spectrumProbeRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isAdded()) return;
            spectrumProbeInFlight = true;
            try {
                startSpectrum();
            } finally {
                spectrumProbeInFlight = false;
            }
        }
    };

    private void startSpectrum() {
        if (!isAdded()) return;
        SpectrumEngine.Result r = SpectrumEngine.getInstance().request(
                requireContext(), SpectrumEngine.OWNER_PLAYER,
                () -> (bound && playerBinder != null) ? playerBinder.getAudioSessionId() : -1,
                engineSink, true);
        if (r == SpectrumEngine.Result.NEED_MIC_PERMISSION) {
            // AudioRecord 降级需要 RECORD_AUDIO（Visualizer 不需要），申请后授权回调重启
            requestSpectrumMicPermission();
        } else if (r == SpectrumEngine.Result.RETRYING || r == SpectrumEngine.Result.FAILED) {
            // 引擎重试中/伪失败（FAILED 常为 mic 线程异步初始化未就绪的同步返回）：
            // 到下周期再探接住 NEED_MIC；RUNNING 到达即不续，探测轮次达上限自然停
            if (!spectrumProbeInFlight) spectrumProbeRetries = 0; // 新触发：重置配额
            if (spectrumProbeRetries < SPECTRUM_PROBE_MAX_RETRIES) {
                spectrumProbeRetries++;
                uiHandler.removeCallbacks(spectrumProbeRunnable);
                uiHandler.postDelayed(spectrumProbeRunnable, SPECTRUM_PROBE_INTERVAL_MS);
            }
        }
    }

    /**
     * 申请 RECORD_AUDIO（仅 Visualizer 构造失败降级麦克风时走到）。
     * 首启竞态兜底：pm clear/首装后常被打进系统悬浮窗设置页，requestPermissions 发起时
     * Activity 非 resumed，系统会吞掉弹窗且不给结果回调——用 outstanding 标记 +
     * onResume 检查补弹（被吞不占配额），授权回调里幂等重启频谱。
     */
    private void requestSpectrumMicPermission() {
        if (spectrumPermDenied) return;
        // 弹窗在途就别再发：重复申请会被系统丢弃并刷 "Can reqeust only one set of permissions"
        if (spectrumPermOutstanding) return;
        spectrumPermOutstanding = true;
        androidx.core.app.ActivityCompat.requestPermissions(requireActivity(),
                new String[]{Manifest.permission.RECORD_AUDIO}, 100);
        // 结果回调不可靠：API 33 上向 Activity 申请的权限结果只回 Activity 的
        // onRequestPermissionsResult，不会分发给平台 Fragment（实测 5555 授权后 permResult
        // 从未到达、频谱不重建，切歌才恢复）——改用轮询授权状态自愈，不依赖回调
        spectrumPermPollCount = 0;
        uiHandler.removeCallbacks(spectrumPermPollRunnable);
        uiHandler.postDelayed(spectrumPermPollRunnable, SPECTRUM_PERM_POLL_MS);
    }

    /** 授权轮询：拿不到回调时也能在授权后重建频谱（Visualizer 构造依赖授权状态） */
    private static final long SPECTRUM_PERM_POLL_MS = 1000;
    private int spectrumPermPollCount = 0;
    private final Runnable spectrumPermPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isAdded()) return;
            boolean granted = androidx.core.content.ContextCompat.checkSelfPermission(
                    requireContext(), Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                spectrumPermOutstanding = false;
                spectrumPermPollCount = 0;
                // 停→起：让引擎重新尝试 Visualizer 构造（13/8.1 构造都依赖该授权状态）
                stopSpectrum();
                startSpectrum();
                return;
            }
            if (spectrumPermDenied || ++spectrumPermPollCount >= 120) return;
            uiHandler.postDelayed(this, SPECTRUM_PERM_POLL_MS);
        }
    };

    private void stopSpectrum() {
        SpectrumEngine.getInstance().release(SpectrumEngine.OWNER_PLAYER);
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        if (activePanel != null) {
            activePanel.dismiss();
            activePanel = null;
        }
        stopSpectrum();
        stopControlsHideTimer();
        spectrumPermOutstanding = false;
        uiHandler.removeCallbacks(spectrumPermPollRunnable);
        uiHandler.removeCallbacks(progressRunnable);
        uiHandler.removeCallbacks(spectrumResumeRetryRunnable);
        try {
            requireContext().unregisterReceiver(songChangedReceiver);
        } catch (Exception ignored) {}
        if (bound) {
            requireContext().unbindService(serviceConnection);
            bound = false;
        }
        // 场景页/效果页 Hub 观察者注销：原缺此步，旧页（含 aurora 引用）滞留
        // PlayerStateHub 观察者列表，封面颜色广播将已销毁实例反复唤醒——幽灵复活，
        // 乐酷 resize 连续重建下多代页面对象累积泄漏（cx 日志 13:58:13 六连复活实锤）。
        // 仅注销不置 null：卸载态调用点（setCover 等）无判空，stale 安全、null 会 NPE
        com.jingxin.jingxinmusic.stage.StagePage[] pages =
                {classicV2Page, immersiveV2Page, recordV2Page, carouselV2Page, galleryV2Page};
        for (com.jingxin.jingxinmusic.stage.StagePage p : pages) if (p != null) p.exit();
        if (lyricEffectManager != null) lyricEffectManager.detach();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    /**
     * 从SharedPreferences加载WebDAV播放列表
     */
    private List<Song> loadWebDavPlaylist() {
        List<Song> songs = new ArrayList<>();
        try {
            String json = requireContext().getSharedPreferences("webdav_playlist", Context.MODE_PRIVATE)
                    .getString("playlist", null);
            if (json != null) {
                org.json.JSONArray arr = new org.json.JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    Song s = Song.fromJson(arr.getJSONObject(i));
                    if (s != null) songs.add(s);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "加载WebDAV播放列表失败: " + e.getMessage());
        }
        return songs;
    }
}