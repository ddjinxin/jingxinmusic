package com.jingxin.jingxinmusic.lx;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 洛雪脚本沙箱引擎：内嵌 QuickJS 承载 v2.0.0 协议脚本。
 * 官方插件用现代 ES 语法/接口（?.、??、Promise.any、replaceAll 等），
 * QuickJS ES2023 原生支持——不再需要语法改写层与 API 垫片（旧 WebView/Chrome61 方案已废弃）。
 * JS 初始化/调用通过 LxQuickJs JNI 桥；HTTP 由 Java OkHttp 代理异步回投；
 * 加密原语同步在引擎线程执行（native 互斥锁内，短耗时可接受）。
 * 所有引擎操作固定跑在专用 HandlerThread（js），UI 不再承担 JS 执行；
 * 解析回调仍回投主线程。撤卡记账在 MusicPlayerService（整曲失败终点），本类只回结果。
 */
public final class LxScriptRuntime {

    private static final String TAG = "LxScriptRuntime";
    /** release 包关闭逐请求/逐回包日志（日志里带直链与签名 token） */
    private final boolean debug;
    private static final long HANDSHAKE_TIMEOUT = 15_000;
    private static final long REQUEST_TIMEOUT = 15_000;
    private static final long HTTP_TIMEOUT = 20_000;
    private static final long IDLE_DESTROY_MS = 10 * 60_000;

    public interface ResolveCallback {
        /** @param lyric 脚本随直链附带的歌词（LRC 文本），未附带为 null */
        void onResult(String url, String lyric, String error);
    }

    private static volatile LxScriptRuntime instance;

    public static LxScriptRuntime getInstance(Context context) {
        if (instance == null) {
            synchronized (LxScriptRuntime.class) {
                if (instance == null) instance = new LxScriptRuntime(context.getApplicationContext());
            }
        }
        return instance;
    }

    private final Context appCtx;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 引擎专用线程：QuickJS 非线程安全，全部 JS 调用收敛于此（重逻辑不再卡主线程） */
    private final android.os.HandlerThread jsThread;
    private final Handler js;

    private volatile LxQuickJs engine;    // QuickJS 引擎（替代 WebView）
    private volatile String loadedScriptFile; // 当前引擎内跑的脚本（主线程 isReady/supports 读）
    private volatile int state = STATE_NONE;  // NONE/LOADING/READY/FAILED
    private volatile String stateError;
    private volatile JSONObject capabilities; // inited 握手结果 { kw:{actions,qualitys}, ... }
    private final java.util.List<Runnable> pendingAfterLoad = new java.util.ArrayList<>();

    private static final int STATE_NONE = 0, STATE_LOADING = 1, STATE_READY = 2, STATE_FAILED = 3;

    private final Map<String, ResolveCallback> pendingRequests = new HashMap<>(); // requestKey -> cb
    // OkHttp dispatcher 线程会并发 remove，必须线程安全容器
    private final Map<String, Call> httpCalls = new java.util.concurrent.ConcurrentHashMap<>(); // httpKey -> call
    private int seq = 0;
    private int engineGen = 0;  // 引擎代次：握手超时定时器防串台
    private OkHttpClient http;

