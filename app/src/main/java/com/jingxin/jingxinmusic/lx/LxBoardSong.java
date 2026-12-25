package com.jingxin.jingxinmusic.lx;

import com.jingxin.jingxinmusic.model.Song;

/**
 * 榜单歌曲（平台无关精简模型）：解析直链只需 source+songmid，其余字段为展示与脚本兜底元信息。
 * 酷我（LxKuwoApi）、网易云（LxWyApi）共用本结构，后续酷狗/QQ/咪咕照抄。
 */
public final class LxBoardSong {

    public final String source;   // kw / wy / kg / tx / mg
    public final String songmid;
    public final String name;
    public final String artist;
    public final String album;
    public final String pic;
    public final long durationMs;
    /** 酷狗 hash（32 位取链标识）：杰翔等脚本的 kg 后端优先用它取链，缺了会退化用 songmid 导致失败 */
    public String hash;

    public LxBoardSong(String source, String songmid, String name, String artist,
                       String album, String pic, long durationMs) {
        this.source = source;
        this.songmid = songmid;
        this.name = name;
        this.artist = artist;
        this.album = album;
        this.pic = pic;
        this.durationMs = durationMs;
    }

    /** 转统一 Song：filePath = lx://source/songmid，进队列后一切复用原生链路 */
    public Song toSong(long id) {
        Song s = new Song();
        s.id = id;
        s.title = name;
        s.artist = artist == null || artist.isEmpty() ? "未知歌手" : artist;
        s.album = album;
        s.albumArt = (pic != null && pic.startsWith("http")) ? pic : null;
        s.duration = durationMs;
        s.displayName = s.artist + " - " + name;
        s.sourceType = Song.SOURCE_LX;
        s.filePath = "lx://" + source + "/" + songmid;
        return s;
    }
}
