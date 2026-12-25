package com.jingxin.jingxinmusic.lx;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 网易云榜单纯联网实现（列表层，与洛雪插件无关）。
 * 加密对齐洛雪 desktop musicSdk/wy/utils/crypto.js 的 weapi：
 * AES-128-CBC(预设串) → base64 → 再用随机 16 字节 key 做 AES-128-CBC → base64 作 params，
 * 随机 key 反转后左补零到 128 字节做裸 RSA 得 encSecKey（16 进制）。
 * 榜单与推荐歌单都走匿名 weapi，不需要登录态；
 * 播放直链仍由脚本沙箱解析，本类只产出榜单歌曲（filePath=lx://wy/songmid）。
 */
public final class LxWyApi {

    private static final String TAG = "LxWyApi";
    private static final String API_PLAYLIST = "https://music.163.com/weapi/v3/playlist/detail";
    private static final String API_REC_PLAYLIST = "https://music.163.com/weapi/personalized/playlist";
    private static final byte[] IV = "0102030405060708".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PRESET_KEY = "0CoJUm6Qyw8W8jud".getBytes(StandardCharsets.UTF_8);
    private static final String BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String PUBLIC_KEY = "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ3"
            + "7BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DD"
            + "aFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB";
    private static final int PAGE_SIZE = 100;
    private static final MediaType FORM = MediaType.parse("application/x-www-form-urlencoded");

    private static volatile OkHttpClient client;
    /** 裸 RSA 公钥只需解析一次 */
    private static volatile PublicKey rsaKey;

    private static OkHttpClient http() {
        if (client == null) {
            synchronized (LxWyApi.class) {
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

    /** 推荐歌单条目（目录卡展示：名称 + 播放量） */
    public static final class Playlist {
        public final String id;
        public final String name;
        public final long playCount;

        Playlist(String id, String name, long playCount) {
            this.id = id;
            this.name = name;
            this.playCount = playCount;
        }
    }

    /** 拉取歌单第一页（网易云榜单本身就是歌单，同一接口，与酷我同为 100 首） */
    public static List<LxBoardSong> getBoard(String id) throws Exception {
        JSONObject body = new JSONObject();
        body.put("id", id);
        body.put("n", PAGE_SIZE);
        body.put("s", 0);
        body.put("csrf_token", "");
        return parseTracks(post(API_PLAYLIST, body));
    }

    /** 推荐歌单（匿名可用，编辑推荐，不需要登录态） */
    public static List<Playlist> getRecommendedPlaylists(int limit) throws Exception {
        JSONObject body = new JSONObject();
        body.put("limit", limit);
        body.put("offset", 0);
        body.put("total", true);
        body.put("n", 1000);
        body.put("csrf_token", "");
        JSONObject data = post(API_REC_PLAYLIST, body);
        JSONArray result = data.optJSONArray("result");
        if (result == null) throw new Exception("推荐歌单为空");
        List<Playlist> out = new ArrayList<>(result.length());
        for (int i = 0; i < result.length(); i++) {
            JSONObject it = result.optJSONObject(i);
            if (it == null) continue;
            String id = String.valueOf(it.optLong("id", 0));
            if ("0".equals(id)) continue;
            out.add(new Playlist(id, it.optString("name", "歌单"), it.optLong("playCount", 0)));
        }
        if (out.isEmpty()) throw new Exception("推荐歌单为空");
        return out;
    }

    /** weapi POST：统一加密 + 客户端头（Referer/Origin/Cookie 缺一个就掉 code） */
    private static JSONObject post(String api, JSONObject body) throws Exception {
        String[] enc = weapi(body);
        String form = "params=" + java.net.URLEncoder.encode(enc[0], "UTF-8")
                + "&encSecKey=" + enc[1];
        Request request = new Request.Builder()
                .url(api)
                .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
                        + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")
                .header("Referer", "https://music.163.com/")
                .header("Origin", "https://music.163.com")
                .header("Cookie", "os=pc; appver=2.9.7; osver=Mac OS; NMTID=0")
                .post(RequestBody.create(FORM, form))
                .build();
        try (Response resp = http().newCall(request).execute()) {
            if (!resp.isSuccessful()) throw new Exception("HTTP " + resp.code());
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            JSONObject data = new JSONObject(raw);
            if (data.optInt("code", -1) != 200) throw new Exception("接口返回 code=" + data.optInt("code", -1));
            return data;
        }
    }

    /** playlist/detail 的 tracks → 统一榜单歌曲 */
    private static List<LxBoardSong> parseTracks(JSONObject data) throws Exception {
        JSONObject playlist = data.optJSONObject("playlist");
        JSONArray tracks = playlist == null ? null : playlist.optJSONArray("tracks");
        if (tracks == null) throw new Exception("歌单数据为空");
        List<LxBoardSong> out = new ArrayList<>(tracks.length());
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject it = tracks.optJSONObject(i);
            if (it == null) continue;
            String mid = String.valueOf(it.optLong("id", 0));
            if (mid == null || mid.isEmpty() || "0".equals(mid)) continue;
            String artist = "";
            JSONArray ar = it.optJSONArray("ar");
            if (ar != null) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < ar.length(); k++) {
                    JSONObject a = ar.optJSONObject(k);
                    if (a == null) continue;
                    if (sb.length() > 0) sb.append('、');
                    sb.append(a.optString("name", ""));
                }
                artist = sb.toString();
            }
            JSONObject al = it.optJSONObject("al");
            String album = al == null ? "" : al.optString("name", "");
            String pic = al == null ? "" : al.optString("picUrl", "");
            if (pic.startsWith("http://")) pic = "https://" + pic.substring(7);
            out.add(new LxBoardSong("wy", mid, it.optString("name", ""), artist,
                    album, pic, it.optLong("dt", 0)));
        }
        if (out.isEmpty()) throw new Exception("歌单数据为空");
        return out;
    }

    // ===== weapi 复刻 =====

    /** @return [params, encSecKey] */
    private static String[] weapi(JSONObject obj) throws Exception {
        String text = obj.toString();
        byte[] secret = new byte[16];
        Random random = new Random();
        for (int i = 0; i < 16; i++) secret[i] = (byte) BASE62.charAt(random.nextInt(BASE62.length()));

        String first = Base64.encodeToString(aesCbc(text.getBytes(StandardCharsets.UTF_8), PRESET_KEY),
                Base64.NO_WRAP);
        String params = Base64.encodeToString(aesCbc(first.getBytes(StandardCharsets.UTF_8), secret),
                Base64.NO_WRAP);

        byte[] reversed = new byte[16];
        for (int i = 0; i < 16; i++) reversed[i] = secret[15 - i];
        byte[] padded = new byte[128];
        System.arraycopy(reversed, 0, padded, 128 - 16, 16);

        if (rsaKey == null) {
            rsaKey = KeyFactory.getInstance("RSA").generatePublic(
                    new X509EncodedKeySpec(Base64.decode(PUBLIC_KEY, Base64.DEFAULT)));
        }
        Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, rsaKey);
        byte[] enc = cipher.doFinal(padded);
        StringBuilder hex = new StringBuilder(256);
        for (byte b : enc) hex.append(String.format("%02x", b));
        return new String[]{params, hex.toString()};
    }

    private static byte[] aesCbc(byte[] input, byte[] key) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(IV));
        return cipher.doFinal(input);
    }

    private LxWyApi() {
    }
}
