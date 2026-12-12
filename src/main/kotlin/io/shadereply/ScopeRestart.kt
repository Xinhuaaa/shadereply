package io.shadereply

internal data class ScopeRestart(
    val systemUi: Boolean,
    val weChat: Boolean,
    val qq: Boolean = false,
) {
    val hasTargets get() = systemUi || weChat || qq

    fun description(): String = buildList {
        if (systemUi) add("系统界面")
        if (weChat) add("微信")
        if (qq) add("QQ")
    }.joinToString("、")

    fun run(userId: Int): String {
        val results = mutableListOf<String>()
        if (systemUi) {
            when (SystemUiRestart.run()) {
                0 -> results += "系统界面已重启"
                4 -> results += "系统界面正在恢复"
                77 -> return "请在 Root 管理器中允许通知快捷回复"
                124 -> return "等待 Root 授权超时"
                else -> results += "系统界面重启失败"
            }
        }
        if (weChat) {
            results += restart(
                userId, "微信", WeChatNotifications.PACKAGE, "${WeChatNotifications.PACKAGE}/.ui.LauncherUI",
            )
        }
        if (qq) {
            results += restart(
                userId, "QQ", QQNotifications.PACKAGE, "${QQNotifications.PACKAGE}/.activity.SplashActivity",
            )
        }
        return results.joinToString("，")
    }

    private fun restart(userId: Int, label: String, packageName: String, component: String): String {
        // stop-app lets Android start the app again without setting the force-stopped flag.
        val restart = RootCommand.run(
            "am stop-app --user $userId $packageName >/dev/null && " +
                "am start --user $userId -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -n $component >/dev/null",
        )
        return when (restart.status()) {
            0 -> "$label 已重新打开"
            77 -> "请在 Root 管理器中允许通知快捷回复"
            124 -> "等待$label 启动超时"
            else -> "$label 重启失败"
        }
    }
}
