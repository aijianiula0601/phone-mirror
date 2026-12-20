package com.phonemirror.app.privacy

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.util.AppLog
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * 投屏时挡住不该给电脑看的应用。
 * 功能：只让用户选过的应用出现在电脑上。银行、信用卡、银联类应用一律挡住。
 * 注意：要靠辅助功能知道当前打开的是哪个应用。通知栏、键盘这类临时界面不会解除遮挡。
 */
object BankGuard {
    private val lock = Any()
    private var bankPackages = emptySet<String>()
    private var sharedPackages = emptySet<String>()
    /** true 表示这次共享整个屏幕，只挡银行应用。 */
    private var shareAll = false
    private var lastRealPackage = ""
    @Volatile private var hiding = false
    @Volatile private var hideBank = false
    @Volatile private var blackJpeg: ByteArray? = null

    /** 挡住或放开时通知投屏服务。参数 true 表示现在要挡住。 */
    @Volatile
    var onChanged: ((Boolean) -> Unit)? = null

    /**
     * 投屏开始时扫一遍手机上已安装的应用，记下哪些是银行相关。
     * 参数 context 用来读应用列表。扫完后按当前前台应用决定要不要挡住。
     */
    fun prepare(context: Context) {
        val found = linkedSetOf<String>()
        found.addAll(KNOWN_PACKAGES)
        try {
            val pm = context.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            for (info in apps) {
                val packageName = info.activityInfo?.packageName ?: continue
                val label = info.loadLabel(pm)?.toString().orEmpty()
                if (isBankPackage(packageName) || isBankLabel(label)) found.add(packageName)
            }
        } catch (error: Exception) {
            AppLog.error("扫描银行应用失败", error)
        }
        synchronized(lock) {
            bankPackages = found
            lastRealPackage = ""
        }
        AppLog.info("银行相关应用已记下 ${found.size} 个")
        syncFromAccessibility()
    }

    /**
     * 这次是不是共享整个屏幕。
     * 参数 all 为 true 时，除了银行应用，其它都能给电脑看。
     */
    fun setShareAll(all: Boolean) {
        synchronized(lock) {
            shareAll = all
        }
        AppLog.info(if (all) "这次共享整个屏幕" else "这次只共享选中的应用")
        syncFromAccessibility()
    }

    /**
     * 记下这次允许共享的应用。
     * 参数 packages 是用户勾选的包名。空的表示还没选，电脑上看不到任何应用。
     */
    fun setSharedApps(packages: Collection<String>) {
        val cleaned = packages.filter { it.isNotBlank() }.toCollection(linkedSetOf())
        synchronized(lock) {
            sharedPackages = cleaned
        }
        AppLog.info("这次共享 ${cleaned.size} 个应用")
        syncFromAccessibility()
    }

    /** 这次共享名单里的第一个应用，连上后用来打开给电脑看。没有就返回 null。 */
    fun firstShared(): String? = synchronized(lock) { sharedPackages.firstOrNull() }

    /**
     * 这个应用是不是银行相关，选应用时用来排除。
     * 参数 packageName 是包名，label 是应用名字。
     */
    fun looksLikeBank(packageName: String, label: String): Boolean {
        return isBankPackage(packageName) || isBankLabel(label)
    }

    /** 投屏结束时清掉状态，避免下次误挡。 */
    fun reset() {
        synchronized(lock) {
            lastRealPackage = ""
            sharedPackages = emptySet()
            shareAll = false
        }
        hideBank = false
        setHiding(false)
        onChanged = null
    }

    /**
     * 现在要不要挡住画面和操作。
     * 返回值 true 表示前台是银行应用，或者不是这次选中要共享的应用。
     * 共享整个屏幕时，只挡银行应用。每次现算，避免沿用上一次的挡住状态。
     */
    fun blocked(): Boolean {
        synchronized(lock) {
            val current = lastRealPackage
            if (current.isEmpty()) return hiding || !shareAll
            val bank = current in bankPackages || isBankPackage(current)
            hideBank = bank
            return bank || (!shareAll && current !in sharedPackages)
        }
    }

