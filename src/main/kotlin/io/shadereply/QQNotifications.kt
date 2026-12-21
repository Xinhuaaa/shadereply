package io.shadereply

import android.app.AppComponentFactory
import android.app.Application
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import io.github.libxposed.api.XposedModule
import java.security.MessageDigest
import java.util.UUID

/**
 * QQ notification enhancement.
 *
 * QQ's builders provide conversation metadata for showNotification(...) on [API_IMPL].
 * When those hooks are bypassed, the framework post can use QQ's own click intent.
 *  - replies go through [SEND_HELPER].sendText(peerUid, chatType, content);
 *  - mark-as-read goes through [CHATS_UTIL].clearUnreadCount(peerUid, chatType, guildId).
 *
 * Conversation identity (peerUid / chatType / group name / sender) is captured while QQ assembles
 * the notification, so it never depends on reverse-parsing the title. A notification without a
 * captured conversation is left untouched. The title regex only supplies the group name on the
 * MsgNotifyItem path, which carries no nickname field.
 */
internal object QQNotifications {

    const val PACKAGE = "com.tencent.mobileqq"
    const val TAG = "ShadeReplyQQ"

    /** Ordinary message channel; group messages use it too in the tested build. */
    const val CHANNEL = "CHANNEL_ID_SHOW_BADGE"

    /** Dedicated group channel, only used by some builds. */
    const val GROUP_CHANNEL = "CHANNEL_ID_GROUP_MSG"

    /** QQ's own notification receiver: not exported and has no intent filter. */
    const val RECEIVER = "com.tencent.qqnt.notification.logic.NotificationBroadcastReceiver"

    /** QQ launcher activity, used as the target of shortcuts and bubbles. */
    const val LAUNCHER = "com.tencent.mobileqq.activity.SplashActivity"

    /** Retag QQ applies to its own notification click intents. */
    private const val MAIN_ACTION = "com.tencent.mobileqq.action.MAINACTIVITY"

    const val ACTION = "io.shadereply.notification."
    const val REPLY = ACTION + "REPLY"
    const val READ = ACTION + "READ"
    const val DISMISS = ACTION + "DISMISS"
    const val KEY_TEXT = ACTION + "TEXT"
    const val CONVERSATION = ACTION + "CONVERSATION"
    const val SHORTCUT_ICON_VERSION = ACTION + "ICON_VERSION"
    const val REVISION = NotificationDiagnostics.REVISION
    const val MESSAGE_ID = NotificationDiagnostics.MESSAGE_ID
    private const val MEDIA_KEY = ACTION + "QQ_MEDIA_KEY"

    // Reflection targets.
    private const val API_IMPL = "com.tencent.qqnt.notification.api.impl.QQNotificationApiImpl"
    private const val BUILDER = "com.tencent.qqnt.notification.struct.NotificationElementBuilder"
    private const val MSG_BUILDER = "com.tencent.qqnt.notification.struct.MsgNotificationElementBuilder"
    private const val RCI = "com.tencent.qqnt.kernel.nativeinterface.RecentContactInfo"
    private const val MSG_ITEM = "com.tencent.qqnt.kernel.nativeinterface.MsgNotifyItem"
    private const val UIN_PROCESSOR = "com.tencent.qqnt.notification.struct.BaseUinTypeProcessor"
    private const val MOBILE_QQ = "mqq.app.MobileQQ"
    private const val APP_INTERFACE = "com.tencent.mobileqq.app.QQAppInterface"
    private const val ROUTE = "com.tencent.mobileqq.qroute.QRoute"
    private const val SEND_HELPER = "com.tencent.qqnt.aio.api.IMsgSendHelper"
    private const val CHATS_UTIL = "com.tencent.qqnt.chats.api.IChatsUtil"

    /** QQNT chatType: 1 is a private chat, 2 is a group. */
    private const val CHAT_TYPE_GROUP = 2
    private const val CHAT_TYPE_PRIVATE = 1

    /** The name QQ itself renders for messages we sent; used to recognise our own echo. */
    private const val SELF_NAME = "我"

    /** How long a sent reply is still recognised as the echo QQ posts for it. */
    private const val ECHO_WINDOW = 600_000L
    private const val ECHO_GUARD = 120_000L
    private val WHITESPACE = Regex("""\s+""")
    private const val SELF_PREFIX = "我："
    private const val SELF_PREFIX_TIGHT = "我:"

    /** Unread suffix in the title, e.g. "Some group(97条新消息)". */
    private val titleCount = Regex("""^(.+?)\((\d+)条新消息\)$""")

    /** Sender prefix in a group body, e.g. "CXH: 自己解锁的adb". */
    private val senderPrefix = Regex("""^(.{1,80}?)[：:]\s+([\s\S]+)$""")

    /** These titles belong to QQ's own aggregate notification, not to a conversation. */
    private val summaryTitles = setOf("QQ", "手机QQ", "QQ消息", "消息")

    private val main = Handler(Looper.getMainLooper())

    /** Conversation captured inside the element builder, read back by showNotification. */
    private val current = ThreadLocal<Incoming>()

    private val history = LinkedHashMap<String, History>()
    private val stateLock = Any()

    private val self = Person.Builder().setName(SELF_NAME).setKey("shadereply.self").build()

    private var process = ""
    private var attached = false
    @Volatile private var loader: ClassLoader? = null

    private val clickTargets = LinkedHashMap<PendingIntent, ClickTarget>()
    private val hookedProcessors = HashSet<Class<*>>()

    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    @Volatile
    private var settings = QQConfig()

    @Volatile
    private var echoTalker: String? = null

    @Volatile
    private var echoAt = 0L

    @Volatile
    private var echoText: String? = null

    private val explicitCancellation = java.util.HashSet<Pair<String?, Int>>()

    private data class Incoming(
        val talker: String,
        val uin: Long,
        val chatType: Int,
        val conversation: String,
        val sender: String?,
        val unread: Long,
        val captured: Long,
        val senderUin: Long = 0L,
        val senderUid: String? = null,
        val ref: QQMessageRef,
    )

    private data class History(val revision: String, val messages: List<Notification.MessagingStyle.Message>)

    private data class ClickTarget(val pending: PendingIntent, val context: Context, val incoming: Incoming)

    @JvmStatic
    fun onModuleLoaded(processName: String) {
        process = processName
    }

