package com.jingxin.jingxinmusic.lx;

import android.util.Log;

/**
 * QuickJS 引擎 JNI 封装。
 * 洛雪脚本执行载体：替代旧 WebView 沙箱（Chrome 61 语法兼容泥潭）。
 * 官方插件用现代 ES 语法/接口（?.、??、Promise.any 等），QuickJS ES2023 原生支持，零改写。
 * 线程模型：引擎非线程安全，所有 JS 调用固定在 LxScriptRuntime 的引擎线程；
 * 每次 eval/callGlobal 挂主线程看门狗，超时置中断标记（拦脚本死循环卡死引擎线程）。
 */
final class LxQuickJs {

    private static final String TAG = "LxQuickJS";
    /** 单次 JS 调用看门狗：超过则中断（正常解析均在百毫秒级） */
    private static final long INTERRUPT_AFTER_MS = 20_000;

    static {
        System.loadLibrary("lxquickjs");
    }

    /** 引擎句柄：volatile + 非 private 句柄统一由本字段管理（看门狗跨线程读取） */
    private volatile long handle;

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
    /** 看门狗在主线程置位：引擎线程死循环时还有别的线程能拉闸 */
    private final android.os.Handler watchdog =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable interruptTask;

    LxQuickJs(Listener listener) {
        this.listener = listener;
        this.handle = nativeNew();
        final LxQuickJs self = this;
        this.interruptTask = () -> {
            long cur = self.handle;
            if (cur != 0) {
                nativeInterrupt(cur);
                Log.w(TAG, "JS 执行超时 " + INTERRUPT_AFTER_MS + "ms，已中断");
            }
        };
    }

    boolean isAlive() {
        return handle != 0;
    }

    /**
     * 执行整段 JS 源码。返回 null=成功；否则为错误信息。
     */
    String eval(String source) {
        if (handle == 0) return "engine dead";
        watchdog.postDelayed(interruptTask, INTERRUPT_AFTER_MS);
        try {
            return nativeEval(handle, source);
        } finally {
            watchdog.removeCallbacks(interruptTask);
        }
    }

    /** 双字符串参数版（__lxCall(rk,payloadJson)/__lxHttpBack(rk,err,respJson) 用） */
    String callGlobal2(String funcName, String a1, String a2) {
        if (handle == 0) return "err:engine dead";
        watchdog.postDelayed(interruptTask, INTERRUPT_AFTER_MS);
        try {
            String r = nativeCallGlobal2(handle, funcName, a1, a2);
            return r == null ? null : r;
        } finally {
            watchdog.removeCallbacks(interruptTask);
        }
    }

    String callGlobal(String funcName, String jsonArg) {
        if (handle == 0) return "err:engine dead";
        return callGlobal3(funcName, jsonArg, null, null);
    }

    String callGlobal3(String funcName, String a1, String a2, String a3) {
        if (handle == 0) return "err:engine dead";
        watchdog.postDelayed(interruptTask, INTERRUPT_AFTER_MS);
        try {
            return nativeCallGlobal3(handle, funcName, a1, a2, a3);
        } finally {
            watchdog.removeCallbacks(interruptTask);
        }
    }

    void destroy() {
        if (handle != 0) {
            watchdog.removeCallbacks(interruptTask);
            nativeInterrupt(handle); // 引擎释放阶段可能仍卡在 JS 回调，置中断防止销毁线程被拖死
            nativeDestroy(handle);
            handle = 0;
        }
    }

    private native long nativeNew();

    private native void nativeDestroy(long h);

    private native String nativeEval(long h, String src);

    private native String nativeCallGlobal2(long h, String func, String a1, String a2);

    private native String nativeCallGlobal3(long h, String func, String a1, String a2, String a3);

    private native void nativeInterrupt(long h);
}
