package com.jingxin.jingxinmusic.lx;

import android.util.Log;

import com.jingxin.jingxinmusic.model.Song;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 酷我榜单纯联网实现（列表层，与洛雪插件无关）。
 * 加密协议对齐洛雪 desktop musicSdk/kw/util.js 的 wbdCrypto：
 * AES-128-ECB 固定密钥 + MD5(appId+data+time) 大写签名，响应为 base64(URI编码) 密文。
 * 播放直链由脚本沙箱（LxScriptRuntime）解析，本类只产出 SOURCE_LX 歌曲（filePath=lx://kw/songmid）。
 */
public final class LxKuwoApi {

    private static final String TAG = "LxKuwoApi";
    private static final String API = "https://wbd.kuwo.cn/api/bd/bang/bang_info";
    private static final String APP_ID = "y67sprxhhpws";
    private static final byte[] AES_KEY = {(byte) 112, (byte) 87, (byte) 39, (byte) 61,
            (byte) 199, (byte) 250, (byte) 41, (byte) 191,
            (byte) 57, (byte) 68, (byte) 45, (byte) 114,
            (byte) 221, (byte) 94, (byte) 140, (byte) 228};
    private static final int PAGE_SIZE = 100;

    /** 榜单歌曲（精简字段：解析直链只需 songmid，其余为展示/兜底用） */
    public static final class BoardSong {
        public final String songmid;
        public final String name;
        public final String artist;
        public final String album;
        public final String pic;
        public final long durationMs; // 原始为秒，转毫秒

        BoardSong(String songmid, String name, String artist, String album, String pic, long durationMs) {
            this.songmid = songmid;
            this.name = name;
            this.artist = artist;
            this.album = album;
            this.pic = pic;
            this.durationMs = durationMs;
        }

        /** 转统一 Song：filePath = lx://kw/songmid，进队列后一切复用原生链路 */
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
            s.filePath = "lx://kw/" + songmid;
            return s;
        }
    }

    private static volatile OkHttpClient client;

    private static OkHttpClient http() {
        if (client == null) {
            synchronized (LxKuwoApi.class) {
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

    /** 拉取指定榜单第一页（车机一期够用；翻页接口同型，二期接入） */
    public static List<BoardSong> getBoard(String bangid) throws Exception {
        JSONObject body = new JSONObject();
        body.put("uid", "");
        body.put("devId", "");
        body.put("sFrom", "kuwo_sdk");
        body.put("user_type", "AP");
        body.put("carSource", "kwplayercar_ar_6.0.1.0_apk_keluze.apk");
        body.put("id", bangid);
        body.put("pn", 0);
        body.put("rn", PAGE_SIZE);
        String query = buildParam(body);

        Request request = new Request.Builder()
                .url(API + "?" + query)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 8.1)")
                .get()
                .build();
        try (Response resp = http().newCall(request).execute()) {
            if (!resp.isSuccessful()) throw new Exception("HTTP " + resp.code());
            ResponseBody rb = resp.body();
            String raw = rb == null ? "" : rb.string();
            JSONObject data = decodeData(raw);
            if (data.optInt("code", -1) != 200) throw new Exception("接口返回 code=" + data.optInt("code", -1));
            JSONArray musiclist = data.optJSONObject("data") == null ? null
                    : data.optJSONObject("data").optJSONArray("musiclist");
            if (musiclist == null) throw new Exception("榜单数据为空");
            List<BoardSong> out = new ArrayList<>(musiclist.length());
            for (int i = 0; i < musiclist.length(); i++) {
                JSONObject it = musiclist.optJSONObject(i);
                if (it == null) continue;
                String mid = String.valueOf(it.opt("id"));
                if (mid == null || mid.isEmpty() || "null".equals(mid)) continue;
                out.add(new BoardSong(
                        mid,
                        decodeName(it.optString("name", "")),
                        decodeName(it.optString("artist", "")),
                        decodeName(it.optString("album", "")),
                        it.optString("pic", ""),
                        it.optLong("duration", 0) * 1000L));
            }
            return out;
        }
    }

    // ===== wbdCrypto 复刻 =====

    private static String buildParam(JSONObject json) throws Exception {
        String data = json.toString();
        long time = System.currentTimeMillis();
        String encoded = aesEncryptBase64(data);
        String sign = md5Hex(APP_ID + encoded + time).toUpperCase();
        return "data=" + java.net.URLEncoder.encode(encoded, "UTF-8")
                + "&time=" + time + "&appId=" + APP_ID + "&sign=" + sign;
    }

    private static JSONObject decodeData(String base64Result) throws Exception {
        String cleaned = base64Result == null ? "" : base64Result.trim();
        if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() >= 2) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(cleaned, "UTF-8");
        } catch (Exception e) {
            decoded = cleaned;
        }
        byte[] cipherBytes = android.util.Base64.decode(decoded, android.util.Base64.DEFAULT);
        byte[] plain = aesDecrypt(cipherBytes);
        return new JSONObject(new String(plain, StandardCharsets.UTF_8).trim());
    }

    private static String aesEncryptBase64(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(AES_KEY, "AES"));
        byte[] out = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP);
    }

    private static byte[] aesDecrypt(byte[] input) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(AES_KEY, "AES"));
        return cipher.doFinal(input);
    }

    private static String md5Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            Log.e(TAG, "md5 失败: " + e.getMessage());
            return "";
        }
    }

    /** 对齐洛雪 decodeName：HTML 实体还原 + 收边 */
    static String decodeName(String s) {
        if (s == null) return "";
        String r = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&nbsp;", " ").trim();
        // 酷我歌手分隔符统一为顿号展示
        return r.replace("/", "、");
    }

    private LxKuwoApi() {
    }
}
