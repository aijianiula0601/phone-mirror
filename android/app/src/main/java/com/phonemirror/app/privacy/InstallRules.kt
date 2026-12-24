package com.phonemirror.app.privacy

/**
 * 识别需要在手机上完成的应用安装、更新和来源授权。无构造参数。
 * 优先使用系统登记的安装器和商店，厂商内置入口与应用内按钮作为补充。
 */
internal object InstallRules {
    private val stores = setOf(
        "com.android.vending", "com.sec.android.app.samsungapps", "com.samsung.android.app.omcagent",
        "com.huawei.appmarket", "com.hihonor.appmarket", "com.xiaomi.market", "com.xiaomi.mipicks",
        "com.oppo.market", "com.heytap.market", "com.bbk.appstore", "com.vivo.appstore",
        "com.meizu.mstore", "com.lenovo.leos.appstore", "com.tencent.android.qqdownloader",
        "com.qihoo.appstore", "com.baidu.appsearch", "org.fdroid.fdroid", "com.amazon.venezia",
        "com.sec.android.soagent", "com.wssyncmldm", "com.android.updater", "com.huawei.android.hwouc",
    )
    private val screens = listOf(
        "packageinstaller", "installstart", "installinstalling", "installstaging", "installconfirm",
        "manageexternalsources", "manageappexternalsources", "externalsourcesdetails", "installunknownapps",
        "appinstall", "installapk", "apkinstall", "appupdate", "appupgrade", "updateapp", "upgradeapp",
        "softwareupdate", "systemupdate", "versionupdate", "updatedialog", "upgradedialog",
    )
    private val actions = setOf(
        "安装", "立即安装", "继续安装", "确认安装", "允许安装", "仍要安装", "重新安装", "安装应用", "下载并安装",
        "更新", "立即更新", "全部更新", "更新全部", "更新应用", "软件更新", "检查更新", "下载更新", "确认更新",
        "升级", "立即升级", "全部升级", "一键升级", "检查升级", "版本升级", "允许来自此来源的应用",
        "允许来自此来源", "允许安装未知应用", "安裝", "立即安裝", "繼續安裝", "立即升級", "升級", "軟體更新",
        "install", "install now", "install anyway", "reinstall", "download and install", "install update",
        "update", "update now", "update all", "update app", "check for updates", "software update",
        "upgrade", "upgrade now", "allow from this source", "install unknown apps",
    )

    /** 参数 packageName 是当前包名，discovered 是系统解析出的安装入口。返回是否应整包只读，不按任意子串判断。 */
    fun isInstaller(packageName: String, discovered: Set<String> = emptySet()): Boolean =
        packageName in discovered || packageName in stores || packageName.endsWith(".packageinstaller")

    /** 参数 className 是窗口的实际类名。仅匹配该页面，不能因为某个设置页可安装就禁用整个设置应用。 */
    fun isInstallScreen(className: String): Boolean {
        val page = className.substringAfterLast('.').lowercase()
        return screens.any { page.contains(it) }
    }

    /** 参数 label 是可操作控件的完整标签。返回是否属于安装或更新操作，不匹配聊天消息中的关键词。 */
    fun isInstallAction(label: String): Boolean = label.length in 2..40 && label.trim().lowercase() in actions
}
