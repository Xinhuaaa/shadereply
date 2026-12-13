package io.shadereply

import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque

internal class WeChatVoice(loader: ClassLoader) {
    private val eventType = loader.loadClass("com.tencent.mm.autogen.events.ExtTranslateVoiceEvent")
    private val constructor = eventType.getDeclaredConstructor()
    private val publish = eventType.getMethod("e")
    private val request = eventType.getField("g")
    private val result = eventType.getField("h")
    private val fileName = request.type.getField("a")
    private val messageId = request.type.getField("b")
    private val operation = request.type.getField("c")
    private val callback = request.type.getField("e")
    private val scene = request.type.getField("f")
    private val conversation = request.type.getField("g")
    private val text = result.type.getField("a")
    private val main = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<Request>()
    private data class Request(
        val talker: String, val localId: Long, val path: String, val onText: (String) -> Unit,
        val retried: Boolean = false,
    )

    fun transcribe(talker: String, localId: Long, path: String?, onText: (String) -> Unit) {
        if (localId <= 0 || path.isNullOrBlank()) return
        main.post {
            if (pending.any { it.talker == talker && it.localId == localId }) return@post
            pending.addLast(Request(talker, localId, path, onText))
            if (pending.size == 1) startNext()
        }
    }

    private fun startNext() {
        val item = pending.peekFirst() ?: return
        val timeout = Runnable { complete(item, null, retry = false) }
        val published = runCatching { publishRequest(item, timeout) }.getOrElse {
            complete(item, null, retry = false)
            return
        }
        if (published) main.postDelayed(timeout, 30_000)
        else complete(item, null)
    }

    private fun publishRequest(item: Request, timeout: Runnable): Boolean {
        val event = constructor.newInstance()
        val args = request.get(event)
        fileName.set(args, item.path)
        messageId.set(args, item.localId.toString())
        conversation.set(args, item.talker)
        operation.setInt(args, 0)
        scene.setInt(args, if (item.talker.endsWith("@chatroom")) 7 else 2)
        callback.set(args, Runnable {
            main.post {
                main.removeCallbacks(timeout)
                val transcript = runCatching { text.get(result.get(event)) as? String }
                    .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                complete(item, transcript)
            }
        })
        return publish.invoke(event) == true
    }

    private fun complete(item: Request, transcript: String?, retry: Boolean = true) {
        if (pending.peekFirst() !== item) return
        pending.removeFirst()
        if (transcript == null && retry && !item.retried) {
            // The voice file may still be downloading when the notification first appears.
            pending.addFirst(item.copy(retried = true))
            main.postDelayed(::startNext, 1_200)
            return
        }
        if (transcript != null) runCatching { item.onText(transcript) }
        if (pending.isNotEmpty()) main.post(::startNext)
    }
}
