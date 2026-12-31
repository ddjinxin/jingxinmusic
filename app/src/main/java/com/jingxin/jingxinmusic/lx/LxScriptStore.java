package com.jingxin.jingxinmusic.lx;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * 洛雪脚本库：文件存 files/lx_scripts/*.js（保持洛雪 gz_+Base64 原格式，可双向复用），
 * 「当前启用脚本 + 默认音质」走独立 prefs，不侵入 NetSource 模型与备份 v2 结构。
 */
public final class LxScriptStore {

    private static final String PREFS = "lx_source";
    private static final String KEY_ACTIVE = "active_script";
    private static final String KEY_QUALITY = "quality_pref"; // "lossless" / "320k"（默认）/ "128k"
    public static final String PREF_LOSSLESS = "lossless";
    private static final String KEY_MIGRATED = "migrated_builtin";
    private static final String KEY_SOURCES = "script_sources"; // "脚本文件|kw,wy" 握手能力快照
    private static final String KEY_DEAD = "script_dead_sources"; // "脚本文件|kw,tx|ts" 脚本后端域名失效快照（含写入时间戳）
    private static final long MAX_SCRIPT_BYTES = 5 * 1024 * 1024;
    /**
     * 脚本协议特征（原来只查含 "lx"，任意 JS 都能入库）。
     * 三种等价出现方式之一即认：显式 lx.on(/lx.send(；解构导入 globalThis.lx
     * （杰翔 2.4.x，无 lx.on 字样）；混淆脚本方括号取值 globalThis['lx']（长青 SVIP 实测）。
     */
    private static final java.util.regex.Pattern LOOKS_LX =
            java.util.regex.Pattern.compile(
                    "lx\\s*\\.\\s*(on|send)\\s*\\("                       // 显式调用
                            + "|globalThis\\s*\\.\\s*lx"                 // 解构导入：const {...} = globalThis.lx
                            + "|globalThis\\s*\\[\\s*['\"]lx['\"]\\s*\\]" // 混淆脚本方括号取值：globalThis['lx']
            );

    /** 列表元信息缓存：key=文件名；脚本大库时避免每次刷新都整份解压（mtime+size 变了才重读） */
    private static final java.util.Map<String, Meta> META = new java.util.HashMap<>();

    private static final class Meta {
        long mtime;
        long size;
        ScriptInfo info;
    }

    /** 脚本元信息（解析头部注释声明，不执行脚本） */
    public static final class ScriptInfo {
        public File file;
        public String fileName;
        public String name = "未命名脚本";
        public String version = "";
        public String author = "";
        public String description = "";
    }

    private final Context ctx;

