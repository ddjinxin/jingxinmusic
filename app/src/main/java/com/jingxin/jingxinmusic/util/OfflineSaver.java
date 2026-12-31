package com.jingxin.jingxinmusic.util;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import com.jingxin.jingxinmusic.lx.LxScriptRuntime;
import com.jingxin.jingxinmusic.lx.LxScriptStore;
import com.jingxin.jingxinmusic.lx.LxUrlCache;
import com.jingxin.jingxinmusic.model.Song;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 离线保存（统一下载口径，B站 / 插件同一条流程）：
 * 取流 → 下载 → 容器探测 → 统一内嵌（封面/歌词/标题/歌手）→ 写公共 Download/music/ → 媒体扫描。
 * 容器白名单为 m4a / mp3 / flac；白名单外直接判失败，不产出旁挂图片/歌词文件。
 */
public class OfflineSaver {

    private static final String TAG = "OfflineSaver";
    private static final String SAVE_DIR_NAME = "music";
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 30000;
    private static final long MAX_COVER = 4L * 1024 * 1024;
    private static final long LX_WAIT_MS = 40_000;

    public interface SaveCallback {
        /** @param path 保存后的相对路径（Download/music/xxx.mp3） */
        void onSuccess(String path);
        void onSkipped(String reason);
        void onFailed(String error);
        void onProgress(int percent); // 0-100
    }

    /** 取流结果：直链 + 请求头 + 插件随直链附带的歌词 */
    private static final class Stream {
        final String url;
        final String lyric;
        final Map<String, String> headers = new HashMap<>();

        Stream(String url, String lyric) {
            this.url = url;
            this.lyric = lyric;
        }
    }

    /** 最近一次取流失败原因（单线程保存使用） */
    private static volatile String lastError;

    /** 当前歌曲是否走统一离线保存（B站 / 插件） */
    public static boolean canSave(Song song) {
        if (song == null) return false;
        if (song.sourceType == Song.SOURCE_BILI || song.sourceType == Song.SOURCE_LX) return true;
        String p = song.filePath;
        return p != null && (p.startsWith("bili://") || p.startsWith("lx://"));
    }

    public static void saveAsync(Context context, Song song, SaveCallback callback) {
        if (song == null) return;
        new Thread(() -> saveSync(context.getApplicationContext(), song, callback),
                "OfflineSave").start();
    }

    private static void saveSync(Context context, Song song, SaveCallback cb) {
        File temp = null;
        try {
            String baseName = Song.toFileName(song.title, song.artist);
            boolean reDownload = isSaved(context, song); // 已存在则覆盖重下（刷歌词/封面用）

            progress(cb, 3);
            lastError = null;
            Stream stream = resolveStream(context, song);
            if (stream == null) {
                fail(cb, lastError != null ? lastError : "获取音频流失败");
                return;
            }

            temp = new File(context.getCacheDir(), baseName + ".dl.tmp");
            if (!downloadFile(stream, temp, p -> progress(cb, 8 + p * 62 / 100))) {
                fail(cb, "下载音频失败");
                return;
            }

            int container = MetadataWriter.detect(temp);
            String ext = MetadataWriter.extOf(container);
            if (ext == null) {
                fail(cb, "该音源格式暂不支持离线保存");
                return;
            }

            // 试听检测：插件源在无版权/未登录时常返回 30/60 秒试听片段，
            // 与曲目真实时长明显不符时直接判失败丢弃，不把废品写进公共目录
            long actualMs = durationOf(temp);
            if (isTrial(song.duration, actualMs)) {
                fail(cb, "该音源仅提供试听片段（" + actualMs / 1000 + "秒），已取消保存");
                return;
            }

            progress(cb, 78);
            byte[] cover = loadCover(context, song);
            String lyric = loadLyric(context, song, stream.lyric);
            if (!MetadataWriter.embed(temp, container, cover, lyric, song.title, song.artist)) {
                fail(cb, "元数据内嵌失败");
                return;
            }

            progress(cb, 92);
            String fileName = baseName + "." + ext;
            Uri uri = writeToPublicDir(context, temp, fileName, MetadataWriter.mimeOf(container));
            if (uri == null) {
                fail(cb, "入公共目录失败");
                return;
            }
            // 覆盖重下时旧扩展名可能不同（如先下 mp3 后来源变 flac）：清掉同基名的其余白名单文件，避免双份
            if (reDownload) deleteSiblings(context, baseName, ext);
            triggerMediaScan(context, uri);
            progress(cb, 100);
            // 音质标注来自文件头魔数实测（flac=无损），非插件声明档位
            String q = MetadataWriter.qualityLabelOf(container);
            if (cb != null) cb.onSuccess((reDownload ? "已重新保存到 " : "已保存到 ")
                    + "Download/music/" + fileName + (q.isEmpty() ? "" : "（" + q + "）"));
        } catch (Exception e) {
            Log.e(TAG, "离线保存失败: " + e.getMessage());
            fail(cb, e.getMessage() != null ? e.getMessage() : "保存失败");
        } finally {
            if (temp != null) temp.delete();
        }
    }

