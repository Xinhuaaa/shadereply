package io.shadereply

import android.app.Notification
import android.app.Notification.MessagingStyle.Message
import android.app.Person
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35], manifest = Config.NONE)
class QQMediaTest {
    private val context = RuntimeEnvironment.getApplication()
    private val sender = Person.Builder().setName("Alex").setKey("alex").build()
    private val self = Person.Builder().setName("我").setKey("self").build()
    // Two synthetic frames in each format. A decode/re-encode would discard the second frame.
    private val gif = Base64.getDecoder().decode(
        "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7")
    private val webp = Base64.getDecoder().decode(
        "UklGRoQAAABXRUJQVlA4WAoAAAACAAAAAwAAAwAAQU5JTQYAAAD/////AABBTk1GKAAAAAAAAAAAAAMAAAMAAPQBAAJW" +
            "UDhMDwAAAC8DwAAABxD1j/4HIqL/AQBBTk1GKAAAAAAAAAAAAAMAAAMAAPQBAABWUDhMDwAAAC8DwAAABxDR//4HIqL/AQA=")

    class Record(val elements: List<Element>) {
        val peerUid = "team"
        val chatType = 2
        val senderUid = "alex"
        val msgId = 7L
        val msgSeq = 15L
        val msgTime = 100L
    }

    class Element(val picElement: Picture? = null, val marketFaceElement: Face? = null)
    class Picture(
        val sourcePath: String,
        val thumbPath: Map<Int, String>,
        val picSubType: Int = 0,
        val summary: String = "[图片]",
        private val flash: Boolean = false,
    ) {
        fun getIsFlashPic() = flash
        @JvmField val fileName = "image.jpg"
        @JvmField val fileUuid = "test"
        @JvmField val md5HexStr = "test"
        @JvmField val isInApplicationDataPath = true
        fun getFileName() = fileName
    }
    class Face(val dynamicFacePath: String, val staticFacePath: String) {
        val emojiId = ""
        val emojiPackageId = 0
    }

    @Test
    fun requiresMatchingConversationSenderAndMessage() {
        val record = Record(emptyList())
        fun matches(ref: QQMessageRef, peer: String = "team", chat: Int = 2, sender: String = "alex") =
            QQMedia.matchesRecord(record, peer, chat, sender, ref)
        val ref = QQMessageRef(7, 15, 100)
        assertTrue(matches(ref))
        assertTrue(matches(ref.copy(id = 0)))
        assertTrue(matches(ref.copy(id = 81, uniqueId = true)))
        assertFalse(matches(ref.copy(id = 81)))
        assertFalse(matches(ref.copy(seq = 16)))
        assertFalse(matches(ref.copy(time = 99)))
        assertFalse(matches(ref.copy(id = 0, seq = 0)))
        assertFalse(matches(ref, peer = "other"))
        assertFalse(matches(ref, chat = 1))
        assertFalse(matches(ref, sender = "different"))
        assertNotEquals(ref.identity, ref.copy(id = 8, seq = 16).identity)
    }

    @Test
    fun selectsCachedPicturesAndStickersAndRejectsFlashPhotos() {
        fun paths(element: Element) = QQMedia.mediaPaths(Record(listOf(element)), javaClass.classLoader!!)
        assertTrue(QQMedia.canPreview("[图片]"))
        assertTrue(QQMedia.canPreview("Alex：[动画表情]"))
        assertTrue(QQMedia.canPreview("[抱抱]"))
        assertFalse(QQMedia.canPreview("你收到了一条新消息"))
        assertFalse(QQMedia.canPreview("[新消息]"))
        assertFalse(QQMedia.canPreview("[闪照]"))
        val thumbs = mapOf(198 to "thumb")
        assertEquals(listOf("thumb", "full"), paths(Element(Picture("full", thumbs))))
        assertEquals(listOf("a.gif", "thumb"), paths(Element(Picture("a.gif", thumbs))))
        assertEquals(listOf("original", "thumb"), paths(Element(Picture("original", thumbs, 1))))
        assertEquals(listOf("anim", "static"), paths(Element(marketFaceElement = Face("anim", "static"))))
        assertNull(paths(Element(Picture("private", thumbs, flash = true))))
        assertNull(paths(Element(Picture("private", thumbs, summary = "[闪照]"))))
        assertNull(paths(Element()))
        val record = Record(listOf(Element(Picture("", emptyMap()))))
        assertEquals(listOf("host-thumb"), QQMedia.mediaPaths(record, javaClass.classLoader!!) { _, _ -> "host-thumb" })
    }

