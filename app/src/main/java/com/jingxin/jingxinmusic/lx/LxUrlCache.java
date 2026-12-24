package com.jingxin.jingxinmusic.lx;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 洛雪直链内存缓存：脚本解析一次的直接复用（音源服务器的直链普遍短时效）。
 * key = 脚本名|平台|songmid|音质，TTL 30 分钟；进程内有效，重启即清（无落盘必要）。
 */
public final class LxUrlCache {

    private static final long TTL_MS = 30 * 60 * 1000L;
    private static final int MAX_ENTRIES = 200;

    private static final Map<String, Entry> cache = new HashMap<>();

    private static final class Entry {
        final String url;
        final long at;

        Entry(String url) {
            this.url = url;
            this.at = System.currentTimeMillis();
        }
    }

    public static String get(String key) {
        synchronized (cache) {
            Entry e = cache.get(key);
            if (e == null) return null;
            if (System.currentTimeMillis() - e.at > TTL_MS) {
                cache.remove(key);
                return null;
            }
            return e.url;
        }
    }

    public static void put(String key, String url) {
        if (key == null || url == null || url.isEmpty()) return;
        synchronized (cache) {
            if (cache.size() >= MAX_ENTRIES) {
                // 过期项优先清；仍超限则按插入序淘汰最旧
                long now = System.currentTimeMillis();
                Iterator<Map.Entry<String, Entry>> it = cache.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().at > TTL_MS) it.remove();
                }
                if (cache.size() >= MAX_ENTRIES) {
                    Iterator<Map.Entry<String, Entry>> it2 = cache.entrySet().iterator();
                    if (it2.hasNext()) it2.remove();
                }
            }
            cache.put(key, new Entry(url));
        }
    }

    /** 脚本切换/删除时清空（不同脚本直链口径可能不同） */
    public static void clear() {
        synchronized (cache) {
            cache.clear();
        }
    }

    /** 按平台+songmid 删缓存键（直链被服务器拒绝/瞬死时重解析前调用，清全部音质档） */
    public static void removeFor(String source, String songmid) {
        if (source == null || songmid == null) return;
        String tail = "|" + source + "|" + songmid + "|";
        synchronized (cache) {
            Iterator<Map.Entry<String, Entry>> it = cache.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getKey().contains(tail)) it.remove();
            }
        }
    }

    private LxUrlCache() {
    }
}
