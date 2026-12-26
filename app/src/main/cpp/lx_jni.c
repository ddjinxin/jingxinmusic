/**
 * 静心音乐 · 洛雪脚本引擎 QuickJS JNI 桥
 * 职责：单线程 JS 引擎宿主（脚本加载/inited 握手/request 分发/HTTP 桥/回调 Java）。
 * 设计约束：
 *  - 所有 JS 调用都在专用引擎线程（QuickJS 非线程安全）；
 *  - JS 通过注入的 lx 桥对象与 Java 双向通信：JS→Java 走 native 函数（post），
 *    Java→JS 走 JS_Eval（__lxDispatch / __lxInited 等全局函数）；
 *  - HTTP 请求由 Java 端（OkHttp）执行后异步回投结果，JS 侧用挂起回调衔接。
 */
#include <pthread.h>
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#include "quickjs/quickjs.h"

#define TAG "LxQuickJS"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
/* 逐请求/逐调用日志：Release 构建（-DNDEBUG）下整体关掉 */
#ifndef NDEBUG
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, TAG, __VA_ARGS__)
#else
#define LOGD(...) ((void) 0)
#endif

/** 引擎会话：互斥锁保护（引擎固定在专用线程调用，锁作双保险） */
typedef struct {
    pthread_mutex_t lock;
    JSRuntime *rt;
    JSContext *ctx;
    volatile int valid;
    volatile int interrupt; // 看门狗置位：JS 死循环时由中断回调终止执行
    jobject ref;       // GlobalRef：Java 端 LxQuickJsEngine（weak 不够，回调要长期持有）
    JavaVM *vm;
} Engine;

static JavaVM *g_vm = NULL;

/** QuickJS 中断回调：返回非 0 终止当前 JS 执行（抛 InternalError 而非崩溃） */
static int lx_interrupt_cb(JSRuntime *rt, void *opaque) {
    Engine *e = (Engine *) opaque;
    return e && e->interrupt;
}

/** JS 侧抛错的便捷封装（返回 JS_UNDEFINED 由调用方继续） */
static JSValue js_throw_str(JSContext *ctx, const char *msg) {
    return JS_ThrowTypeError(ctx, "%s", msg);
}

/** 取引擎指针（fastipc 对象私有槽） */
static Engine *engine_of(JSContext *ctx) {
    // 放在 runtime 关联数据，避免每次构造对象带槽
    return (Engine *) JS_GetRuntimeOpaque(JS_GetRuntime(ctx));
}

// ===== Java 回调快捷封装 =====

/** 调 Java：onJsPost(String action, String json) */
static void post_to_java(Engine *e, const char *action, const char *json) {
    LOGD("post_to_java action=%s valid=%d", action ? action : "null", e ? e->valid : -1);
    if (!e || !e->ref || !e->valid) return;
    JNIEnv *env = NULL;
    int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
        attached = 1;
    }
    jclass cls = (*env)->GetObjectClass(env, e->ref);
    jmethodID mid = (*env)->GetMethodID(env, cls, "onJsPost",
                                         "(Ljava/lang/String;Ljava/lang/String;)V");
    if (mid) {
        jstring ja = (*env)->NewStringUTF(env, action);
        jstring jj = (*env)->NewStringUTF(env, json);
        (*env)->CallVoidMethod(env, e->ref, mid, ja, jj);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, cls);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

/** 同步调 Java：String onJsCall(String method, String argJson) → String（null 透传 undefined） */
static JSValue js_call_sync(JSContext *ctx, JSValueConst this_val,
                            int argc, JSValueConst *argv);

