package com.jingxin.jingxinmusic.util;

import java.io.File;
import java.io.FileInputStream;

/**
 * 离线保存的统一内嵌入口：容器判定 + 分派。
 * 判定以文件头魔数为准（插件直链常无后缀或带鉴权参数，扩展名不可信）。
 * 白名单外容器返回 UNKNOWN —— 上层直接拒绝下载，不产出旁挂图片/歌词文件。
 */
public final class MetadataWriter {

    public static final int UNKNOWN = 0;
    public static final int M4A = 1;    // ISOBMFF（B站 DASH，部分网易云/QQ 直链）
    public static final int MP3 = 2;    // ID3v2 或裸帧同步
    public static final int FLAC = 3;   // fLaC

    /** 容器 → 落盘扩展名；UNKNOWN 返回 null */
    public static String extOf(int container) {
        switch (container) {
            case M4A: return "m4a";
            case MP3: return "mp3";
            case FLAC: return "flac";
            default: return null;
        }
    }

    public static String mimeOf(int container) {
        switch (container) {
            case M4A: return "audio/mp4";
            case MP3: return "audio/mpeg";
            case FLAC: return "audio/flac";
            default: return "application/octet-stream";
        }
    }

    /** 容器 → 用户可读音质描述（Toast 用）：flac=无损 */
    public static String qualityLabelOf(int container) {
        switch (container) {
            case M4A: return "AAC (m4a)";
            case MP3: return "MP3";
            case FLAC: return "无损 FLAC";
            default: return "";
        }
    }

    /** 读文件头魔数判容器（不依赖扩展名） */
    public static int detect(File f) {
        byte[] h = new byte[12];
        int n;
        try (FileInputStream in = new FileInputStream(f)) {
            n = in.read(h);
        } catch (Exception e) {
            return UNKNOWN;
        }
        if (n < 4) return UNKNOWN;
        if (h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C') return FLAC;
        if (h[0] == 'I' && h[1] == 'D' && h[2] == '3') return MP3;
        if ((h[0] & 0xFF) == 0xFF && n >= 2 && (h[1] & 0xE0) == 0xE0) return MP3; // 无 ID3 头的裸帧
        if (n >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') return M4A;
        return UNKNOWN;
    }

    /**
     * 统一内嵌：把封面、歌词、标题、歌手一次写进音频文件。
     * @return true=已内嵌；false=该容器写入失败（调用方按保存失败处理，不落裸文件）
     */
    public static boolean embed(File f, int container, byte[] cover, String lyrics,
                                String title, String artist) {
        switch (container) {
            case M4A: return M4aMetadataWriter.embed(f, cover, lyrics, title, artist);
            case MP3: return Mp3MetadataWriter.embed(f, cover, lyrics, title, artist);
            case FLAC: return FlacMetadataWriter.embed(f, cover, lyrics, title, artist);
            default: return false;
        }
    }

    private MetadataWriter() {
    }
}
