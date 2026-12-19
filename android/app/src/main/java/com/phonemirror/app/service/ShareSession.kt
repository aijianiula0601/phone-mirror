package com.phonemirror.app.service

/**
 * 这一次投屏要共享什么。
 * 功能：在弹出系统录屏确认前后记住选择。页面被系统回收再回来时，也不会把「共享整个屏幕」弄丢。
 * 注意：只存在内存里。投屏开始后由服务自己保存，这里可以清掉。
 */
object ShareSession {
    /** true 表示共享整个屏幕。 */
    @Volatile
    var shareAll: Boolean = false

    /** 共享某些应用时勾上的包名。共享整个屏幕时是空的。 */
    @Volatile
    var packages: ArrayList<String> = arrayListOf()

    /** 记下共享整个屏幕。 */
    fun chooseAll() {
        shareAll = true
        packages = arrayListOf()
    }

    /**
     * 记下要共享的应用。
     * 参数 selected 是用户勾上的包名。
     */
    fun chooseApps(selected: ArrayList<String>) {
        shareAll = false
        packages = ArrayList(selected)
    }
}
