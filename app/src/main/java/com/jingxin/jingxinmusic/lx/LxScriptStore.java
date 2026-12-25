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
import java.util.zip.GZIPInputStream;

/**
 * 洛雪脚本库：文件存 files/lx_scripts/*.js（保持洛雪 gz_+Base64 原格式，可双向复用），
 * 「当前启用脚本 + 默认音质」走独立 prefs，不侵入 NetSource 模型与备份 v2 结构。
 */
public final class LxScriptStore {

    private static final String PREFS = "lx_source";
    private static final String KEY_ACTIVE = "active_script";
    private static final String KEY_QUALITY = "quality_pref"; // "320k"（默认，失败降128k）/ "128k"
    private static final String KEY_MIGRATED = "migrated_builtin";
    private static final String KEY_SOURCES = "script_sources"; // "脚本文件|kw,wy" 握手能力快照
    private static final long MAX_SCRIPT_BYTES = 5 * 1024 * 1024;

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
        if (content.length() > MAX_SCRIPT_BYTES) return "脚本过大（上限 5MB）";
        String decoded = decodeScript(content);
        if (decoded == null) return "脚本格式无法识别（需为明文 JS 或 gz_+Base64）";
        // 基本协议特征校验（不能执行的留给握手超时去拦）
        if (!decoded.contains("lx")) return "不是洛雪音源脚本（缺少 lx 协议调用）";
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
        if (fileName.equals(getActive())) prefs().edit().remove(KEY_ACTIVE).apply();
    }

    public String getActive() {
        String name = prefs().getString(KEY_ACTIVE, null);
        if (name == null) return null;
        return new File(dir(), name).exists() ? name : null;
    }

    public void setActive(String fileName) {
        prefs().edit().putString(KEY_ACTIVE, fileName).apply();
    }

    public ScriptInfo activeInfo() {
        String name = getActive();
        if (name == null) return null;
        File f = new File(dir(), name);
        return f.exists() ? parseInfo(f) : null;
    }

    /** 默认音质偏好："320k"（优先320k，失败自动降128k）或 "128k"（优先128k） */
    public String getQualityPref() {
        return prefs().getString(KEY_QUALITY, "320k");
    }

    public void setQualityPref(String quality) {
        prefs().edit().putString(KEY_QUALITY, "320k".equals(quality) ? "320k" : "128k").apply();
    }

    /** 按偏好展开音质尝试序列（与脚本声明能力取交集由运行时负责） */
    public List<String> qualityOrder() {
        List<String> order = new ArrayList<>();
        if ("128k".equals(getQualityPref())) {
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

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private ScriptInfo parseInfo(File f) {
        String content = readContent(f);
        if (content == null) return null;
        ScriptInfo info = new ScriptInfo();
        info.file = f;
        info.fileName = f.getName();
        // 头部注释声明（对齐洛雪协议：@name/@version/@author/@description）
        int headEnd = content.indexOf("*/");
        String head = headEnd > 0 ? content.substring(0, headEnd) : content.substring(0, Math.min(content.length(), 2000));
        info.name = tag(head, "name", "未命名脚本");
        info.version = tag(head, "version", "");
        info.author = tag(head, "author", "");
        info.description = tag(head, "description", "");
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