    private LxScriptRuntime(Context ctx) {
        this.appCtx = ctx;
        this.debug = (ctx.getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        jsThread = new android.os.HandlerThread("LxJSEngine");
        jsThread.start();
        js = new Handler(jsThread.getLooper());
    }

    // ===== 对外 API（均须主线程）=====

    /** 引擎是否就绪（脚本已握手成功） */
    public boolean isReady() {
        return state == STATE_READY && engine != null && engine.isAlive();
    }

    /** 当前脚本对某平台某音质的解析能力（未声明按不支持处理） */
    public boolean supports(String source, String quality) {
        if (capabilities == null) return false;
        JSONObject src = capabilities.optJSONObject(source);
        if (src == null) return false;
        JSONArray qualitys = src.optJSONArray("qualitys");
        if (qualitys == null) return false;
        for (int i = 0; i < qualitys.length(); i++) {
            if (qualitys.optString(i).equals(quality)) return true;
        }
        return false;
    }

    /**
     * 握手成功后把“可播平台”快照落盘（目录层据此决定露出哪些平台卡，不必等引擎常驻）。
     * 判定：该平台声明了至少一档音质即视为可播（actions 已由沙箱按 musicUrl/lyric/pic 交集过滤）。
     */
    private void saveSupportedSources() {
        if (capabilities == null || loadedScriptFile == null) return;
        java.util.List<String> ok = new java.util.ArrayList<>();
        java.util.Iterator<String> it = capabilities.keys();
        while (it.hasNext()) {
            String s = it.next();
            JSONObject src = capabilities.optJSONObject(s);
            JSONArray q = src == null ? null : src.optJSONArray("qualitys");
            if (q != null && q.length() > 0) ok.add(s);
        }
        LxScriptStore.get(appCtx).setSupportedSources(loadedScriptFile, ok);
    }

    /**
     * 解析直链：自动确保脚本加载+握手完成后下发请求；回调在主线程。
     * url 非空即成功；error 为给用户的失败原因。
     * musicInfo 全字段下发（songmid/name/singer/albumName/interval）：
     * 大量脚本按歌名搜索或向后端要元数据，只发 songmid 会直接 PARAM_ERROR（豆包/溯音/幻音实锤）。
     */
    public void resolveMusicUrl(String source, String songmid, String quality,
                                String name, String singer, String albumName, String hash,
                                long intervalSec, ResolveCallback cb) {
        js.post(() -> {
            LxScriptStore store = LxScriptStore.get(appCtx);
            String active = store.getActive();
            if (active == null) {
                safeDone(cb, null, null, "未导入洛雪脚本，请先在洛雪音源页导入");
                return;
            }
            Runnable doResolve = () -> {
                if (state == STATE_FAILED) {
                    // 脚本本身没起来（语法错/握手失败）：回真实原因，别误报成"不支持该音质"
                    safeDone(cb, null, null, stateError != null ? stateError : "洛雪脚本加载失败");
                    return;
                }
                if (!supports(source, quality)) {
                    // 脚本没声明该平台/音质：直接按失败降档处理
                    safeDone(cb, null, null, "当前脚本不支持 " + quality);
                    return;
                }
                String rk = "req_" + (++seq);
                pendingRequests.put(rk, cb);
                JSONObject payload = new JSONObject();
                try {
                    payload.put("source", source);
                    payload.put("action", "musicUrl");
                    JSONObject info = new JSONObject();
                    info.put("type", quality);
                    JSONObject musicInfo = new JSONObject();
                    musicInfo.put("songmid", songmid);
                    if (name != null) musicInfo.put("name", name);
                    if (singer != null) musicInfo.put("singer", singer);
                    if (albumName != null) musicInfo.put("albumName", albumName);
                    if (hash != null && !hash.isEmpty()) musicInfo.put("hash", hash); // 杰翔等 kg 后端优先用 hash 取链
                    musicInfo.put("interval", intervalSec); // 秒（洛雪同口径）
                    info.put("musicInfo", musicInfo);
                    payload.put("info", info);
                } catch (Exception ignored) {
                }
                if (debug) Log.d(TAG, "下发解析: " + rk + " " + source + " " + songmid + " " + quality);
                callJs("__lxCall", rk, payload.toString());
                final int gen = engineGen;
                js.postDelayed(() -> {
                    ResolveCallback c = pendingRequests.remove(rk);
                    if (c != null) {
                        Log.w(TAG, "解析超时: " + rk + " (gen=" + gen + ")");
                        safeDone(c, null, null, "脚本解析超时（" + quality + "），可尝试更换脚本");
                    }
                }, REQUEST_TIMEOUT);
            };
            if (state == STATE_READY && active.equals(loadedScriptFile)) {
                doResolve.run();
            } else {
                // 先入队再建引擎：buildEngine 内部会销毁旧引擎，但不得清掉本任务
                pendingAfterLoad.add(doResolve);
                ensureLoaded(active);
            }
        });
    }

    /** 脚本切换/删除后调用：整箱重建，清空直链缓存 */
    public void reset() {
        js.post(() -> {
            destroyEngine();
            LxUrlCache.clear();
        });
    }

    /** 空闲回收（防车机分屏/画中画下沙箱长期占内存）；在途请求非零时顺延 */
    public void scheduleIdleDestroy() {
        js.removeCallbacks(idleDestroy);
        js.postDelayed(idleDestroy, IDLE_DESTROY_MS);
    }

    private final Runnable idleDestroy = new Runnable() {
        @Override
        public void run() {
            if (!pendingRequests.isEmpty() || !httpCalls.isEmpty()) {
                js.postDelayed(this, 60_000); // 在途请求未清：顺延回收
                return;
            }
            destroyEngine();
        }
    };

    // ===== 引擎构建与握手 =====

    private void ensureLoaded(String scriptFile) {
        if (state == STATE_LOADING) return; // 别人正在载，回调已入队
        if (state == STATE_READY || state == STATE_FAILED) destroyEngine(false); // 保留已入队的解析任务
        state = STATE_LOADING;
        stateError = null;
        LxScriptStore store = LxScriptStore.get(appCtx);
        LxScriptStore.ScriptInfo info = store.activeInfo();
        String script = store.readContent(new java.io.File(store.dir(), scriptFile));
        if (script == null) {
            state = STATE_FAILED;
            stateError = "脚本文件读取失败";
            flushPending();
            return;
        }
        buildEngine(info, script);
        loadedScriptFile = scriptFile;
        // buildEngine 内部的 destroyEngine 会把 state 复位成 NONE；失败已置 FAILED，其余补回 LOADING
        // （否则握手超时守卫 state==LOADING 永不成立，脚本不调 inited 时会无限重建引擎）
        if (state == STATE_NONE) state = STATE_LOADING;
        final int gen = ++engineGen;
        js.postDelayed(() -> {
            if (state == STATE_LOADING && gen == engineGen) {
                state = STATE_FAILED;
                stateError = "脚本握手超时（未调用 inited），可能不是 v2.0.0 协议脚本";
                flushPending();
            }
        }, HANDSHAKE_TIMEOUT);
    }

    /**
     * QuickJS 引擎构建（主线程）：先注入协议层 JS（定义 globalThis.lx），再跑脚本体。
     * 与 WebView 不同：同步执行，异常直接返回；异步部分（inited/request handler）
     * 由脚本自行 Promise 衔接，回调经 __LxBridge.post 回投 Java。
     */
    private void buildEngine(LxScriptStore.ScriptInfo info, String script) {
        destroyEngine(false); // 只甩旧引擎，保留 ensureLoaded 之前排队的 doResolve
        LxQuickJs qjs = new LxQuickJs(new LxQuickJs.Listener() {
            @Override
            public void onPost(String action, String json) {
                js.post(() -> onJsMessage(action, json));
            }

            @Override
            public String onCall(String method, String argJson) {
                return onJsCall(method, argJson);
            }
        });
        String infoJson;
        JSONObject o = new JSONObject();
        try {
            o.put("name", info != null ? info.name : "");
            o.put("description", info != null ? info.description : "");
            o.put("version", info != null ? info.version : "");
            o.put("author", info != null ? info.author : "");
            infoJson = o.toString();
        } catch (Exception e) {
            infoJson = "{}";
        }
        // 协议层 JS（与旧 WebView preload 同构：lx 对象/http 队列/request 分发）
        String err = qjs.eval(PROTOCOL_JS.replace("__SCRIPT_INFO__", infoJson));
        if (err != null) {
            Log.e(TAG, "协议层注入失败: " + err);
            qjs.destroy();
            state = STATE_FAILED;
            stateError = "协议层初始化失败: " + err;
            flushPending();
            return;
        }
        // 脚本体（同步顶层执行；顶层 throw 在此捕获）
        err = qjs.eval(script);
        if (err != null) {
            Log.w(TAG, "脚本运行异常: " + err);
            qjs.destroy();
            state = STATE_FAILED;
            stateError = "脚本运行异常: " + err;
            flushPending();
            return;
        }
        engine = qjs;
        Log.i(TAG, "沙箱构建完成: " + (info != null ? info.name : script.hashCode()));
    }

    private void destroyEngine() {
        destroyEngine(true);
    }

    /** @param clearPending 是否丢弃排队中的解析任务（切换/删除脚本须丢；重建引擎本身不丢） */
    private void destroyEngine(boolean clearPending) {
        engineGen++;
        if (engine != null) {
            try {
                engine.destroy();
            } catch (Throwable ignored) {
            }
            engine = null;
        }
        loadedScriptFile = null;
        capabilities = null;
        state = STATE_NONE;
        if (clearPending) pendingAfterLoad.clear();
        // 撤卡记账在 MusicPlayerService（方案A）：此处只回结果，不算平台故障
        failAllPending("引擎已重建，请重试");
        cancelAllHttp();
        js.removeCallbacks(idleDestroy);
    }

    private void flushPending() {
        java.util.List<Runnable> todo = new java.util.ArrayList<>(pendingAfterLoad);
        pendingAfterLoad.clear();
        for (Runnable r : todo) r.run();
        if (state == STATE_READY) scheduleIdleDestroy();
    }

    /** JS→Java 消息统一入口（主线程） */
    private void onJsMessage(String action, String json) {
        JSONObject d;
        try {
            d = new JSONObject(json == null ? "{}" : json);
        } catch (Exception e) {
            Log.w(TAG, "桥消息解析失败: " + e.getMessage());
            return;
        }
        switch (action == null ? "" : action) {
            case "console": {
                String line = d.optString("text", "");
                if ("error".equals(d.optString("level"))) {
                    Log.w(TAG, "[沙箱] " + line);
                } else {
                    if (debug) Log.d(TAG, "[沙箱] " + line);
                }
                break;
            }
            case "scriptCrash": {
                // 脚本自身 Promise 决裂且没接回回调：在途请求立即快速失败（丢掉剩余音质一起终止，避免拖满超时）
                Log.w(TAG, "[沙箱] 脚本异常自毁: " + d.optString("message"));
                failAllPending("脚本内部错误：" + d.optString("message"));
                break;
            }
            case "inited": {
                if (d.optBoolean("status")) {
                    capabilities = d.optJSONObject("sources");
                    state = STATE_READY;
                    Log.i(TAG, "握手成功: " + (capabilities != null ? capabilities.keys() : "?"));
                    saveSupportedSources();
                } else {
                    state = STATE_FAILED;
                    stateError = "脚本握手失败（inited 缺少 sources）";
                    Log.w(TAG, "握手失败: " + json);
                }
                flushPending();
                break;
            }
            case "response": {
                String rk = d.optString("requestKey");
                ResolveCallback cb = pendingRequests.remove(rk);
                if (cb == null) return; // 已超时清理
                boolean ok = d.optBoolean("status");
                if (debug) Log.d(TAG, "脚本回包: " + rk + " status=" + ok
                        + (ok ? "" : " err=" + d.optString("errorMessage", "")));
                if (!ok) {
                    safeDone(cb, null, null, d.optString("errorMessage", "脚本解析失败"));
                    break;
                }
                JSONObject result = d.optJSONObject("result");
                JSONObject data = result == null ? null : result.optJSONObject("data");
                String url = data == null ? "" : data.optString("url", "");
                if (url.isEmpty()) {
                    // 回了 status 但没给直链：按失败回，整曲记账由 Service 终点处理
                    safeDone(cb, null, null, "脚本未返回有效直链");
                } else {
                    // 歌词掘附：脚本后端常随直链带回歌词（星海实测 lrc 字段），透传给上层落本地缓存
                    safeDone(cb, url, data.optString("lyric", null), null);
                }
                break;
            }
            case "updateAlert": {
                // 更新提示只允许一次（协议层已拦）；静心不做升级引导，仅日志
                Log.i(TAG, "脚本提示更新: " + d.optString("message", d.optString("updateUrl", "")));
                break;
            }
            case "runError": {
                Log.w(TAG, "脚本运行异常: " + d.optString("message"));
                break;
            }
            default:
                break;
        }
    }

    /** Java→JS：调全局函数（两个字符串参数）；引擎不在时记日志 */
    private void callJs(String func, String a1, String a2) {
        callJs3(func, a1, a2, null);
    }

    private void callJs3(String func, String a1, String a2, String a3) {
        if (engine == null) {
            Log.w(TAG, "callJs 引擎不在: " + func);
            return;
        }
        // __lxHttpBack 三参：a3 与 a2 合并为一条命令传给 JS 分发器
        String r = engine.callGlobal3(func, a1, a2, a3);
        if (r != null && r.startsWith("err:")) {
            Log.w(TAG, func + " 调用失败: " + r);
        }
    }

    /** 原生桥同步调用分发（JS→Java；返回 JSON 字符串或原始字符串） */
    public String onJsCall(String method, String argJson) {
        try {
            switch (method) {
                case "http": {
                    JSONObject d = new JSONObject(argJson);
                    http(d.optString("key"), d.optString("url"), d.optJSONObject("options") != null
                            ? d.optJSONObject("options").toString() : "{}");
                    return "ok";
                }
                case "httpCancel": {
                    httpCancel(new org.json.JSONArray(argJson).isNull(0) ? "" : String.valueOf(new org.json.JSONArray(argJson).get(0)));
                    return "ok";
                }
                case "md5": {
                    return md5(argJson.startsWith("\"") ? String.valueOf(new org.json.JSONTokener(argJson).nextValue()) : argJson);
                }
                case "aesEncrypt": case "aesDecrypt": {
                    org.json.JSONArray a = new org.json.JSONArray(argJson);
                    return "aesEncrypt".equals(method)
                            ? aesEncrypt(a.optString(0), a.optString(1), a.optString(2), a.optString(3))
                            : aesDecrypt(a.optString(0), a.optString(1), a.optString(2), a.optString(3));
                }
                case "rsaEncrypt": {
                    org.json.JSONArray a = new org.json.JSONArray(argJson);
                    return rsaEncrypt(a.optString(0), a.optString(1));
                }
                case "randomBytes": {
                    int n;
                    try { n = Integer.parseInt(argJson.trim()); } catch (Exception e) { n = 16; }
                    return randomBytes(n);
                }
                case "b64encode": {
                    org.json.JSONArray a = new org.json.JSONArray(argJson);
                    byte[] b = new byte[a.length()];
                    for (int i = 0; i < a.length(); i++) b[i] = (byte) a.optInt(i);
                    return Base64.encodeToString(b, Base64.NO_WRAP);
                }
                case "b64decode": {
                    String s = String.valueOf(new org.json.JSONTokener(argJson).nextValue());
                    return new String(Base64.decode(s, Base64.DEFAULT), StandardCharsets.ISO_8859_1);
                }
                case "zlibInflate": {
                    org.json.JSONArray a = new org.json.JSONArray(argJson);
                    byte[] in = new byte[a.length()];
                    for (int i = 0; i < a.length(); i++) in[i] = (byte) a.optInt(i);
                    return Base64.encodeToString(zlibInflate(in), Base64.NO_WRAP);
                }
                case "zlibDeflate": {
                    org.json.JSONArray a = new org.json.JSONArray(argJson);
                    byte[] in = new byte[a.length()];
                    for (int i = 0; i < a.length(); i++) in[i] = (byte) a.optInt(i);
                    return Base64.encodeToString(zlibDeflate(in), Base64.NO_WRAP);
                }
                case "timerStart": {
                    // 真实定时器：id 在 JS 侧登记，到点回投 __lxTimerFire（与 http 回包同机制）
                    org.json.JSONArray a = new org.json.JSONArray(argJson);
                    final int timerId = a.optInt(0);
                    long ms = Math.max(0, Math.min(a.optLong(1, 0), 15 * 60_000)); // 单次上限15分钟
                    final int gen = engineGen;
                    js.postDelayed(() -> {
                        if (gen != engineGen || engine == null) return; // 引擎已重建/销毁：过期定时器丢弃
                        callJs3("__lxTimerFire", String.valueOf(timerId), null, null);
                    }, ms);
                    return "ok";
                }
                case "timerStop": {
                    return "ok"; // JS 侧已删回调，过期触发在 __lxTimerFire 内自然空转
                }
                default:
                    return null;
            }
        } catch (Exception e) {
            Log.w(TAG, "onJsCall " + method + " 失败: " + e.getMessage());
            return null;
        }
    }

    /**
     * 撤卡记账已移至 MusicPlayerService（方案A：整曲全音质失败终点计一次）。
     * 本类不再做平台健康度判定，只负责把结果回投调用方。
     */
    private void safeDone(ResolveCallback cb, String url, String lyric, String error) {
        if (cb != null) main.post(() -> cb.onResult(url, lyric, error));
    }

    private void failAllPending(String reason) {
        for (ResolveCallback cb : pendingRequests.values()) safeDone(cb, null, null, reason);
        pendingRequests.clear();
    }

    private void cancelAllHttp() {
        for (Call c : httpCalls.values()) {
            try {
                c.cancel();
            } catch (Throwable ignored) {
            }
        }
        httpCalls.clear();
    }

    // ===== 原生服务原语（JS 经 native 桥同步调用：HTTP 队列 + 加密原语）=====

    public void http(final String requestKey, final String url, final String optionsJson) {
        js.post(() -> {
            try {
                JSONObject opt = new JSONObject(optionsJson == null ? "{}" : optionsJson);
                String method = opt.optString("method", "get").toLowerCase();
                if (debug) Log.d(TAG, "脚本HTTP: " + method + " " + url);
                Request.Builder rb = new Request.Builder().url(url);
                // headers 兼容两种格式：洛雪/needle 语义为对象 {k:v}；数组 [k,v,...] 也接受
                if ("post".equals(method)) {
                    String body = opt.optString("body", "");
                    String contentType = "text/plain;charset=utf-8";
                    applyHeaders(rb, opt.opt("headers"));
                    String ct = rb.build().header("Content-Type");
                    if (ct != null) contentType = ct;
                    rb.post(okhttp3.RequestBody.create(body.getBytes(StandardCharsets.UTF_8),
                            okhttp3.MediaType.parse(contentType)));
                } else {
                    applyHeaders(rb, opt.opt("headers"));
                    if ("head".equals(method)) rb.head();
                }
                Call call = httpClient().newCall(rb.build());
                httpCalls.put(requestKey, call);
                call.enqueue(new okhttp3.Callback() {
                    @Override
                    public void onFailure(Call call, java.io.IOException e) {
                        httpCalls.remove(requestKey);
                        Log.w(TAG, "脚本HTTP失败: " + url + " " + e.getMessage());
                        httpBack(requestKey, e.getMessage(), 0, null, null, null, null);
                    }

                    @Override
                    public void onResponse(Call call, Response response) {
                        httpCalls.remove(requestKey);
                        if (debug) Log.d(TAG, "脚本HTTP回: " + response.code() + " " + url);
                        try (ResponseBody body = response.body()) {
                             String text = body == null ? "" : body.string();
                            Map<String, String> respHeaders = new HashMap<>();
                            for (String k : response.headers().names()) {
                                // Node http 语义：响应头键全小写（脚本按小写读 content-type 等）
                                respHeaders.put(k.toLowerCase(), response.header(k));
                            }
                            // statusMessage（Node http 字段，脚本偶有读取）
                            String statusMsg = response.message() == null ? "" : response.message();
                            // 重定向后的最终 URL（needle 语义 res.url）：豆包“长青/念心 302→206”类线路靠它拿直链
                            httpBack(requestKey, null, response.code(), text, respHeaders,
                                    response.request().url().toString(), statusMsg);
                        } catch (Exception e) {
                            httpBack(requestKey, e.getMessage(), 0, null, null, null, null);
                        }
                    }
                });
            } catch (Exception e) {
                httpBack(requestKey, "请求构建失败: " + e.getMessage(), 0, null, null, null, null);
            }
        });
    }

    private void httpBack(String requestKey, String error, int code, String body,
                          Map<String, String> headers, String finalUrl, String statusMessage) {
        js.post(() -> {
            if (engine == null) return;
            JSONObject resp = new JSONObject();
            try {
                if (error == null) {
                    resp.put("statusCode", code);
                    if (finalUrl != null) resp.put("url", finalUrl); // 脚本 res.url（重定向后最终地址）
                    if (statusMessage != null) resp.put("statusMessage", statusMessage);
                    // body 智能类型：JSON 文本转对象（真实脚本两种用法都存在），其余原样字符串
                    String t = body == null ? "" : body.trim();
                    if (t.startsWith("{") || t.startsWith("[")) {
                        try {
                            resp.put("body", new org.json.JSONTokener(t).nextValue());
                        } catch (Exception e) {
                            resp.put("body", body);
                        }
                    } else {
                        resp.put("body", body == null ? "" : body);
                    }
                    JSONObject h = new JSONObject();
                    if (headers != null) {
                        for (Map.Entry<String, String> e : headers.entrySet()) h.put(e.getKey(), e.getValue());
                    }
                    resp.put("headers", h);
                    resp.put("bytes", body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length); // needle 语义：响应字节数
                    // 不再附 raw：body 已完整回投，raw 等于再拷一份，大 JSON 会过桥两份
                }
            } catch (Exception ignored) {
            }
            callJs3("__lxHttpBack", requestKey,
                    error,
                    error == null && resp != null ? resp.toString() : null);
        });
    }

    /** headers 兼容：{k:v,...}（洛雪/needle 对象语义）或 ["k","v",...] 数组 */
    private static void applyHeaders(Request.Builder rb, Object headers) {
        if (headers == null) return;
        if (headers instanceof JSONObject) {
            JSONObject o = (JSONObject) headers;
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                rb.header(k, o.optString(k));
            }
        } else if (headers instanceof JSONArray) {
            JSONArray a = (JSONArray) headers;
            for (int i = 0; i + 1 < a.length(); i += 2) {
                rb.header(a.optString(i), a.optString(i + 1));
            }
        }
    }

