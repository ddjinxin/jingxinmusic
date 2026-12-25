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
 * 加密原语同步在 JS 调用线程执行（native 互斥锁内，短耗时可接受）。
 * 主线程单例；命令队列 + 超时；切换脚本整箱重建（旧脚本闭包/全局变量必须清干净）。
 */
public final class LxScriptRuntime {

    private static final String TAG = "LxScriptRuntime";
    private static final long HANDSHAKE_TIMEOUT = 15_000;
    private static final long REQUEST_TIMEOUT = 15_000;
    private static final long HTTP_TIMEOUT = 20_000;
    private static final long IDLE_DESTROY_MS = 10 * 60_000;

    public interface ResolveCallback {
        void onResult(String url, String error);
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

    private LxQuickJs engine;             // QuickJS 引擎（替代 WebView）
    private String loadedScriptFile;      // 当前引擎内跑的脚本
    private int state = STATE_NONE;       // NONE/LOADING/READY/FAILED
    private String stateError;
    private JSONObject capabilities;      // inited 握手结果 { kw:{actions,qualitys}, ... }
    private final java.util.List<Runnable> pendingAfterLoad = new java.util.ArrayList<>();

    private static final int STATE_NONE = 0, STATE_LOADING = 1, STATE_READY = 2, STATE_FAILED = 3;

    private final Map<String, ResolveCallback> pendingRequests = new HashMap<>(); // requestKey -> cb
    private final Map<String, Call> httpCalls = new HashMap<>();                  // httpKey -> call
    private int seq = 0;
    private int engineGen = 0;  // 引擎代次：握手超时定时器防串台
    private OkHttpClient http;

