package com.jingxin.jingxinmusic.lx;

/**
 * 洛雪目录的静态清单：平台 → 榜单。
 * 榜单 id 对齐洛雪 desktop musicSdk/{source}/leaderboard.js 的 boardList（只取主榜，不全搬）。
 * 平台是否需要展示由当前脚本握手能力决定（LxScriptStore.supportedSources），本类只管数据。
 */
public final class LxBoards {

    /** 榜单条目：bangid 为各平台榜单接口的 id（酷我 wbd 的 bangid / 网易云歌单 id） */
    public static final class Board {
        public final String source;
        public final String bangid;
        public final String name;

        Board(String source, String bangid, String name) {
            this.source = source;
            this.bangid = bangid;
            this.name = name;
        }
    }

    /** 平台：source 与洛雪 source 代号一致（kw/wy/kg/tx/mg） */
    public static final class Platform {
        public final String source;
        public final String name;
        public final Board[] boards;

        Platform(String source, String name, Board[] boards) {
            this.source = source;
            this.name = name;
            this.boards = boards;
        }
    }

    private static Board kw(String bangid, String name) {
        return new Board("kw", bangid, name);
    }

    private static Board wy(String bangid, String name) {
        return new Board("wy", bangid, name);
    }

    /** 酷我 44 榜（原样保留） */
    private static final Board[] KW_BOARDS = {
        // 顶部主打
        kw("93", "飙升榜"), kw("17", "新歌榜"), kw("16", "热歌榜"),
        kw("158", "抖音热歌榜"), kw("292", "铃声榜"), kw("284", "热评榜"),
        kw("290", "ACG新歌榜"), kw("286", "台湾KKBOX榜"),
        // 场景情绪
        kw("279", "冬日暖心榜"), kw("281", "巴士随身听榜"), kw("255", "KTV点唱榜"),
        kw("280", "家务进行曲榜"), kw("282", "熬夜修仙榜"), kw("283", "枕边轻音乐榜"),
        kw("278", "古风音乐榜"), kw("264", "Vlog音乐榜"), kw("242", "电音榜"),
        kw("187", "流行趋势榜"), kw("204", "现场音乐榜"), kw("186", "ACG神曲榜"),
        kw("185", "最强翻唱榜"),
        // 怀旧 / 语种
        kw("26", "经典怀旧榜"), kw("104", "华语榜"), kw("182", "粤语榜"),
        kw("22", "欧美榜"), kw("184", "韩语榜"), kw("183", "日语榜"),
        // 网络 / 垂类
        kw("145", "会员畅听榜"), kw("153", "网红新歌榜"), kw("64", "影视金曲榜"),
        kw("176", "DJ嗨歌榜"), kw("106", "真声音"),
        // 国际权威
        kw("12", "Billboard榜"), kw("49", "iTunes音乐榜"), kw("180", "beatport电音榜"),
        kw("13", "英国UK榜"), kw("164", "百大DJ榜"), kw("246", "YouTube音乐排行榜"),
        kw("265", "韩国Genie榜"), kw("14", "韩国M-net榜"), kw("8", "香港电台中文金曲榜"),
        kw("277", "日本公信榜"), kw("258", "Melon音乐榜"),
        // 兜底分组（权威榜之外的官方补充）
        kw("287", "经典粤语榜"), kw("273", "经典华语榜"), kw("274", "经典欧美榜"),
    };

    /** 网易云 12 主榜（洛雪 wy leaderboard 的 topList 取主打，全量 40+ 不搬） */
    private static final Board[] WY_BOARDS = {
        wy("3778678", "热歌榜"), wy("3779629", "新歌榜"), wy("19723756", "飙升榜"),
        wy("2884035", "原创榜"), wy("991319590", "说唱榜"), wy("1978921795", "电音榜"),
        wy("71384707", "古典榜"), wy("2809513713", "欧美热歌榜"), wy("745956260", "韩语榜"),
        wy("71385702", "ACG榜"), wy("5059633707", "摇滚榜"), wy("5059661515", "民谣榜"),
    };

    private static Board kg(String bangid, String name) {
        return new Board("kg", bangid, name);
    }

    private static Board tx(String bangid, String name) {
        return new Board("tx", bangid, name);
    }

    /** QQ 12 主榜（对齐洛雪 tx boardList 主打；前 5 个日榜，其余周榜） */
    private static final Board[] TX_BOARDS = {
        tx("26", "热歌榜"), tx("62", "飙升榜"), tx("27", "新歌榜"),
        tx("4", "流行指数榜"), tx("60", "抖音热歌榜"), tx("58", "说唱榜"),
        tx("28", "网络歌曲榜"), tx("3", "欧美榜"), tx("16", "韩国榜"),
        tx("17", "日本榜"), tx("65", "国风热歌榜"), tx("72", "动漫音乐榜"),
    };

    /** 酷狗 12 主榜（对齐洛雪 kg leaderboard list 的主打顺序） */
    private static final Board[] KG_BOARDS = {
        kg("8888", "TOP500"), kg("23784", "网络榜"), kg("6666", "飙升榜"),
        kg("21101", "分享榜"), kg("33164", "纯音乐榜"), kg("33161", "古风榜"),
        kg("33165", "粤语榜"), kg("33166", "欧美榜"), kg("33160", "电音榜"),
        kg("24971", "DJ热歌榜"), kg("44412", "说唱先锋榜"), kg("52144", "抖音热歌榜"),
    };

    public static final Platform[] PLATFORMS = {
        new Platform("kw", "酷我音乐", KW_BOARDS),
        new Platform("wy", "网易云音乐", WY_BOARDS),
        new Platform("kg", "酷狗音乐", KG_BOARDS),
        new Platform("tx", "QQ音乐", TX_BOARDS),
    };

    /** 默认平台（脚本能力缺失时的兜底） */
    public static final String DEFAULT_SOURCE = "kw";

    /** 平台下「推荐歌单」虚拟目录（不是榜单，走 personalized/playlist，匿名可用） */
    public static final String REC_NAME = "推荐歌单";

    /** 哪些平台支持推荐歌单：目前只有网易云有匿名可用的推荐歌单接口 */
    public static boolean hasRecommend(String source) {
        return "wy".equals(source);
    }

    private LxBoards() {
    }

    public static Platform platformOf(String source) {
        if (source == null) return null;
        for (Platform p : PLATFORMS) {
            if (p.source.equals(source)) return p;
        }
        return null;
    }

    public static String platformName(String source) {
        Platform p = platformOf(source);
        return p != null ? p.name : source;
    }

    /** 按 source+bangid 取榜单名（路径栏用）；未知返回 null */
    public static String boardName(String source, String bangid) {
        Platform p = platformOf(source == null ? DEFAULT_SOURCE : source);
        if (p == null || bangid == null) return null;
        for (Board b : p.boards) {
            if (b.bangid.equals(bangid)) return b.name;
        }
        return null;
    }

    /** 兼容老引用（lx://board/{bangid} 无平台段）：一律按酷我解析 */
    public static String boardNameLegacy(String bangid) {
        return boardName(DEFAULT_SOURCE, bangid);
    }
}
