package com.phonemirror.app.privacy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证安装和更新的远控限制。无构造参数，直接传入包名、类名和按钮文字，不访问设备。 */
class InstallRulesTest {
    /** 无参数、无返回值。系统安装器和商店交给手机操作，普通设置和权限页面不能按整包拦截。 */
    @Test fun identifiesInstallersAndStoresByPackage() {
        for (name in listOf("com.android.packageinstaller", "com.google.android.packageinstaller", "com.android.vending", "com.sec.android.app.samsungapps")) {
            assertTrue(name, InstallRules.isInstaller(name))
        }
        for (name in listOf("com.android.settings", "com.android.permissioncontroller", "com.tencent.mm")) {
            assertFalse(name, InstallRules.isInstaller(name))
        }
    }

    /** 无参数、无返回值。动态发现的商店只匹配完整包名，避免影响同名前缀的应用。 */
    @Test fun matchesOnlyDiscoveredPackages() {
        val store = "com.example.catalog"
        assertFalse(InstallRules.isInstaller(store))
        assertTrue(InstallRules.isInstaller(store, setOf(store)))
        assertFalse(InstallRules.isInstaller("$store.reader", setOf(store)))
    }

    /** 无参数、无返回值。区分安装和版本更新页面、普通设置页面及修改个人资料页面。 */
    @Test fun distinguishesInstallScreensFromOtherSettings() {
        assertTrue(InstallRules.isInstallScreen("com.android.packageinstaller.PackageInstallerActivity"))
        assertTrue(InstallRules.isInstallScreen("com.android.settings.Settings\$ManageExternalSourcesActivity"))
        assertTrue(InstallRules.isInstallScreen("com.example.app.AppUpdateActivity"))
        assertFalse(InstallRules.isInstallScreen("com.android.settings.Settings"))
        assertFalse(InstallRules.isInstallScreen("com.example.contacts.UpdateProfileActivity"))
    }

    /** 无参数、无返回值。只按完整操作名称判断，不能因为聊天正文或说明里提到更新就禁止操作。 */
    @Test fun matchesActionLabelsWithoutMatchingSentences() {
        for (label in listOf("立即更新", "安装", "Update all", "Install", "更新", "升级", "软件更新", "允许来自此来源的应用")) {
            assertTrue(label, InstallRules.isInstallAction(label))
        }
        for (label in listOf("更新资料", "安装说明", "你安装好了吗？", "Please update your profile", "")) {
            assertFalse(label, InstallRules.isInstallAction(label))
        }
    }
}
