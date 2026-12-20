package io.shadereply

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.UUID

internal object TestNotification {
    private const val CHANNEL = "test_notification"
    private const val SHORTCUT_ID = "shadereply.test_group"
    private const val ID = 1
    const val REPLY = "io.shadereply.TEST_NOTIFICATION_REPLY"
    const val TEXT = "text"
    private val self = Person.Builder().setName("我").build()

    private fun groupAvatarBitmap(): Bitmap {
        val size = 192
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.parseColor("#DDDFE2"))
        val colors = intArrayOf(
            Color.parseColor("#4A90E2"), Color.parseColor("#50C878"), Color.parseColor("#F5A623"),
            Color.parseColor("#E57373"), Color.parseColor("#9575CD"), Color.parseColor("#4DD0E1"),
            Color.parseColor("#81C784"), Color.parseColor("#FFB74D"), Color.parseColor("#F06292"),
        )
        val padding = 10f
        val gap = 6f
        val cell = (size - padding * 2f - gap * 2f) / 3f
        val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 255, 255, 255) }
        val rect = RectF()
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                val left = padding + col * (cell + gap)
                val top = padding + row * (cell + gap)
                rect.set(left, top, left + cell, top + cell)
                tilePaint.color = colors[row * 3 + col]
                canvas.drawRoundRect(rect, 6f, 6f, tilePaint)
                // Draw a simple person silhouette inside each tile like a WeChat group grid avatar.
                val cx = left + cell * 0.5f
                canvas.drawCircle(cx, top + cell * 0.38f, cell * 0.16f, iconPaint)
                canvas.drawArc(
                    RectF(left + cell * 0.2f, top + cell * 0.58f, left + cell * 0.8f, top + cell * 1.06f),
                    180f, 180f, true, iconPaint,
                )
            }
        }
        return bitmap
    }

    fun onReply(context: Context, reply: CharSequence, revision: String?) {
        if (WeChatConfig.read(WeChatConfig.local(context)).closeAfterReply) {
            // SystemUI normally dismisses this after the native banner animation.
            val manager = context.getSystemService(NotificationManager::class.java)
            Handler(Looper.getMainLooper()).postDelayed({
                val current = manager.activeNotifications.firstOrNull { it.id == ID && it.tag == null }
                if (current != null && NotificationDiagnostics.revision(current.notification) == revision) {
                    manager.cancel(ID)
                }
            }, 2200)
        } else {
            post(context, reply)
        }
    }

    fun post(context: Context, reply: CharSequence? = null): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "测试通知", NotificationManager.IMPORTANCE_HIGH))
        if (manager.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) return false
        val builder = if (reply == null) {
            val revision = UUID.randomUUID().toString()
            val receiver = Intent(context, TestNotificationReceiver::class.java).setAction(REPLY).setIdentifier(revision)
            val inputIntent = PendingIntent.getBroadcast(context, ID, receiver, PendingIntent.FLAG_MUTABLE)
            val openIntent = Intent(context, GestureSettingsActivity::class.java).setAction(Intent.ACTION_VIEW)
            val open = PendingIntent.getActivity(context, ID, openIntent, PendingIntent.FLAG_IMMUTABLE)
            val avatar = Icon.createWithBitmap(groupAvatarBitmap())
            val adaptiveAvatar = WeChatNotifications.adaptiveShortcutIcon(context, avatar)
            val sender = Person.Builder().setName("ShadeReply 测试").setKey("sample").setIcon(avatar).build()
            runCatching {
                val shortcutManager = context.getSystemService(ShortcutManager::class.java)
                val shortcut = ShortcutInfo.Builder(context, SHORTCUT_ID)
                    .setShortLabel("ShadeReply 测试群")
                    .setIcon(adaptiveAvatar)
                    .setIntent(openIntent)
                    .setPerson(Person.Builder().setName("ShadeReply 测试群").setKey(SHORTCUT_ID).setIcon(adaptiveAvatar).build())
                    .setLongLived(true)
                    .build()
                shortcutManager.pushDynamicShortcut(shortcut)
            }
            Notification.Builder(context, CHANNEL)
                .addExtras(Bundle().apply { putString(NotificationDiagnostics.REVISION, revision) })
                .setSmallIcon(R.drawable.module_icon_foreground)
                .setLargeIcon(avatar)
                .setShortcutId(SHORTCUT_ID)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_send), "回复", inputIntent,
                ).addRemoteInput(RemoteInput.Builder(TEXT).setLabel("输入测试回复").build())
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .setAuthenticationRequired(true).setAllowGeneratedReplies(false).build())
                .setStyle(Notification.MessagingStyle(self)
                    .setGroupConversation(true)
                    .setConversationTitle("ShadeReply 测试群")
                    .addMessage("这是一条本机测试消息，可以长按或下拉试试。", System.currentTimeMillis(), sender))
        } else {
            val old = manager.activeNotifications.firstOrNull { it.id == ID && it.tag == null }?.notification
                ?: return false
            val style = Notification.MessagingStyle(self)
            old.extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
                .orEmpty().takeLast(6).forEach { message ->
                    val text = message.getCharSequence("text") ?: return@forEach
                    style.addMessage(text, message.getLong("time"), message.getParcelable("sender_person", Person::class.java))
                }
            style.addMessage(Notification.MessagingStyle.Message(reply, System.currentTimeMillis(), null as Person?))
            Notification.Builder.recoverBuilder(context, old).setStyle(style).setOnlyAlertOnce(true)
                .setRemoteInputHistory(null)
        }
        manager.notify(ID, builder.useCompactViews().build())
        return true
    }
}

class TestNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TestNotification.REPLY) return
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TestNotification.TEXT)
        if (reply.isNullOrBlank()) return
        TestNotification.onReply(context, reply, intent.identifier)
    }
}
