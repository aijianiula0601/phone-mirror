# 安装和更新保护测试

在 `android` 目录运行 `./gradlew :app:testDebugUnitTest --tests '*InstallRulesTest'`，无需连接手机。

检查系统安装器、应用商店、安装页面和中英文操作按钮的识别，也检查普通设置、聊天消息和「更新资料」等操作不会被误拦。
