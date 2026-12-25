package com.jingxin.jingxinmusic.cloud;

/**
 * 云盘目录项：多源统一结构。
 * 与 WebDavScanner.DavItem / Cloud189Api.DavItem 字段一一对应，
 * 由各 Provider 在 listDir 时转换，上层浏览/播放只认这一种。
 */
public class CloudItem {
    public String name;          // 显示名
    public String path;          // webdav: 路径；云盘: 目录/文件 id
    public String url;           // 浏览/播放引用（webdav: http URL；云盘: scheme://id）
    public boolean isDirectory;
    public long size;
    public long modified;
    public String contentType;

    public CloudItem(String name, String path, String url, boolean isDirectory,
                     long size, long modified, String contentType) {
        this.name = name;
        this.path = path;
        this.url = url;
        this.isDirectory = isDirectory;
        this.size = size;
        this.modified = modified;
        this.contentType = contentType;
    }

    // ===== 富信息扩展（洛雪榜单等源用，普通云盘源为 null/0）=====
    public String artist;        // 歌手
    public String album;         // 专辑
    public String coverUrl;      // 网络封面直链（http）
    public long duration;        // 时长毫秒
    public String lxHash;        // 洛雪酷狗源专用：kg hash（脚本后端取链优先用）
}
