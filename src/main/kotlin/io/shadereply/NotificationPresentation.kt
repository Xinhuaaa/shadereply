package io.shadereply

import android.app.Notification
import android.app.Notification.MessagingStyle
import android.app.Notification.MessagingStyle.Message
import android.app.Person
import android.content.Context
import android.os.Parcelable

/** Version 0.1.90 split the original list just before its last entry. Keep insertion order. */
internal fun Notification.conversationMessages(): List<Message> {
    fun read(key: String): List<Message> {
        val entries = extras.getParcelableArray(key, Parcelable::class.java) ?: return emptyList()
        return Message.getMessagesFromBundleArray(entries)
    }
    return read(Notification.EXTRA_HISTORIC_MESSAGES) + read(Notification.EXTRA_MESSAGES)
}

/** Replace the entire conversation on new posts, replies and attachment refreshes. */
internal fun Notification.conversationBuilder(
    context: Context,
    self: Person,
    messages: List<Message>,
    group: Boolean = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION),
    title: CharSequence? = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE),
): Notification.Builder {
    val source = clone()
    // A recovered builder can otherwise write the old history back alongside the merged list.
    source.extras.remove(Notification.EXTRA_HISTORIC_MESSAGES)
    val style = MessagingStyle(self).apply {
        setGroupConversation(group)
        if (group) setConversationTitle(title)
        messages.forEach(::addMessage)
    }
    return Notification.Builder.recoverBuilder(context, source)
        .setCustomContentView(null)
        .setCustomHeadsUpContentView(null)
        .setCustomBigContentView(null)
        .setStyle(style)
}

/** Existing posts can update their conversation silently without affecting a new chat's first alert. */
internal fun Notification.Builder.setOnlyAlertOnceForConversationUpdate(
    previous: Notification?,
    conversation: String,
    conversationExtra: String,
): Notification.Builder = apply {
    if (previous?.extras?.getString(conversationExtra) == conversation) setOnlyAlertOnce(true)
}

/** Render the preview from an independent snapshot. Android 15 can retain its extras in the view. */
@Suppress("DEPRECATION")
internal fun Notification.Builder.buildConversation(context: Context): Notification {
    val notification = build()
    val conversation = style as? MessagingStyle ?: return notification
    val latest = conversation.messages.lastOrNull() ?: return notification
    val compact = runCatching {
        if (conversation.messages.size == 1) {
            createContentView()
        } else {
            val preview = notification.conversationBuilder(context, conversation.user, listOf(latest))
            // Materialize the single-message extras before the template reads them.
            preview.build()
            preview.createContentView()
        }
    }.getOrNull() ?: return notification
    notification.contentView = compact
    notification.headsUpContentView = compact
    return notification
}
