package com.jingxin.jingxinmusic.lx;

import android.util.Log;

/**
 * QuickJS 引擎 JNI 封装。
 * 洛雪脚本执行载体：替代旧 WebView 沙箱（Chrome 61 语法兼容泥潭）。
 * 官方插件用现代 ES 语法/接口（?.、??、Promise.any 等），QuickJS ES2023 原生支持，零改写。
 * 线程模型：引擎非线程安全，native 层互斥锁保护；JS→Java 回调（onJsPost）可能来自任意
 * 持锁调用的线程，Java 侧统一投主线程处理。
 */
final class LxQuickJs {

    private static final String TAG = "LxQuickJS";

    static {
        System.loadLibrary("lxquickjs");
    }

    private long handle;

    /** JS→Java 异步消息（协议事件：console/inited/response/...），native 持锁线程调用 */
    @SuppressWarnings("unused")
    public void onJsPost(String action, String json) {
        if (listener != null) listener.onPost(action, json);
    }

    /** JS→Java 同步调用（服务原语：http/md5/aes/b64/...），在 JS 执行线程内联调用 */
    @SuppressWarnings("unused")
    public String onJsCall(String method, String argJson) {
        return listener != null ? listener.onCall(method, argJson) : null;
    }

    interface Listener {
        void onPost(String action, String json);

        String onCall(String method, String argJson);
    }

    private final Listener listener;

    LxQuickJs(Listener listener) {
        this.listener = listener;
        this.handle = nativeNew();
    }

    boolean isAlive() {
        return handle != 0;
    }

    /**
     * 执行整段 JS 源码。返回 null=成功；否则为错误信息。
     */
    String eval(String source) {
        if (handle == 0) return "engine dead";
        return nativeEval(handle, source);
    }

    /**
     * 调全局函数（单参：JSON 字符串）。返回值为函数返回值 JSON 序列化；
     * 以 "err:" 开头表示调用失败。
     */
    /** 双字符串参数版（__lxCall(rk,payloadJson)/__lxHttpBack(rk,err,respJson) 用） */
    String callGlobal2(String funcName, String a1, String a2) {
        if (handle == 0) return "err:engine dead";
        String r = nativeCallGlobal2(handle, funcName, a1, a2);
        return r == null ? null : r;
    }

    String callGlobal(String funcName, String jsonArg) {
        if (handle == 0) return "err:engine dead";
        return callGlobal3(funcName, jsonArg, null, null);
    }

    String callGlobal3(String funcName, String a1, String a2, String a3) {
        if (handle == 0) return "err:engine dead";
        return nativeCallGlobal3(handle, funcName, a1, a2, a3);
    }

    void destroy() {
        if (handle != 0) {
            nativeDestroy(handle);
            handle = 0;
        }
    }

    private native long nativeNew();

    private native void nativeDestroy(long h);

    private native String nativeEval(long h, String src);

    private native String nativeCallGlobal(long h, String func, String jsonArg);

    private native String nativeCallGlobal2(long h, String func, String a1, String a2);

    private native String nativeCallGlobal3(long h, String func, String a1, String a2, String a3);

    static {
        // 类加载即触发 static 初始化（loadLibrary）
    }
}
