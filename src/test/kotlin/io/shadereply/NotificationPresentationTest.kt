package io.shadereply

import android.app.Notification
import android.app.Notification.MessagingStyle
import android.app.Notification.MessagingStyle.Message
import android.app.Person
import android.app.RemoteInput
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Parcel
import android.os.Parcelable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35], manifest = Config.NONE)
class NotificationPresentationTest {
    private val context = RuntimeEnvironment.getApplication()
    private val self = Person.Builder().setName("Me").setKey("self").build()
    private val sender = Person.Builder().setName("Alex").setKey("alex").build()

    private fun newCard() = Notification.Builder(context, "test")
        .setSmallIcon(android.R.drawable.ic_dialog_email)

    private fun RemoteViews.renderedText(): List<String> = buildList {
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view is TextView) add(view.text.toString())
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        visit(apply(context, FrameLayout(context)))
    }

    private fun Notification.roundTrip(): Notification {
        val parcel = Parcel.obtain()
        return try {
            writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Notification.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun recognizesQqPreviewAfterParcelAndRejectsUnrelatedUris() {
        val message = Message("[动画表情]", 1L, sender).apply {
            extras.putString(NotificationDiagnostics.MESSAGE_ID, "sticker")
        }
        val uri = Uri.parse("content://com.tencent.mobileqq.external.fileprovider/cache/shadereply-previews/a.gif")
        val pending = newCard().setStyle(MessagingStyle(self).addMessage(message)).build().roundTrip()
        val entries = pending.conversationMessages().withQQPreview("sticker", "image/gif", uri)!!
        val posted = pending.conversationBuilder(context, self, entries).setOnlyAlertOnce(true)
            .buildConversation(context).roundTrip()
        val received = posted.conversationMessages().single()
        assertTrue(NotificationMedia.isPreview(received))
        assertEquals(uri, received.dataUri)
        assertEquals("image/gif", received.dataMimeType)
        assertFalse(NotificationMedia.isPreview(received.withoutQQPreview()))
        assertFalse(NotificationMedia.isPreview(received.setData("image/gif", uri.buildUpon().authority("unrelated").build())))
        assertFalse(NotificationMedia.isPreview(received.setData("image/gif", uri.buildUpon().path("/cache/other/a.gif").build())))
        val wechat = uri.buildUpon().authority("com.tencent.mm.external.fileprovider").build()
        assertTrue(NotificationMedia.isPreview(received.setData("image/gif", wechat)))
    }

    @Test
    fun migratesSplitHistoryOnceAndKeepsMessageMetadata() {
        val image = Uri.parse("content://example/preview")
        val first = Message("photo", 2L, sender).setData("image/png", image)
        first.extras.putString("messageId", "first")
        val old = newCard().setStyle(
            MessagingStyle(self).setGroupConversation(true).setConversationTitle("Team")
                .addHistoricMessage(first)
                .addHistoricMessage(Message("ok", 3L, self))
                .addMessage(Message("latest", 1L, sender))
        ).build().roundTrip()
        val messages = old.conversationMessages()
        assertEquals(listOf("photo", "ok", "latest"), messages.map { it.text.toString() })
        val reply = Message("reply", 4L, self)
        val refreshed = old.conversationBuilder(context, self, messages + reply).buildConversation(context).roundTrip()
        assertTrue(old.extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES))
        assertFalse(refreshed.extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES))
        assertEquals(4, refreshed.extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java)?.size)
        assertEquals("Team", refreshed.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE))
        assertTrue(refreshed.extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION))

        val rebuilt = refreshed.conversationBuilder(context, self, refreshed.conversationMessages())
            .buildConversation(context).roundTrip().conversationMessages()
        assertEquals(listOf("photo", "ok", "latest", "reply"), rebuilt.map { it.text.toString() })
        assertEquals("alex", rebuilt.first().senderPerson?.key)
        assertEquals("first", rebuilt.first().extras.getString("messageId"))
        assertEquals("image/png", rebuilt.first().dataMimeType)
        assertEquals(image, rebuilt.first().dataUri)
    }

    @Test
    fun updatesSameConversationWithoutAlertingAgain() {
        val first = Message("first message", 1L, sender)
        val previous = newCard().setStyle(MessagingStyle(self).addMessage(first)).build().apply {
            extras.putString("conversation", "chat-a")
        }
        val next = Message("new message", 2L, sender)
        val updated = previous.conversationBuilder(context, self, listOf(first, next))
            .setOnlyAlertOnceForConversationUpdate(previous, "chat-a", "conversation")
            .buildConversation(context).roundTrip()

        assertTrue(updated.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(listOf("first message", "new message"), updated.conversationMessages().map { it.text.toString() })

        val newConversation = newCard()
            .setOnlyAlertOnceForConversationUpdate(previous, "chat-b", "conversation")
            .build()
        assertFalse(newConversation.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Suppress("DEPRECATION")
    @Test
    fun keepsRepeatedMessagesAndReplyAction() {
        val source = newCard().build()
        assertTrue(source.conversationMessages().isEmpty())
        val first = Message("same", 1L, sender)
        val icon = Icon.createWithResource(context, android.R.drawable.ic_menu_send)
        val reply = Notification.Action.Builder(icon, "Reply", null)
            .addRemoteInput(RemoteInput.Builder("text").build()).build()
        val post = source.conversationBuilder(context, self, listOf(first), false, "Alex")
            .addAction(reply).buildConversation(context).roundTrip()
        assertTrue(post.contentView.renderedText().any { it.contains("same") })
        val entries = post.conversationMessages() + Message("same", 2L, sender)
        val update = post.conversationBuilder(context, self, entries).buildConversation(context).roundTrip()
        assertEquals(listOf(1L, 2L), update.conversationMessages().map { it.timestamp })
        assertEquals("text", update.actions.single().remoteInputs.single().resultKey)
        assertFalse(update.extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION))
        assertNotNull(update.contentView)
        assertNotNull(update.headsUpContentView)
        assertNotNull(Notification.Builder.recoverBuilder(context, update).createBigContentView())
    }

    @Suppress("DEPRECATION")
    @Test
    fun rendersCurrentPreviewAndExpandedHistoryAfterReply() {
        val first = Message("first message", 1L, sender)
        val posted = newCard().build().conversationBuilder(context, self, listOf(first), true, "Team")
            .apply {
                extras.putString("revision", "original")
                // 0.1.90 also saved the expanded layout. It must not be reused on refresh.
                setCustomBigContentView(createBigContentView())
            }
            .buildConversation(context).roundTrip()
        val entries = posted.conversationMessages() + Message("my reply", 2L, self)
        val updated = posted.conversationBuilder(context, self, entries).buildConversation(context).roundTrip()
        assertEquals("original", updated.extras.getString("revision"))
        val compact = updated.contentView.renderedText()
        val banner = updated.headsUpContentView.renderedText()
        val expanded = Notification.Builder.recoverBuilder(context, updated).createBigContentView()!!.renderedText()
        assertTrue("Compact card: $compact", compact.any { it.contains("my reply") })
        assertTrue("Banner: $banner", banner.any { it.contains("my reply") })
        assertFalse("Compact card: $compact", compact.any { it.contains("first message") })
        assertFalse("Banner: $banner", banner.any { it.contains("first message") })
        assertTrue("Expanded card: $expanded", expanded.containsAll(listOf("first message", "my reply")))
    }
}
