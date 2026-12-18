package com.jingxin.jingxinmusic.util;

import android.app.ActivityManager;
import android.content.Context;
import android.util.Log;

/**
 * 设备档位：动态背景（烟雾/极光/星空/月夜/深海）按总内存分两档。
 *
 * 低端档（总内存 ≤ 3.5G，如 2.7G 车机）：帧率 20fps、小画布分频加大、fbm 减一层；
 * 其余：30fps 与原有画质。只降背景的成本，前景（歌词/频谱/封面）不变。
 */
public final class PerfProfile {

    private static final String TAG = "BackdropPerf";
    /** 低端阈值：总内存 ≤ 3.5G */
    private static final long LOW_MEM = 3584L * 1024 * 1024;

    private static int low = -1;

    private PerfProfile() {
    }

    /** 进程内首次构造背景时调用一次；失败按高端档处理 */
    public static synchronized void init(Context ctx) {
        if (low >= 0) return;
        long total = 0;
        try {
            ActivityManager am = (ActivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            total = mi.totalMem;
            low = (total > 0 && total <= LOW_MEM) || am.isLowRamDevice() ? 1 : 0;
        } catch (Throwable e) {
            low = 0;
        }
        Log.i(TAG, "lowEnd=" + (low == 1) + " totalMem=" + (total >> 20) + "MB");
    }

    public static boolean lowEnd() {
        return low == 1;
    }

    /** 帧间隔：低端 20fps，其余 30fps */
    public static int frameMs() {
        return lowEnd() ? 50 : 33;
    }

    /** 烟雾小画布分频：画布高 = 视口高 / div */
    public static int fogDiv() {
        return lowEnd() ? 10 : 8;
    }

    /** 极光小画布分频 */
    public static int polarDiv() {
        return lowEnd() ? 8 : 6;
    }

    /** 星空小画布分频：底色层结构与烟雾同源（同 4 次 fbm/像素），同档取值 */
    public static int starDiv() {
        return lowEnd() ? 10 : 8;
    }

    /** 月夜小画布分频：水面是场景主体，比烟雾/星空细一档（约 10 noise/px，低于两者的 20）；
     *  波纹门控按窗口等效像素高（画布高×div），小画布自动抹掉最细一级波 */
    public static int moonDiv() {
        return lowEnd() ? 8 : 6;
    }

    /** 深海小画布分频：逐像素三档角度噪声 + 一次 fbm（约 12 noise/px），比月夜略粗一档 */
    public static int deepDiv() {
        return lowEnd() ? 10 : 8;
    }

    /** fbm 层数：低端 4 层（最高一层振幅只剩 0.03，小画布放大后本就不可辨） */
    public static int fbmOctaves() {
        return lowEnd() ? 4 : 5;
    }
}
