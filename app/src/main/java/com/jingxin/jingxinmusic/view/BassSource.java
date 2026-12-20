package com.jingxin.jingxinmusic.view;

/**
 * 低音包络源（背景渲染器的低频驱动）
 *
 * 播放页的五个皮肤背景（烟雾/极光/星空/月夜/深海）取 SpectrumView 的真值；
 * 歌词效果页没有频谱视图，由 LyricEffectManager 把播放页的低频包络包一层传进来。
 */
public interface BassSource {

    /** 0~1 平滑低音（驱动整体起伏） */
    float getBassLevel();

    /** 0~1 原始低频（月夜等瞬时响应） */
    float getRawLowLevel();
}
