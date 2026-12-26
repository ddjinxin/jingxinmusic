package com.jingxin.jingxinmusic.lx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 酷狗榜单纯联网实现（列表层，与洛雪插件无关）。
 * 对齐洛雪 desktop musicSdk/kg/leaderboard.js 的 v3 rank/song 接口：
 * 纯 GET 无签名，songmid 取 audio_id（与洛雪 kg 口径一致），
 * 封面用 album_sizable_cover 的 {size} 占位符替换为 240。
 * 播放直链仍由脚本沙箱解析，本类只产出榜单歌曲（filePath=lx://kg/songmid）。
 */
public final class LxKgApi {

    private static final String API =
            "http://mobilecdnbj.kugou.com/api/v3/rank/song?version=9108&ranktype=1&plat=0"
                    + "&pagesize=%d&area_code=1&page=1&rankid=%s&with_res_tag=0&show_portrait_mv=1";
    private static final int PAGE_SIZE = 100;

    private static volatile OkHttpClient client;

    private static OkHttpClient http() {
        if (client == null) {
            synchronized (LxKgApi.class) {
                if (client == null) {
                    client = new OkHttpClient.Builder()
                            .connectTimeout(10, TimeUnit.SECONDS)
                            .readTimeout(15, TimeUnit.SECONDS)
                            .build();
                }
            }
        }
        return client;
    }

    /** 拉取指定榜单第一页（TOP500 等榜均为 100 首） */
    public static List<LxBoardSong> getBoard(String rankid) throws Exception {
        Request request = new Request.Builder()
                .url(String.format(API, PAGE_SIZE, rankid))
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 8.1)")
                .get()
                .build();
        try (Response resp = http().newCall(request).execute()) {
            if (!resp.isSuccessful()) throw new Exception("HTTP " + resp.code());
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            JSONObject data = new JSONObject(raw);
            if (data.optInt("errcode", -1) != 0) throw new Exception("接口返回 errcode=" + data.optInt("errcode", -1));
            JSONObject d = data.optJSONObject("data");
            JSONArray info = d == null ? null : d.optJSONArray("info");
            if (info == null) throw new Exception("榜单数据为空");
            List<LxBoardSong> out = new ArrayList<>(info.length());
            for (int i = 0; i < info.length(); i++) {
                JSONObject it = info.optJSONObject(i);
                if (it == null) continue;
                String mid = String.valueOf(it.optLong("audio_id", 0));
                if (mid == null || mid.isEmpty() || "0".equals(mid)) continue;
                String artist = "";
                JSONArray authors = it.optJSONArray("authors");
                if (authors != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < authors.length(); k++) {
                        JSONObject a = authors.optJSONObject(k);
                        if (a == null) continue;
                        if (sb.length() > 0) sb.append('、');
                        sb.append(a.optString("author_name", ""));
                    }
                    artist = sb.toString();
                }
                String pic = it.optString("album_sizable_cover", "");
                if (pic.contains("{size}")) pic = pic.replace("{size}", "240");
                if (pic.startsWith("http://")) pic = "https://" + pic.substring(7); // http 会被系统拦截降级，直接走 https
                String album = it.optString("remark", "");
                if (album.startsWith("《") && album.endsWith("》") && !album.contains("：")) {
                    album = album.substring(1, album.length() - 1); // 备注是「《专辑》」式文案，去书名号当专辑名
                }
                String hash = it.optString("hash", "");
                if (hash == null || hash.isEmpty()) hash = it.optString("320hash", "");
                if (artist.isEmpty()) artist = it.optString("singer_name", ""); // 部分榜单条目无 authors
                LxBoardSong song = new LxBoardSong("kg", mid, it.optString("songname", ""), artist,
                        album, pic, it.optLong("duration", 0) * 1000L);
                song.hash = hash;
                out.add(song);
            }
            if (out.isEmpty()) throw new Exception("榜单数据为空");
            return out;
        }
    }

    private LxKgApi() {
    }
}
