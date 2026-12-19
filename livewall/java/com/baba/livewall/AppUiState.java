package com.baba.livewall;

/**
 * 主进程里"用户是不是正在看着本应用的界面"。
 *
 * AudioHostService 原来读进程 importance，悬浮球是 overlay 服务时会把
 * importance 抬到 FOREGROUND，导致桌面音频被误判成"打开了应用"而暂停。
 * 改为由 SettingsActivity 明确登记 onResume/onPause，宿主只认这一个事实。
 */
final class AppUiState {

    /*
     * 用“还活着的 Activity 数”而不是单个布尔值。
     * 设置页启动构图页时顺序是：构图页 onResume → 设置页 onStop；
     * 旧布尔会被设置页的 false 覆盖，导致构图页里 BGM 继续响。
     */
    private static volatile int resumedActivities = 0;

    private AppUiState() {
    }

    static synchronized void activityResumed() {
        resumedActivities++;
    }

    static synchronized void activityStopped() {
        if (resumedActivities > 0) resumedActivities--;
    }

    static boolean isSettingsVisible() {
        return resumedActivities > 0;
    }
}