    public void httpCancel(String requestKey) {
        js.post(() -> {
            Call c = httpCalls.remove(requestKey);
            if (c != null) {
                try {
                    c.cancel();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // ===== 同步加密原语（前缀编解码：str: 文本 / b64: 二进制字节序列）=====

    public String md5(String arg) {
        byte[] in = decodeArg(arg);
        if (in == null) return "";
        return hex(md5Bytes(in));
    }

    public String aesEncrypt(String dataArg, String mode, String keyArg, String ivArg) {
        return transformCipher(Cipher.ENCRYPT_MODE, dataArg, mode, keyArg, ivArg);
    }

    public String aesDecrypt(String dataArg, String mode, String keyArg, String ivArg) {
        return transformCipher(Cipher.DECRYPT_MODE, dataArg, mode, keyArg, ivArg);
    }

    public String rsaEncrypt(String dataArg, String keyPem) {
        try {
            String pem = keyPem == null ? "" : keyPem
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s", "");
            byte[] keyBytes = Base64.decode(pem, Base64.DEFAULT);
            java.security.PublicKey pub = KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(keyBytes));
            // 洛雪语义：RSA_NO_PADDING，左侧零填充到密钥模数长度（原先写死 128 字节，2048 位公钥会错）
            int size = pub instanceof java.security.interfaces.RSAPublicKey
                    ? (((java.security.interfaces.RSAPublicKey) pub).getModulus().bitLength() + 7) / 8
                    : 128;
            Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, pub);
            byte[] in = decodeArg(dataArg);
            if (in.length > size) {
                Log.w(TAG, "rsaEncrypt 入参超长(" + in.length + ">" + size + ")");
                return "";
            }
            if (in.length < size) {
                byte[] padded = new byte[size];
                System.arraycopy(in, 0, padded, size - in.length, in.length);
                in = padded;
            }
            byte[] out = cipher.doFinal(in);
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            Log.w(TAG, "rsaEncrypt 失败: " + e.getMessage());
            return "";
        }
    }

    public String randomBytes(int n) {
        if (n <= 0 || n > 4096) return "[]";
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(b[i] & 0xFF);
        }
        return sb.append(']').toString();
    }

    private String transformCipher(int opMode, String dataArg, String mode, String keyArg, String ivArg) {
        try {
            byte[] key = decodeArg(keyArg);
            if (key == null || key.length < 8) return "";
            String m = mode == null ? "" : mode.toLowerCase(); // 形如 aes-128-ecb / aes-128-cfb
            String algorithm = "AES";
            if (m.contains("des3") || m.contains("triple")) {
                algorithm = "DESede";
            } else if (m.contains("-des-") || m.startsWith("des-")) {
                algorithm = "DES";
            }
            // 模式解析：原先只认 cbc，cfb/ctr/ofb 会被静默当成 ECB（结果错但无报错）
            String cipherMode = null;
            for (String c : new String[]{"ecb", "cbc", "cfb", "ofb", "ctr"}) {
                if (m.endsWith("-" + c) || m.endsWith(c)) {
                    cipherMode = c;
                    break;
                }
            }
            if (cipherMode == null) {
                Log.w(TAG, "未知加密模式(" + mode + ")，按 ECB 处理");
                cipherMode = "ecb";
            }
            SecretKeySpec keySpec = new SecretKeySpec(key, algorithm);
            Cipher cipher;
            if ("ecb".equals(cipherMode)) {
                cipher = Cipher.getInstance(algorithm + "/ECB/PKCS5Padding");
                cipher.init(opMode, keySpec);
            } else {
                byte[] iv = decodeArg(ivArg);
                int ivLen = "AES".equals(algorithm) ? 16 : 8;
                if (iv.length < ivLen) {
                    byte[] pad = new byte[ivLen];
                    System.arraycopy(iv, 0, pad, 0, iv.length);
                    iv = pad;
                }
                // CFB/OFB/CTR 是流模式，Node 侧无填充，必须 NoPadding 才能对上密文
                String padding = "cbc".equals(cipherMode) ? "/PKCS5Padding" : "/NoPadding";
                cipher = Cipher.getInstance(algorithm + "/" + cipherMode.toUpperCase() + padding);
                cipher.init(opMode, keySpec, new IvParameterSpec(iv));
            }
            if (opMode == Cipher.ENCRYPT_MODE) {
                byte[] out = cipher.doFinal(decodeArg(dataArg));
                return Base64.encodeToString(out, Base64.NO_WRAP);
            }
            byte[] in = Base64.decode(stripPrefix(dataArg), Base64.DEFAULT);
            byte[] out = cipher.doFinal(in);
            return Base64.encodeToString(out, Base64.NO_WRAP); // JS 侧 fromJava 转 Uint8Array
        } catch (Exception e) {
            Log.w(TAG, "aes 失败(" + mode + "): " + e.getMessage());
            return "";
        }
    }

    /** 前缀解码：str:xxx 文本字节 / b64:xxx 二进制；无前缀按文本 */
    private byte[] decodeArg(String arg) {
        if (arg == null) return new byte[0];
        if (arg.startsWith("str:")) return arg.substring(4).getBytes(StandardCharsets.UTF_8);
        if (arg.startsWith("b64:")) return Base64.decode(arg.substring(4), Base64.DEFAULT);
        return arg.getBytes(StandardCharsets.UTF_8);
    }

    private String stripPrefix(String arg) {
        if (arg != null && (arg.startsWith("str:") || arg.startsWith("b64:"))) return arg.substring(4);
        return arg;
    }

    private static byte[] zlibInflate(byte[] input) {
        // Node zlib.inflate 处理 zlib 头（RFC1950）；deflate 用的也是带头的 Deflater，两端必须一致
        byte[] z = inflate(input, false);
        if (z != null) return z;
        byte[] raw = inflate(input, true); // 兼容个别脚本传 raw deflate
        return raw != null ? raw : new byte[0];
    }

    private static byte[] inflate(byte[] input, boolean nowrap) {
        java.util.zip.Inflater inf = new java.util.zip.Inflater(nowrap);
        try {
            inf.setInput(input);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            inf.end();
        }
    }

    private static byte[] zlibDeflate(byte[] input) {
        try {
            java.util.zip.Deflater def = new java.util.zip.Deflater();
            def.setInput(input);
            def.finish();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!def.finished()) {
                int n = def.deflate(buf);
                bos.write(buf, 0, n);
            }
            def.end();
            return bos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private static byte[] md5Bytes(byte[] input) {
    try {
        return MessageDigest.getInstance("MD5").digest(input);
    } catch (Exception e) {
        return new byte[0];
    }
    }

    private static String hex(byte[] d) {
    StringBuilder sb = new StringBuilder();
    for (byte b : d) sb.append(String.format("%02x", b));
    return sb.toString();
    }

    private OkHttpClient httpClient() {
    if (http == null) {
        http = new OkHttpClient.Builder()
                .connectTimeout(HTTP_TIMEOUT, TimeUnit.SECONDS)
                .readTimeout(HTTP_TIMEOUT, TimeUnit.SECONDS)
                .build();
    }
    return http;
    }

    // ===== preload（页面内运行的 lx 协议兼容层，对齐洛雪 v2.0.0）=====

    // ===== 协议层 JS（QuickJS 内运行：lx 对象/http 队列/request 分发，对齐洛雪 v2.0.0）=====
    // 与旧 WebView preload 同构；无需任何语法兼容层（QuickJS ES2023 原生）。
    // Java→JS：__lxCall(rk, payloadJson) / __lxHttpBack(rk, err, respJson) —— 参数用 \u0001 拼接传入
    // JS→Java：__LxBridge.post(action, jsonStr)（异步）、__LxBridge.call(method, argJson)（同步）
    private static final String PROTOCOL_JS =
            "(function(){\n" +
            "var post = function(action, data){ try{ __LxBridge.post(action, JSON.stringify(data||{})); }catch(e){} };\n" +
            "var jlog = function(level, args){ try{ var s=[]; for(var i=0;i<args.length;i++) s.push(typeof args[i]==='object'?JSON.stringify(args[i]):String(args[i])); __LxBridge.post('console', JSON.stringify({level:level, text:s.join(' ')})); }catch(e){} };\n" +
            "var console = { log:function(){ jlog('log', arguments); }, warn:function(){ jlog('warn', arguments); }, error:function(){ jlog('error', arguments); }, info:function(){ jlog('info', arguments); }, debug:function(){ jlog('log', arguments); } };\n" +
            "globalThis.console = console;\n" +
            "// 未捕获 Promise 决裂 → 快速失败在途请求（脚本自身 bug 宿主不无限等）\n" +
            "globalThis.onunhandledrejection = null;\n" +
            "var trackRejection = function(p){ try{ p && p.catch && p.catch(function(err){ jlog('error', ['unhandledRejection:', (err&&err.message)||''+err]); post('scriptCrash', {message: (err&&err.message)||'unhandled rejection'}); }); }catch(e){} return p; };\n" +
            "globalThis.trackRejection = trackRejection;\n" +
            "var EVENT_NAMES = { request:'request', inited:'inited', updateAlert:'updateAlert' };\n" +
            "var events = {}; var httpQueue = {}; var httpSeq = 0; var isInited = false; var alerted = false;\n" +
            "var allSources = ['kw','kg','tx','wy','mg'];\n" +
            "var maxQualitys = ['128k','320k','flac','flac24bit'];\n" +
            "var maxActions = ['musicUrl','lyric','pic'];\n" +
            "function b64fromBytes(x){ var s=''; for(var i=0;i<x.length;i++) s+=String.fromCharCode(x[i]&0xff); return s; }\n" +
            "function b64toBytes(s){ var b=atob(s), a=new Uint8Array(b.length); for(var i=0;i<b.length;i++) a[i]=b.charCodeAt(i); return a; }\n" +
            "// QuickJS 无 atob/btoa：base64 走 buffer 桥（输入字节序列或字符串）\n" +
            "function atob(s){ var r = __LxBridge.call('b64decode', JSON.stringify(s)); try{ return r==null?'':String(r); }catch(e){ return ''; } }\n" +
            // 注意：JSON.stringify(typedArray) 得到 {"0":..} 对象而非数组，必须 Array.from 摊平
            "function btoa(s){ var a = new Uint8Array(s.length); for(var i=0;i<s.length;i++) a[i]=s.charCodeAt(i)&0xff; var r = __LxBridge.call('b64encode', JSON.stringify(Array.from(a))); try{ return r==null?'':String(r); }catch(e){ return ''; } }\n" +
            "globalThis.atob = atob; globalThis.btoa = btoa;\n" +
            "function toJava(x){ if(x===null||x===undefined) return 'str:'; if(typeof x==='object'&&typeof x.length==='number') return 'b64:'+btoa(b64fromBytes(x)); return 'str:'+x; }\n" +
            "// Java -> JS：解析请求分发（参数用 \\u0001 拼接）\n" +
            "globalThis.__lxCall = function(rk, payloadStr){\n" +
            "  jlog('log', ['__lxCall enter', rk]);\n" +
            "  var d; try{ d = JSON.parse(payloadStr); }catch(e){ return; }\n" +
            "  if(!events.request){ jlog('error', ['__lxCall: request 未注册']); post('response',{requestKey:rk,status:false,errorMessage:'Request event is not defined'}); return; }\n" +
            "  try{\n" +
            "    var pr = events.request.call(globalThis.lx, d);\n" +
            "    trackRejection(Promise.resolve(pr).then(function(response){\n" +
            "      var result;\n" +
            "      if(d.action === 'musicUrl'){\n" +
            "        if(typeof response !== 'string' || response.length > 2048 || !/^https?:/.test(response))\n" +
            "          throw new Error('解析结果不是有效直链');\n" +
            "        result = { source:d.source, action:'musicUrl', data:{ type:d.info.type, url:response } };\n" +
            "      } else { throw new Error('不支持的动作: ' + d.action); }\n" +
            "      post('response',{requestKey:rk,status:true,result:result});\n" +
            "    }));\n" +
            "  }catch(err){ jlog('error', ['__lxCall: 同步异常', (err&&err.message)||''+err]); post('response',{requestKey:rk,status:false,errorMessage:(err&&err.message)||'script error'}); }\n" +
            "};\n" +
            "// Java -> JS：http 回包\n" +
            "globalThis.__lxHttpBack = function(rk, errStr, respStr){\n" +
            "  var t = httpQueue[rk]; if(!t) return; delete httpQueue[rk];\n" +
            "  var err = errStr ? String(errStr) : null;\n" +
            "  var resp = null;\n" +
            "  try{ resp = respStr ? JSON.parse(respStr) : null; }catch(e){}\n" +
            "  jlog('log', ['__lxHttpBack', rk, 'err=' + (err ? String(err) : 'none'), 'hasResp=' + (resp != null), 'bodyLen=' + (resp && resp.body != null ? String(JSON.stringify(resp.body)).length : -1)]);\n" +
            "  try{ if(err) t.cb(new Error(err), null, null); else t.cb(null, resp, resp ? resp.body : undefined); }catch(e){ jlog('error', ['http cb 异常', e.message]); }\n" +
            "};\n" +
            "function intersectInit(info){\n" +
            "  var out = { sources:{} };\n" +
            "  for(var i=0;i<allSources.length;i++){\n" +
            "    var s = allSources[i]; var us = info && info.sources && info.sources[s];\n" +
            "    if(!us || us.type !== 'music') continue;\n" +
            "    out.sources[s] = { type:'music',\n" +
            "      actions: maxActions.filter(function(a){ return us.actions && us.actions.indexOf(a)>-1; }),\n" +
            "      qualitys: maxQualitys.filter(function(q){ return us.qualitys && us.qualitys.indexOf(q)>-1; }) };\n" +
            "  }\n" +
            "  return out;\n" +
            "}\n" +
            "var lx = {\n" +
            "  EVENT_NAMES: EVENT_NAMES, version: '2.0.0', env: 'mobile',\n" +
            "  currentScriptInfo: __SCRIPT_INFO__,\n" +
            "  request: function(url, options, callback){\n" +
            "    options = options || {}; httpSeq++;\n" +
            "    // 洛雪同款：form/formData 序列化为表单体；超时上限 60s\n" +
            "    var body = options.body;\n" +
            "    if (body == null && options.form) { body = Object.keys(options.form).map(function(k){ return encodeURIComponent(k)+'='+encodeURIComponent(options.form[k]); }).join('&'); options.body = body; if(!options.headers) options.headers = []; options.headers.push('Content-Type'); options.headers.push('application/x-www-form-urlencoded'); }\n" +
            "    if (body == null && options.formData) { var fd = options.formData; body = Object.keys(fd).map(function(k){ return encodeURIComponent(k)+'='+encodeURIComponent(fd[k]); }).join('&'); options.body = body; }\n" +
            "    var rk = 'http__' + httpSeq + '_' + Math.random().toString(36).slice(2,8);\n" +
            "    httpQueue[rk] = { cb: callback || function(){} };\n" +
            "    try{ __LxBridge.call('http', JSON.stringify({key:rk, url:url, options:options})); }catch(e){\n" +
            "      delete httpQueue[rk]; if(callback) callback(new Error((e&&e.message)||'request failed'), null, null); }\n" +
            "    return function(){ try{ __LxBridge.call('httpCancel', JSON.stringify(rk)); }catch(e){} };\n" +
            "  },\n" +
            "  send: function(name, data){\n" +
            "    return new Promise(function(resolve, reject){\n" +
            "      if(name === EVENT_NAMES.inited){\n" +
            "        if(isInited) return reject(new Error('Script is inited'));\n" +
            "        isInited = true;\n" +
            "        if(!data || !data.sources){ post('inited',{status:false}); reject(new Error('Missing required parameter init info')); return; }\n" +
            "        post('inited',{status:true, sources: intersectInit(data).sources});\n" +
            "        resolve();\n" +
            "      } else if(name === EVENT_NAMES.updateAlert){\n" +
            "        if(alerted) return reject(new Error('The update alert can only be called once.'));\n" +
            "        alerted = true; post('updateAlert', data||{}); resolve();\n" +
            "      } else reject(new Error('The event is not supported: ' + name));\n" +
            "    });\n" +
            "  },\n" +
            "  on: function(name, handler){ if(name===EVENT_NAMES.request) events.request = handler; return Promise.resolve(); },\n" +
            "  utils: {\n" +
            "    crypto: {\n" +
            "      md5: function(input){ try{ return __LxBridge.call('md5', JSON.stringify(toJava(input))); }catch(e){ return ''; } },\n" +
            "      aesEncrypt: function(data, mode, key, iv){ try{ return b64toBytes(__LxBridge.call('aesEncrypt', JSON.stringify([toJava(data), mode||'aes-128-ecb', toJava(key), toJava(iv)]))); }catch(e){ return new Uint8Array(0); } },\n" +
            "      aesDecrypt: function(data, mode, key, iv){ try{ return b64toBytes(__LxBridge.call('aesDecrypt', JSON.stringify([toJava(data), mode||'aes-128-ecb', toJava(key), toJava(iv)]))); }catch(e){ return new Uint8Array(0); } },\n" +
            "      rsaEncrypt: function(data, key){ try{ return __LxBridge.call('rsaEncrypt', JSON.stringify([toJava(data), key||''])); }catch(e){ return ''; } },\n" +
            "      randomBytes: function(n){ try{ var a=JSON.parse(__LxBridge.call('randomBytes', JSON.stringify(n||16))), u=new Uint8Array(a.length); for(var i=0;i<a.length;i++)u[i]=a[i]&0xff; return u; }catch(e){ return new Uint8Array(n||16); } }\n" +
            "    },\n" +
            "    buffer: {\n" +
            "      from: function(input, enc){ if(typeof input==='string'&&enc==='base64') return b64toBytes(input); return input; },\n" +
            "      bufToString: function(buf, fmt){ if(fmt==='base64') return btoa(b64fromBytes(buf)); return buf; }\n" +
            "    },\n" +
            "    zlib: {\n" +
            "      inflate: function(buf){ return new Promise(function(resolve, reject){ try{ var r = __LxBridge.call('zlibInflate', JSON.stringify(Array.from(buf))); if(!r){ reject(new Error('inflate failed')); return; } resolve(b64toBytes(r)); }catch(e){ reject(e); } }); },\n" +
            "      deflate: function(buf){ return new Promise(function(resolve, reject){ try{ var r = __LxBridge.call('zlibDeflate', JSON.stringify(Array.from(buf))); if(!r){ reject(new Error('deflate failed')); return; } resolve(b64toBytes(r)); }catch(e){ reject(e); } }); }\n" +
            "    }\n" +
            "  }\n" +
            "};\n" +
            "globalThis.lx = lx;\n" +
            "// navigator/document/location 最小垫（脚本探测宿主环境用；QuickJS 无 DOM）\n" +
            "globalThis.navigator = { userAgent:'Mozilla/5.0 (Linux; Android) JingxinMusic/1.1 lx-quickjs' };\n" +
            "globalThis.location = { href:'about:blank', protocol:'https:' };\n" +
            // 真定时器：timerStart 走 Java 桥，到点回投 __lxTimerFire（与 http 回包同机制）\n" +
            "var timerSeq = 0; var timerCbs = {};\n" +
            "function lxArmTimer(id){ try{ __LxBridge.call('timerStart', JSON.stringify([id, timerCbs[id].ms])); }catch(e){ delete timerCbs[id]; } }\n" +
            "globalThis.__lxTimerFire = function(idStr){\n" +
            "  var id = Number(idStr); var t = timerCbs[id]; if(!t) return;\n" +
            "  try{ t.fn(); }catch(e){ jlog('error', ['timer cb 异常', (e&&e.message)||''+e]); }\n" +
            "  if(t.interval && timerCbs[id] === t){ lxArmTimer(id); } else delete timerCbs[id];\n" +
            "};\n" +
            "globalThis.setTimeout = function(fn, ms){ if(typeof fn !== 'function') return 0; timerSeq++; timerCbs[timerSeq] = {fn:fn, ms:Math.max(0, Number(ms)||0)}; lxArmTimer(timerSeq); return timerSeq; };\n" +
            "globalThis.setInterval = function(fn, ms){ if(typeof fn !== 'function') return 0; timerSeq++; timerCbs[timerSeq] = {fn:fn, ms:Math.max(4, Number(ms)||4), interval:true}; lxArmTimer(timerSeq); return timerSeq; };\n" +
            "globalThis.clearTimeout = function(id){ delete timerCbs[id]; }; globalThis.clearInterval = globalThis.clearTimeout;\n" +
            "})();\n";

}
