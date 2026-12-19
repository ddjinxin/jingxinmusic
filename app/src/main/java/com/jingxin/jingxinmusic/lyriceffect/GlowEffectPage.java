package com.jingxin.jingxinmusic.lyriceffect;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.jingxin.jingxinmusic.model.Song;
import com.jingxin.jingxinmusic.player.PlayerStateHub;
import com.jingxin.jingxinmusic.util.KrcParser;
import com.jingxin.jingxinmusic.view.CoverFlowView;
import com.jingxin.jingxinmusic.view.GlowLyricView;
import com.jingxin.jingxinmusic.view.StarfieldView;

/**
 * 歌词效果②：流光（移植 folia classic：逐词三态点亮 + 字素双光晕 + 行级散布/呼吸）
 *
 * 结构：星空底（同星空/时计/心象页：星点独立闪烁+深空渐变+星云） /
 *       中央逐词点亮歌词（词随音弹入发光，唱过保持余韵缓转） /
 *       底部封面流（同星空页交互）
 * 单击任意位置退出；无按键无控件。
 */
public class GlowEffectPage extends LyricEffectPage {

    private StarfieldView starfield;
    private GlowLyricView lyric;
    private CoverFlowView coverFlow;
    private final CoverFlowView.SongProvider songProvider;
    private final LyricEffectManager.PlayerController controller;

    public GlowEffectPage(Context context, PlayerStateHub hub,
                          CoverFlowView.SongProvider songProvider,
                          LyricEffectManager.PlayerController controller) {
        super(context, hub);
        this.songProvider = songProvider;
        this.controller = controller;
    }

    @Override
    protected void build(LayoutInflater inflater, ViewGroup host) {
        Context ctx = getContext();
        setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 星空底（复用 StarfieldEffectPage 同款：星点独立闪烁+深空渐变+星云，自带底色）
        starfield = new StarfieldView(ctx);
        LayoutParams sp = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        addView(starfield, sp);

        // 歌词
        lyric = new GlowLyricView(ctx);
        LayoutParams lp = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        addView(lyric, lp);

        // 封面流（底部，同星空页：左二上一曲/中心播放暂停/右二下一曲）
        coverFlow = new CoverFlowView(ctx, songProvider);
        LayoutParams cp = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        addView(coverFlow, cp);

        coverFlow.setOnCoverTapListener(offset -> {
            if (controller == null) return;
            if (offset == 0) controller.togglePlayPause();
            else controller.playSongAt(offset); // 侧卡按偏移量循环切歌（首尾相接，与轮播一致）
        });

        // 单击退出（根消费）
        setClickable(true);
        setOnClickListener(v -> {
            if (exitListener != null) exitListener.onClick(v);
        });
    }

    @Override
    public void onSongChanged(Song song) {
        if (lyric == null) return;
        if (coverFlow != null) coverFlow.notifySongChanged();
        if (hub != null) {
            lyric.setLyricData(hub.getLyricData());
            lyric.updatePosition(hub.getPositionMs());
        }
    }

    /** 壁纸模式：隐藏星空底自绘背景（壁纸层已垫底；GONE 停刷省性能） */
    @Override
    public void onWallpaperModeChanged(boolean wallpaper) {
        if (starfield != null) starfield.setVisibility(wallpaper ? View.GONE : View.VISIBLE);
    }

    @Override
    public void onLyricLoaded(KrcParser.LyricData data) {
        if (lyric != null) {
            lyric.setLyricData(data);
            lyric.updatePosition(hub != null ? hub.getPositionMs() : 0);
        }
    }

    @Override
    public void onProgress(int positionMs, int durationMs) {
        if (lyric != null) lyric.updatePosition(positionMs);
    }

    /** 应用播放页高亮歌词色（词点亮高亮色，随主题/封面取色变化） */
    @Override
    public void applyHighlightColor(int color) {
        if (lyric != null) lyric.setHighlightColor(color);
    }

    /** 封面取色广播（Manager 转发）：星空底自带深空色板，无需换色（空实现保持接口） */
    public void onCoverColorsChanged(int top, int bottom) {
    }
}
