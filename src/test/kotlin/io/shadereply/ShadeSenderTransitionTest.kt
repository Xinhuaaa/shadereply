package io.shadereply

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Notification
import android.app.Notification.MessagingStyle.Message
import android.app.Person
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShadeSenderTransitionTest {
    private val activity = Robolectric.setupActivity(Activity::class.java)
    private val host = FrameLayout(activity).also { activity.setContentView(it) }
    private val self = Person.Builder().setName("Me").setKey("self").build()
    private val sender = Person.Builder().setName("Alex").setKey("alex").build()
    private lateinit var compact: View
    private lateinit var expanded: View
    private lateinit var from: TextView
    private lateinit var to: TextView
    private var group = true

    @Suppress("DEPRECATION")
    private fun templates(isGroup: Boolean = true) {
        group = isGroup
        val messages = listOf(Message("earlier", 1L, self), Message("latest", 2L, sender))
        val card = Notification.Builder(activity, "test").setSmallIcon(android.R.drawable.ic_dialog_email)
            .build().conversationBuilder(activity, self, messages, group, "Team").buildConversation(activity)
        fun add(remote: RemoteViews) = remote.apply(activity, host).also {
            host.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            // Force both native templates fully transparent to isolate the moving name.
            it.alpha = 0f
        }
        compact = add(card.contentView)
        expanded = add(Notification.Builder.recoverBuilder(activity, card).createBigContentView()!!)
        layout()
        fun lastName(root: View): TextView {
            val rows = root.findViewById<ViewGroup>(NotificationResources.id("notification_messaging"))
            return rows.getChildAt(rows.childCount - 1).findViewById(NotificationResources.id("message_name"))
        }
        from = if (group) lastName(compact) else compact.findViewById(android.R.id.title)
        to = lastName(expanded)
        assertEquals(if (group) "Alex:" else "Alex", from.text.toString())
        assertEquals("Alex", to.text.toString())
    }

    private fun layout() {
        host.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        host.layout(0, 0, 400, 600)
    }

    private fun update(opening: Boolean, fraction: Float, animator: ValueAnimator? = null) {
        ShadeSenderTransition.update(host, compact, expanded, group, opening, fraction, animator)
        host.viewTreeObserver.dispatchOnPreDraw()
    }

    private data class Ink(val top: Int, val bottom: Int, val maxAlpha: Int, val pixels: Int)

    private fun ink(): Ink {
        val image = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(image))
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        image.recycle()
        var top = host.height
        var bottom = -1
        var maxAlpha = 0
        var count = 0
        for (i in pixels.indices) {
            val alpha = Color.alpha(pixels[i])
            if (alpha == 0) continue
            top = minOf(top, i / host.width)
            bottom = maxOf(bottom, i / host.width)
            maxAlpha = maxOf(maxAlpha, alpha)
            count++
        }
        return Ink(top, bottom, maxAlpha, count)
    }

    @Test
    fun keepsShortGroupNameVisibleOnTheSamePathInBothDirections() {
        templates()
        val text = BannerTemplateTransition.senderTrack(host, from, to)!!
        val compactValue = text.javaClass.getDeclaredField("compactValue").apply { isAccessible = true }.get(text)
        val expandedValue = text.javaClass.getDeclaredField("value").apply { isAccessible = true }.get(text)
        assertEquals("Alex:", compactValue.toString())
        assertEquals("Alex", expandedValue.toString())
        assertEquals(0, ink().pixels)
        val frames = (0..8).map { step ->
            update(true, step / 8f)
            assertEquals(0f, from.transitionAlpha)
            assertEquals(0f, to.transitionAlpha)
            ink()
        }
        assertTrue("Missing name in $frames", frames.all { it.maxAlpha >= 160 && it.pixels > 30 })
        assertTrue("Sender did not move: $frames", frames.first().top + 10 < frames.last().top)
        assertTrue("Position reversed: $frames", frames.zipWithNext().all { (a, b) -> a.top <= b.top })
        for (step in listOf(8, 7, 6, 4, 2, 3, 4, 1, 0)) {
            update(false, 1f - step / 8f)
            assertEquals(frames[step], ink())
        }
        expanded.visibility = View.INVISIBLE
        host.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(1f, from.transitionAlpha)
        assertEquals(1f, to.transitionAlpha)
        assertEquals(0, ink().pixels)
    }

    @Test
    fun movesPrivateTitleToSenderAndReversesATapWithoutJumping() {
        templates(isGroup = false)
        val opening = ValueAnimator.ofFloat(0f, 1f)
        val closing = ValueAnimator.ofFloat(0f, 1f)
        update(true, 0f, opening)
        val start = ink()
        update(true, 0.625f, opening)
        val middle = ink()
        assertTrue("No movement from $start to $middle", middle.top > start.top && middle.pixels > 30)
        update(false, 0f, closing)
        assertEquals(middle, ink())
        update(false, 1f, closing)
        assertEquals(start, ink())
    }

    @Test
    fun ignoresDifferentSendersAndReleasesReboundOrDetachedLabels() {
        templates()
        to.text = "Other"
        layout()
        update(true, 0.5f)
        assertEquals(1f, from.transitionAlpha)
        assertEquals(0, ink().pixels)
        to.text = "Alex"
        from.text = "Alex："
        from.transitionAlpha = 0.8f
        layout()
        update(true, 0.4f)
        assertEquals(0f, from.transitionAlpha)
        to.text = "Other"
        host.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(0.8f, from.transitionAlpha)
        assertEquals(1f, to.transitionAlpha)
        assertEquals(0, ink().pixels)
        to.text = "Alex"
        layout()
        update(true, 0.5f)
        assertEquals(0f, to.transitionAlpha)
        (host.parent as ViewGroup).removeView(host)
        assertEquals(0.8f, from.transitionAlpha)
        assertEquals(1f, to.transitionAlpha)
    }
}