static char *call_to_java_sync(Engine *e, const char *method, const char *arg) {
    if (!e || !e->ref || !e->valid) return NULL;
    JNIEnv *env = NULL;
    int attached = 0;
    if ((*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
        attached = 1;
    }
    char *result = NULL;
    jclass cls = (*env)->GetObjectClass(env, e->ref);
    jmethodID mid = (*env)->GetMethodID(env, cls, "onJsCall",
                                         "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    if (mid) {
        jstring jm = (*env)->NewStringUTF(env, method);
        jstring ja = arg ? (*env)->NewStringUTF(env, arg) : NULL;
        jstring jr = (jstring) (*env)->CallObjectMethod(env, e->ref, mid, jm, ja);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            result = NULL;
        } else if (jr) {
            const char *c = (*env)->GetStringUTFChars(env, jr, NULL);
            if (c) {
                result = strdup(c);
                (*env)->ReleaseStringUTFChars(env, jr, c);
            }
        }
        if (jr) (*env)->DeleteLocalRef(env, jr);
        if (ja) (*env)->DeleteLocalRef(env, ja);
        (*env)->DeleteLocalRef(env, jm);
    }
    (*env)->DeleteLocalRef(env, cls);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
    return result;
}

// ===== lx 协议桥（JS 全局对象 lx）=====

/** lx.utils.buffer.from / bufToString / crypto 垫片不在此层 —— 由 Java 预置 JS 基础库实现 */

/** lx_core.post(action, jsonStr)：JS→Java 唯一通道 */
static JSValue js_post(JSContext *ctx, JSValueConst this_val,
                       int argc, JSValueConst *argv) {
    Engine *e = engine_of(ctx);
    LOGD("js_post enter argc=%d", argc);
    if (e && argc >= 2 && JS_IsString(argv[0]) && JS_IsString(argv[1])) {
        const char *a = JS_ToCString(ctx, argv[0]);
        const char *d = JS_ToCString(ctx, argv[1]);
        if (a && d) {
            post_to_java(e, a, d);
            // 日志/控制台类 action 只在调试包贴到 logcat，便于现场排查
            if (strcmp(a, "console") == 0 || strcmp(a, "scriptCrash") == 0) {
                LOGD("[js] %s %.400s", a, d);
            }
        }
        JS_FreeCString(ctx, a);
        JS_FreeCString(ctx, d);
    }
    return JS_UNDEFINED;
}

/** __LxBridge.call(method, argJson)：同步取值（crypto/base64/http 入队） */
static JSValue js_call_sync(JSContext *ctx, JSValueConst this_val,
                            int argc, JSValueConst *argv) {
    Engine *e = engine_of(ctx);
    if (e && argc >= 1 && JS_IsString(argv[0])) {
        const char *m = JS_ToCString(ctx, argv[0]);
        const char *a = argc >= 2 && JS_IsString(argv[1]) ? JS_ToCString(ctx, argv[1]) : NULL;
        LOGD("native call: %s %.200s", m, a ? a : "");
        char *r = call_to_java_sync(e, m, a);
        JS_FreeCString(ctx, m);
        JS_FreeCString(ctx, a);
        if (r) {
            JSValue v = JS_NewString(ctx, r);
            free(r);
            return v;
        }
        return JS_UNDEFINED;
    }
    return js_throw_str(ctx, "call(method, arg) 参数错误");
}

/** setTimeout 垫片（Java 端立即返回"1"，JS 侧直接同步触发回调） */
static JSValue js_set_timeout(JSContext *ctx, JSValueConst this_val,
                              int argc, JSValueConst *argv) {
    // 同步模型：不真等；由 JS 层决定是否跑回调（PROTOCOL_JS 已处理）
    return JS_NewInt32(ctx, 1);
}

static const JSCFunctionListEntry lx_core_funcs[] = {
        JS_CFUNC_DEF("post", 2, js_post),
        JS_CFUNC_DEF("call", 2, js_call_sync),
        JS_CFUNC_DEF("setTimeout", 1, js_set_timeout),
};

/** 在 ctx 上构建全局桥：__LxBridge.post/call/setTimeout 平铺挂函数（JS 侧同路径调用） */
static int install_bridge(Engine *e) {
    JSContext *ctx = e->ctx;
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue bridge = JS_NewObject(ctx);
    JS_SetPropertyFunctionList(ctx, bridge, lx_core_funcs, 3);
    JS_SetPropertyStr(ctx, global, "__LxBridge", bridge);
    JS_FreeValue(ctx, global);
    LOGD("bridge installed");
    return 0;
}

// ===== 引擎生命周期 =====

