package io.shadereply

import android.content.Context
import android.content.SharedPreferences

internal data class WeChatConfig(
    val enabled: Boolean = true,
    val bubbles: Boolean = true,
    val hideRead: Boolean = false,
    val clearHistory: Boolean = false,
    val imageMode: Int = IMAGE_THUMB,
    val waitSticker: Boolean = true,
    val voiceText: Boolean = true,
    val closeAfterReply: Boolean = true,
    val keepReplyHistory: Boolean = true,
    val historyLimit: Int = DEFAULT_HISTORY_LIMIT,
) {
    fun saveLocal(context: Context) = edit(local(context)).apply()

    fun save(prefs: SharedPreferences): Boolean = edit(prefs).commit()

    private fun edit(prefs: SharedPreferences) = prefs.edit()
        .putBoolean("enabled", enabled)
        .putBoolean("bubbles", bubbles)
        .putBoolean("hide_read", hideRead)
        .putBoolean("clear_history", clearHistory)
        .putInt("image_mode", imageMode)
        .putBoolean("wait_sticker", waitSticker)
        .putBoolean("voice_text", voiceText)
        .putBoolean("close_after_reply", closeAfterReply)
        .putBoolean("keep_reply_history", keepReplyHistory)
        .putInt("history_limit", historyLimit.coerceIn(MIN_HISTORY_LIMIT, MAX_HISTORY_LIMIT))

    companion object {
        const val GROUP = "wechat_notifications"
        const val IMAGE_OFF = 0
        const val IMAGE_THUMB = 1
        const val IMAGE_LARGE = 2
        const val MIN_HISTORY_LIMIT = 1
        const val MAX_HISTORY_LIMIT = 20
        const val DEFAULT_HISTORY_LIMIT = 7

        fun local(context: Context): SharedPreferences =
            context.getSharedPreferences(GROUP, Context.MODE_PRIVATE)

        private val defaults = WeChatConfig()

        fun read(prefs: SharedPreferences) = WeChatConfig(
            prefs.getBoolean("enabled", defaults.enabled),
            prefs.getBoolean("bubbles", defaults.bubbles),
            prefs.getBoolean("hide_read", defaults.hideRead),
            prefs.getBoolean("clear_history", defaults.clearHistory),
            prefs.getInt("image_mode", defaults.imageMode).coerceIn(IMAGE_OFF, IMAGE_LARGE),
            prefs.getBoolean("wait_sticker", defaults.waitSticker),
            prefs.getBoolean("voice_text", defaults.voiceText),
            prefs.getBoolean("close_after_reply", defaults.closeAfterReply),
            prefs.getBoolean("keep_reply_history", defaults.keepReplyHistory),
            prefs.getInt("history_limit", defaults.historyLimit).coerceIn(MIN_HISTORY_LIMIT, MAX_HISTORY_LIMIT),
        )
    }
}
