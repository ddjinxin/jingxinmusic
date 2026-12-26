package com.jingxin.jingxinmusic.cloud;

import android.content.Context;

import com.jingxin.jingxinmusic.lx.LxBoardSong;
import com.jingxin.jingxinmusic.lx.LxBoards;
import com.jingxin.jingxinmusic.lx.LxKgApi;
import com.jingxin.jingxinmusic.lx.LxKuwoApi;
import com.jingxin.jingxinmusic.lx.LxScriptStore;
import com.jingxin.jingxinmusic.lx.LxTxApi;
import com.jingxin.jingxinmusic.lx.LxWyApi;
import com.jingxin.jingxinmusic.model.NetSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 洛雪音源 Provider：并入云盘目录模式，与其他云盘完全同型。
 * 根 = 平台目录卡（酷我 / 网易云…，按当前脚本握手能力过滤）；
 * 平台 = 推荐歌单目录卡 + 该平台榜单目录卡；
 * 歌单/榜单 = 前 100 首歌曲卡（带封面/歌手/时长）。
 * 直链播放不走本类：歌曲引用 lx://{source}/{songmid} 由 MusicPlayerService 沙箱解析。
 */
public class LxProvider implements CloudProvider {

    public static final String ROOT = "lx://boards";
    public static final String PLATFORM_PREFIX = "lx://src/";   // lx://src/{source}
    public static final String REC_PREFIX = "lx://rec/";        // lx://rec/{source} 推荐歌单列表
    public static final String PLAYLIST_PREFIX = "lx://pl/";    // lx://pl/{source}/{id} 歌单歌曲
    public static final String BOARD_PREFIX = "lx://board/";    // lx://board/{source}/{bangid}

    private static final int REC_LIMIT = 20;

    /** 歌曲缓存：歌单天级变化，重复进出秒回；key = source|board:{id} / source|pl:{id} */
    private static final Map<String, List<LxBoardSong>> songCache = new HashMap<>();
    /** 推荐歌单缓存 + 歌单名（路径栏用），进程内有效 */
    private static final Map<String, List<LxWyApi.Playlist>> recCache = new HashMap<>();
    private static final Map<String, String> playlistNames = new HashMap<>();

    private final Context ctx;
    private final NetSource src;

    public LxProvider(Context context, NetSource source) {
        this.ctx = context.getApplicationContext();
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
        // 只认根与目录前缀：歌曲引用 lx://{source}/{songmid} 不是目录，否则会被当目录去 listDir
        return ref != null && (ROOT.equals(ref) || ref.startsWith(PLATFORM_PREFIX)
                || ref.startsWith(REC_PREFIX) || ref.startsWith(PLAYLIST_PREFIX)
                || ref.startsWith(BOARD_PREFIX));
    }

    @Override
    public List<CloudItem> listDir(String ref) throws IOException {
        if (ref == null || ROOT.equals(ref)) return listPlatforms();
        if (ref.startsWith(PLATFORM_PREFIX)) return listBoards(ref.substring(PLATFORM_PREFIX.length()));
        if (ref.startsWith(REC_PREFIX)) return listRecommended(ref.substring(REC_PREFIX.length()));
        if (ref.startsWith(PLAYLIST_PREFIX)) return listPlaylistSongs(ref.substring(PLAYLIST_PREFIX.length()));
        if (ref.startsWith(BOARD_PREFIX)) return listBoardSongs(ref.substring(BOARD_PREFIX.length()));
        throw new IOException("未知的洛雪目录");
    }

    /** 根：平台目录。当前脚本握手声明支持的平台才露出；尚无快照（未握手过）时全露出。
     *  已判定后端域名失效的平台（连续全 DNS 失败 3 次的）不显示，避免用户点进去必然失败 */
    private List<CloudItem> listPlatforms() {
        LxScriptStore store = LxScriptStore.get(ctx);
        Set<String> supported = store.supportedSources();
        Set<String> dead = store.deadSources();
        List<CloudItem> out = new ArrayList<>(LxBoards.PLATFORMS.length);
        for (LxBoards.Platform p : LxBoards.PLATFORMS) {
            if (!supported.isEmpty() && !supported.contains(p.source)) continue;
            if (dead.contains(p.source)) continue; // 脚本后端域名已死：撤卡
            out.add(new CloudItem(p.name, p.source, PLATFORM_PREFIX + p.source,
                    true, 0, 0, null));
        }
        // 脚本仅支持未列入清单的平台（极少见）：兜底露出酷我，避免根目录空白
        if (out.isEmpty()) {
            android.util.Log.w("LxProvider", "当前脚本无可用平台（全部未声明或已撤卡），兜底显示酷我");
            LxBoards.Platform kw = LxBoards.platformOf(LxBoards.DEFAULT_SOURCE);
            out.add(new CloudItem(kw.name, kw.source, PLATFORM_PREFIX + kw.source,
                    true, 0, 0, null));
        }
        return out;
    }

    /** 平台：推荐歌单（网易云）+ 该平台榜单目录卡 */
    private List<CloudItem> listBoards(String source) throws IOException {
        LxBoards.Platform p = LxBoards.platformOf(source);
        if (p == null) throw new IOException("未知平台：" + source);
        List<CloudItem> out = new ArrayList<>(p.boards.length + 1);
        if (LxBoards.hasRecommend(source)) {
            out.add(new CloudItem(LxBoards.REC_NAME, source, REC_PREFIX + source, true, 0, 0, null));
        }
        for (LxBoards.Board b : p.boards) {
            out.add(new CloudItem(b.name, b.bangid,
                    BOARD_PREFIX + b.source + "/" + b.bangid, true, 0, 0, null));
        }
        return out;
    }

