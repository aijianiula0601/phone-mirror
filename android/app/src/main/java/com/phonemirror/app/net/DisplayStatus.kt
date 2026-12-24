package com.phonemirror.app.net

/**
 * 屏幕当前允许的共享方式。mode 在协议中占一个字节，reason 是给电脑持续显示的原因。
 * 暂停时清掉旧画面。只读锁屏仅适用于系统没有设置凭据的普通锁屏。
 */
enum class DisplayStatus(val mode: Int, val reason: String) {
    LIVE(0, ""),
    WAITING_FRAME(1, "正在等待手机提供新画面"),
    SCREEN_OFF(1, "手机已熄屏，亮屏后自动恢复"),
    SECURE_LOCK(1, "手机已锁定，请在手机上解锁"),
    APP_LOCK(1, "锁屏界面不在本次共享应用范围内"),
    PRIVATE_APP(1, "当前应用受保护或未加入共享"),
    PASSWORD(1, "手机正在输入密码"),
    INSTALL(2, "安装和更新应用只能在手机上操作，退出后恢复电脑控制"),
    NO_ACCESS(1, "请在手机上打开「允许电脑操作」"),
    CAPTURE_FAILED(1, "系统暂未提供可共享画面，正在等待恢复"),
    READ_ONLY_LOCK(2, "手机已锁屏，仅显示系统允许共享的画面"),
}
