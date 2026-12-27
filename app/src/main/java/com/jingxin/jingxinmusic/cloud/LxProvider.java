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
        List<LxWyApi.Playlist> list;
        try {
            list = loadRecommended(source);
        } catch (Exception e) {
            throw new IOException(e.getMessage() != null ? e.getMessage() : "推荐歌单加载失败");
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
        List<LxBoardSong> songs;
        try {
            songs = loadSongs(source, id, playlist);
        } catch (Exception e) {
            throw new IOException(e.getMessage() != null ? e.getMessage() : "加载失败");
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
        return LxKuwoApi.getBoard(id); // 默认酷我；其他平台在此分派
    }

    /** 榜单/歌单歌曲（带进程缓存）：目录浏览与目录卡封面共用，进过即秒回 */
    private static List<LxBoardSong> loadSongs(String source, String id, boolean playlist) throws Exception {
        String key = source + "|" + (playlist ? "pl:" : "board:") + id;
        synchronized (songCache) {
            List<LxBoardSong> cached = songCache.get(key);
            if (cached != null) return cached;
        }
        List<LxBoardSong> songs = fetchSongs(source, id);
        synchronized (songCache) {
            songCache.put(key, songs);
        }
        return songs;
    }

    /** 推荐歌单列表（带进程缓存） */
    private static List<LxWyApi.Playlist> loadRecommended(String source) throws Exception {
        String key = source + "|rec";
        synchronized (recCache) {
            List<LxWyApi.Playlist> cached = recCache.get(key);
            if (cached != null) return cached;
        }
        List<LxWyApi.Playlist> list = LxWyApi.getRecommendedPlaylists(REC_LIMIT);
        synchronized (recCache) {
            recCache.put(key, list);
        }
        return list;
    }

    // ==================== 目录卡封面：从最底层音乐的第一首继承 ====================

    /** 封面 URL 缓存（ref → 图片直链），10 分钟过期：榜单日更，失败也允许重试 */
    private static final Map<String, String> coverUrlCache = new HashMap<>();
    private static final Map<String, Long> coverUrlTime = new HashMap<>();
    private static final long COVER_TTL_MS = 10 * 60_000L;

    /**
     * 目录卡封面：与本地目录卡一致，穿透到最底层第一首歌取封面。
     * 平台 → 首个推荐歌单（无则首个榜单）→ 首曲；推荐容器 → 首个歌单 → 首曲；榜单/歌单 → 首曲。
     * @return 封面图片 URL（无封面或失败为 null），下载与落盘由浏览层负责
     */
    public static String firstSongCoverUrl(String ref) {
        if (ref == null || ROOT.equals(ref)) return null;
        long now = System.currentTimeMillis();
        synchronized (coverUrlCache) {
            Long t = coverUrlTime.get(ref);
            if (t != null && now - t < COVER_TTL_MS) return coverUrlCache.get(ref);
        }
        String url = resolveFirstCoverUrl(ref);
        synchronized (coverUrlCache) {
            coverUrlCache.put(ref, url);
            coverUrlTime.put(ref, now);
        }
        return url;
    }

    private static String resolveFirstCoverUrl(String ref) {
        try {
            if (ref.startsWith(PLATFORM_PREFIX)) {
                String source = ref.substring(PLATFORM_PREFIX.length());
                LxBoards.Platform p = LxBoards.platformOf(source);
                if (p == null) return null;
                if (LxBoards.hasRecommend(source)) {
                    String c = firstCoverOfRecommended(source, false);
                    if (c != null) return c;
                }
                if (p.boards.length > 0) return firstCoverOfSongs(source, p.boards[0].bangid, false);
                return null;
            }
            if (ref.startsWith(REC_PREFIX)) {
                return firstCoverOfRecommended(ref.substring(REC_PREFIX.length()), true);
            }
            if (ref.startsWith(PLAYLIST_PREFIX)) {
                String rest = ref.substring(PLAYLIST_PREFIX.length());
                int slash = rest.indexOf('/');
                String source = slash > 0 ? rest.substring(0, slash) : LxBoards.DEFAULT_SOURCE;
                String id = slash > 0 ? rest.substring(slash + 1) : rest;
                return firstCoverOfSongs(source, id, true);
            }
            if (ref.startsWith(BOARD_PREFIX)) {
                String rest = ref.substring(BOARD_PREFIX.length());
                int slash = rest.indexOf('/');
                String source = slash > 0 ? rest.substring(0, slash) : LxBoards.DEFAULT_SOURCE;
                String bangid = slash > 0 ? rest.substring(slash + 1) : rest;
                return firstCoverOfSongs(source, bangid, false);
            }
        } catch (Exception e) {
            android.util.Log.w("LxProvider", "目录封面解析失败 " + ref + ": " + e.getMessage());
        }
        return null;
    }

    /** 推荐歌单层封面：wholeList=false 只看首个歌单（平台卡），true 逐个歌单找（推荐容器卡） */
    private static String firstCoverOfRecommended(String source, boolean wholeList) {
        if (!LxBoards.hasRecommend(source)) return null;
        try {
            List<LxWyApi.Playlist> recs = loadRecommended(source);
            if (recs == null || recs.isEmpty()) return null;
            int n = wholeList ? recs.size() : 1;
            for (int i = 0; i < n; i++) {
                String c = firstCoverOfSongs(source, recs.get(i).id, true);
                if (c != null) return c;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String firstCoverOfSongs(String source, String id, boolean playlist) {
        try {
            List<LxBoardSong> songs = loadSongs(source, id, playlist);
            if (songs != null) {
                for (LxBoardSong s : songs) {
                    if (s.pic != null && !s.pic.isEmpty()) return s.pic;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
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
        return "个人插件";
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