    // ==================== 取流 ====================

    private static Stream resolveStream(Context context, Song song) {
        String path = song.filePath != null ? song.filePath : "";
        if (song.sourceType == Song.SOURCE_BILI || path.startsWith("bili://")) {
            return resolveBili(context, song);
        }
        if (song.sourceType == Song.SOURCE_LX || path.startsWith("lx://")) {
            return resolveLx(context, song);
        }
        lastError = "该音源暂不支持离线保存";
        return null;
    }

    private static Stream resolveBili(Context context, Song song) {
        BiliConfig config = new BiliConfig(context);
        if (!config.isConfigured()) {
            lastError = "未登录B站";
            return null;
        }
        if (song.bvid == null || song.bvid.isEmpty()) {
            lastError = "B站歌曲信息缺失";
            return null;
        }
        BiliApi.AudioPlayInfo info = song.cid > 0
                ? BiliApi.getAudioPlayInfo(song.bvid, song.cid, config)
                : BiliApi.getAudioPlayInfo(song.bvid, config);
        if (info == null || info.audioUrl == null || info.audioUrl.isEmpty()) {
            lastError = "获取音频流失败";
            return null;
        }
        Stream s = new Stream(info.audioUrl, null);
        s.headers.put("Referer", "https://www.bilibili.com");
        s.headers.put("Cookie", config.getAuthCookie());
        return s;
    }

    /** 插件取流：沿用播放链的音质序列（320k→128k 逐档降级），直链缓存命中优先 */
    private static Stream resolveLx(Context context, Song song) {
        String ref = song.filePath != null ? song.filePath : "";
        String source = "kw";
        String songmid = ref.startsWith("lx://") ? ref.substring(5) : ref;
        int slash = songmid.indexOf('/');
        if (slash > 0) {
            source = songmid.substring(0, slash);
            songmid = songmid.substring(slash + 1);
        }
        if (songmid.isEmpty()) {
            lastError = "歌曲引用无效";
            return null;
        }

        LxScriptRuntime rt = LxScriptRuntime.getInstance(context);
        LxScriptStore store = LxScriptStore.get(context);
        String script = store.getActive();
        if (script == null) {
            lastError = "未导入洛雪脚本，请先在洛雪音源页导入";
            return null;
        }

        String failed = null;
        for (String quality : store.qualityOrder()) {
            if (!rt.supports(source, quality)) {
                if (failed == null) failed = "当前脚本不支持 " + quality;
                continue;
            }
            String cacheKey = script + "|" + source + "|" + songmid + "|" + quality;
            String cached = LxUrlCache.get(cacheKey);
            if (cached != null) return new Stream(cached, null);

            String[] r = resolveLxBlocking(rt, song, source, songmid, quality);
            if (r[0] != null) {
                LxUrlCache.put(cacheKey, r[0]);
                return new Stream(r[0], r[1]);
            }
            if (r[2] != null) failed = r[2];
        }
        lastError = failed != null ? failed : "插件音源解析失败";
        return null;
    }

