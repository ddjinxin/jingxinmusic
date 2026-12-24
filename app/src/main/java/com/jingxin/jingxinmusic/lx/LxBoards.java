package com.jingxin.jingxinmusic.lx;

/**
 * 酷我官方榜单静态清单（对齐洛雪 desktop musicSdk/kw/leaderboard.js 的 boardList）。
 * 洛雪默认只露出前 9 个，其余在 boardList 备用；车机榜单页全部展示。
 */
public final class LxBoards {

    /** 榜单条目：bangid 为酷我 wbd 接口的榜单 id */
    public static final class Board {
        public final String id;     // "kw__93"
        public final String name;   // "飙升榜"
        public final String bangid; // "93"

        Board(String bangid, String name) {
            this.id = "kw__" + bangid;
            this.name = name;
            this.bangid = bangid;
        }
    }

    public static final Board[] BOARDS = {
        // 顶部主打
        new Board("93", "飙升榜"), new Board("17", "新歌榜"), new Board("16", "热歌榜"),
        new Board("158", "抖音热歌榜"), new Board("292", "铃声榜"), new Board("284", "热评榜"),
        new Board("290", "ACG新歌榜"), new Board("286", "台湾KKBOX榜"),
        // 场景情绪
        new Board("279", "冬日暖心榜"), new Board("281", "巴士随身听榜"), new Board("255", "KTV点唱榜"),
        new Board("280", "家务进行曲榜"), new Board("282", "熬夜修仙榜"), new Board("283", "枕边轻音乐榜"),
        new Board("278", "古风音乐榜"), new Board("264", "Vlog音乐榜"), new Board("242", "电音榜"),
        new Board("187", "流行趋势榜"), new Board("204", "现场音乐榜"), new Board("186", "ACG神曲榜"),
        new Board("185", "最强翻唱榜"),
        // 怀旧 / 语种
        new Board("26", "经典怀旧榜"), new Board("104", "华语榜"), new Board("182", "粤语榜"),
        new Board("22", "欧美榜"), new Board("184", "韩语榜"), new Board("183", "日语榜"),
        // 网络 / 垂类
        new Board("145", "会员畅听榜"), new Board("153", "网红新歌榜"), new Board("64", "影视金曲榜"),
        new Board("176", "DJ嗨歌榜"), new Board("106", "真声音"),
        // 国际权威
        new Board("12", "Billboard榜"), new Board("49", "iTunes音乐榜"), new Board("180", "beatport电音榜"),
        new Board("13", "英国UK榜"), new Board("164", "百大DJ榜"), new Board("246", "YouTube音乐排行榜"),
        new Board("265", "韩国Genie榜"), new Board("14", "韩国M-net榜"), new Board("8", "香港电台中文金曲榜"),
        new Board("277", "日本公信榜"), new Board("258", "Melon音乐榜"),
        // 兜底分组（权威榜之外的官方补充）
        new Board("287", "经典粤语榜"), new Board("273", "经典华语榜"), new Board("274", "经典欧美榜"),
    };

    private LxBoards() {
    }

    /** 按 bangid 取榜单名（LxProvider 路径栏用）；未知返回 null */
    public static String nameOf(String bangid) {
        if (bangid == null) return null;
        for (Board b : BOARDS) {
            if (b.bangid.equals(bangid)) return b.name;
        }
        return null;
    }

    /** 默认选中：热歌榜（车机进榜单页光标停热歌榜首曲） */
    public static int defaultIndex() {
        for (int i = 0; i < BOARDS.length; i++) {
            if ("16".equals(BOARDS[i].bangid)) return i;
        }
        return 0;
    }
}