static void *worker_nothing(void *arg) { return NULL; }  // 引擎在调用线程使用，占位

static Engine *engine_new(JNIEnv *env, jobject javaRef) {
    Engine *e = calloc(1, sizeof(Engine));
    pthread_mutex_init(&e->lock, NULL);
    e->rt = JS_NewRuntime();
    if (!e->rt) { free(e); return NULL; }
    // 内存上限：32MB（脚本隔离与防失控；QuickJS 抛 OOM 异常优雅失败）
    JS_SetMemoryLimit(e->rt, 32L * 1024 * 1024);
    // 栈上限 1MB（混淆脚本递归改写产物可能偏深）
    JS_SetMaxStackSize(e->rt, 1024 * 1024);
    e->ctx = JS_NewContext(e->rt);
    if (!e->ctx) { JS_FreeRuntime(e->rt); free(e); return NULL; }
    JS_SetRuntimeOpaque(e->rt, e);
    e->valid = 1;
    e->interrupt = 0;
    e->ref = (*env)->NewGlobalRef(env, javaRef);
    e->vm = g_vm;
    // CPU 看门狗：内存/栈上限拦不了死循环，中断处理器能优雅终止 JS 执行
    JS_SetInterruptHandler(e->rt, lx_interrupt_cb, e);
    install_bridge(e);
    return e;
}

static void engine_free(Engine *e, JNIEnv *env) {
    if (!e) return;
    pthread_mutex_lock(&e->lock);
    e->valid = 0;
    if (e->ctx) JS_FreeContext(e->ctx);
    if (e->rt) JS_FreeRuntime(e->rt);
    if (e->ref && env) (*env)->DeleteGlobalRef(env, e->ref);
    pthread_mutex_unlock(&e->lock);
    pthread_mutex_destroy(&e->lock);
    free(e);
}

/** 微任务泵：执行 Promise/async 挂起的 job 直到队列空（上限防失控） */
static void pump_jobs(JSContext *ctx) {
    int executed = 0;
    while (executed < 10000) {
        JSContext *ctx1 = ctx;
        int done = JS_ExecutePendingJob(JS_GetRuntime(ctx), &ctx1);
        if (done <= 0) break;
        executed++;
    }
}

// ===== JNI 导出 =====

/** 引擎构造：nativeNew(Object javaCallback) → long */
JNIEXPORT jlong JNICALL
Java_com_jingxin_jingxinmusic_lx_LxQuickJs_nativeNew(JNIEnv *env, jobject thiz) {
    Engine *e = engine_new(env, thiz);
    return (jlong) (intptr_t) e;
}

/** 引擎销毁 */
JNIEXPORT void JNICALL
Java_com_jingxin_jingxinmusic_lx_LxQuickJs_nativeDestroy(JNIEnv *env, jobject thiz,
                                                         jlong handle) {
    engine_free((Engine *) (intptr_t) handle, env);
}

/** 执行 JS 源码（整段脚本或后续注入片段）。出错时可选返回错误信息 */
JNIEXPORT jstring JNICALL
Java_com_jingxin_jingxinmusic_lx_LxQuickJs_nativeEval(JNIEnv *env, jobject thiz,
                                                      jlong handle, jstring src) {
    Engine *e = (Engine *) (intptr_t) handle;
    if (!e || !e->valid) return NULL;
    const char *code = (*env)->GetStringUTFChars(env, src, NULL);
    if (!code) return NULL;
    jstring result = NULL;
    pthread_mutex_lock(&e->lock);
    if (e->valid) {
        e->interrupt = 0; // 清理上一次可能残留的中断标记
        JSValue v = JS_Eval(e->ctx, code, strlen(code), "<lx-script>",
                            JS_EVAL_TYPE_GLOBAL);
        if (JS_IsException(v)) {
            JSValue exc = JS_GetException(e->ctx);
            const char *msg = NULL;
            if (JS_IsError(e->ctx, exc)) {
                JSValue stack = JS_GetPropertyStr(e->ctx, exc, "stack");
                const char *s = JS_ToCString(e->ctx, stack);
                msg = JS_ToCString(e->ctx, exc);
                if (s) LOGW("eval异常栈: %s", s);
                JS_FreeCString(e->ctx, s);
                JS_FreeValue(e->ctx, stack);
            }
            result = (*env)->NewStringUTF(env, msg ? msg : "script error");
            if (msg) JS_FreeCString(e->ctx, msg);
            JS_FreeValue(e->ctx, exc);
        } else {
            result = NULL; // 正常
        }
        JS_FreeValue(e->ctx, v);
        pump_jobs(e->ctx); // async 脚本顶部 await 链续跑
    }
    pthread_mutex_unlock(&e->lock);
    (*env)->ReleaseStringUTFChars(env, src, code);
    return result;
}

