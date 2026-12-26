package com.jingxin.jingxinmusic.lx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * QQ 音乐榜单纯联网实现（列表层，与洛雪插件无关）。
 * 对齐洛雪 desktop musicSdk/tx/leaderboard.js：POST u.y.qq.com musicu.fcg
 * （musicToplist.ToplistInfoServer.GetDetail），无签名；JSON key 走 "toplist" 包装。
 * period 是关键坑：日榜（26/27/4/62/67…）为 "yyyy-MM-dd"，周榜（3/58/28/60/65/36/29/72…）
 * 为 "yyyy_WW"；日榜喂周榜 period 会返回空 songInfoList，反之亦然。
 * 周数口径直接用 ISO 周（GregorianCalendar setFirstDayOfWeek(MONDAY) setMinimalDaysInFirstWeek(4)），
 * 与排行榜页 data-date（周榜）实测一致；过界（跨年周）由服务端校验兜底：失败时自动回退上周重试。
 * 播放直链仍由脚本沙箱解析，本类只产出榜单歌曲（filePath=lx://tx/songmid），songmid 取歌曲 mid。
 */
public final class LxTxApi {

    private static final String API = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final int PAGE_SIZE = 100;

    private static volatile OkHttpClient client;

    private static OkHttpClient http() {
        if (client == null) {
            synchronized (LxTxApi.class) {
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

    /** 拉取指定榜单第一页：先按本期 period 试，周榜空/失败自动回退上一期（跨年场景兜底） */
    public static List<LxBoardSong> getBoard(String topid) throws Exception {
        boolean daily = isDailyBoard(topid);
        Exception last = null;
        for (int back = 0; back <= 1; back++) {
            String period = daily ? datePeriod(-back) : weekPeriod(-back);
            try {
                List<LxBoardSong> out = fetch(topid, period);
                if (!out.isEmpty()) return out;
                last = new Exception("榜单数据为空（period=" + period + "）");
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new Exception("榜单加载失败");
    }

    private static List<LxBoardSong> fetch(String topid, String period) throws Exception {
        long tid;
        try {
            tid = Long.parseLong(topid.trim());
        } catch (Exception e) {
            throw new Exception("非法榜单 id: " + topid); // 未校验时这里会抛 NumberFormatException（英文异常直达用户）
        }
        JSONObject param = new JSONObject();
        param.put("topid", tid);
        param.put("num", PAGE_SIZE);
        param.put("period", period);
        JSONObject toplist = new JSONObject();
        toplist.put("module", "musicToplist.ToplistInfoServer");
        toplist.put("method", "GetDetail");
        toplist.put("param", param);
        JSONObject comm = new JSONObject();
        comm.put("uin", 0);
        comm.put("format", "json");
        comm.put("ct", 20);
        comm.put("cv", 1859);
        JSONObject body = new JSONObject();
        body.put("toplist", toplist);
        body.put("comm", comm);

        Request request = new Request.Builder()
                .url(API)
                .header("User-Agent", "Mozilla/5.0 (compatible; MSIE 9.0; Windows NT 6.1; "
                        + "WOW64; Trident/5.0)")
                .header("Referer", "https://c.y.qq.com/")
                .post(RequestBody.create(JSON, body.toString()))
                .build();
        try (Response resp = http().newCall(request).execute()) {
            if (!resp.isSuccessful()) throw new Exception("HTTP " + resp.code());
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            JSONObject data = new JSONObject(raw);
            JSONObject tl = data.optJSONObject("toplist");
            if (tl == null || tl.optInt("code", -1) != 0) {
                throw new Exception("接口返回 code=" + (tl != null ? tl.optInt("code", -1) : "null"));
            }
            JSONObject d = tl.optJSONObject("data");
            JSONArray songsJson = d == null ? null : d.optJSONArray("songInfoList");
            if (songsJson == null || songsJson.length() == 0) {
                throw new Exception("榜单数据为空");
            }
            List<LxBoardSong> out = new ArrayList<>(songsJson.length());
            for (int i = 0; i < songsJson.length(); i++) {
                JSONObject it = songsJson.optJSONObject(i);
                if (it == null) continue;
                String mid = it.optString("mid", "");
                if (mid == null || mid.isEmpty()) continue;
                String artist = "";
                JSONArray singers = it.optJSONArray("singer");
                if (singers != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < singers.length(); k++) {
                        JSONObject sg = singers.optJSONObject(k);
                        if (sg == null) continue;
                        if (sb.length() > 0) sb.append('、');
                        sb.append(sg.optString("name", ""));
                    }
                    artist = sb.toString();
                }
                JSONObject album = it.optJSONObject("album");
                String albumName = album == null ? "" : album.optString("name", "");
                String albumMidStr = album == null ? "" : album.optString("mid", "");
                String pic = "";
                if (!albumMidStr.isEmpty()) {
                    pic = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + albumMidStr + ".jpg";
                }
                out.add(new LxBoardSong("tx", mid, it.optString("name", ""), artist,
                        albumName, pic, it.optLong("interval", 0) * 1000L));
            }
            if (out.isEmpty()) throw new Exception("榜单数据为空");
            return out;
        }
    }

    /** 日榜（日更）：top/62 飙升、26 热歌、27 新歌、4 流行指数、67 听歌识曲等 */
    private static boolean isDailyBoard(String topid) {
        switch (topid) {
            case "26": case "27": case "4": case "62": case "67":
                return true;
            default:
                return false;
        }
    }

    /** 当天（backWeeks=0）或往前 backDays 天的 "yyyy-MM-dd" */
    private static String datePeriod(int backDays) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, backDays);
        return String.format(Locale.US, "%04d-%02d-%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    /** 本周（backWeeks=0）或往前 backWeeks 周的 "yyyy_WW"（ISO 周） */
    private static String weekPeriod(int backWeeks) {
        Calendar c = new GregorianCalendar();
        c.setFirstDayOfWeek(Calendar.MONDAY);
        c.setMinimalDaysInFirstWeek(4);
        c.add(Calendar.WEEK_OF_YEAR, backWeeks);
        int week = c.get(Calendar.WEEK_OF_YEAR);
        int year = c.get(Calendar.YEAR);
        // 跨年周岁：12 月末若 ISO 周为 1，属下一年；1 月初若周为 52/53，属上一年
        if (c.get(Calendar.MONTH) == Calendar.DECEMBER && week == 1) year += 1;
        if (c.get(Calendar.MONTH) == Calendar.JANUARY && week >= 52) year -= 1;
        return String.format(Locale.US, "%04d_%02d", year, week);
    }

    private LxTxApi() {
    }
}
