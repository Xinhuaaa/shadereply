package io.shadereply

import android.app.Notification
import android.app.Notification.MessagingStyle.Message
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

private fun Message.copyText() = Message(text, timestamp, senderPerson).also { it.extras.putAll(extras) }

internal fun Message.withoutQQPreview(): Message {
    if (!extras.getBoolean(NotificationMedia.PREVIEW)) return this
    return copyText().also { it.extras.remove(NotificationMedia.PREVIEW) }
}

internal fun List<Message>.withQQPreview(messageId: String, mime: String, uri: Uri): List<Message>? {
    val index = indexOfFirst { it.extras.getString(NotificationDiagnostics.MESSAGE_ID) == messageId }
    if (index < 0 || this[index].dataUri != null) return null
    val attachment = this[index].copyText().setData(mime, uri)
    attachment.extras.putBoolean(NotificationMedia.PREVIEW, true)
    return toMutableList().also { it[index] = attachment }
}

/** A reply can change the visible history without changing the conversation revision. */
internal fun Notification?.matchesQQHistory(key: String, revision: String, saved: List<Message>): Boolean {
    if (this == null || visibility == Notification.VISIBILITY_SECRET ||
        extras.getString(QQNotifications.CONVERSATION) != key ||
        extras.getString(NotificationDiagnostics.REVISION) != revision) return false
    val displayed = conversationMessages()
    return displayed.size == saved.size && displayed.indices.all { index ->
        val posted = displayed[index]
        val expected = saved[index]
        posted.extras.getString(NotificationDiagnostics.MESSAGE_ID) == expected.extras.getString(NotificationDiagnostics.MESSAGE_ID) &&
            posted.timestamp == expected.timestamp && posted.text.toString() == expected.text.toString() &&
            posted.dataUri == expected.dataUri
    }
}

/** QQ puts msgId or msgUniqueId in key_msg_id depending on the notification builder. */
internal data class QQMessageRef(val id: Long, val seq: Long, val time: Long, val uniqueId: Boolean = false) {
    val available get() = id != 0L || (seq > 0 && time > 0)
    val identity get() = if (seq > 0 && time > 0) "$seq/$time" else "$id"

    fun matches(recordId: Long, recordSeq: Long, recordTime: Long): Boolean {
        if (seq > 0 && recordSeq != seq || time > 0 && recordTime != time) return false
        return (id != 0L && id == recordId) || ((uniqueId || id == 0L) && seq > 0 && time > 0)
    }
}

