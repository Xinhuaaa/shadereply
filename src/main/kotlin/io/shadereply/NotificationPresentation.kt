package io.shadereply

import android.app.Notification

/** Uses the platform's compact template for collapsed and heads-up states. */
@Suppress("DEPRECATION")
internal fun Notification.Builder.useCompactViews(): Notification.Builder {
    val compact = runCatching { createContentView() }.getOrNull() ?: return this
    runCatching { setCustomContentView(compact) }
    runCatching { createBigContentView() }.getOrNull()?.let { expanded ->
        runCatching { setCustomBigContentView(expanded) }
    }
    return runCatching { setCustomHeadsUpContentView(compact) }.getOrDefault(this)
}


/** Marks retained conversation context as historical so only the latest message is current. */
internal fun Notification.MessagingStyle.addConversationMessages(
    messages: List<Notification.MessagingStyle.Message>,
) {
    messages.dropLast(1).forEach(::addHistoricMessage)
    messages.lastOrNull()?.let(::addMessage)
}
