package com.phonemirror.app.capture

/** 统一画面来源的生命周期。每个采集器负责释放对应的线程和系统资源。 */
interface ScreenCapturer {
    /** 首次启动或辅助功能重新绑定时调用。无参数，返回是否就绪，重复调用不能重建虚拟屏。 */
    fun start(): Boolean

    /** 屏幕尺寸、连接或隐私状态变化后重新检查采集条件。无参数、无返回值，可从任意线程调用。 */
    fun refresh()

    /** 停止接收画面并回收资源。无参数、无返回值，停止后不能再次启动。 */
    fun stop()
}