/** The host supplies both the message record and its local media paths. */
internal object QQMedia {
    private const val KERNEL = "com.tencent.qqnt.kernel.api.IKernelService"
    private const val CONTACT = "com.tencent.qqnt.kernelpublic.nativeinterface.Contact"
    private const val CALLBACK = "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback"
    private const val FACE_STORAGE = "com.tencent.mobileqq.emoticon.data.MarketFaceStorageUtil"
    private const val PROVIDER = "androidx.core.content.FileProvider"
    private val worker = ThreadPoolExecutor(
        2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(12), ThreadPoolExecutor.DiscardOldestPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    // QQ also uses a sticker's own name in brackets, e.g. [抱抱].
    private val previewHint = Regex("""(?:^|[：:\s])(?:\[[^\]\r\n]{1,64}]|【[^】\r\n]{1,64}】)$""")

    private val privateHints = setOf("[新消息]", "[消息]", "新消息", "内容已隐藏", "消息内容已隐藏", "已隐藏消息内容")
    private val genericAlert = Regex("""[你您]?收到了?[一\d]+条新消息[。！!]?""")
    fun hidden(body: String): Boolean = body.trim().let { it in privateHints || genericAlert.matches(it) }

    fun canPreview(body: String): Boolean =
        !hidden(body) && !body.contains("闪照") && previewHint.containsMatchIn(body.trim())

    fun resolve(
        context: Context, loader: ClassLoader, runtime: () -> Any?, talker: String, chatType: Int,
        sender: String?, ref: QQMessageRef, pending: () -> Boolean, diagnostic: (String, String) -> Unit,
        callback: (String, Uri) -> Unit,
    ) {
        val started = SystemClock.elapsedRealtime()
        worker.execute {
            runCatching {
                if (!pending() || SystemClock.elapsedRealtime() - started > 4_000L) return@execute
                val host = runtime() ?: return@execute diagnostic("qq_media_skipped", "reason=no_runtime")
                val lookup = Lookup(loader, host, talker, chatType)
                val roots = listOfNotNull(
                    context.dataDir, context.getExternalFilesDir(null)?.parentFile, *context.externalMediaDirs,
                ).map { it.canonicalFile }
                var matched = false
                // A notification may precede both record insertion and the thumbnail write.
                for (delay in longArrayOf(0, 180, 450, 900, 1_500)) {
                    if (delay > 0) SystemClock.sleep(delay)
                    if (!pending() || SystemClock.elapsedRealtime() - started > 5_000L) break
                    val record = lookup.find(ref, sender) ?: continue
                    matched = true
                    val paths = mediaPaths(record, loader, lookup::cachedPicture) ?: return@execute diagnostic(
                        "qq_media_skipped", "reason=no_preview_element")
                    val (mime, bytes) = paths.firstNotNullOfOrNull { readFile(it, roots) } ?: continue
                    if (!pending()) return@execute
                    val provider = loader.loadClass(PROVIDER).getMethod(
                        "getUriForFile", Context::class.java, String::class.java, File::class.java)
                    val uri = MediaPreview.store(context, provider, mime, bytes)
                    diagnostic("qq_media_ready", "format=$mime bytes=${bytes.size}")
                    callback(mime, uri)
                    return@execute
                }
                diagnostic("qq_media_timeout", "matched=$matched")
            }.onFailure { diagnostic("qq_media_failed", "error=${NotificationDiagnostics.errorType(it)}") }
        }
    }

    private class Lookup(
        private val loader: ClassLoader, host: Any, private val talker: String, private val chatType: Int,
    ) {
        private val contactType = loader.loadClass(CONTACT)
        private val contact = contactType.getConstructor(Int::class.javaPrimitiveType, String::class.java,
            String::class.java).newInstance(chatType, talker, "")
        private val callbackType = loader.loadClass(CALLBACK)
        private val kernelType = loader.loadClass(KERNEL)
        private val kernel = host.javaClass.getMethod("getRuntimeService", Class::class.java, String::class.java)
            .invoke(host, kernelType, "")
        private val serviceGetter = kernelType.getMethod("getMsgService")
        private val service = serviceGetter.invoke(kernel)

        // QQNT can leave thumbPath empty and resolve an existing file by its media metadata.
        fun cachedPicture(pic: Any, preferOriginal: Boolean): String? {
            val infoType = loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.RichMediaFilePathInfo")
            val info = infoType.getConstructor().newInstance()
            infoType.getField("elementType").setInt(info, 2)
            infoType.getField("elementSubType").setInt(info, pic.get("PicSubType") as Int)
            infoType.getField("downloadType").setInt(info, 2)
            infoType.getField("needCreate").setBoolean(info, false)
            for (field in listOf("md5HexStr", "fileName", "fileUuid", "isInApplicationDataPath")) {
                infoType.getField(field).set(info, pic.javaClass.getField(field).get(pic))
            }
            val spec = loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.RMPicSpec")
            val choices = if (preferOriginal) listOf(1 to 0, 2 to 198, 2 to 720)
                else listOf(2 to 0, 2 to 198, 2 to 720, 1 to 0)
            val sizes = choices.mapTo(ArrayList()) { (type, size) ->
                spec.getConstructor().newInstance().also {
                    spec.getField("picType").setInt(it, type)
                    spec.getField("thumbSize").setInt(it, size)
                }
            }
            return serviceGetter.returnType.getMethod("getAIOPicLocalPath", infoType, ArrayList::class.java)
                .invoke(service, info, sizes)?.get("LocalPath") as? String
        }

        fun find(ref: QQMessageRef, sender: String?): Any? {
            fun match(records: List<*>): Any? = records.filterNotNull().singleOrNull { record ->
                matchesRecord(record, talker, chatType, sender, ref)
            }
            if (ref.id != 0L) {
                val records = query { callback ->
                    serviceGetter.returnType.getMethod("getMsgsByMsgId", contactType, ArrayList::class.java, callbackType)
                        .invoke(service, contact, arrayListOf(ref.id), callback)
                }
                match(records)?.let { return it }
            }
            if (ref.seq <= 0 || ref.time <= 0 || (ref.id != 0L && !ref.uniqueId)) return null
            // MsgNotifyItem's unique ID can differ from MsgRecord.msgId. Require an exact seq + time.
            return match(query { callback ->
                serviceGetter.returnType.getMethod("getMsgsBySeqAndCount", contactType, Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, callbackType)
                    .invoke(service, contact, ref.seq, 2, true, callback)
            })
        }

        private fun query(send: (Any) -> Unit): List<*> {
            val result = CompletableFuture<List<*>>()
            val listener = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> "ShadeReplyMediaCallback"
                    "onResult" -> {
                        val rows = if (args?.get(0) == 0) args[2] as? List<*> else null
                        result.complete(rows.orEmpty().toList())
                        null
                    }
                    else -> null
                }
            }
            send(listener)
            return result.get(1200, TimeUnit.MILLISECONDS)
        }
    }

    internal fun matchesRecord(record: Any, talker: String, chatType: Int, sender: String?, ref: QQMessageRef): Boolean =
        record.get("PeerUid") == talker && record.get("ChatType") == chatType &&
            (sender == null || record.get("SenderUid") == sender) &&
            ref.matches(record.long("MsgId"), record.long("MsgSeq"), record.long("MsgTime"))

    /** Null means a non-media or ephemeral message. An empty list can still be waiting for the cache. */
    internal fun mediaPaths(
        record: Any, loader: ClassLoader, cachedPicture: (Any, Boolean) -> String? = { _, _ -> null },
    ): List<String>? {
        val elements = record.get("Elements") as? List<*> ?: return null
        for (element in elements.filterNotNull()) {
            val pic = element.get("PicElement")
            if (pic != null) {
                if (pic.get("IsFlashPic") == true || (pic.get("Summary") as? String)?.contains("闪照") == true) {
                    return null
                }
                val source = pic.get("SourcePath") as? String
                val thumbs = (pic.get("ThumbPath") as? Map<*, *>)?.values.orEmpty().filterIsInstance<String>()
                // A custom face may have a static thumbnail and an animated original.
                val name = (pic.get("FileName") as? String).orEmpty()
                val animated = pic.get("PicSubType") != 0 || name.endsWith(".gif", true) || name.endsWith(".webp", true) ||
                    source?.endsWith(".gif", true) == true || source?.endsWith(".webp", true) == true
                val cached = runCatching { cachedPicture(pic, animated) }.getOrNull()
                val paths = if (animated) listOfNotNull(source, cached) + thumbs
                    else thumbs + listOfNotNull(cached, source)
                return paths.filter(String::isNotBlank).distinct()
            }
            val market = element.get("MarketFaceElement") ?: continue
            val paths = mutableListOf(market.get("DynamicFacePath") as? String, market.get("StaticFacePath") as? String)
            val pack = market.get("EmojiPackageId")?.toString()
            val emoji = market.get("EmojiId") as? String
            if (!pack.isNullOrBlank() && !emoji.isNullOrBlank()) {
                for (method in listOf("getAIOPreviewImagePath", "getPanelPreviewImagePath")) {
                    paths += runCatching {
                        loader.loadClass(FACE_STORAGE).getMethod(method, String::class.java, String::class.java)
                            .invoke(null, pack, emoji) as? String
                    }.getOrNull()
                }
            }
            return paths.filterNotNull().filter(String::isNotBlank).distinct()
        }
        return null
    }

    internal fun readFile(path: String, roots: List<File>): Pair<String, ByteArray>? = runCatching {
        val file = File(path).canonicalFile
        if (roots.none { file.startsWith(it) } || !file.isFile || file.length() !in 1L..MediaPreview.MAX_INPUT.toLong()) {
            return null
        }
        val bytes = file.inputStream().use { it.readNBytes(MediaPreview.MAX_INPUT + 1) }
        if (bytes.size > MediaPreview.MAX_INPUT || bytes.size.toLong() != file.length()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        MediaPreview.encode(bytes, keepAnimation = true)
    }.getOrNull()

    private fun Any.get(property: String): Any? = javaClass.getMethod("get$property").invoke(this)
    private fun Any.long(property: String) = (get(property) as Number).toLong()
}