    private LxScriptRuntime(Context ctx) {
        this.appCtx = ctx;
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
    /** 本次下发解析的 source（下发时设置，回包/失败后清理）；同一首歌多档音质视为一个窗口，
     *  最后一档结束后按最终结果记账 */
    private String windowSource;
    private int windowAttempts;   // 窗口内音质档数（降档会新开 __lxCall）
    private String windowFirstRk; // 窗口首请求 rk（用于识别新窗口）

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
        main.post(() -> {
            LxScriptStore store = LxScriptStore.get(appCtx);
            String active = store.getActive();
            if (active == null) {
                safeDone(cb, null, "未导入洛雪脚本，请先在洛雪音源页导入");
                return;
            }
            Runnable doResolve = () -> {
                if (!supports(source, quality)) {
                    // 脚本没声明该平台/音质：直接按失败降档处理
                    safeDone(cb, null, "当前脚本不支持 " + quality);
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
                Log.d(TAG, "下发解析: " + rk + " " + source + " " + songmid + " " + quality);
                if (windowSource == null || !windowSource.equals(source) || windowFirstRk == null) {
                    // 新歌/新平台：开新窗口
                    windowSource = source;
                    windowAttempts = 0;
                    windowFirstRk = rk;
                }
                windowAttempts++;
                callJs("__lxCall", rk, payload.toString());
                final int gen = engineGen;
                main.postDelayed(() -> {
                    ResolveCallback c = pendingRequests.remove(rk);
                    if (c != null) {
                        Log.w(TAG, "解析超时: " + rk + " (gen=" + gen + ")");
                        settleWindow(false);
                        safeDone(c, null, "脚本解析超时（" + quality + "），可尝试更换脚本");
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
        main.post(() -> {
            destroyEngine();
            LxUrlCache.clear();
        });
    }

    /** 空闲回收（防车机分屏/画中画下 WebView 长期占内存）；在途请求非零时顺延 */
    public void scheduleIdleDestroy() {
        main.removeCallbacks(idleDestroy);
        main.postDelayed(idleDestroy, IDLE_DESTROY_MS);
    }

    private final Runnable idleDestroy = new Runnable() {
        @Override
        public void run() {
            if (!pendingRequests.isEmpty() || !httpCalls.isEmpty()) {
                main.postDelayed(this, 60_000); // 在途请求未清：顺延回收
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
        final int gen = ++engineGen;
        main.postDelayed(() -> {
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
                main.post(() -> onJsMessage(action, json));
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
        // 诊断探针：协议层注入后自检 LS 通路（保持一段版本，验证后移除）
        qjs.eval("globalThis.__probe = function(){ try{ __LxBridge.post('console', JSON.stringify({level:'log',text:'DIRECT-POST-OK'})); return 'posted'; }catch(e){ return 'throw:' + e; } };");
        String perr = qjs.callGlobal("__probe", "null");
        Log.i(TAG, "直连post探针: " + perr);
        if (err == null) {
            String peek = qjs.callGlobal("typeofCheck", "{}");
            Log.i(TAG, "探针 callGlobal: " + peek);
        }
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
        failAllPending("引擎已重建，请重试");
        cancelAllHttp();
        main.removeCallbacks(idleDestroy);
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
                    Log.d(TAG, "[沙箱] " + line);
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
                Log.d(TAG, "脚本回包: " + rk + " status=" + d.optBoolean("status") + " " + json);
                ResolveCallback cb = pendingRequests.remove(rk);
                if (cb == null) return; // 已超时清理
                if (d.optBoolean("status")) {
                    settleWindow(true);
                }
                if (d.optBoolean("status")) {
                    String url = d.optJSONObject("result") != null
                            && d.optJSONObject("result").optJSONObject("data") != null
                            ? d.optJSONObject("result").optJSONObject("data").optString("url", null)
                            : null;
                    if (url == null || url.isEmpty()) {
                        settleWindow(false);
                        safeDone(cb, null, "脚本未返回有效直链");
                    } else {
                        settleWindow(true);
                        safeDone(cb, url, null);
                    }
                } else {
                    settleWindow(false);
                    safeDone(cb, null, d.optString("errorMessage", "脚本解析失败"));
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
                    main.postDelayed(() -> {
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
     * 解析结果记账（方案：只看结果不看原因）。
     * 成功（拿到直链）→ 清零并复活该平台；
     * 失败（任何原因：域名死/接口下线/上游 5xx/超时/无直链）→ 记一次失败，
     * 连续满阈值（同一窗口多档音质算一次）后撤卡，24h 过期重探。
     */
    private void settleWindow(boolean success) {
        String src = windowSource;
        if (src == null) return;
        if (success) {
            // 解析成功只终结窗口，不动计数：直链可能仍放不出来（幻音死链实锤），
            // 播放级成功由 MusicPlayerService 起播时 notePlaybackSuccess 确认
            windowSource = null;
            windowFirstRk = null;
            return;
        }
        windowAttempts--;
        if (windowAttempts <= 0 || rkEqualsLastWindow()) {
            // 窗口内最后一档也失败了：这首歌整体失败，计一次
            LxScriptStore.get(appCtx).noteResolveFailure(src);
            windowSource = null;
            windowFirstRk = null;
        }
    }

    private boolean rkEqualsLastWindow() {
        return windowFirstRk != null && pendingRequests.isEmpty();
    }

    private void safeDone(ResolveCallback cb, String url, String error) {
        if (cb != null) main.post(() -> cb.onResult(url, error));
    }

    private void failAllPending(String reason) {
        for (ResolveCallback cb : pendingRequests.values()) safeDone(cb, null, reason);
        pendingRequests.clear();
        if (windowSource != null) {
            // 脚本自毁/引擎重建：本窗口判定失败（撤卡计数 +1）
            LxScriptStore.get(appCtx).noteResolveFailure(windowSource);
            windowSource = null;
            windowFirstRk = null;
        }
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
        main.post(() -> {
            try {
                JSONObject opt = new JSONObject(optionsJson == null ? "{}" : optionsJson);
                String method = opt.optString("method", "get").toLowerCase();
                Log.d(TAG, "脚本HTTP: " + method + " " + url);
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
                        Log.d(TAG, "脚本HTTP回: " + response.code() + " " + url);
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
        main.post(() -> {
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
                    resp.put("raw", body == null ? "" : body); // 字符串近似（ndarray 语义的二进制缓冲，脚本极少读）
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
        main.post(() -> {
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
            // 洛雪语义：RSA_NO_PADDING（脚本侧用 128 字节前置零填充后传入）
            Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, pub);
            byte[] in = decodeArg(dataArg);
            if (in.length < 128) {
                byte[] padded = new byte[128];
                System.arraycopy(in, 0, padded, 128 - in.length, in.length);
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
            String m = mode == null ? "" : mode.toLowerCase(); // 形如 aes-128-ecb
            String algorithm = "AES";
            if (m.contains("-des-")) {
                algorithm = "DES";
            } else if (m.contains("des3") || m.contains("triple")) {
                algorithm = "DESede";
            }
            SecretKeySpec keySpec = new SecretKeySpec(key, algorithm);
            Cipher cipher;
            if (m.endsWith("cbc")) {
                byte[] iv = decodeArg(ivArg);
                if (iv == null) iv = new byte[8];
                cipher = Cipher.getInstance(
                        ("DESede".equals(algorithm) ? "DESede" : algorithm) + "/CBC/PKCS5Padding");
                cipher.init(opMode, keySpec, new IvParameterSpec(iv));
            } else {
                cipher = Cipher.getInstance(algorithm + "/ECB/PKCS5Padding");
                cipher.init(opMode, keySpec);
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
        try {
            java.util.zip.Inflater inf = new java.util.zip.Inflater(true); // raw deflate? 洛雪 zlib.inflate 处理 zlib 头
            inf.setInput(input);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && inf.needsInput()) break;
                bos.write(buf, 0, n);
            }
            inf.end();
            return bos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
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
            "function btoa(s){ var a = new Uint8Array(s.length); for(var i=0;i<s.length;i++) a[i]=s.charCodeAt(i)&0xff; var r = __LxBridge.call('b64encode', JSON.stringify([a])); try{ return r==null?'':String(r); }catch(e){ return ''; } }\n" +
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
            "globalThis.typeofCheck = function(){ return typeof globalThis.lx + '/' + typeof __LxBridge; };\n" +
            "// navigator/document/location 最小垫（脚本探测宿主环境用；QuickJS 无 DOM）\n" +
            "globalThis.navigator = { userAgent:'Mozilla/5.0 (Linux; Android) JingxinMusic/1.1 lx-quickjs' };\n" +
            "globalThis.location = { href:'about:blank', protocol:'https:' };\n" +
            "// 洛雪同款语义的最小近似：注册不立即执行（同步引擎无真定时器；超时兜底挂起，成功路径由 http 回调推进）\n" +
            "globalThis.setTimeout = function(fn, ms){ return 0; };\n" +
            "globalThis.setInterval = globalThis.setTimeout;\n" +
            "globalThis.clearTimeout = function(){}; globalThis.clearInterval = function(){};\n" +
            "})();\n";

}
