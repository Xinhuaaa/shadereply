package io.shadereply

import android.content.Context
import android.content.SharedPreferences

/**
 * QQ notification settings. Mirrors [WeChatConfig] for the options QQ can actually honour.
 *
 * The WeChat-only switches are intentionally absent: QQ has no sticker cache to wait for and no
 * WeChat voice-to-text service, so `wait_sticker` / `voice_text` would be dead toggles. Image
 * preview is the same story — QQ already ships `android.largeIcon` (the conversation avatar), but
 * there is no image-message preview implementation yet.
 *
 * [historyLimit] is QQ-only: the conversation notification keeps the last N messages, and QQ users
 * tend to want a different depth than WeChat's fixed seven.
 */
internal data class QQConfig(
    val enabled: Boolean = true,
    val bubbles: Boolean = true,
    val hideRead: Boolean = false,
    val clearHistory: Boolean = false,
    val historyLimit: Int = HISTORY_DEFAULT,
) {
    fun saveLocal(context: Context): Boolean = save(local(context))

    fun save(prefs: SharedPreferences): Boolean = prefs.edit()
        .putBoolean("enabled", enabled)
        .putBoolean("bubbles", bubbles)
        .putBoolean("hide_read", hideRead)
        .putBoolean("clear_history", clearHistory)
        .putInt("history_limit", historyLimit)
        .commit()

    companion object {
        const val GROUP = "qq_notifications"

        /** Message count kept in a conversation notification when nothing else is chosen. */
        const val HISTORY_DEFAULT = 7

        /** The counts offered by the settings screen; anything else falls back to the default. */
        val HISTORY_OPTIONS = intArrayOf(3, 5, 7, 10)

        fun local(context: Context): SharedPreferences =
            context.getSharedPreferences(GROUP, Context.MODE_PRIVATE)

        private val defaults = QQConfig()

        fun read(prefs: SharedPreferences) = QQConfig(
            prefs.getBoolean("enabled", defaults.enabled),
            prefs.getBoolean("bubbles", defaults.bubbles),
            prefs.getBoolean("hide_read", defaults.hideRead),
            prefs.getBoolean("clear_history", defaults.clearHistory),
            prefs.getInt("history_limit", defaults.historyLimit)
                .takeIf { it in HISTORY_OPTIONS } ?: defaults.historyLimit,
        )
    }
}