/** 调用全局函数（单参 JSON 字符串），返回其结果（stringified） */
JNIEXPORT jstring JNICALL
Java_com_jingxin_jingxinmusic_lx_LxQuickJs_nativeCallGlobal2(JNIEnv *env, jobject thiz,
                                                             jlong handle, jstring func,
                                                             jstring arg1, jstring arg2) {
    Engine *e = (Engine *) (intptr_t) handle;
    if (!e || !e->valid) return NULL;
    const char *fname = (*env)->GetStringUTFChars(env, func, NULL);
    const char *arg = arg1 ? (*env)->GetStringUTFChars(env, arg1, NULL) : NULL;
    const char *arg2c = arg2 ? (*env)->GetStringUTFChars(env, arg2, NULL) : NULL;
    jstring result = NULL;
    pthread_mutex_lock(&e->lock);
    if (e->valid) {
        e->interrupt = 0; // 清理上一次可能残留的中断标记
        JSValue global = JS_GetGlobalObject(e->ctx);
        JSValue fn = JS_GetPropertyStr(e->ctx, global, fname);
        if (JS_IsFunction(e->ctx, fn)) {
            JSValue s1 = arg ? JS_NewString(e->ctx, arg) : JS_UNDEFINED;
            JSValue s2 = arg2c ? JS_NewString(e->ctx, arg2c) : JS_UNDEFINED;
            JSValueConst argv[2] = {s1, s2};
            JSValue ret = JS_Call(e->ctx, fn, JS_UNDEFINED, 2, argv);
            if (JS_IsException(ret)) {
                JSValue exc = JS_GetException(e->ctx);
                const char *msg = NULL;
                if (JS_IsError(e->ctx, exc)) msg = JS_ToCString(e->ctx, exc);
                result = (*env)->NewStringUTF(env, msg ? msg : "call error");
                if (msg) JS_FreeCString(e->ctx, msg);
                JS_FreeValue(e->ctx, exc);
            } else {
                // stringified 返回；undefined → null
                if (!JS_IsUndefined(ret) && !JS_IsNull(ret)) {
                    JSValue s = JS_JSONStringify(e->ctx, ret, JS_UNDEFINED, JS_UNDEFINED);
                    if (JS_IsString(s)) {
                        const char *c = JS_ToCString(e->ctx, s);
                        if (c) result = (*env)->NewStringUTF(env, c);
                        JS_FreeCString(e->ctx, c);
                    } else {
                        JS_FreeValue(e->ctx, JS_GetException(e->ctx)); // 吞循环引用 stringify 异常
                    }
                    JS_FreeValue(e->ctx, s);
                }
            }
            JS_FreeValue(e->ctx, ret);
            JS_FreeValue(e->ctx, s1);
            JS_FreeValue(e->ctx, s2);
        } else {
            result = (*env)->NewStringUTF(env, "no such function");
        }
        JS_FreeValue(e->ctx, fn);
        JS_FreeValue(e->ctx, global);
        pump_jobs(e->ctx); // handler 返回 promise：job 执行推进解析链
    }
    pthread_mutex_unlock(&e->lock);
    (*env)->ReleaseStringUTFChars(env, func, fname);
    if (arg && arg1) (*env)->ReleaseStringUTFChars(env, arg1, arg);
    if (arg2c && arg2) (*env)->ReleaseStringUTFChars(env, arg2, arg2c);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_jingxin_jingxinmusic_lx_LxQuickJs_nativeCallGlobal3(JNIEnv *env, jobject thiz,
                                                             jlong handle, jstring func,
                                                             jstring arg1, jstring arg2, jstring arg3) {
    Engine *e = (Engine *) (intptr_t) handle;
    if (!e || !e->valid) return NULL;
    const char *fname = (*env)->GetStringUTFChars(env, func, NULL);
    const char *a1 = arg1 ? (*env)->GetStringUTFChars(env, arg1, NULL) : NULL;
    const char *a2 = arg2 ? (*env)->GetStringUTFChars(env, arg2, NULL) : NULL;
    const char *a3 = arg3 ? (*env)->GetStringUTFChars(env, arg3, NULL) : NULL;
    jstring result = NULL;
    pthread_mutex_lock(&e->lock);
    if (e->valid) {
        e->interrupt = 0; // 清理上一次可能残留的中断标记
        JSValue global = JS_GetGlobalObject(e->ctx);
        JSValue fn = JS_GetPropertyStr(e->ctx, global, fname);
        if (JS_IsFunction(e->ctx, fn)) {
            JSValue v1 = a1 ? JS_NewString(e->ctx, a1) : JS_UNDEFINED;
            JSValue v2 = a2 ? JS_NewString(e->ctx, a2) : JS_UNDEFINED;
            JSValue v3 = a3 ? JS_NewString(e->ctx, a3) : JS_UNDEFINED;
            JSValueConst argv[3] = {v1, v2, v3};
            // 固定 3 位传参（null 位以 undefined 占位，避免位置错乱）
            JSValue ret = JS_Call(e->ctx, fn, JS_UNDEFINED, 3, argv);
            // JS_Call 抛异常返回的是 JS_EXCEPTION 而非 Error 对象，必须用 JS_IsException 判定
            if (JS_IsException(ret)) {
                JSValue exc = JS_GetException(e->ctx);
                const char *msg = NULL;
                if (JS_IsError(e->ctx, exc)) msg = JS_ToCString(e->ctx, exc);
                result = (*env)->NewStringUTF(env, msg ? msg : "call error");
                if (msg) JS_FreeCString(e->ctx, msg);
                JS_FreeValue(e->ctx, exc);
            } else if (!JS_IsUndefined(ret) && !JS_IsNull(ret)) {
                JSValue sv = JS_JSONStringify(e->ctx, ret, JS_UNDEFINED, JS_UNDEFINED);
                if (JS_IsString(sv)) {
                    const char *c = JS_ToCString(e->ctx, sv);
                    if (c) result = (*env)->NewStringUTF(env, c);
                    JS_FreeCString(e->ctx, c);
                } else {
                    JS_FreeValue(e->ctx, JS_GetException(e->ctx));
                }
                JS_FreeValue(e->ctx, sv);
            }
            JS_FreeValue(e->ctx, ret);
            JS_FreeValue(e->ctx, v1);
            JS_FreeValue(e->ctx, v2);
            JS_FreeValue(e->ctx, v3);
        } else {
            result = (*env)->NewStringUTF(env, "err:no such function");
        }
        JS_FreeValue(e->ctx, fn);
        JS_FreeValue(e->ctx, global);
        pump_jobs(e->ctx);
    }
    pthread_mutex_unlock(&e->lock);
    (*env)->ReleaseStringUTFChars(env, func, fname);
    if (a1 && arg1) (*env)->ReleaseStringUTFChars(env, arg1, a1);
    if (a2 && arg2) (*env)->ReleaseStringUTFChars(env, arg2, a2);
    if (a3 && arg3) (*env)->ReleaseStringUTFChars(env, arg3, a3);
    return result;
}

jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

/** 由 Java 看门狗调用：置中断标记，下一次解释器检查点终止 JS 执行 */
JNIEXPORT void JNICALL
Java_com_jingxin_jingxinmusic_lx_LxQuickJs_nativeInterrupt(JNIEnv *env, jobject thiz,
                                                           jlong handle) {
    Engine *e = (Engine *) (intptr_t) handle;
    if (e) e->interrupt = 1;
}