    @JvmStatic
    fun onPackageReady(module: XposedModule, classLoader: ClassLoader) {
        if (attached || !isOurProcess(process)) return
        runCatching {
            loader = classLoader
            val prefs = module.getRemotePreferences(QQConfig.GROUP)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                main.post { settings = QQConfig.read(prefs) }
            }
            preferenceListener = listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
            settings = QQConfig.read(prefs)
            attach(module, classLoader)
            attached = true
            module.log(Log.INFO, TAG, "QQ notification settings loaded ($process), enabled=${settings.enabled}", null)
        }.onFailure {
            module.log(Log.WARN, TAG, "Could not attach to QQ ($process)", it)
        }
    }

    private fun isOurProcess(name: String): Boolean =
        name == PACKAGE || name.startsWith("$PACKAGE:")

    private fun attach(module: XposedModule, classLoader: ClassLoader) {
        runCatching { hookShowNotification(module, classLoader) }
            .onFailure { trace(module, "qq_show_hook_failed", NotificationDiagnostics.errorType(it)) }
        hookElementBuilder(module, classLoader)
        hookBubbleCancellation(module)
        hookActions(module, classLoader)
        runCatching {
            val onCreate = Instrumentation::class.java.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
            module.hook(onCreate).intercept { chain ->
                val result = chain.proceed()
                val app = chain.getArg(0) as? Application
                if (app?.packageName == PACKAGE) hookClickContact(module, app.classLoader)
                result
            }
        }.onFailure { trace(module, "qq_application_hook_failed", NotificationDiagnostics.errorType(it)) }
        hookClickTargetCreation(module)
        hookNotificationPosts(module)
        module.log(Log.INFO, TAG, "QQ hooks ready ($process)", null)
    }

    // ---------------------------------------------------------------- hooks

    /**
     * Hooks QQ's only notification funnel. QQ hands the notify call to a queue, but the same
     * Notification object reference travels with it, so replacing the argument here takes effect.
     */
    private fun hookShowNotification(module: XposedModule, classLoader: ClassLoader) {
        val impl = Class.forName(API_IMPL, false, classLoader)
        val show = impl.getDeclaredMethod(
            "showNotification",
            Context::class.java,
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Notification::class.java,
            Boolean::class.javaPrimitiveType,
        )
        module.hook(show).intercept { chain ->
            val context = chain.getArg(0) as? Context
            val source = chain.getArg(4) as? Notification
            if (context == null || source == null || !settings.enabled) {
                return@intercept chain.proceed()
            }
            if (source.extras?.containsKey(REVISION) == true) return@intercept chain.proceed()
            val uniqueId = chain.getArg(1) as? String ?: ""
            // QQ passes a constant literal tag to this funnel, but the queued notify() call it makes
            // is the untagged overload, so the posted notification's real tag is always null. Every
            // lookup below has to use that null, otherwise activeNotifications never matches.
            val postedTag: String? = null
            val id = (chain.getArg(3) as? Int) ?: 0
            val cancel = (chain.getArg(5) as? Boolean) ?: false
            val captured = taken()
            if (isChatChannel(source)) {
                trace(module, "qq_show_notification", "peer=${captured != null} summary=${isSummary(source)}")
            }
            if (isEcho(source)) {
                trace(module, "qq_echo_dropped", "")
                return@intercept null
            }
            val enhanced = runCatching { enhance(module, context, source, captured, postedTag, id) }
                .onFailure { trace(module, "qq_enhance_failed", it.javaClass.simpleName) }
                .getOrNull()
            if (enhanced == null) return@intercept chain.proceed()
            trace(module, "qq_enhanced", "")
            chain.proceed(arrayOf(context, uniqueId, chain.getArg(2), id, enhanced, cancel))
        }
    }

    /**
     * Captures the RecentContactInfo while QQ assembles the notification. The builder and
     * showNotification run on the same call stack, so a ThreadLocal is enough.
     */
    private fun hookElementBuilder(module: XposedModule, classLoader: ClassLoader) {
        // QQ has two assembly paths, each with its own builder:
        //   RecentContactInfo path -> struct/NotificationElementBuilder.b()
        //   MsgNotifyItem path     -> struct/MsgNotificationElementBuilder.a()
        // Hook both; one missing must not affect the other.
        val targets = listOf(
            BUILDER to "b",
            MSG_BUILDER to "a",
        )
        var hooked = 0
        targets.forEach { (name, method) ->
            runCatching {
                val builder = Class.forName(name, false, classLoader)
                val build = builder.getDeclaredMethod(method)
                module.hook(build).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        capture(chain.thisObject)
                        trace(module, "qq_builder", "builder=$method peer=${current.get() != null}")
                    }
                        .onFailure { trace(module, "qq_capture_failed", it.javaClass.simpleName) }
                    result
                }
                hooked++
            }.onFailure {
                module.log(Log.DEBUG, TAG, "Could not hook $name.$method()", it)
            }
        }
        if (hooked == 0) module.log(Log.WARN, TAG, "Could not hook any QQ notification builder", null)
    }

    /** Keeps bubbles alive: expanding one makes QQ or the system cancelAsUser the original. */
    private fun hookBubbleCancellation(module: XposedModule) {
        runCatching {
            val method = NotificationManager::class.java.getDeclaredMethod(
                "cancelAsUser",
                String::class.java,
                Int::class.javaPrimitiveType,
                UserHandle::class.java,
            )
            module.hook(method).intercept { chain ->
                val manager = chain.thisObject as? NotificationManager
                val tag = chain.getArg(0) as? String
                val id = (chain.getArg(1) as? Int) ?: 0
                val user = chain.getArg(2) as? UserHandle
                if (manager != null && user == Process.myUserHandle() &&
                    settings.enabled && settings.bubbles
                ) {
                    val active = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == id }
                    val posted = active?.notification
                    if (posted != null && posted.flags and Notification.FLAG_BUBBLE != 0 &&
                        posted.extras?.containsKey(REVISION) == true
                    ) {
                        val explicit = synchronized(stateLock) {
                            if (explicitCancellation.remove(tag to id)) false else true
                        }
                        if (explicit) return@intercept null
                    }
                }
                chain.proceed()
            }
        }.onFailure {
            module.log(Log.DEBUG, TAG, "Could not hook bubble cancellation", it)
        }
    }

    /**
     * Covers QQ posts that bypass its builders and filters the extra notification QQ can post
     * after an inline reply.
     */
    private fun hookNotificationPosts(module: XposedModule) {
        val untagged = runCatching {
            NotificationManager::class.java.getDeclaredMethod(
                "notify",
                Int::class.javaPrimitiveType,
                Notification::class.java,
            )
        }.getOrNull()
        val tagged = runCatching {
            NotificationManager::class.java.getDeclaredMethod(
                "notify",
                String::class.java,
                Int::class.javaPrimitiveType,
                Notification::class.java,
            )
        }.getOrNull()
        var hooked = 0
        for (method in listOfNotNull(untagged, tagged)) {
            val notification = if (method.parameterCount == 2) 1 else 2
            runCatching {
                module.hook(method).intercept { chain ->
                    val source = chain.getArg(notification) as? Notification
                    if (source == null || !settings.enabled || source.extras?.containsKey(REVISION) == true) {
                        return@intercept chain.proceed()
                    }
                    if (isEcho(source)) {
                        trace(module, "qq_echo_post_dropped", "")
                        return@intercept null
                    }
                    // notify(id, notification) delegates to this overload. Enhance once here.
                    if (notification == 2 && isChatChannel(source) && !isSummary(source)) {
                        val tag = chain.getArg(0) as? String
                        val id = chain.getArg(1) as Int
                        val enhanced = runCatching { enhanceAtPost(module, source, tag, id) }
                            .onFailure { trace(module, "qq_post_enhance_failed", NotificationDiagnostics.errorType(it)) }
                            .getOrNull()
                        if (enhanced != null) return@intercept chain.proceed(arrayOf(tag, id, enhanced))
                    }
                    chain.proceed()
                }
                hooked++
            }.onFailure { module.log(Log.DEBUG, TAG, "Could not hook NotificationManager.notify", it) }
        }
        if (hooked == 0) module.log(Log.WARN, TAG, "Could not hook NotificationManager.notify", null)
    }

    /**
     * Lets the QQ process instantiate our receiver. It reuses the NotificationBroadcastReceiver
     * component name QQ already declares, whose only purpose here is to bring the process up.
     */
    private fun hookActions(module: XposedModule, classLoader: ClassLoader) {
        val method = runCatching {
            val factory = Class.forName("androidx.core.app.CoreComponentFactory", false, classLoader)
            factory.getDeclaredMethod(
                "instantiateReceiver",
                ClassLoader::class.java,
                String::class.java,
                Intent::class.java,
            )
        }.getOrElse {
            runCatching {
                AppComponentFactory::class.java.getDeclaredMethod(
                    "instantiateReceiver",
                    ClassLoader::class.java,
                    String::class.java,
                    Intent::class.java,
                )
            }.getOrNull()
        } ?: run {
            module.log(Log.WARN, TAG, "Could not find instantiateReceiver on QQ", null)
            return
        }
        module.hook(method).intercept { chain ->
            val name = chain.getArg(1) as? String
            val intent = chain.getArg(2) as? Intent
            if (name != RECEIVER || intent?.component != ComponentName(PACKAGE, RECEIVER)) {
                return@intercept chain.proceed()
            }
            when (intent.action) {
                REPLY, READ, DISMISS -> object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        receiveAction(module, this, context, intent)
                    }
                }
                else -> chain.proceed()
            }
        }
    }

    // ------------------------------------------------------------- capture

    private fun capture(builder: Any?) {
        current.remove()
        if (builder == null) return
        val loader = builder.javaClass.classLoader
        val contactType = runCatching { Class.forName(RCI, false, loader) }.getOrNull()
        val itemType = runCatching { Class.forName(MSG_ITEM, false, loader) }.getOrNull()
        // The two builders keep their payload in differently named fields (RecentContactInfo in
        // `b`, MsgNotifyItem in `a`), so dispatch on the declared type instead of the field name.
        for (field in builder.javaClass.declaredFields) {
            runCatching { field.isAccessible = true }
            val value = runCatching { field.get(builder) }.getOrNull() ?: continue
            when {
                contactType != null && contactType.isInstance(value) -> {
                    readContact(value)?.let(current::set)
                    return
                }
                itemType != null && itemType.isInstance(value) -> {
                    captureItem(value)
                    return
                }
            }
        }
    }

    private fun readContact(contact: Any): Incoming? {
        val fields = listOf(
            "peerUid", "peerUin", "chatType", "peerName", "remark", "sendNickName", "sendMemberName",
            "unreadCnt", "senderUin", "senderUid", "msgId", "msgSeq", "msgTime",
        ).mapNotNull { runCatching { contact.javaClass.getField(it) }.getOrNull() }
        val values = fields.associate { field ->
            field.name to runCatching { field.get(contact) }.getOrNull()
        }
        val talker = (values["peerUid"] as? String)?.takeIf(String::isNotBlank) ?: return null
        val uin = (values["peerUin"] as? Number)?.toLong() ?: 0L
        val chatType = (values["chatType"] as? Int) ?: 1
        val remark = (values["remark"] as? String).orEmpty()
        val name = (values["peerName"] as? String).orEmpty()
        val nick = (values["sendNickName"] as? String).orEmpty()
        val member = (values["sendMemberName"] as? String).orEmpty()
        val unread = (values["unreadCnt"] as? Number)?.toLong() ?: 0L
        return Incoming(
            talker = talker,
            uin = uin,
            chatType = chatType,
            conversation = remark.ifEmpty { name },
            sender = member.ifEmpty { nick }.ifEmpty { null },
            unread = unread,
            captured = SystemClock.uptimeMillis(),
            senderUin = (values["senderUin"] as? Number)?.toLong() ?: 0L,
            senderUid = (values["senderUid"] as? String)?.takeIf(String::isNotBlank),
            ref = QQMessageRef(
                (values["msgId"] as? Number)?.toLong() ?: 0L,
                (values["msgSeq"] as? Number)?.toLong() ?: 0L,
                (values["msgTime"] as? Number)?.toLong() ?: 0L,
            ),
        )
    }

    /**
     * MsgNotifyItem path: identity lives in msgInfo, but there is no nickname or remark, so
     * enhance() falls back to the title regex for the conversation name.
     */
    private fun captureItem(item: Any) {
        val info = read(item, "getMsgInfo") ?: return
        val talker = read(info, "getPeerUid") as? String ?: return
        if (talker.isBlank()) return
        val uin = (read(info, "getPeerUin") as? Number)?.toLong() ?: 0L
        val chatType = (read(info, "getChatType") as? Int) ?: 1
        val badge = read(item, "getAlertInfo")?.let { read(it, "getBadge") } as? Number
        current.set(
            Incoming(
                talker = talker,
                uin = uin,
                chatType = chatType,
                conversation = "",
                sender = null,
                unread = badge?.toLong() ?: 0L,
                captured = SystemClock.uptimeMillis(),
                senderUin = (read(info, "getSenderUin") as? Number)?.toLong() ?: 0L,
                senderUid = (read(info, "getSenderUid") as? String)?.takeIf(String::isNotBlank),
                ref = QQMessageRef(
                    (read(info, "getMsgUniqueId") as? Number)?.toLong() ?: 0L,
                    (read(info, "getMsgSeq") as? Number)?.toLong() ?: 0L,
                    (read(info, "getMsgTime") as? Number)?.toLong() ?: 0L,
                    uniqueId = true,
                ),
            )
        )
    }

    /**
     * Consumes the captured identity. The entry is dropped either way, so a builder run that never
     * ends in showNotification cannot let the next notification inherit a stale conversation. The
     * age check additionally covers a builder and a post running on different threads of the queue.
     */
    private fun taken(): Incoming? {
        val entry = current.get() ?: return null
        current.remove()
        return entry.takeIf { SystemClock.uptimeMillis() - it.captured < 2_000 }
    }

    private fun read(target: Any, method: String): Any? =
        runCatching { target.javaClass.getMethod(method).invoke(target) }.getOrNull()

    // ------------------------------------------------------------- enhance

    private fun isChatChannel(source: Notification): Boolean =
        source.channelId == CHANNEL || source.channelId == GROUP_CHANNEL

    private fun isSummary(source: Notification): Boolean =
        source.flags and Notification.FLAG_GROUP_SUMMARY != 0

    private fun hookClickContact(module: XposedModule, classLoader: ClassLoader) {
        runCatching {
            val processor = Class.forName(UIN_PROCESSOR, false, classLoader)
            synchronized(hookedProcessors) {
                if (processor in hookedProcessors) return
                val contactField = processor.declaredFields.single { it.type.name == RCI }
                    .apply { isAccessible = true }
                val create = processor.getDeclaredMethod("m", Int::class.javaPrimitiveType, Intent::class.java)
                module.hook(create).intercept { chain ->
                    val result = chain.proceed()
                    if (result is PendingIntent && settings.enabled) {
                        runCatching {
                            val contact = contactField.get(chain.thisObject)?.let(::readContact)
                            val matched = synchronized(clickTargets) {
                                val target = clickTargets[result]
                                if (contact == null || target?.pending !== result ||
                                    contact.talker != target.incoming.talker ||
                                    contact.chatType != target.incoming.chatType ||
                                    (contact.uin != 0L && target.incoming.uin != 0L && contact.uin != target.incoming.uin)
                                ) {
                                    false
                                } else {
                                    // The MsgNotifyItem processor can carry a synthetic recent contact.
                                    val click = target.incoming.ref
                                    val ref = when {
                                        !click.available -> contact.ref
                                        click.id != 0L && click.id == contact.ref.id -> contact.ref
                                        else -> click
                                    }
                                    clickTargets[result] = target.copy(incoming = contact.copy(ref = ref))
                                    true
                                }
                            }
                            if (matched) loader = classLoader
                            trace(module, "qq_click_contact", "matched=$matched uin=${(contact?.senderUin ?: 0) > 0}")
                        }.onFailure { trace(module, "qq_click_contact_failed", NotificationDiagnostics.errorType(it)) }
                    }
                    result
                }
                hookedProcessors.add(processor)
            }
            val builder = Class.forName(BUILDER, false, classLoader).getDeclaredMethod("b")
            val deoptimized = module.deoptimize(builder)
            trace(module, "qq_contact_hook_ready", "deoptimized=$deoptimized")
        }.onFailure { trace(module, "qq_contact_hook_failed", NotificationDiagnostics.errorType(it)) }
    }

    private fun hookClickTargetCreation(module: XposedModule) {
        PendingIntent::class.java.declaredMethods.forEach { factory ->
            if (factory.name != "getActivity" && factory.name != "getBroadcast") return@forEach
            val types = factory.parameterTypes
            if (types.size < 4 || types[0] != Context::class.java || types[2] != Intent::class.java) {
                return@forEach
            }
            runCatching {
                module.hook(factory).intercept { chain ->
                    val result = chain.proceed()
                    val context = chain.getArg(0) as? Context
                    val click = chain.getArg(2) as? Intent
                    if (result is PendingIntent && context?.packageName == PACKAGE) {
                        val incoming = if (settings.enabled && click != null) {
                            runCatching { readClickTarget(click) }
                                .onFailure { trace(module, "qq_click_capture_failed", NotificationDiagnostics.errorType(it)) }
                                .getOrNull()
                        } else {
                            null
                        }
                        synchronized(clickTargets) {
                            // Android can return a new wrapper for an updated token.
                            clickTargets.remove(result)
                            if (incoming != null) {
                                clickTargets[result] = ClickTarget(result, context.applicationContext ?: context, incoming)
                                if (clickTargets.size > 128) clickTargets.remove(clickTargets.keys.first())
                            }
                        }
                        if (incoming != null) {
                            val appLoader = context.applicationContext?.classLoader ?: context.classLoader
                            hookClickContact(module, appLoader)
                            // The actual frame identifies the defining loader even under QQ's class loader wrappers.
                            if (android.os.Build.VERSION.SDK_INT >= 37) {
                                runCatching {
                                    StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
                                        frames.filter { it.className == UIN_PROCESSOR }.findFirst()
                                            .orElse(null)?.declaringClass?.classLoader
                                    }?.takeIf { it !== appLoader }?.let { hookClickContact(module, it) }
                                }.onFailure { trace(module, "qq_contact_stack_failed", NotificationDiagnostics.errorType(it)) }
                            }
                            trace(module, "qq_click_captured", "factory=${factory.name}")
                        }
                    }
                    result
                }
            }.onFailure {
                trace(module, "qq_click_hook_failed", "${factory.name} ${NotificationDiagnostics.errorType(it)}")
            }
        }
    }

    private fun enhanceAtPost(
        module: XposedModule,
        source: Notification,
        tag: String?,
        id: Int,
    ): Notification? {
        if (source.visibility == Notification.VISIBILITY_SECRET) return null
        val pending = source.contentIntent ?: return null
        val target = synchronized(clickTargets) {
            clickTargets[pending]?.takeIf {
                it.pending === pending && SystemClock.uptimeMillis() - it.incoming.captured < 10_000
            }
        }
        trace(module, "qq_post_click_target", "peer=${target != null}")
        if (target == null) return null
        val enhanced = enhance(module, target.context, source, target.incoming, tag, id) ?: return null
        trace(module, "qq_post_enhanced", "")
        return enhanced
    }

    private fun readClickTarget(click: Intent): Incoming? {
        if ((click.component?.packageName ?: click.`package`) != PACKAGE) return null
        if (!click.getBooleanExtra("key_notification_click_action", false)) return null
        val talker = click.getStringExtra("key_peerId")?.takeIf(String::isNotBlank) ?: return null
        val chatType = click.getIntExtra("key_chat_type", 0)
        if (chatType != CHAT_TYPE_PRIVATE && chatType != CHAT_TYPE_GROUP) return null
        val uin = click.getLongExtra("key_peerUin", 0L)
        return Incoming(
            talker = talker,
            uin = uin,
            chatType = chatType,
            conversation = click.getStringExtra("key_chat_name").orEmpty(),
            sender = null,
            unread = 0L,
            captured = SystemClock.uptimeMillis(),
            ref = QQMessageRef(
                click.getLongExtra("key_msg_id", 0L),
                click.getLongExtra("key_msg_seq", 0L),
                click.getLongExtra("key_msg_time", 0L),
                uniqueId = true,
            ),
        )
    }

    private fun appRuntime(classLoader: ClassLoader): Any? {
        val mobileQQ = Class.forName(MOBILE_QQ, false, classLoader)
        val app = mobileQQ.getField("sMobileQQ").get(null) ?: return null
        return mobileQQ.getMethod("peekAppRuntime").invoke(app)
    }

    private fun loadSenderIcon(module: XposedModule, uin: Long): Icon? {
        if (uin <= 0) return null
        val classLoader = loader ?: return null
        return runCatching {
            val runtime = appRuntime(classLoader) ?: return null
            val qq = Class.forName(APP_INTERFACE, false, classLoader)
            if (!qq.isInstance(runtime)) return null
            val bitmap = qq.getMethod("getFaceBitmap", String::class.java, Boolean::class.javaPrimitiveType)
                .invoke(runtime, uin.toString(), true) as? Bitmap
            bitmap?.takeUnless(Bitmap::isRecycled)?.let(Icon::createWithBitmap)
        }.onFailure { trace(module, "qq_sender_avatar_failed", NotificationDiagnostics.errorType(it)) }.getOrNull()
    }

    private fun enhance(
        module: XposedModule,
        context: Context,
        source: Notification,
        incoming: Incoming?,
        tag: String?,
        id: Int,
    ): Notification? {
        val extras = source.extras ?: return null
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val rawText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (source.visibility == Notification.VISIBILITY_SECRET || rawText.isBlank()) return null
        if (rawTitle.isEmpty() || rawTitle in summaryTitles) return null
        if (source.contentIntent == null) return null
        if (isSummary(source)) return null
        val channel = source.channelId
        if (channel != null && channel != CHANNEL && channel != GROUP_CHANNEL) return null

        // Without the assembled conversation there is no peer to reply or mark read for, and the
        // title alone is a display name, so leave QQ's own notification untouched.
        val peer = incoming ?: return null
        val chatType = peer.chatType
        val parsed = titleCount.matchEntire(rawTitle)
        // The MsgNotifyItem path carries no remark or nickname, so fall back to the title.
        val conversation = peer.conversation.takeIf { it.isNotBlank() }
            ?: parsed?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
            ?: rawTitle
        val group = chatType == CHAT_TYPE_GROUP
        val prefix = senderPrefix.matchEntire(rawText)
        // QQ prefixes messages we sent ourselves with "我： " even in one-to-one chats. Leaving that
        // prefix in the bubble text would also stop the echo from matching the copy we add locally.
        val selfEcho = !group && prefix?.groupValues?.get(1)?.trim() == SELF_NAME
        val sender = if (group || selfEcho) prefix else null
        val messageText = sender?.groupValues?.get(2) ?: rawText
        if (QQMedia.hidden(messageText)) {
            synchronized(stateLock) { history.remove(peer.talker) }
            return null
        }
        val senderName = peer.sender ?: sender?.groupValues?.get(1)

        val talker = peer.talker
        val key = conversationId(talker)
        val revision = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val whenPosted = source.`when`.takeIf { it in 1..now + 60_000 } ?: now

        val icon: Icon? = source.getLargeIcon()

        // A message we sent ourselves comes back with the "我" sender prefix. It must not borrow the
        // peer's picture, and it must not be added twice: the reply path already put it in the list.
        val selfAuthored = senderName == SELF_NAME
        val senderIcon = if (selfAuthored) null else if (group) loadSenderIcon(module, peer.senderUin)
            else icon ?: loadSenderIcon(module, peer.uin)
        if (group) trace(module, "qq_sender_avatar", "sender=${peer.senderUin > 0} bitmap=${senderIcon != null}")
        val participant = if (selfAuthored) {
            self
        } else {
            Person.Builder()
                .setName(senderName ?: conversation)
                .setKey(if (group) {
                    val senderId = peer.senderUid ?: peer.senderUin.takeIf { it > 0 }?.toString() ?: senderName
                    senderId?.let { "$talker#$it" } ?: talker
                } else talker)
                .apply { senderIcon?.let(::setIcon) }
                .build()
        }

        val message = Notification.MessagingStyle.Message(messageText, whenPosted, participant)
        message.extras.putString(MESSAGE_ID, revision)
        val media = settings.mediaPreview && !selfAuthored && peer.ref.available &&
            (chatType == CHAT_TYPE_PRIVATE || group) && QQMedia.canPreview(messageText)
        // Two consecutive pictures can have the same timestamp, sender and placeholder text.
        val mediaKey = if (media) {
            conversationId("$chatType/$talker/${peer.ref.identity}").also { message.extras.putString(MEDIA_KEY, it) }
        } else null

        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        val previousForConversation = active(manager, tag, id)
            ?.takeIf { it.extras?.getString(CONVERSATION) == key }
        val restored = conversationHistory(manager, key)
        val entries = synchronized(stateLock) {
            val previous = normalize(history[talker]?.messages ?: restored)
            val old = if (settings.mediaPreview) previous else previous.map { it.withoutQQPreview() }
            val duplicate = old.any {
                if (mediaKey != null) it.extras.getString(MEDIA_KEY) == mediaKey
                else it.timestamp == message.timestamp && it.text == message.text &&
                    it.senderPerson?.key == message.senderPerson?.key
            } || (
                selfAuthored && old.lastOrNull()?.let {
                    it.senderPerson?.key == self.key && sameBubble(it, message)
                } == true
                )
            val next = (if (duplicate) old else mergeDuplicates(old + message)).takeLast(settings.historyLimit)
            remember(talker, History(revision, next))
            trace(module, "qq_history", "previous=${old.size} bundled=${next.size} restored=${restored.size}")
            next
        }

        return source.conversationBuilder(context, self, entries, group, conversation)
            .setOnlyAlertOnceForConversationUpdate(previousForConversation, key, CONVERSATION).apply {
            icon?.let(::setLargeIcon)
            // QQ puts "(N条新消息)" in the title, which the conversation name strips. Surface it as
            // the card's sub text instead of letting the information disappear.
            if (peer.unread > 0) {
                setSubText("${peer.unread} 条未读")
                setNumber(peer.unread.toInt())
            }
            setDeleteIntent(
                actionIntent(context, DISMISS, talker, chatType, tag, id, revision, source.deleteIntent)
            )

            val actions = source.actions.orEmpty().toMutableList()
            if (actions.none { action -> action.remoteInputs.orEmpty().any { it.allowFreeFormInput } }) {
                actions += Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_send),
                    "回复",
                    actionIntent(context, REPLY, talker, chatType, tag, id, revision),
                )
                    .addRemoteInput(RemoteInput.Builder(KEY_TEXT).setLabel("输入回复内容").build())
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .setAllowGeneratedReplies(false)
                    .setAuthenticationRequired(true)
                    .build()
            }
            if (!settings.hideRead) {
                actions += Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_view),
                    "标为已读",
                    actionIntent(context, READ, talker, chatType, tag, id, revision),
                )
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ)
                    .setAuthenticationRequired(true)
                    .build()
            }
            setActions(*actions.toTypedArray())

            // A shortcut failure must never cost the notification itself.
            runCatching {
                val shortcutPerson = if (group && !selfAuthored) participant.toBuilder().setIcon(icon).build()
                    else participant
                addConversationShortcut(
                    context, key, talker, chatType, peer.uin, conversation, shortcutPerson, icon,
                )
            }
        }.buildConversation(context).also {
            // Builder.extras is a deprecated compatibility field that build() overwrites from
            // mUserExtras, so the extras are written into the finished Notification instead.
            it.extras.putString(CONVERSATION, key)
            it.extras.putString(REVISION, revision)
            if (mediaKey != null) {
                val pending = entries.lastOrNull { entry ->
                    entry.extras.getString(MEDIA_KEY) == mediaKey && entry.dataUri == null
                }
                pending?.extras?.getString(MESSAGE_ID)?.let { messageId ->
                    runCatching { addMediaPreview(module, context, peer, tag, id, messageId) }
                        .onFailure { error -> trace(module, "qq_media_setup_failed", NotificationDiagnostics.errorType(error)) }
                }
            }
        }
    }

    private fun addMediaPreview(
        module: XposedModule, context: Context, peer: Incoming, tag: String?, id: Int, messageId: String,
    ) {
        val host = context.applicationContext ?: context
        val classLoader = loader ?: host.classLoader
        fun pending(): Boolean = settings.enabled && settings.mediaPreview && synchronized(stateLock) {
            history[peer.talker]?.messages?.any {
                it.extras.getString(MESSAGE_ID) == messageId && it.dataUri == null
            } == true
        }
        fun report(stage: String, detail: String) = NotificationDiagnostics.record(module, messageId, stage, detail)
        report("qq_media_lookup", "id=${peer.ref.id != 0L} seq=${peer.ref.seq > 0}")
        QQMedia.resolve(host, classLoader, { appRuntime(classLoader) }, peer.talker, peer.chatType,
            peer.senderUid, peer.ref, ::pending, ::report) { mime, uri ->
            val talker = peer.talker
            val key = conversationId(talker)
            // A cache hit may beat QQ's queued notify(). Wait briefly for the matching active card.
            fun refresh(attempt: Int) {
                if (!pending()) return
                runCatching {
                    val saved = synchronized(stateLock) { history[talker] } ?: return
                    val manager = host.getSystemService(NotificationManager::class.java) ?: return
                    val card = current(manager, tag, id, saved.revision)
                    if (card == null || !card.matchesQQHistory(key, saved.revision, saved.messages)) {
                        if (attempt < 4) main.postDelayed({ refresh(attempt + 1) }, 100L shl attempt)
                        else report("qq_media_skipped", "reason=row_missing")
                        return
                    }
                    val updated = saved.messages.withQQPreview(messageId, mime, uri) ?: return
                    val refreshed = card.conversationBuilder(host, self, updated)
                        .setOnlyAlertOnce(true).buildConversation(host)
                    if (!active(manager, tag, id).matchesQQHistory(key, saved.revision, saved.messages) || !pending()) return
                    synchronized(stateLock) {
                        if (history[talker] !== saved) {
                            if (attempt < 4) main.postDelayed({ refresh(attempt + 1) }, 100)
                            return
                        }
                        manager.notify(tag, id, refreshed)
                        history[talker] = saved.copy(messages = updated)
                    }
                    report("qq_media_posted", "count=${updated.size}")
                }.onFailure { report("qq_media_update_failed", "error=${NotificationDiagnostics.errorType(it)}") }
            }
            main.post { refresh(0) }
        }
    }

    private fun Notification.Builder.addConversationShortcut(
        context: Context,
        key: String,
        talker: String,
        chatType: Int,
        uin: Long,
        label: String,
        participant: Person,
        icon: Icon?,
    ) {
        val shortcuts = context.getSystemService(ShortcutManager::class.java) ?: return
        val existing = runCatching {
            shortcuts.getShortcuts(ShortcutManager.FLAG_MATCH_DYNAMIC or ShortcutManager.FLAG_MATCH_CACHED)
                .firstOrNull { it.id == key }
        }.getOrNull()
        val activity = ComponentName(PACKAGE, LAUNCHER)
        // QQ builds its own notification click target the same way: the alias launcher intent plus
        // the peer extras its processor reads. A bare data URI would be ignored and only drop the
        // user on the conversation list.
        val chat = runCatching {
            val splash = Class.forName(LAUNCHER, false, loader)
            splash.getMethod("getAliasIntent", Context::class.java).invoke(null, context) as Intent
        }.getOrElse { Intent(Intent.ACTION_VIEW).setClassName(PACKAGE, LAUNCHER) }
            .putExtra("key_peerId", talker)
            .putExtra("key_peerUin", uin)
            .putExtra("key_chat_type", chatType)
            .putExtra("entrance", 6)
            .putExtra("key_notification_click_action", true)
            .putExtra("key_chat_name", label)
            .let { intent ->
                // QQ's own intent processor runs the click intent through BaseAIOUtils and retags it,
                // so a shortcut built without that step lands on the splash page instead of the chat.
                runCatching {
                    val utils = Class.forName("com.tencent.mobileqq.activity.aio.BaseAIOUtils", false, loader)
                    val prepare = utils.getMethod("g", Intent::class.java, IntArray::class.java)
                    prepare.invoke(null, intent, IntArray(0)) as Intent
                }.getOrElse { intent }
                    .setAction(MAIN_ACTION)
            }
        val iconVersion = if (icon == null) 1 else 3
        // Refresh an existing shortcut in place: Android keeps the user's per-conversation bubble
        // setting on it, so replacing it outright would discard that choice.
        val stale = existing?.isEnabled != true || existing.shortLabel?.toString() != label.take(40) ||
            (existing.extras?.getInt(SHORTCUT_ICON_VERSION) ?: 0) < iconVersion
        if (stale) {
            val shortcutIcon = icon?.let { adaptiveShortcutIcon(context, it) }
                ?: Icon.createWithResource(context, context.applicationInfo.icon)
            val info = ShortcutInfo.Builder(context, key)
                .setShortLabel(label.take(40))
                .setLongLabel(label.take(80))
                .setIcon(shortcutIcon)
                .setActivity(activity)
                .setIntent(chat)
                .setPerson(participant)
                .setLongLived(true)
                .setExtras(PersistableBundle().apply { putInt(SHORTCUT_ICON_VERSION, iconVersion) })
                .build()
            runCatching {
                if (existing?.isEnabled == true) shortcuts.updateShortcuts(listOf(info))
                else shortcuts.pushDynamicShortcut(info)
            }
        }
        setShortcutId(key)
        if (settings.bubbles) {
            runCatching {
                setBubbleMetadata(
                    Notification.BubbleMetadata.Builder(key)
                        .setDesiredHeight(560)
                        .setAutoExpandBubble(false)
                        .setSuppressNotification(false)
                        .build()
                )
            }
        }
    }

    /**
     * Fits the avatar into the visible part of an adaptive icon. The launcher mask crops the outer
     * extra-inset margin, so the bitmap is centred in the 2/3 viewport and its edges are clamped
     * into the bleed area instead of being cut off.
     */
    private fun adaptiveShortcutIcon(context: Context, source: Icon): Icon? {
        val appIcon = Icon.createWithResource(context, context.applicationInfo.icon)
        val loaded = source.loadDrawable(context) ?: return appIcon
        val drawable = if (loaded is BitmapDrawable && loaded.bitmap.config == Bitmap.Config.HARDWARE) {
            BitmapDrawable(context.resources, loaded.bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return appIcon)
        } else {
            loaded
        }
        if (drawable is AdaptiveIconDrawable) return source
        val width = drawable.intrinsicWidth.coerceAtLeast(1)
        val height = drawable.intrinsicHeight.coerceAtLeast(1)
        val size = 216
        val viewport = Math.round(size / (1f + 2f * AdaptiveIconDrawable.getExtraInsetFraction()))
            .coerceAtLeast(1)
        val inset = (size - viewport) / 2f
        val scale = viewport.toFloat() / minOf(width, height)
        val inner = Bitmap.createBitmap(viewport, viewport, Bitmap.Config.ARGB_8888)
        val innerCanvas = Canvas(inner)
        innerCanvas.translate((viewport - width * scale) / 2f, (viewport - height * scale) / 2f)
        innerCanvas.scale(scale, scale)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(innerCanvas)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val shader = BitmapShader(inner, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(Matrix().apply { setTranslate(inset, inset) })
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader }
        Canvas(bitmap).drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        inner.recycle()
        return Icon.createWithAdaptiveBitmap(bitmap)
    }

    // ------------------------------------------------------------- actions

    private fun receiveAction(
        module: XposedModule,
        receiver: BroadcastReceiver,
        context: Context,
        intent: Intent,
    ) {
        val talker = intent.getStringExtra("talker")
        val revision = intent.getStringExtra(REVISION)
        val tag = intent.getStringExtra("tag")
        val id = intent.getIntExtra("id", 0)
        if (talker.isNullOrBlank() || revision.isNullOrBlank() || !matchesActionRoute(intent, talker, tag, id, revision)) {
            module.log(Log.WARN, TAG, "QQ notification action arrived without valid routing data", null)
            return
        }
        if (intent.action == DISMISS) {
            synchronized(stateLock) {
                if (history[talker]?.revision == revision) history.remove(talker)
            }
            intent.getParcelableExtra("original", PendingIntent::class.java)?.send()
            return
        }
        if (!settings.enabled) return

        val text = if (intent.action == REPLY) {
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_TEXT)?.toString()
                ?.takeIf(String::isNotBlank)
                ?: run {
                    trace(module, "reply_rejected", "reason=remote_input_missing")
                    return
                }
        } else {
            null
        }

        val chatType = intent.getIntExtra("chatType", 1)
        val pending = receiver.goAsync()
        val deadline = SystemClock.uptimeMillis() + 7_000
        main.post {
            performAction(module, context, tag, id, talker, chatType, text, revision, deadline, pending::finish)
        }
    }

    private fun performAction(
        module: XposedModule,
        context: Context,
        tag: String?,
        id: Int,
        talker: String,
        chatType: Int,
        text: String?,
        revision: String,
        deadline: Long,
        finish: () -> Unit,
    ) {
        var retryScheduled = false
        try {
            if (!settings.enabled) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val before = current(manager, tag, id, revision)
            val done = if (text == null) markRead(talker, chatType) else sendText(talker, chatType, text)
            if (!done && SystemClock.uptimeMillis() < deadline) {
                retryScheduled = true
                main.postDelayed(
                    { performAction(module, context, tag, id, talker, chatType, text, revision, deadline, finish) },
                    250,
                )
                return
            }
            if (!done) {
                trace(module, "action_failed", if (text == null) "read" else "reply")
                return
            }
            if (text == null) {
                synchronized(stateLock) {
                    if (history[talker]?.revision == revision) history.remove(talker)
                }
                if (current(manager, tag, id, revision) != null) {
                    synchronized(stateLock) { explicitCancellation.add(tag to id) }
                    manager.cancel(tag, id)
                }
                trace(module, "read_ok", "")
                return
            }
            echoTalker = talker
            echoText = text
            echoAt = SystemClock.uptimeMillis()
            val next = synchronized(stateLock) {
                val stored = history[talker]
                // A reply from an older card still belongs to this chat. Keep any messages received since.
                val prior = stored?.messages ?: before?.conversationMessages().orEmpty()
                val next = appendReply(prior, text, clearReceived = stored == null || stored.revision == revision)
                remember(talker, History(stored?.revision ?: revision, next))
                next
            }
            runCatching { markRead(talker, chatType) }
            val latest = current(manager, tag, id, revision) ?: return
            if (synchronized(stateLock) { history[talker]?.revision != revision }) return
            val builder = latest.conversationBuilder(context, self, next).apply {
                setOnlyAlertOnce(true)
                setAutoCancel(true)
                setRemoteInputHistory(null)
            }
            val refreshed = builder.buildConversation(context)
            refreshed.extras.putString(REVISION, revision)
            refreshed.extras.putString(CONVERSATION, conversationId(talker))
            manager.notify(tag, id, refreshed)
            trace(module, "reply_refresh_posted", "")
        } catch (error: Throwable) {
            module.log(Log.WARN, TAG, "QQ notification action failed", error)
        } finally {
            if (!retryScheduled) runCatching { finish() }
        }
    }

    private fun sendText(talker: String, chatType: Int, text: String): Boolean {
        val helper = runCatching {
            val type = Class.forName(SEND_HELPER, false, loader)
            val route = Class.forName(ROUTE, false, loader)
            route.getMethod("api", Class::class.java).invoke(null, type)
        }.getOrNull() ?: return false
        return runCatching {
            helper.javaClass.getMethod(
                "sendText",
                String::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).invoke(helper, talker, chatType, text)
            true
        }.onFailure {
            Log.w(TAG, "Could not send the QQ reply", it)
        }.getOrDefault(false)
    }

    private fun markRead(talker: String, chatType: Int): Boolean {
        // IChatsUtil is a QRouteApi, not an IRuntimeService, so it must come from QRoute.api().
        val chats = runCatching {
            val type = Class.forName(CHATS_UTIL, false, loader)
            val route = Class.forName(ROUTE, false, loader)
            route.getMethod("api", Class::class.java).invoke(null, type)
        }.getOrNull() ?: return false
        return runCatching {
            chats.javaClass.getMethod(
                "clearUnreadCount",
                String::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).invoke(chats, talker, chatType, "")
            true
        }.onFailure {
            Log.w(TAG, "Could not mark the QQ conversation as read", it)
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------- helpers

    private fun active(manager: NotificationManager, tag: String?, id: Int): Notification? =
        manager.activeNotifications.firstOrNull { it.tag == tag && it.id == id }?.notification

    private fun current(manager: NotificationManager, tag: String?, id: Int, revision: String): Notification? =
        active(manager, tag, id)?.takeIf { it.extras?.getString(REVISION) == revision }

    private fun conversationHistory(manager: NotificationManager, key: String): List<Notification.MessagingStyle.Message> =
        manager.activeNotifications.asSequence()
            .filter { it.notification.extras?.getString(CONVERSATION) == key }
            .maxByOrNull { it.postTime }?.notification?.conversationMessages().orEmpty()

    /** Call with stateLock held. */
    private fun remember(talker: String, value: History) {
        history.remove(talker)
        history[talker] = value
        if (history.size > 64) history.remove(history.keys.first())
    }

    /**
     * Older builds stored our own echoes under the peer's [Person], which made the bubble show the
     * other party's picture. Rewriting them to [self] keeps the neutral avatar and lets the merge
     * step recognise them as ours.
     */
    private fun normalize(
        messages: List<Notification.MessagingStyle.Message>,
    ): List<Notification.MessagingStyle.Message> = messages.map { message ->
        val person = message.senderPerson
        if (person?.name?.toString() == SELF_NAME && person.key != self.key) {
            Notification.MessagingStyle.Message(message.text, message.timestamp, self).also { copy ->
                message.extras?.let { copy.extras.putAll(it) }
                if (message.dataUri != null) copy.setData(message.dataMimeType, message.dataUri)
            }
        } else {
            message
        }
    }

    private fun appendReply(
        previous: List<Notification.MessagingStyle.Message>,
        text: String,
        clearReceived: Boolean,
    ): List<Notification.MessagingStyle.Message> {
        val base = normalize(previous).let { messages ->
            if (settings.mediaPreview) messages else messages.map { it.withoutQQPreview() }
        }
        val kept = if (clearReceived && settings.clearHistory) base.filter { it.senderPerson?.key == self.key } else base
        // No icon on purpose: SystemUI then falls back to its own default avatar, which is the
        // neutral grey one rather than the other party's picture.
        val message = Notification.MessagingStyle.Message(text, System.currentTimeMillis(), self)
        return mergeDuplicates(kept + message).takeLast(settings.historyLimit)
    }

    /**
     * Collapses the two copies of a reply that can end up next to each other: the one we add locally
     * (keyed shadereply.self, no icon) and QQ's own echo of the same message (keyed by the peer). A
     * pair only merges when exactly one of the two is ours, so the same text sent twice by us, or
     * said twice by the other side, still shows up twice.
     */
    private fun mergeDuplicates(
        messages: List<Notification.MessagingStyle.Message>,
    ): List<Notification.MessagingStyle.Message> {
        val merged = ArrayList<Notification.MessagingStyle.Message>(messages.size)
        for (message in messages) {
            val last = merged.lastOrNull()
            val mine = message.senderPerson?.key == self.key
            val lastMine = last?.senderPerson?.key == self.key
            val echo = last != null && mine != lastMine &&
                sameBubble(last, message) &&
                kotlin.math.abs(message.timestamp - last.timestamp) < ECHO_WINDOW
            if (echo) {
                // Keep the plain copy: SystemUI draws its neutral default avatar for it, while the
                // echo carries the conversation picture, which reads as if the peer wrote the reply.
                if (mine) merged[merged.size - 1] = message
                continue
            }
            merged.add(message)
        }
        return merged
    }

    /**
     * QQ truncates a multi line message at the first line break when it builds the notification text,
     * so the echo of our own reply can be a strict prefix of the copy we assembled from the full text.
     * Whitespace is normalised before comparing for the same reason.
     */
    private fun sameBubble(
        a: Notification.MessagingStyle.Message,
        b: Notification.MessagingStyle.Message,
    ): Boolean {
        val leftRaw = a.text.toString()
        val rightRaw = b.text.toString()
        val left = leftRaw.replace(WHITESPACE, " ").trim()
        val right = rightRaw.replace(WHITESPACE, " ").trim()
        if (left == right) return true
        val shorterRaw = if (leftRaw.length < rightRaw.length) leftRaw else rightRaw
        val longerRaw = if (leftRaw.length < rightRaw.length) rightRaw else leftRaw
        val firstLine = longerRaw.substringBefore('\n').trim()
        val shorter = shorterRaw.replace(WHITESPACE, " ").trim()
        val first = firstLine.replace(WHITESPACE, " ").trim()
        return shorter.isNotEmpty() && shorter == first
    }

    /**
     * QQ posts its own notification for a message we just sent. The reply path already refreshed the
     * conversation notification with that message, so letting QQ post its copy adds a second bubble
     * carrying the peer's picture and, on one-to-one chats, a visible "我" prefix.
     */
    /**
     * QQ announces a message we sent from here as a separate notification of its own: the title is
     * just "我" (or the body starts with "我： ") and the large icon is the conversation picture. It
     * arrives on a path that does not always run the builder, so this check must not depend on a
     * captured conversation - the reply window alone is enough to recognise it.
     */
    private fun isEcho(source: Notification): Boolean {
        if (echoTalker == null) return false
        if (SystemClock.uptimeMillis() - echoAt > ECHO_GUARD) return false
        val sent = echoText?.replace(WHITESPACE, " ")?.trim().orEmpty()
        if (sent.isEmpty()) return false
        val extras = source.extras ?: return false
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title != SELF_NAME && !text.startsWith(SELF_PREFIX) && !text.startsWith(SELF_PREFIX_TIGHT)) {
            return false
        }
        val body = when {
            text.startsWith(SELF_PREFIX) -> text.substring(SELF_PREFIX.length).trimStart()
            text.startsWith(SELF_PREFIX_TIGHT) -> text.substring(SELF_PREFIX_TIGHT.length).trimStart()
            else -> text
        }.replace(WHITESPACE, " ").trim()
        val firstLine = sent.substringBefore('\n').trim()
        return body.isNotEmpty() && (body == sent || body == firstLine)
    }

    private fun actionIntent(
        context: Context,
        action: String,
        talker: String,
        chatType: Int,
        tag: String?,
        id: Int,
        revision: String,
        original: PendingIntent? = null,
    ): PendingIntent {
        val isReply = action == REPLY
        val intent = Intent(action)
            .setComponent(ComponentName(PACKAGE, RECEIVER))
            .setData(if (isReply) replyRoute(talker, tag, id) else revisionRoute(revision))
            .putExtra("talker", talker)
            .putExtra("chatType", chatType)
            .putExtra("tag", tag)
            .putExtra("id", id)
            .putExtra(REVISION, revision)
        if (original != null) intent.putExtra("original", original)
        val flags = if (isReply) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    private fun matchesActionRoute(intent: Intent, talker: String, tag: String?, id: Int, revision: String): Boolean =
        if (intent.action == REPLY) {
            intent.data == replyRoute(talker, tag, id)
        } else {
            intent.data == revisionRoute(revision)
        }

    private fun revisionRoute(revision: String): Uri = Uri.parse("shadereply://notification/$revision")

    private fun replyRoute(talker: String, tag: String?, id: Int): Uri {
        val builder = Uri.Builder()
            .scheme("shadereply")
            .authority("reply")
            .appendPath(conversationId(talker))
            .appendPath(id.toString())
        tag?.let { builder.appendPath(conversationId(it)) }
        return builder.build()
    }

    private fun conversationId(talker: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(talker.toByteArray())
        return "shadereply." + digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun trace(module: XposedModule, stage: String, detail: String) {
        if (!NotificationDiagnostics.isEnabled()) return
        NotificationDiagnostics.record(module, TAG, stage, "process=$process $detail")
    }
}