    /**
     * 给电脑看的全黑画面。
     * 返回值是一张很小的黑色 JPEG，电脑会把它铺满窗口。
     */
    fun blackJpeg(): ByteArray {
        blackJpeg?.let { return it }
        val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK)
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 60, stream)
        bitmap.recycle()
        val bytes = stream.toByteArray()
        blackJpeg = bytes
        return bytes
    }

    /** 电脑点到被挡住的应用时给它看的说明。 */
    fun refuseMessage(): String {
        return if (hideBank) {
            "手机正在使用银行相关应用，电脑上看不到，也不能操作。请在手机上退出后再继续"
        } else {
            "这个应用没有加入共享，电脑上看不到，也不能操作。请在手机上打开已选的应用"
        }
    }

    /**
     * 前台应用变了。
     * 参数 packageName 是刚出现在前台的包名。空的就忽略。
     */
    fun onForeground(packageName: String?) {
        val current = packageName?.trim().orEmpty()
        if (current.isEmpty()) return
        if (isTransient(current)) return
        val hide = synchronized(lock) {
            lastRealPackage = current
            val bank = current in bankPackages || isBankPackage(current)
            hideBank = bank
            bank || (!shareAll && current !in sharedPackages)
        }
        setHiding(hide)
    }

    /** 用辅助功能再读一次当前前台应用，防止漏掉窗口切换。 */
    fun syncFromAccessibility() {
        onForeground(MirrorAccessibilityService.foregroundPackage())
    }

    /** 挡住状态变了才通知外面。参数 hide 为 true 表示开始挡住。 */
    private fun setHiding(hide: Boolean) {
        if (hiding == hide) return
        hiding = hide
        AppLog.info(if (hide) "------------- 当前应用不能共享，挡住投屏 -------------" else "------------- 已回到共享应用，恢复投屏 -------------")
        onChanged?.invoke(hide)
    }

    /** 包名本身就能看出是银行、信用卡或银联。 */
    private fun isBankPackage(packageName: String): Boolean {
        if (packageName in KNOWN_PACKAGES) return true
        val lower = packageName.lowercase(Locale.US)
        return PACKAGE_MARKS.any { lower.contains(it) }
    }

    /** 应用名字里带银行、信用卡这些字，就当成银行相关。 */
    private fun isBankLabel(label: String): Boolean {
        if (label.isBlank()) return false
        val lower = label.lowercase(Locale.US)
        return LABEL_MARKS.any { lower.contains(it) }
    }

    /**
     * 通知栏、权限弹窗、输入法这些会盖在银行应用上面。
     * 它们出现时继续按刚才那个真正的应用判断，免得电脑突然看到银行画面。
     */
    private fun isTransient(packageName: String): Boolean {
        if (packageName in TRANSIENT_PACKAGES) return true
        val lower = packageName.lowercase(Locale.US)
        return lower.contains("inputmethod") || lower.contains("keyboard") || lower.contains("honeyboard")
    }

    /** 应用名字里出现这些字，就当成银行相关。 */
    private val LABEL_MARKS = listOf(
        "银行",
        "信用社",
        "农商",
        "农信",
        "村镇银行",
        "信用卡",
        "银联",
        "bank",
        "credit card",
        "工银",
        "融e行",
        "掌上生活",
        "买单吧",
        "动卡空间",
        "发现精彩",
        "全民生活",
        "浦大喜奔",
        "云闪付",
    )

    /** 包名里出现这些片段，就当成银行相关。 */
    private val PACKAGE_MARKS = listOf(
        "mobilebank",
        ".bank",
        "bank.",
        "bankcomm",
        "unionpay",
        "creditcard",
        "cibmb",
        "spdb",
        "cmbc",
        "cebbank",
        "ecitic",
        "pingan.bank",
        "bankabc",
        "chinamworld",
    )

    /** 这些界面盖上来时，不改变挡住还是放开。 */
    private val TRANSIENT_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.samsung.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.app.cocktailbarservice",
        "com.samsung.android.sidegesturepad",
    )

    /**
     * 常见银行、信用卡、银联应用的包名。
     * 有的名字里没有「银行」两个字，比如工银融e行，只能靠包名认。
     */
    private val KNOWN_PACKAGES = setOf(
        "com.icbc",
        "com.icbc.androidclient",
        "com.icbc.im",
        "com.chinamworld.main",
        "com.chinamworld.bocmbci",
        "com.android.bankabc",
        "com.bankcomm.Bankcomm",
        "com.bankcomm.maidanba",
        "cmb.pb",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "com.yitong.mbank.psbc",
        "com.psbc.citizencard",
        "cn.com.spdb.mobilebank.per",
        "com.spdbccc.app",
        "cn.com.cmbc.newmbank",
        "com.cmbc.creditcard",
        "com.cib.cibmb",
        "com.cib.xyk",
        "com.pingan.bank",
        "com.pingan.paces.ccms",
        "com.cebbank.mobile.cemb",
        "com.ebank.creditcard",
        "com.hxb.mobile.client",
        "com.cgbchina.xpt",
        "com.ecitic.bank.mobile",
        "com.citiccard.mobilebank",
        "com.hfbank.mobile",
        "cn.jsb.china",
        "com.nbbank",
        "cn.com.njcb.android.mobilebank",
        "com.bjbank.mobilebanking",
        "com.bankofbeijing.mobilebanking",
        "com.shengjingbank.mobile.cust",
        "com.csii.tianjin.mobilebank",
        "com.webank.wemoney",
        "com.mybank.android.phone",
        "com.unionpay",
        "com.unionpay.tsmservice",
        "com.android.bankabc.digitalwallet",
        "com.sdb.mobilebank",
        "com.czbank.mbank",
        "com.czbank.qymb",
        "com.bos.mobilebank",
        "cn.com.shbank.mper",
        "com.hzbank.mobilebank",
        "com.hzbank.perbank",
        "com.cbhb.mbank",
        "com.citic.jk.bank",
        "com.dlb.mobilebank",
        "com.csii.mobilebank",
        "com.iss.bank",
        "com.yitong.mbank",
        "com.csii.zybk.ui",
        "com.bankofchina.mobilebanking",
        "com.chinamworld.klb",
        "com.forms.mobilebank",
        "com.sunyard.mobilebank",
        "com.adbc.mobilebank",
        "com.cdb.mobilebank",
        "com.eximbank.mobile",
        "com.bochk.mobilebank",
        "com.hsbc.hsbchkmobilebanking",
        "com.hsbc.mobilebanking",
        "com.citibank.mobile",
        "com.sc.mobilebanking",
        "com.standardchartered.mobilebanking",
        "com.dbs.dbspaylah",
        "com.hangseng.rbmobile",
        "com.za.bank",
        "com.welab.bank",
        "com.livibank.hk",
        "com.mox.app",
        "com.fusionbank.mobile",
        "com.antbank.hk",
        "hk.com.hsbc.hsbchkmobilebanking",
    )
}
