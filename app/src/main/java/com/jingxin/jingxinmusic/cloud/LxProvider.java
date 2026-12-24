package com.jingxin.jingxinmusic.cloud;

import android.content.Context;

import com.jingxin.jingxinmusic.lx.LxBoards;
import com.jingxin.jingxinmusic.lx.LxKuwoApi;
import com.jingxin.jingxinmusic.model.NetSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 洛雪音源 Provider：并入云盘目录模式，与其他云盘完全同型。
 * 根目录 = 44 个酷我榜单目录卡；进目录 = 前 100 首歌曲卡（带封面/歌手/时长）。
 * 直链播放不走本类：歌曲引用 lx://kw/songmid 由 MusicPlayerService 沙箱解析。
 */
public class LxProvider implements CloudProvider {

    public static final String ROOT = "lx://boards";
    public static final String BOARD_PREFIX = "lx://board/";

    /** 板单内容进程内缓存：榜单数据天级变化，重复进出秒回不重打加密请求 */
    private static final Map<String, List<LxKuwoApi.BoardSong>> boardCache = new HashMap<>();

    private final NetSource src;

    public LxProvider(Context context, NetSource source) {
        this.src = source;
    }

    @Override
    public NetSource source() {
        return src;
    }

    @Override
    public String root() {
        return ROOT;
    }

    @Override
    public boolean isUnderRoot(String ref) {
        return ref != null && ref.startsWith("lx://");
    }

    @Override
    public List<CloudItem> listDir(String ref) throws IOException {
        if (ref == null || ROOT.equals(ref)) {
            List<CloudItem> out = new ArrayList<>(LxBoards.BOARDS.length);
            for (LxBoards.Board b : LxBoards.BOARDS) {
                out.add(new CloudItem(b.name, b.id, BOARD_PREFIX + b.bangid,
                        true, 0, 0, null));
            }
            return out;
        }
        if (ref.startsWith(BOARD_PREFIX)) {
            String bangid = ref.substring(BOARD_PREFIX.length());
            List<LxKuwoApi.BoardSong> songs;
            synchronized (boardCache) {
                songs = boardCache.get(bangid);
            }
            if (songs == null) {
                try {
                    songs = LxKuwoApi.getBoard(bangid);
                } catch (Exception e) {
                    throw new IOException(e.getMessage() != null ? e.getMessage() : "榜单加载失败");
                }
                synchronized (boardCache) {
                    boardCache.put(bangid, songs);
                }
            }
            List<CloudItem> out = new ArrayList<>(songs.size());
            for (LxKuwoApi.BoardSong s : songs) {
                CloudItem it = new CloudItem(s.name, s.songmid,
                        "lx://kw/" + s.songmid, false, 0, 0, "audio/mpeg");
                it.artist = s.artist;
                it.album = s.album;
                it.coverUrl = s.pic;
                it.duration = s.durationMs;
                out.add(it);
            }
            return out;
        }
        throw new IOException("未知的洛雪目录");
    }

    /** 直链由脚本沙箱（LxScriptRuntime）解析，浏览层不会调到这里；仅为满足接口 */
    @Override
    public String resolvePlayUrl(String ref) throws IOException {
        throw new IOException("洛雪直链由脚本沙箱解析，不支持 Provider 解析");
    }

    @Override
    public Map<String, String> playHeaders() {
        return new HashMap<>();
    }

    @Override
    public String rootLabel() {
        return "洛雪音源";
    }

    @Override
    public String nameOf(String ref) {
        if (ref == null) return null;
        if (ref.startsWith(BOARD_PREFIX)) {
            return LxBoards.nameOf(ref.substring(BOARD_PREFIX.length()));
        }
        return ROOT.equals(ref) ? rootLabel() : null;
    }
}