    /** 推荐歌单：歌单卡（名称 + 播放量），点进去复用 playlist/detail */
    private List<CloudItem> listRecommended(String source) throws IOException {
        if (!LxBoards.hasRecommend(source)) throw new IOException("该平台暂无推荐歌单");
        String key = source + "|rec";
        List<LxWyApi.Playlist> list;
        synchronized (recCache) {
            list = recCache.get(key);
        }
        if (list == null) {
            try {
                list = LxWyApi.getRecommendedPlaylists(REC_LIMIT);
            } catch (Exception e) {
                throw new IOException(e.getMessage() != null ? e.getMessage() : "推荐歌单加载失败");
            }
            synchronized (recCache) {
                recCache.put(key, list);
            }
        }
        List<CloudItem> out = new ArrayList<>(list.size());
        for (LxWyApi.Playlist pl : list) {
            synchronized (playlistNames) {
                playlistNames.put(source + "|" + pl.id, pl.name);
            }
            String label = pl.playCount > 0 ? pl.name + "（" + playCount(pl.playCount) + "）" : pl.name;
            out.add(new CloudItem(label, pl.id, PLAYLIST_PREFIX + source + "/" + pl.id,
                    true, 0, 0, null));
        }
        return out;
    }

    /** 歌单歌曲：与榜单同一接口，只是 id 换成歌单 id */
    private List<CloudItem> listPlaylistSongs(String rest) throws IOException {
        String source = LxBoards.DEFAULT_SOURCE;
        String id = rest;
        int slash = rest.indexOf('/');
        if (slash > 0) {
            source = rest.substring(0, slash);
            id = rest.substring(slash + 1);
        }
        return songItems(source, id, true);
    }

    /** 榜单歌曲。ref 兼容老格式 lx://board/{bangid}（无平台段按酷我） */
    private List<CloudItem> listBoardSongs(String rest) throws IOException {
        String source = LxBoards.DEFAULT_SOURCE;
        String bangid = rest;
        int slash = rest.indexOf('/');
        if (slash > 0) {
            source = rest.substring(0, slash);
            bangid = rest.substring(slash + 1);
        }
        return songItems(source, bangid, false);
    }

    private List<CloudItem> songItems(String source, String id, boolean playlist) throws IOException {
        String key = source + "|" + (playlist ? "pl:" : "board:") + id;
        List<LxBoardSong> songs;
        synchronized (songCache) {
            songs = songCache.get(key);
        }
        if (songs == null) {
            try {
                songs = fetchSongs(source, id);
            } catch (Exception e) {
                throw new IOException(e.getMessage() != null ? e.getMessage() : "加载失败");
            }
            synchronized (songCache) {
                songCache.put(key, songs);
            }
        }
        List<CloudItem> out = new ArrayList<>(songs.size());
        for (LxBoardSong s : songs) {
            CloudItem it = new CloudItem(s.name, s.songmid,
                    "lx://" + s.source + "/" + s.songmid, false, 0, 0, "audio/mpeg");
            it.artist = s.artist;
            it.album = s.album;
            it.coverUrl = s.pic;
            it.duration = s.durationMs;
            it.lxHash = s.hash;
            out.add(it);
        }
        return out;
    }

    private static List<LxBoardSong> fetchSongs(String source, String id) throws Exception {
        if ("wy".equals(source)) return LxWyApi.getBoard(id);
        if ("kg".equals(source)) return LxKgApi.getBoard(id);
        if ("tx".equals(source)) return LxTxApi.getBoard(id);
        return LxKuwoApi.getBoard(id); // 默认酷我；后续 tx/mg 在此分派
    }

    /** 播放量展示：过万按「x.x万」收边 */
    private static String playCount(long n) {
        if (n >= 10000) return String.format("%.1f万", n / 10000f);
        return String.valueOf(n);
    }

    /** 歌单名（路径栏用，推荐歌单列表加载后才有） */
    public static String playlistNameOf(String source, String id) {
        synchronized (playlistNames) {
            return playlistNames.get(source + "|" + id);
        }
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
        if (ref.startsWith(PLATFORM_PREFIX)) {
            return LxBoards.platformName(ref.substring(PLATFORM_PREFIX.length()));
        }
        if (ref.startsWith(REC_PREFIX)) return LxBoards.REC_NAME;
        if (ref.startsWith(PLAYLIST_PREFIX)) {
            String rest = ref.substring(PLAYLIST_PREFIX.length());
            int slash = rest.indexOf('/');
            String source = slash > 0 ? rest.substring(0, slash) : LxBoards.DEFAULT_SOURCE;
            String id = slash > 0 ? rest.substring(slash + 1) : rest;
            String name = playlistNameOf(source, id);
            return name != null ? name : "歌单";
        }
        if (ref.startsWith(BOARD_PREFIX)) {
            String rest = ref.substring(BOARD_PREFIX.length());
            int slash = rest.indexOf('/');
            return slash > 0
                    ? LxBoards.boardName(rest.substring(0, slash), rest.substring(slash + 1))
                    : LxBoards.boardNameLegacy(rest);
        }
        return ROOT.equals(ref) ? rootLabel() : null;
    }
}