    @Test
    fun latePreviewsKeepIndependentPicturesAndNewerReplies() {
        fun incoming(id: String) = Message("[图片]", 1L, sender).also {
            it.extras.putString(NotificationDiagnostics.MESSAGE_ID, id)
        }
        val first = incoming("a")
        val second = incoming("b")
        val messages = listOf(first, second, Message("ok", 2L, self))
        val base = "content://com.tencent.mobileqq.external.fileprovider/cache/shadereply-previews/"
        val photo = Uri.parse(base + "photo.jpg")
        val face = Uri.parse(base + "face.gif")
        val newer = messages.withQQPreview("b", "image/gif", face)!!
        val both = newer.withQQPreview("a", "image/jpeg", photo)!!
        assertNull(first.dataUri)
        assertNull(second.dataUri)
        assertNull(both.withQQPreview("a", "image/gif", face))
        assertNull(both.drop(1).withQQPreview("a", "image/jpeg", photo))
        val original = Notification.Builder(context, "chat").setSmallIcon(android.R.drawable.ic_dialog_email)
            .build().apply { extras.putString(NotificationDiagnostics.REVISION, "latest") }
        val updated = original.conversationBuilder(context, self, both, true, "Team")
            .setOnlyAlertOnce(true).buildConversation(context)
        val restored = updated.conversationMessages()
        assertEquals("latest", updated.extras.getString(NotificationDiagnostics.REVISION))
        assertTrue(updated.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(listOf(photo, face, null), restored.map { it.dataUri })
        assertTrue(restored[0].extras.getBoolean(NotificationMedia.PREVIEW))
        assertEquals("image/gif", restored[1].dataMimeType)
        assertEquals("ok", restored.last().text.toString())
        val plain = restored[0].withoutQQPreview()
        assertNull(plain.dataUri)
        assertFalse(plain.extras.getBoolean(NotificationMedia.PREVIEW))
        assertEquals("a", plain.extras.getString(NotificationDiagnostics.MESSAGE_ID))
    }

    @Test
    fun skipsDismissedReplacedAndRepliedCards() {
        val received = Message("[图片]", 1L, sender).apply {
            extras.putString(NotificationDiagnostics.MESSAGE_ID, "image-id")
        }
        val saved = listOf(received)
        val card = Notification.Builder(context, "chat").setSmallIcon(android.R.drawable.ic_dialog_email)
            .build().conversationBuilder(context, self, saved).buildConversation(context).apply {
                extras.putString(NotificationDiagnostics.REVISION, "current")
                extras.putString(QQNotifications.CONVERSATION, "team")
            }
        assertTrue(card.matchesQQHistory("team", "current", saved))
        assertFalse(null.matchesQQHistory("team", "current", saved))
        assertFalse(card.matchesQQHistory("other", "current", saved))
        assertFalse(card.matchesQQHistory("team", "old", saved))
        val replied = card.conversationBuilder(context, self, saved + Message("ok", 2L, self))
            .buildConversation(context)
        assertFalse(replied.matchesQQHistory("team", "current", saved))
        card.visibility = Notification.VISIBILITY_SECRET
        assertFalse(card.matchesQQHistory("team", "current", saved))
    }

    @Test
    fun existingPreferencesEnablePreviewAndRespectOptOut() {
        val prefs = QQConfig.local(context)
        prefs.edit().clear().putInt("history_limit", 10).putBoolean("bubbles", false).commit()
        val previous = QQConfig.read(prefs)
        assertTrue(previous.mediaPreview)
        assertTrue(previous.copy(mediaPreview = false).saveLocal(context))
        assertEquals(QQConfig(bubbles = false, historyLimit = 10, mediaPreview = false), QQConfig.read(prefs))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boundsCacheInputAndPreservesAnimationBytes() {
        val root = context.cacheDir.canonicalFile
        val file = File(root, "custom")
        val roots = listOf(root)
        file.writeBytes(gif)
        val (mime, bytes) = QQMedia.readFile(file.path, roots)!!
        assertEquals("image/gif", mime)
        assertArrayEquals(gif, bytes)
        file.writeBytes(webp)
        val (webpMime, frames) = QQMedia.readFile(file.path, roots)!!
        assertEquals("image/webp", webpMime)
        assertArrayEquals(webp, frames)
        assertNull(QQMedia.readFile(file.path, listOf(File(root, "other"))))
        file.writeText("unrecognized bytes")
        assertNull(QQMedia.readFile(file.path, roots))
        file.writeBytes(ByteArray(MediaPreview.MAX_INPUT + 1))
        assertNull(QQMedia.readFile(file.path, roots))
        val largeAnimation = webp.copyOf(WeChatPreviewProvider.MAX_BYTES + 1)
        assertArrayEquals(largeAnimation, MediaPreview.encode(largeAnimation, keepAnimation = true)!!.second)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reducesLargePhotosAndKeepsSmallPngIntact() {
        val random = java.util.Random(91)
        val photo = Bitmap.createBitmap(IntArray(1200 * 800) { random.nextInt() or 0xff000000.toInt() },
            1200, 800, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        assertTrue(photo.compress(Bitmap.CompressFormat.JPEG, 95, out))
        photo.recycle()
        assertTrue(out.size() > WeChatPreviewProvider.MAX_BYTES)
        val (mime, compressed) = MediaPreview.encode(out.toByteArray(), keepAnimation = true)!!
        assertEquals("image/webp", mime)
        assertTrue(compressed.size <= WeChatPreviewProvider.MAX_BYTES)
        val decoded = BitmapFactory.decodeByteArray(compressed, 0, compressed.size)!!
        assertEquals(600, decoded.width)
        assertEquals(400, decoded.height)
        decoded.recycle()
        out.reset()
        val icon = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        assertTrue(icon.compress(Bitmap.CompressFormat.PNG, 100, out))
        icon.recycle()
        val (pngMime, png) = MediaPreview.encode(out.toByteArray(), keepAnimation = true)!!
        assertEquals("image/png", pngMime)
        assertArrayEquals(out.toByteArray(), png)
    }

    @Suppress("DEPRECATION")
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bindsPreviewDrawableInCompactBannerAndExpandedViews() {
        val authority = "com.tencent.mobileqq.external.fileprovider"
        val uri = Uri.parse("content://$authority/cache/shadereply-previews/test.gif")
        // Robolectric's native Windows decoder accepts streams, but Android file descriptors are device-only.
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { gif.inputStream() }
        val sticker = Message("[动画表情]", 2L, sender).apply {
            extras.putString(NotificationDiagnostics.MESSAGE_ID, "face")
        }
        val messages = listOf(Message("earlier", 1L, sender), sticker).withQQPreview("face", "image/gif", uri)!!
        val card = Notification.Builder(context, "chat").setSmallIcon(android.R.drawable.ic_dialog_email)
            .build().conversationBuilder(context, self, messages).setOnlyAlertOnce(true).buildConversation(context)
        fun preview(view: View): Drawable? {
            if (view.visibility == View.GONE) return null
            if (view.javaClass.name == "com.android.internal.widget.MessagingImageMessage") {
                return view.javaClass.getDeclaredField("mDrawable").apply { isAccessible = true }.get(view) as? Drawable
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) preview(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        fun verify(label: String, remote: RemoteViews) {
            val drawable = preview(remote.apply(context, FrameLayout(context)))
            assertTrue("$label drawable: $drawable", drawable != null && drawable.intrinsicWidth > 0)
        }
        verify("compact", card.contentView)
        verify("banner", card.headsUpContentView)
        verify("expanded", Notification.Builder.recoverBuilder(context, card).createBigContentView()!!)
    }

    class Contact(val type: Int, val peer: String, val guild: String)
    class FileInfo {
        @JvmField var elementType = 0
        @JvmField var elementSubType = 0
        @JvmField var downloadType = 0
        @JvmField var needCreate = true
        @JvmField var fileName = ""
        @JvmField var fileUuid = ""
        @JvmField var md5HexStr = ""
        @JvmField var isInApplicationDataPath: Boolean? = null
    }
    class Spec {
        @JvmField var picType = 0
        @JvmField var thumbSize = 0
    }
    class Local(val localPath: String)
    interface Callback {
        fun onResult(code: Int, detail: String, rows: ArrayList<Record>)
    }

    // Reproduce both QQNT query signatures, including an initially empty cache.
    class Host(private val file: File) {
        var calls = 0
        fun getRuntimeService(type: Class<*>, scope: String): Host {
            check(type == Host::class.java && scope.isEmpty())
            return this
        }
        fun getMsgService() = this
        fun getMsgsByMsgId(chat: Contact, ids: ArrayList<Long>, callback: Callback) {
            check(chat.peer == "team" && ids == listOf(81L))
            callback.onResult(0, "", arrayListOf())
        }
        fun getMsgsBySeqAndCount(chat: Contact, seq: Long, count: Int, backwards: Boolean, callback: Callback) {
            check(chat.type == 2 && chat.guild == "" && seq == 15L && backwards && count > 0)
            calls++
            callback.onResult(0, "", arrayListOf(Record(listOf(Element(Picture("", emptyMap()))))))
        }
        fun getAIOPicLocalPath(info: FileInfo, specs: ArrayList<Spec>): Local {
            check(info.fileName == "image.jpg" && info.elementType == 2 && info.downloadType == 2)
            check(!info.needCreate && info.isInApplicationDataPath == true)
            check(specs.map { it.thumbSize } == listOf(0, 198, 720, 0))
            return Local(if (calls == 1) "" else file.path)
        }
    }

    object Provider {
        @JvmStatic
        fun getUriForFile(context: Context, authority: String, file: File): Uri {
            check(authority == context.packageName + ".external.fileprovider")
            return Uri.fromFile(file)
        }
    }

    @Test
    fun resolvesDelayedCacheThroughQqCallbackAndProvider() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> = when (name.substringAfterLast('.')) {
                "IKernelService" -> Host::class.java
                "Contact" -> Contact::class.java
                "RMPicSpec" -> Spec::class.java
                "RichMediaFilePathInfo" -> FileInfo::class.java
                "IMsgOperateCallback" -> Callback::class.java
                "FileProvider" -> Provider::class.java
                else -> super.loadClass(name)
            }
        }
        val original = File(context.cacheDir, "input.gif").apply { writeBytes(gif) }
        val host = Host(original)
        val result = CompletableFuture<Pair<String, Uri>>()
        QQMedia.resolve(context, loader, { host }, "team", 2, "alex", QQMessageRef(81, 15, 100, true),
            { true }, { stage, detail ->
                if (stage != "qq_media_ready") result.completeExceptionally(AssertionError("$stage $detail"))
            }) { mime, uri -> result.complete(mime to uri) }
        val (mime, uri) = result.get(6, TimeUnit.SECONDS)
        assertEquals(2, host.calls)
        assertEquals("image/gif", mime)
        val preview = File(uri.path!!)
        assertEquals("shadereply-previews", preview.parentFile!!.name)
        assertArrayEquals(gif, preview.readBytes())
    }
}