    public LxScriptStore(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public static LxScriptStore get(Context context) {
        return new LxScriptStore(context);
    }

    public File dir() {
        File d = new File(ctx.getFilesDir(), "lx_scripts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 脚本列表（按文件名排序） */
    public List<ScriptInfo> list() {
        List<ScriptInfo> out = new ArrayList<>();
        File[] files = dir().listFiles((d, n) -> n.endsWith(".js"));
        if (files == null) return out;
        java.util.Arrays.sort(files, java.util.Comparator.comparing(f -> f.getName()));
        for (File f : files) {
            ScriptInfo info = parseInfo(f);
            if (info != null) out.add(info);
        }
        return out;
    }

    /** 读文件内容（自动解 gz_+Base64） */
    public String readContent(File f) {
        try {
            // Files.readAllBytes 需 API26，用传统流读取兼容 minSdk21
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            }
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            String decoded = decodeScript(text);
            if (decoded == null) return null;
            // 排除系统导入的六音/社区脚本可能带 BOM
            return decoded.startsWith("\uFEFF") ? decoded.substring(1) : decoded;
        } catch (Exception e) {
            return null;
        }
    }

    /** 校验并保存脚本；返回错误信息，null=成功 */
    public String save(String fileName, String content) {
        if (content == null || content.trim().isEmpty()) return "脚本内容为空";
        // 按字节算（原用字符数，中文/Base64 会低估，跟 saveFromStream 口径不一致）
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_SCRIPT_BYTES) return "脚本过大（上限 5MB）";
        String decoded = decodeScript(content);
        if (decoded == null) return "脚本格式无法识别（需为明文 JS 或 gz_+Base64）";
        // 基本协议特征校验（不能执行的留给握手超时去拦）
        if (!LOOKS_LX.matcher(decoded).find()) return "不是洛雪音源脚本（缺少 lx.on/lx.send 协议调用）";
        String safe = fileName == null || fileName.trim().isEmpty()
                ? "script_" + System.currentTimeMillis() + ".js" : sanitize(fileName);
        if (!safe.endsWith(".js")) safe += ".js";
        try (FileOutputStream fos = new FileOutputStream(new File(dir(), safe))) {
            // 存原始内容（含 gz_ 前缀原样），解压在读取时做
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return "保存失败: " + e.getMessage();
        }
        // 新导入脚本直接接管启用（导入即想用；旧脚本留库可随时切回）
        setActive(safe);
        return null;
    }

    public void delete(String fileName) {
        File f = new File(dir(), fileName);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        synchronized (META) {
            META.remove(fileName);
        }
        if (fileName.equals(getActive())) prefs().edit().remove(KEY_ACTIVE).apply();
    }

    public String getActive() {
        String name = prefs().getString(KEY_ACTIVE, null);
        if (name == null) return null;
        return new File(dir(), name).exists() ? name : null;
    }

    public void setActive(String fileName) {
        // 切脚本：旧脚本的失效快照与失败计数一并清空（新脚本后端不同，旧判定无意义）
        SharedPreferences.Editor ed = prefs().edit()
                .putString(KEY_ACTIVE, fileName)
                .remove(KEY_DEAD)
                .remove(KEY_DEAD + "_ts");
        for (String k : prefs().getAll().keySet()) {
            if (k.startsWith(KEY_DEAD + "_cnt_")) ed.remove(k);
        }
        ed.apply();
    }

    public ScriptInfo activeInfo() {
        String name = getActive();
        if (name == null) return null;
        File f = new File(dir(), name);
        return f.exists() ? parseInfo(f) : null;
    }

    /**
     * 默认音质偏好。默认 lossless（无损优先逐档降：flac→flac24bit→320k→128k）。
     * 注意：老用户已存过偏好（320k/128k）的保持原值，升级不改变其选择；
     * 未存过偏好的新用户/新装机才是无损优先。
     */
    public String getQualityPref() {
        return prefs().getString(KEY_QUALITY, PREF_LOSSLESS);
    }

    public void setQualityPref(String quality) {
        prefs().edit().putString(KEY_QUALITY,
                PREF_LOSSLESS.equals(quality) || "320k".equals(quality) || "128k".equals(quality)
                        ? quality : PREF_LOSSLESS).apply();
    }

    /**
     * 按偏好展开音质尝试序列（与脚本声明能力取交集由调用方负责）。
     * lossless：flac24bit → flac → 320k → 128k（从协议最高档逐级降，Hi-Res 也拿得到）；
     * 320k：最高有损优先；128k：省流优先（失败仍上探高档兑底）。
     */
    public List<String> qualityOrder() {
        List<String> order = new ArrayList<>();
        if (PREF_LOSSLESS.equals(getQualityPref())) {
            order.add("flac24bit");
            order.add("flac");
            order.add("320k");
            order.add("128k");
        } else if ("128k".equals(getQualityPref())) {
            order.add("128k");
            order.add("320k");
        } else {
            order.add("320k");
            order.add("128k");
        }
        return order;
    }

    // ===== 内部 =====

    /**
     * 保存当前脚本握手声明的可播平台（目录层据此过滤平台卡）。
     * 以脚本文件名为键：切脚本后旧快照自动失效，回到“未知则全露”
     */
    public void setSupportedSources(String scriptFile, List<String> sources) {
        StringBuilder sb = new StringBuilder();
        for (String s : sources) {
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        if (scriptFile == null || sb.length() == 0) {
            prefs().edit().remove(KEY_SOURCES).apply();
            return;
        }
        prefs().edit().putString(KEY_SOURCES, scriptFile + "|" + sb).apply();
    }

    /** 当前启用脚本声明支持的平台；无快照或快照不属于当前脚本时返回空集（调用方按“未知”处理） */
    public java.util.Set<String> supportedSources() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        String active = getActive();
        String v = prefs().getString(KEY_SOURCES, null);
        if (active == null || v == null) return out;
        int bar = v.indexOf('|');
        if (bar < 0 || !v.substring(0, bar).equals(active)) return out;
        for (String s : v.substring(bar + 1).split(",")) {
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    // ===== 平台健康度（后端域名是否还活着）=====

    /** 连续整曲失败达到该值才撤卡：一窗多档音质算一次，兼顾不误杀偶发抖动 */
    public static final int DEAD_THRESHOLD = 3;

    /**
     * 记一次某平台“整曲解析失败”（任意原因：域名死/接口下线/上游 5xx/超时/无直链）。
     * 达阈值后写入失效快照（24h 有效），目录层据此撤卡。
     */
    public void noteResolveFailure(String source) {
        String active = getActive();
        if (active == null || source == null || source.isEmpty()) return;
        int n = prefs().getInt(KEY_DEAD + "_cnt_" + source, 0) + 1;
        if (n >= DEAD_THRESHOLD) {
            Set<String> dead = getDeadSourcesRaw();
            dead.add(source); // Set 自动去重
            prefs().edit()
                    .putString(KEY_DEAD, active + "|" + joinDead(dead))
                    .putInt(KEY_DEAD + "_ts", (int) (System.currentTimeMillis() / 1000))
                    .remove(KEY_DEAD + "_cnt_" + source)
                    .apply();
        } else {
            prefs().edit().putInt(KEY_DEAD + "_cnt_" + source, n).apply();
        }
    }

    /**
     * 某平台取得“播放级成功”（直链真正能放，由播放器起播确认）：
     * 清零失败计数并从失效快照移除（后端可能恢复）。
     * 注意普通的解析成功不算——脚本可能秒回死链（幻音实锤），只有出声才作数，
     * 否则补记的失败会被下一首的假成功清零，计数永远到不了阈值。
     */
    /** 播放级成功：真正出了声，清零并复活该平台（由播放器起播确认调用） */
    public void notePlaybackSuccess(String source) {
        noteSuccess(source);
    }

    public void noteSuccess(String source) {
        prefs().edit().remove(KEY_DEAD + "_cnt_" + source).apply();
        Set<String> dead = getDeadSourcesRaw();
        if (dead.remove(source)) {
            String active = getActive();
            if (active != null && !dead.isEmpty()) {
                prefs().edit().putString(KEY_DEAD, active + "|" + joinDead(dead)).apply();
            } else {
                prefs().edit().remove(KEY_DEAD).apply();
            }
        }
    }

    /** 失效域名快照原始读取（未校验归属与时效） */
    private Set<String> getDeadSourcesRaw() {
        Set<String> out = new java.util.LinkedHashSet<>();
        String v = prefs().getString(KEY_DEAD, null);
        if (v == null) return out;
        int bar = v.indexOf('|');
        if (bar < 0) return out;
        for (String s : v.substring(bar + 1).split(",")) {
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static String joinDead(Set<String> set) {
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }

    /**
     * 已判定“脚本后端域名失效”的平台（当前脚本 + 快照 24h 内有效）。
     * 目录层将不显示这些平台的卡。
     */
    public java.util.Set<String> deadSources() {
        Set<String> out = new java.util.LinkedHashSet<>();
        String active = getActive();
        if (active == null) return out;
        String v = prefs().getString(KEY_DEAD, null);
        if (v == null) return out;
        int bar = v.indexOf('|');
        if (bar < 0 || !v.substring(0, bar).equals(active)) return out;
        int ts = prefs().getInt(KEY_DEAD + "_ts", 0);
        if (ts > 0 && System.currentTimeMillis() / 1000 - ts > 24 * 3600) {
            return out; // 快照过期：域名可能复活，重新探测
        }
        for (String s : v.substring(bar + 1).split(",")) {
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private ScriptInfo parseInfo(File f) {
        String name = f.getName();
        long mtime = f.lastModified();
        long size = f.length();
        synchronized (META) {
            Meta m = META.get(name);
            if (m != null && m.mtime == mtime && m.size == size && m.info != null) return m.info;
        }
        String content = readContent(f);
        if (content == null) return null;
        ScriptInfo info = new ScriptInfo();
        info.file = f;
        info.fileName = name;
        // 头部注释声明（对齐洛雪协议：@name/@version/@author/@description）
        int headEnd = content.indexOf("*/");
        String head = headEnd > 0 ? content.substring(0, headEnd) : content.substring(0, Math.min(content.length(), 2000));
        info.name = tag(head, "name", "未命名脚本");
        info.version = tag(head, "version", "");
        info.author = tag(head, "author", "");
        info.description = tag(head, "description", "");
        synchronized (META) {
            Meta m = new Meta();
            m.mtime = mtime;
            m.size = size;
            m.info = info;
            META.put(name, m);
        }
        return info;
    }

    private static String tag(String head, String key, String def) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("@\\s*" + key + "\\s+([^\\r\\n@*/]+)")
                .matcher(head);
        String out = m.find() ? m.group(1).trim() : "";
        return out.isEmpty() ? def : out;
    }

    /** gz_+Base64（洛雪导出格式）或明文 JS；非法返回 null */
    private static String decodeScript(String text) {
        String t = text == null ? "" : text.trim();
        if (t.startsWith("gz_")) {
            try {
                byte[] compressed = Base64.decode(t.substring(3), Base64.DEFAULT);
                try (GZIPInputStream gz = new GZIPInputStream(new java.io.ByteArrayInputStream(compressed))) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = gz.read(buf)) > 0) bos.write(buf, 0, n);
                    return new String(bos.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                return null;
            }
        }
        // 明文 JS：至少看着是脚本
        return t.contains("lx") && t.length() > 50 ? t : null;
    }

    static String sanitize(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
    }

    /** 从 ContentResolver 流读脚本（文件选择器导入路径） */
    public String saveFromStream(Context context, android.net.Uri uri, String hintName) {
        try (InputStream is = context.getContentResolver().openInputStream(uri)) {
            if (is == null) return "无法读取所选文件";
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            if (bos.size() > MAX_SCRIPT_BYTES) return "脚本过大（上限 5MB）";
            if (looksGzip(bos.toByteArray())) {
                // 直接的 gzip 二进制（无 gz_ 前缀）：包成 gz_+Base64 存储
                String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                return save(hintName, "gz_" + b64);
            }
            return save(hintName, new String(bos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return "导入失败: " + e.getMessage();
        }
    }

    private static boolean looksGzip(byte[] head) {
        return head.length > 2 && (head[0] & 0xFF) == 0x1f && (head[1] & 0xFF) == 0x8b;
    }
}
