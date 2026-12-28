package com.jingxin.jingxinmusic.util;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import com.jingxin.jingxinmusic.model.Song;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 播放历史管理器
 * 记录播放过的歌曲，自动去重，按时间倒序
 * 存储在 getExternalFilesDir("history")/history.json
 */
public class HistoryManager {

    private static final String TAG = "HistoryManager";
    private static final int MAX_HISTORY = 200; // 最多保存200条

    // ===== 合并写 =====
    // 旧实现每切一首歌 new 一个线程做 读全量→去重→写全量（快速连切10首=10线程10次全量IO）。
    // 现：单线程写入 + 500ms 合并窗口，连续记录合并成一次 读-插-写 落盘
    private static final java.util.concurrent.ExecutorService WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "HistoryWriter");
                t.setDaemon(true);
                return t;
            });
    private static final java.util.ArrayDeque<Object[]> PENDING = new java.util.ArrayDeque<>();
    private static final Object WRITE_LOCK = new Object();
    private static boolean flushScheduled = false;

    /**
     * 异步记录播放历史（合并写，调用线程零阻塞）
     */
    public static void addHistoryAsync(final File historyDir, final Song song) {
        if (song == null || song.title == null) return;
        synchronized (WRITE_LOCK) {
            // 同一首歌重复触发（单曲循环）只保留一条
            java.util.Iterator<Object[]> it = PENDING.iterator();
            while (it.hasNext()) {
                Song s = (Song) it.next()[1];
                if (song.title.equals(s.title)
                        && (song.artist == null ? s.artist == null : song.artist.equals(s.artist))) {
                    it.remove();
                }
            }
            PENDING.addLast(new Object[]{historyDir, song});
            if (flushScheduled) return;
            flushScheduled = true;
        }
        WRITER.execute(() -> {
            // 合并窗口：500ms 内的连续切歌一起落盘
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            java.util.List<Object[]> batch;
            synchronized (WRITE_LOCK) {
                batch = new java.util.ArrayList<>(PENDING);
                PENDING.clear();
                flushScheduled = false;
            }
            if (batch.isEmpty()) return;
            try {
                File dir = (File) batch.get(0)[0];
                List<HistoryItem> list = loadHistory(dir);
                for (Object[] entry : batch) {
                    insertHistoryFront(list, (Song) entry[1]);
                }
                saveHistory(dir, list);
            } catch (Exception e) {
                Log.e(TAG, "合并写历史失败: " + e.getMessage());
            }
        });
    }

    /** 去重插入到表头（与原 addHistory 的去重口径一致） */
    private static void insertHistoryFront(List<HistoryItem> list, Song song) {
        for (int i = list.size() - 1; i >= 0; i--) {
            HistoryItem item = list.get(i);
            if (item.song.title != null && item.song.title.equals(song.title) &&
                (item.song.artist == null || item.song.artist.equals(song.artist))) {
                list.remove(i);
            }
        }
        list.add(0, new HistoryItem(song));
        while (list.size() > MAX_HISTORY) {
            list.remove(list.size() - 1);
        }
    }

    /**
     * 历史记录项
     */
    public static class HistoryItem {
        public final Song song;
        public long playedAt;

        public HistoryItem(Song song) {
            this.song = song;
            this.playedAt = System.currentTimeMillis();
        }

        public HistoryItem(Song song, long playedAt) {
            this.song = song;
            this.playedAt = playedAt;
        }

        public String getDisplayName() {
            if (song.artist != null && !song.artist.isEmpty() && !"<unknown>".equals(song.artist)) {
                return song.artist + " - " + song.title;
            }
            return song.title;
        }
    }

    /**
     * 添加播放记录（去重：相同歌名+歌手则更新时间）
     */
    public static void addHistory(File historyDir, Song song) {
        if (song == null || song.title == null) return;

        List<HistoryItem> list = loadHistory(historyDir);

        // 去重：找到相同歌名+歌手的记录，移除旧的
        for (int i = list.size() - 1; i >= 0; i--) {
            HistoryItem item = list.get(i);
            if (item.song.title != null && item.song.title.equals(song.title) &&
                (item.song.artist == null || item.song.artist.equals(song.artist))) {
                list.remove(i);
            }
        }

        // 添加新记录到开头
        HistoryItem item = new HistoryItem(song);
        list.add(0, item);

        // 限制数量
        while (list.size() > MAX_HISTORY) {
            list.remove(list.size() - 1);
        }

        saveHistory(historyDir, list);
    }

    /**
     * 加载历史记录（按时间倒序）
     */
    public static List<HistoryItem> loadHistory(File historyDir) {
        File file = new File(historyDir, "history.json");
        if (!file.exists()) return new ArrayList<>();

        try {
            String content = FileUtil.readFile(file);
            if (content == null || content.isEmpty()) return new ArrayList<>();

            JSONArray array = new JSONArray(content);
            List<HistoryItem> list = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.getJSONObject(i);
                Song song = Song.fromJson(obj);
                if (song != null && song.title != null && !song.title.isEmpty()) {
                    long playedAt = obj.optLong("playedAt", 0);
                    list.add(new HistoryItem(song, playedAt));
                }
            }

            // 按时间倒序
            Collections.sort(list, (a, b) -> Long.compare(b.playedAt, a.playedAt));
            return list;
        } catch (Exception e) {
            Log.e(TAG, "加载历史失败: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 清空历史
     */
    public static void clearHistory(File historyDir) {
        File file = new File(historyDir, "history.json");
        if (file.exists()) {
            file.delete();
        }
    }

    /**
     * 保存到 JSON 文件
     */
    private static void saveHistory(File historyDir, List<HistoryItem> list) {
        try {
            historyDir.mkdirs();
            JSONArray array = new JSONArray();
            for (HistoryItem item : list) {
                JSONObject obj = item.song.toJson();
                obj.put("playedAt", item.playedAt);
                array.put(obj);
            }
            FileUtil.writeFile(new File(historyDir, "history.json"), array.toString());
        } catch (Exception e) {
            Log.e(TAG, "保存历史失败: " + e.getMessage());
        }
    }

}