    /** 沙箱回调在主线程，这里在保存线程上等待一次解析结果 */
    private static String[] resolveLxBlocking(LxScriptRuntime rt, Song song, String source,
                                              String songmid, String quality) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String[]> holder =
                new AtomicReference<>(new String[]{null, null, null});
        rt.resolveMusicUrl(source, songmid, quality, song.title, song.artist, song.album,
                song.lxHash, song.duration > 0 ? song.duration / 1000 : 0,
                (url, lyric, error) -> {
                    holder.set(new String[]{url, lyric, error});
                    latch.countDown();
                });
        try {
            latch.await(LX_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return holder.get();
    }

    // ==================== 试听检测 ====================

    /** 读本地音频文件时长（ms），失败返回 -1 */
    private static long durationOf(File f) {
        android.media.MediaMetadataRetriever mmr = null;
        try {
            mmr = new android.media.MediaMetadataRetriever();
            mmr.setDataSource(f.getAbsolutePath());
            String d = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d != null ? Long.parseLong(d) : -1;
        } catch (Exception e) {
            return -1;
        } finally {
            try {
                if (mmr != null) mmr.release();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 是否试听片段（预期 expectedMs / 实际 actualMs，均毫秒）：
     * ① 预期 ≤ 65s 且实际 ≤ 65s 且两值接近：源对无版权曲直接标试听时长（QQ 典型），
     *    基准已被"试听化"，比对失效，按区间判定。
     * ② 预期 ≥ 90s 才有正常比对基准：实际 ≥ 预期 70% 视为完整；
     *    否则实际 ≤ 65s（典型 30/60 秒试听）或不足预期一半（会员曲截断）判为试听。
     * ③ 其余（预期 0 或 65~90s 之间）无从判定，放行，宁可漏拦不可误杀。
     */
    private static boolean isTrial(long expectedMs, long actualMs) {
        if (actualMs <= 0) return false;
        // ① 基准被试听化：预期与实际都落在试听区间且差距小（<20%）视为同一份试听流
        if (expectedMs > 0 && expectedMs <= 65_000 && actualMs <= 65_000
                && Math.abs(expectedMs - actualMs) * 5 < Math.max(expectedMs, actualMs)) {
            return true;
        }
        if (expectedMs < 90_000) return false;
        if (actualMs >= expectedMs * 7 / 10) return false;
        return actualMs <= 65_000 || actualMs * 2 < expectedMs;
    }

    // ==================== 封面 / 歌词 ====================

    /** 封面：优先应用内已缓存（播放时落盘），缺失时按 song.coverUrl 在线取一次 */
    private static byte[] loadCover(Context context, Song song) {
        try {
            File dir = context.getExternalFilesDir("covers");
            if (dir != null) {
                File f = new File(dir, Song.toFileName(song.title, song.artist) + ".jpg");
                if (f.exists() && f.length() > 0 && f.length() <= MAX_COVER) {
                    return readAll(f);
                }
            }
            String url = song.coverUrl != null && !song.coverUrl.isEmpty()
                    ? song.coverUrl : song.albumArt;
            if (url != null && url.startsWith("http")) {
                byte[] b = HttpUtil.getBytes(url);
                if (b != null && b.length > 0 && b.length <= MAX_COVER) return b;
            }
        } catch (Exception e) {
            Log.w(TAG, "封面获取失败: " + e.getMessage());
        }
        return null;
    }

    /** 歌词：插件随直链附带的优先，其次本地歌词缓存（.lrc/.krc），兜底只写标签头 */
    private static String loadLyric(Context context, Song song, String inline) {
        if (inline != null && !inline.trim().isEmpty()) return inline;
        try {
            File dir = new File(context.getExternalFilesDir(null), "lyrics");
            if (dir.isDirectory()) {
                String[] names = {song.title, song.artist + " - " + song.title};
                for (String name : names) {
                    for (String ext : new String[]{".lrc", ".krc"}) {
                        File f = new File(dir, FileUtil.sanitizeFileName(name) + ext);
                        if (!f.exists()) continue;
                        if (".krc".equals(ext)) {
                            KrcParser.LyricData data = KrcParser.parseKrcFile(f);
                            if (data != null) return data.toLrcText();
                        } else {
                            return FileUtil.readFileWithNewlines(f);
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "歌词读取失败: " + e.getMessage());
        }
        StringBuilder sb = new StringBuilder();
        if (song.title != null) sb.append("[ti:").append(song.title).append("]\n");
        if (song.artist != null) sb.append("[ar:").append(song.artist).append("]\n");
        if (song.album != null) sb.append("[al:").append(song.album).append("]\n");
        if (song.duration > 0) sb.append("[length:").append(song.duration / 1000).append("]\n");
        return sb.toString();
    }

    // ==================== 下载 ====================

    private interface ProgressCallback {
        void onProgress(int percent);
    }

    private static boolean downloadFile(Stream stream, File destFile, ProgressCallback progressCb) {
        // 网易云等直链是 302 跳转型（HttpURLConnection 不跟跨协议跳转），手动跟随
        String url = stream.url;
        Map<String, String> headers = stream.headers;
        for (int hop = 0; hop < 6; hop++) {
            Result r = tryDownload(url, headers, destFile, progressCb);
            if (r.ok) return true;
            if (r.redirect != null) {
                url = r.redirect;
                continue;
            }
            return false;
        }
        return false;
    }

    /** 单次请求：200/206 开始下载；301/302/303/307/308 返回跳转地址 */
    private static Result tryDownload(String urlStr, Map<String, String> headers,
                                      File destFile, ProgressCallback progressCb) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            conn.setInstanceFollowRedirects(false);

            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                if (location != null && !location.isEmpty()) {
                    return Result.redirect(new URL(url, location).toString());
                }
                return Result.fail();
            }
            if (code != 200 && code != 206) {
                Log.e(TAG, "下载失败 HTTP " + code);
                return Result.fail();
            }
            int contentLength = conn.getContentLength();
            long total = 0;
            int lastPercent = -1;
            try (InputStream is = conn.getInputStream();
                 OutputStream os = new FileOutputStream(destFile)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int n;
                while ((n = is.read(buffer)) != -1) {
                    os.write(buffer, 0, n);
                    total += n;
                    if (contentLength > 0 && progressCb != null) {
                        int percent = (int) (total * 100 / contentLength);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            progressCb.onProgress(percent);
                        }
                    }
                }
                os.flush();
            }
            return Result.ok();
        } catch (Exception e) {
            Log.e(TAG, "下载文件失败: " + e.getMessage());
            return Result.fail();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static final class Result {
        final boolean ok;
        final String redirect;

        private Result(boolean ok, String redirect) {
            this.ok = ok;
            this.redirect = redirect;
        }

        static Result ok() { return new Result(true, null); }
        static Result fail() { return new Result(false, null); }
        static Result redirect(String url) { return new Result(false, url); }
    }

    // ==================== 公共目录写入 ====================

    /** Android 10+ 走 MediaStore.Downloads，9- 走 File API */
    private static Uri writeToPublicDir(Context context, File srcFile,
                                        String displayName, String mimeType) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            Uri downloadsUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + SAVE_DIR_NAME;

            Uri existingUri = null;
            String[] projection = {MediaStore.Downloads._ID};
            String selection = MediaStore.Downloads.DISPLAY_NAME + " = ? AND "
                    + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
            String[] args = {displayName, "%" + SAVE_DIR_NAME + "%"};
            try (Cursor cursor = resolver.query(downloadsUri, projection, selection, args, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    existingUri = android.content.ContentUris.withAppendedId(downloadsUri,
                            cursor.getLong(0));
                }
            } catch (Exception ignored) {
            }

            Uri targetUri = existingUri;
            if (targetUri == null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
                values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                values.put(MediaStore.Downloads.RELATIVE_PATH, relativePath);
                targetUri = resolver.insert(downloadsUri, values);
            }
            if (targetUri == null) return null;

            try (InputStream is = new FileInputStream(srcFile);
                 OutputStream os = resolver.openOutputStream(targetUri, "w")) {
                if (os == null) return null;
                byte[] buffer = new byte[BUFFER_SIZE];
                int n;
                while ((n = is.read(buffer)) > 0) os.write(buffer, 0, n);
                os.flush();
            } catch (Exception e) {
                Log.e(TAG, "MediaStore 写入失败: " + e.getMessage());
                if (existingUri == null) {
                    try {
                        resolver.delete(targetUri, null, null);
                    } catch (Exception ignored) {
                    }
                }
                return null;
            }
            return targetUri;
        } else {
            File downloadsDir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            File dir = new File(downloadsDir, SAVE_DIR_NAME);
            if (!dir.exists() && !dir.mkdirs()) return null;
            File destFile = new File(dir, displayName);
            try {
                copyFile(srcFile, destFile);
                return Uri.fromFile(destFile);
            } catch (Exception e) {
                Log.e(TAG, "File API 写入失败: " + e.getMessage());
                return null;
            }
        }
    }

    /** 是否已保存过（按「歌名 - 歌手.扩展名」判定，白名单三种一起查） */
    public static boolean isSaved(Context context, Song song) {
        String base = Song.toFileName(song.title, song.artist);
        String[] names = {base + ".m4a", base + ".mp3", base + ".flac"};

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            Uri downloadsUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String[] projection = {MediaStore.Downloads._ID};
            String selection = MediaStore.Downloads.DISPLAY_NAME + " IN (?,?,?) AND "
                    + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
            String[] args = {names[0], names[1], names[2], "%" + SAVE_DIR_NAME + "%"};
            try (Cursor cursor = resolver.query(downloadsUri, projection, selection, args, null)) {
                if (cursor != null && cursor.getCount() > 0) return true;
            } catch (Exception e) {
                Log.w(TAG, "查询已下载失败: " + e.getMessage());
            }
        }
        File dir = getLegacySaveDir();
        if (dir == null) return false;
        for (String name : names) {
            if (new File(dir, name).exists()) return true;
        }
        return false;
    }

    private static File getLegacySaveDir() {
        File downloadsDir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        File dir = new File(downloadsDir, SAVE_DIR_NAME);
        if (!dir.exists() && !dir.mkdirs()) return null;
        return dir;
    }

    /** 覆盖重下后清同基名其它扩展名文件（仅白名单三种，仅 Android 10- 走 File、10+ 走 MediaStore 行删） */
    private static void deleteSiblings(Context context, String baseName, String keepExt) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            Uri downloadsUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            for (String ext : new String[]{"m4a", "mp3", "flac"}) {
                if (ext.equals(keepExt)) continue;
                String name = baseName + "." + ext;
                String selection = MediaStore.Downloads.DISPLAY_NAME + " = ? AND "
                        + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
                String[] args = {name, "%" + SAVE_DIR_NAME + "%"};
                try (Cursor cursor = resolver.query(downloadsUri,
                        new String[]{MediaStore.Downloads._ID}, selection, args, null)) {
                    if (cursor != null) {
                        while (cursor.moveToNext()) {
                            try {
                                resolver.delete(android.content.ContentUris.withAppendedId(
                                        downloadsUri, cursor.getLong(0)), null, null);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } else {
            File dir = getLegacySaveDir();
            if (dir == null) return;
            for (String ext : new String[]{"m4a", "mp3", "flac"}) {
                if (ext.equals(keepExt)) continue;
                File f = new File(dir, baseName + "." + ext);
                if (f.exists()) f.delete();
            }
        }
    }

    // ==================== 工具 ====================

    private static void progress(SaveCallback cb, int percent) {
        if (cb != null) cb.onProgress(Math.min(100, Math.max(0, percent)));
    }

    private static void fail(SaveCallback cb, String msg) {
        if (cb != null) cb.onFailed(msg);
    }

    private static byte[] readAll(File f) throws Exception {
        try (InputStream is = new FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int read = 0;
            while (read < data.length) {
                int n = is.read(data, read, data.length - read);
                if (n <= 0) break;
                read += n;
            }
            return data;
        }
    }

    private static void copyFile(File src, File dest) throws Exception {
        try (InputStream is = new FileInputStream(src);
             OutputStream os = new FileOutputStream(dest)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int len;
            while ((len = is.read(buffer)) > 0) os.write(buffer, 0, len);
        }
    }

    private static void triggerMediaScan(Context context, Uri uri) {
        try {
            android.media.MediaScannerConnection.scanFile(context,
                    new String[]{uri.toString()}, null, null);
        } catch (Exception e) {
            Log.w(TAG, "媒体扫描失败: " + e.getMessage());
        }
    }

    private OfflineSaver() {
    }
}
