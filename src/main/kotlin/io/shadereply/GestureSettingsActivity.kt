package io.shadereply

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.libxposed.service.XposedService
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardDefaults
import io.github.suqi8.coui.kmp.basic.HorizontalDivider
import io.github.suqi8.coui.kmp.basic.Scaffold
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TopAppBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.ListPreference
import io.github.suqi8.coui.kmp.preference.ListPreferenceEntry
import io.github.suqi8.coui.kmp.preference.SliderPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.theme.darkColorScheme
import io.github.suqi8.coui.kmp.theme.lightColorScheme
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class GestureSettingsActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) postTestNotification() else toast("允许通知后才能发送测试通知")
    }
    private val serviceWorker = Executors.newSingleThreadExecutor()
    private val module get() = application as ModuleApplication
    private val launcher by lazy { ComponentName(this, "$packageName.Launcher") }
    private val version by lazy { packageManager.getPackageInfo(packageName, 0) }

    private var savedGestures = GestureConfig.DEFAULT
    private var settings by mutableStateOf(GestureConfig.DEFAULT)
    private var weChat by mutableStateOf(WeChatConfig())
    private var qq by mutableStateOf(QQConfig())
    private var detailedLogging by mutableStateOf(false)
    private var activation by mutableStateOf(Activation(ModuleState.CHECKING))
    private var hiddenIcon by mutableStateOf(false)
    private var checkingScope by mutableStateOf(false)
    private var restartTargets by mutableStateOf<ScopeRestart?>(null)
    // The system bubble preference is stored per package, so keep one entry per package name.
    private val bubblePreferences = mutableStateMapOf<String, Int>()
    private var applyingBubblePreference by mutableStateOf<String?>(null)
    private var restarting by mutableStateOf(false)
    private var statusRequest = 0

    private data class Activation(val state: ModuleState, val framework: String? = null)

    private enum class ModuleState(val label: String, val detail: String) {
        CHECKING("检查中", "正在读取模块状态"),
        INACTIVE("未激活", "请在 LSPosed 中启用模块，再重启作用域"),
        NO_SCOPE("待激活", "请在 LSPosed 中勾选需要启用的应用"),
        PENDING("待激活", "重启作用域后加载模块"),
        RUNNING("已激活", "模块正在作用域中运行"),
        STALE("已激活", "重启作用域后加载新版"),
        UNKNOWN("状态未知", "LSPosed 未提供模块运行状态"),
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        savedGestures = GestureConfig.readLocal(this)
        settings = savedGestures
        weChat = WeChatConfig.read(WeChatConfig.local(this))
        qq = QQConfig.read(QQConfig.local(this))
        detailedLogging = DiagnosticSettings.readLocal(this)
        if (savedInstanceState?.getBoolean("confirm_restart") == true) {
            restartTargets = ScopeRestart(savedInstanceState.getBoolean("restart_system_ui"),
                savedInstanceState.getBoolean("restart_wechat"),
                savedInstanceState.getBoolean("restart_qq"))
        }
        hiddenIcon = packageManager.getComponentEnabledSetting(launcher) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        setContent {
            COUITheme(colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                SettingsScreen()
            }
        }
    }

    private enum class Page(val title: String) {
        HOME("通知快捷回复"), GESTURES("回复手势"), WECHAT("微信通知"), QQ("QQ 通知"),
    }

    @Composable
    private fun SettingsScreen() {
        var page by rememberSaveable { mutableStateOf(Page.HOME) }
        val homeScroll = rememberScrollState()
        val back = { page = Page.HOME }
        val stack = if (page == Page.HOME) listOf(Page.HOME) else listOf(Page.HOME, page)
        SettingsPages(stack, back) { current ->
            Scaffold(topBar = {
                TopAppBar(title = current.title, showDivider = false, navigationIcon = {
                    if (current != Page.HOME) BackButton(back)
                })
            }) { insets ->
                val scroll = if (current == Page.HOME) homeScroll else rememberScrollState()
                Column(
                    Modifier.fillMaxSize().padding(insets).verticalScroll(scroll)
                        .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        when (current) {
                            Page.HOME -> HomePage { page = it }
                            Page.GESTURES -> {
                                HoldSettings()
                                PullSettings()
                            }
                            Page.WECHAT -> WeChatSettings()
                            Page.QQ -> QQSettings()
                        }
                    }
                }
                if (current == Page.HOME) RestartDialog()
            }
        }
    }

    @Composable
    private fun HomePage(open: (Page) -> Unit) {
        ActivationCard()
        Group {
            SwitchPreference(
                title = "回复后关闭通知", checked = weChat.closeAfterReply,
                summary = "所有应用快捷回复后收起弹窗并移除对应通知",
                onCheckedChange = { updateWeChat(weChat.copy(closeAfterReply = it)) },
            )
            RowDivider()
            val gestures = when {
                settings.hold() && settings.pull() -> "长按、下拉"
                settings.hold() -> "长按"
                settings.pull() -> "下拉"
                else -> "已关闭"
            }
            ArrowPreference(title = Page.GESTURES.title, statusText = gestures, onClick = { open(Page.GESTURES) })
            RowDivider()
            ArrowPreference(title = Page.WECHAT.title, statusText = if (weChat.enabled) "已开启" else "已关闭",
                onClick = { open(Page.WECHAT) })
            RowDivider()
            ArrowPreference(title = Page.QQ.title, statusText = if (qq.enabled) "已开启" else "已关闭",
                onClick = { open(Page.QQ) })
            RowDivider()
            ArrowPreference(title = "发送测试通知", onClick = ::postTestNotification)
        }
        SettingsSection("模块管理") { ModuleSettings() }
    }

    @Composable
    private fun SettingsSection(title: String, content: @Composable () -> Unit) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 5.dp).semantics { heading() },
                style = COUITheme.textStyles.subtitle,
                color = COUITheme.colorScheme.onSurfaceVariantSummary,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }

    @Composable
    private fun ModuleSettings() {
        Group {
            ArrowPreference(
                title = when {
                    checkingScope -> "正在读取作用域…"
                    restarting -> "正在重启作用域…"
                    else -> "重启作用域"
                },
                enabled = !checkingScope && !restarting && restartTargets == null,
                onClick = ::confirmScopeRestart,
            )
            RowDivider()
            SwitchPreference(
                title = "隐藏桌面图标", checked = hiddenIcon,
                summary = "隐藏后从 LSPosed 打开。开启会撤销本应用的通知权限。",
                onCheckedChange = ::setLauncherHidden,
            )
            RowDivider()
            SwitchPreference(
                title = "详细日志", checked = detailedLogging,
                onCheckedChange = ::updateLogging,
            )
            RowDivider()
            ArrowPreference(title = "恢复默认设置", onClick = {
                settings = GestureConfig.DEFAULT
                saveGestures()
                updateWeChat(WeChatConfig())
                updateQQ(QQConfig())
                updateLogging(false)
            })
            RowDivider()
            ArrowPreference(title = "关于", statusText = "v${version.versionName}", onClick = {
                startActivity(Intent(this, AboutActivity::class.java))
            })
        }
    }

    private fun postTestNotification() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val app = applicationContext
        serviceWorker.execute {
            val posted = runCatching {
                app.getSystemService(NotificationManager::class.java).areNotificationsEnabled() && TestNotification.post(app)
            }.getOrDefault(false)
            if (!posted) runOnUiThread {
                if (!isDestroyed) toast("请在系统设置中开启 ShadeReply 的测试通知")
            }
        }
    }

    @Composable
    private fun RestartDialog() {
        val targets = restartTargets
        OverlayDialog(
            show = targets != null,
            title = "确认重启作用域？",
            summary = targets?.let {
                buildString {
                    append("将重启${it.description()}。")
                    if (it.systemUi) append("状态栏和通知栏会暂时隐藏。")
                    if (it.weChat) append("微信会关闭并重新打开。")
                    if (it.qq) append("QQ 会关闭并重新打开。")
                    append("首次使用需授予 Root 权限。")
                }
            },
            onDismissRequest = { restartTargets = null },
        ) {
            DialogButtonBar(
                modifier = Modifier.padding(horizontal = 8.dp),
                negative = DialogButtonBarAction(text = "取消", onClick = { restartTargets = null }),
                positive = DialogButtonBarAction(
                    text = "确认重启",
                    onClick = {
                        if (targets != null && restartTargets === targets) {
                            restartTargets = null
                            restartScope(targets)
                        }
                    },
                    recommended = true,
                ),
            )
        }
    }

    @Composable
    private fun ActivationCard() {
        val dark = isSystemInDarkTheme()
        val state = activation.state
        val running = state == ModuleState.RUNNING || state == ModuleState.STALE
        val pending = state == ModuleState.PENDING || state == ModuleState.NO_SCOPE
        val background = when {
            running -> if (dark) Color(0xFF195939) else Color(0xFF147648)
            pending -> if (dark) Color(0xFF4B361E) else Color(0xFFFFEDD5)
            else -> COUITheme.colorScheme.surfaceContainer
        }
        val foreground = when {
            running -> Color.White
            pending -> if (dark) Color(0xFFFFDBA9) else Color(0xFF6C3F13)
            else -> COUITheme.colorScheme.onSurfaceContainer
        }
        Card(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            },
            colors = CardDefaults.defaultColors(color = background, contentColor = foreground),
            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Canvas(Modifier.size(36.dp)) {
                    drawCircle(foreground.copy(alpha = 0.16f))
                    val stroke = 2.6.dp.toPx()
                    if (running) {
                        val corner = Offset(size.width * 0.45f, size.height * 0.59f)
                        drawLine(foreground, Offset(size.width * 0.33f, size.height * 0.48f), corner,
                            stroke, StrokeCap.Round)
                        drawLine(foreground, corner, Offset(size.width * 0.67f, size.height * 0.38f),
                            stroke, StrokeCap.Round)
                    } else {
                        drawLine(foreground, Offset(center.x, size.height * 0.33f),
                            Offset(center.x, size.height * 0.50f), stroke, StrokeCap.Round)
                        drawCircle(foreground, radius = 1.4.dp.toPx(),
                            center = Offset(center.x, size.height * 0.65f))
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(state.label, color = foreground, style = COUITheme.textStyles.title2,
                        fontWeight = FontWeight.Bold)
                    val subtitle = if (running) activation.framework ?: state.detail else state.detail
                    Text(subtitle, color = foreground.copy(alpha = if (running) 0.92f else 0.85f),
                        style = COUITheme.textStyles.subtitle)
                    if (state == ModuleState.STALE && subtitle != state.detail) {
                        Text(state.detail, color = foreground.copy(alpha = 0.92f),
                            style = COUITheme.textStyles.subtitle)
                    }
                }
            }
        }
    }

    @Composable
    private fun HoldSettings() {
        Group {
            SwitchPreference(
                title = "长按回复", checked = settings.hold(),
                onCheckedChange = {
                    update(hold = it)
                    saveGestures()
                },
            )
            RowDivider()
            DistanceSlider("长按时长", "毫秒", settings.holdMs(), GestureConfig.HOLD_MIN,
                GestureConfig.HOLD_MAX, 10, settings.hold()) { update(time = it) }
        }
    }

    @Composable
    private fun PullSettings() {
        Group {
            SwitchPreference(
                title = "下拉回复", checked = settings.pull(),
                onCheckedChange = {
                    update(pull = it)
                    saveGestures()
                },
            )
            RowDivider()
            DistanceSlider("横幅下拉距离", "dp", settings.bannerDp(), GestureConfig.BANNER_MIN,
                GestureConfig.BANNER_MAX, 1, settings.pull()) { update(banner = it) }
            RowDivider()
            DistanceSlider("通知栏卡片下拉距离", "dp", settings.shadeDp(), GestureConfig.SHADE_MIN,
                GestureConfig.SHADE_MAX, 1, settings.pull()) { update(shade = it) }
        }
    }

    @Composable
    private fun WeChatSettings() {
        Group {
            SwitchPreference(
                title = "微信通知增强", checked = weChat.enabled,
                summary = "首次启用需在 LSPosed 勾选微信并重启微信",
                onCheckedChange = { updateWeChat(weChat.copy(enabled = it)) },
            )
            if (weChat.enabled) {
                RowDivider()
                SwitchPreference(
                    title = "隐藏「标为已读」", checked = weChat.hideRead,
                    onCheckedChange = { updateWeChat(weChat.copy(hideRead = it)) },
                )
            }
        }
        if (!weChat.enabled) return

        SettingsSection("聊天记录") {
            Group {
                SwitchPreference(
                    title = "回复后清空收到的消息", checked = weChat.clearHistory,
                    onCheckedChange = { updateWeChat(weChat.copy(clearHistory = it)) },
                )
                if (weChat.closeAfterReply) {
                    RowDivider()
                    SwitchPreference(
                        title = "关闭通知后保留记录", checked = weChat.keepReplyHistory,
                        summary = "下次收到同一会话的消息时显示，微信退出后清空",
                        onCheckedChange = { updateWeChat(weChat.copy(keepReplyHistory = it)) },
                    )
                    if (weChat.keepReplyHistory) {
                        RowDivider()
                        ListPreference(
                            title = "保留条数", cancelButtonText = "取消",
                            entries = historyLimits.map { ListPreferenceEntry("$it 条") },
                            selectedIndex = historyLimits.indexOf(weChat.historyLimit),
                            onSelectedIndexChange = { updateWeChat(weChat.copy(historyLimit = historyLimits[it])) },
                        )
                    }
                }
            }
        }
        SettingsSection("媒体预览") {
            Group {
                ListPreference(
                    title = "图片预览", cancelButtonText = "取消",
                    entries = listOf(ListPreferenceEntry("关闭"), ListPreferenceEntry("缩略图"),
                        ListPreferenceEntry("优先大图")),
                    selectedIndex = weChat.imageMode,
                    onSelectedIndexChange = { updateWeChat(weChat.copy(imageMode = it)) },
                )
                RowDivider()
                SwitchPreference(
                    title = "等待贴纸预览", checked = weChat.waitSticker,
                    onCheckedChange = { updateWeChat(weChat.copy(waitSticker = it)) },
                )
                RowDivider()
                SwitchPreference(
                    title = "语音自动转文字", checked = weChat.voiceText,
                    onCheckedChange = { updateWeChat(weChat.copy(voiceText = it)) },
                )
            }
        }
        SettingsSection("聊天气泡") {
            Group {
                SwitchPreference(
                    title = "原生聊天气泡", checked = weChat.bubbles,
                    summary = "点按通知上的气泡图标，将该对话加入气泡",
                    onCheckedChange = { updateWeChat(weChat.copy(bubbles = it)) },
                )
                if (weChat.bubbles) {
                    RowDivider()
                    ListPreference(
                        title = "系统气泡设置", cancelButtonText = "取消",
                        entries = listOf(
                            ListPreferenceEntry("不允许气泡"),
                            ListPreferenceEntry("仅所选对话"),
                            ListPreferenceEntry("所有支持的对话"),
                        ),
                        selectedIndex = bubbleModes.indexOf(
                            bubblePreferences[WeChatNotifications.PACKAGE] ?: -1
                        ),
                        onSelectedIndexChange = {
                            applyBubblePreference(WeChatNotifications.PACKAGE, bubbleModes[it])
                        },
                        onExpandedChange = {
                            if (it) readBubblePreference(WeChatNotifications.PACKAGE)
                        },
                    )
                }
            }
        }
    }

    @Composable
    private fun QQSettings() {
        Group {
            SwitchPreference(
                title = "QQ 通知进化", checked = qq.enabled,
                summary = "对话样式、合并消息记录、快捷回复和标为已读。首次启用需在 LSPosed 勾选 QQ 并重启 QQ。",
                onCheckedChange = { updateQQ(qq.copy(enabled = it)) },
            )
            RowDivider()
            SwitchPreference(
                title = "原生聊天气泡", checked = qq.bubbles, enabled = qq.enabled,
                summary = "QQ 通知本身不带气泡，开启后把该对话加入气泡。系统气泡设置可选「仅所选对话」。",
                onCheckedChange = { updateQQ(qq.copy(bubbles = it)) },
            )
            RowDivider()
            ListPreference(
                title = "系统气泡设置", cancelButtonText = "取消",
                entries = listOf(
                    ListPreferenceEntry("不允许气泡"),
                    ListPreferenceEntry("仅所选对话"),
                    ListPreferenceEntry("所有支持的对话"),
                ),
                selectedIndex = bubbleModes.indexOf(
                    bubblePreferences[QQNotifications.PACKAGE] ?: -1
                ),
                onSelectedIndexChange = {
                    applyBubblePreference(QQNotifications.PACKAGE, bubbleModes[it])
                },
                enabled = qq.enabled && qq.bubbles,
                onExpandedChange = { if (it) readBubblePreference(QQNotifications.PACKAGE) },
            )
            RowDivider()
            SwitchPreference(
                title = "隐藏「标为已读」", checked = qq.hideRead, enabled = qq.enabled,
                onCheckedChange = { updateQQ(qq.copy(hideRead = it)) },
            )
            RowDivider()
            SwitchPreference(
                title = "图片和表情包预览", checked = qq.mediaPreview, enabled = qq.enabled,
                summary = "在通知中显示 QQ 已缓存的图片和表情包。闪照和隐藏内容的消息跳过预览。",
                onCheckedChange = { updateQQ(qq.copy(mediaPreview = it)) },
            )
            RowDivider()
            SwitchPreference(
                title = "回复后清空收到的消息", checked = qq.clearHistory, enabled = qq.enabled,
                onCheckedChange = { updateQQ(qq.copy(clearHistory = it)) },
            )
            RowDivider()
            ListPreference(
                title = "保留消息条数", cancelButtonText = "取消",
                entries = QQConfig.HISTORY_OPTIONS.map { count ->
                    ListPreferenceEntry("$count 条")
                },
                selectedIndex = QQConfig.HISTORY_OPTIONS.indexOf(qq.historyLimit),
                enabled = qq.enabled,
                onSelectedIndexChange = {
                    updateQQ(qq.copy(historyLimit = QQConfig.HISTORY_OPTIONS[it]))
                },
            )
        }
    }

    @Composable
    private fun RowDivider() {
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
    }

    @Composable
    private fun Group(content: @Composable () -> Unit) {
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp),
            cornerRadius = CardDefaults.GroupCornerRadius, weight = CardDefaults.GroupWeight,
        ) { content() }
    }

    @Composable
    private fun DistanceSlider(
        title: String, unit: String, value: Int, minimum: Int, maximum: Int,
        step: Int, enabled: Boolean, change: (Int) -> Unit,
    ) {
        SliderPreference(
            title = title, value = value.toFloat(),
            onValueChange = { change(minimum + ((it - minimum) / step).roundToInt() * step) },
            onValueChangeFinished = ::saveGestures,
            valueText = "$value $unit",
            valueRange = minimum.toFloat()..maximum.toFloat(),
            steps = (maximum - minimum) / step - 1,
            enabled = enabled,
        )
    }

    private fun update(
        hold: Boolean = settings.hold(), time: Int = settings.holdMs(),
        pull: Boolean = settings.pull(), banner: Int = settings.bannerDp(), shade: Int = settings.shadeDp(),
    ) {
        settings = GestureConfig(hold, time, pull, banner, shade)
    }

    override fun onResume() {
        super.onResume()
        hiddenIcon = packageManager.getComponentEnabledSetting(launcher) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        module.watchConnection(::refreshStatus)
        refreshStatus()
    }

    override fun onPause() {
        saveGestures()
        module.watchConnection(null)
        super.onPause()
    }

    override fun onDestroy() {
        serviceWorker.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("confirm_restart", restartTargets != null)
        outState.putBoolean("restart_system_ui", restartTargets?.systemUi == true)
        outState.putBoolean("restart_wechat", restartTargets?.weChat == true)
        outState.putBoolean("restart_qq", restartTargets?.qq == true)
        super.onSaveInstanceState(outState)
    }

    private fun refreshStatus() {
        if (isDestroyed) return
        val request = ++statusRequest
        val service = module.service()
        if (service == null) {
            window.decorView.postDelayed({
                if (!isDestroyed && statusRequest == request) {
                    activation = Activation(ModuleState.INACTIVE)
                }
            }, 900)
            return
        }
        serviceWorker.execute {
            val result = checkActivation(service)
            runOnUiThread {
                if (!isDestroyed && statusRequest == request) {
                    activation = result
                    Log.i("QuickReplySettings", "Module state ${result.state.name}")
                }
            }
        }
    }

    private fun checkActivation(service: XposedService): Activation {
        val state = try {
            val scope = service.scope
            val running = service.runningTargets.filter { target ->
                target.processName in scope ||
                    (WeChatNotifications.PACKAGE in scope && target.processName == "${WeChatNotifications.PACKAGE}:push") ||
                    (QQNotifications.PACKAGE in scope && target.processName.startsWith("${QQNotifications.PACKAGE}:"))
            }
            when {
                scope.isEmpty() -> ModuleState.NO_SCOPE
                running.isEmpty() -> ModuleState.PENDING
                running.any { it.loadedVersionCode != version.longVersionCode } -> ModuleState.STALE
                else -> ModuleState.RUNNING
            }
        } catch (_: RuntimeException) {
            ModuleState.UNKNOWN
        }
        val framework = if (state == ModuleState.RUNNING || state == ModuleState.STALE) {
            runCatching { "${service.frameworkName} ${service.frameworkVersion} · API ${service.apiVersion}" }
                .getOrNull()
        } else null
        return Activation(state, framework)
    }

    private fun confirmScopeRestart() {
        if (checkingScope || restarting || restartTargets != null) return
        val service = module.service()
        if (service == null) {
            toast("请先在 LSPosed 中启用模块")
            return
        }
        checkingScope = true
        serviceWorker.execute {
            val targets = runCatching {
                val scope = service.scope
                ScopeRestart(
                    ModuleApplication.SYSTEM_UI in scope,
                    WeChatNotifications.PACKAGE in scope,
                    QQNotifications.PACKAGE in scope,
                )
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                checkingScope = false
                when {
                    targets == null -> toast("无法读取 LSPosed 作用域")
                    !targets.hasTargets -> toast("请先在 LSPosed 中勾选作用域")
                    else -> restartTargets = targets
                }
            }
        }
    }

    private fun restartScope(targets: ScopeRestart) {
        if (restarting) return
        restarting = true
        Thread({
            val result = targets.run(android.os.Process.myUid() / 100_000)
            Log.i("QuickReplySettings", result)
            runOnUiThread {
                if (!isDestroyed) {
                    restarting = false
                    toast(result)
                    refreshStatus()
                    window.decorView.postDelayed(::refreshStatus, 1200)
                }
            }
        }, "QuickReplyRestart").start()
    }

    // The system uses 0 for none, 1 for all and 2 for selected conversations.
    private val bubbleModes = listOf(0, 2, 1)
    private val historyLimits = (WeChatConfig.MIN_HISTORY_LIMIT..WeChatConfig.MAX_HISTORY_LIMIT).toList()

    private fun readBubblePreference(packageName: String) {
        if (applyingBubblePreference != null) return
        serviceWorker.execute {
            val uid = runCatching {
                packageManager.getPackageUid(packageName, PackageManager.PackageInfoFlags.of(0))
            }.getOrNull()
            val preference = uid?.let { BubbleSettings.read(packageName, it) } ?: -1
            runOnUiThread {
                if (!isDestroyed && applyingBubblePreference == null) {
                    bubblePreferences[packageName] = preference
                }
            }
        }
    }

    private fun applyBubblePreference(packageName: String, value: Int) {
        if (applyingBubblePreference != null) return
        applyingBubblePreference = packageName
        serviceWorker.execute {
            val saved = BubbleSettings.apply(
                packageName, android.os.Process.myUid() / 100_000, value
            )
            runOnUiThread {
                if (!isDestroyed) {
                    applyingBubblePreference = null
                    if (saved) bubblePreferences[packageName] = value
                    else toast("无法保存系统气泡设置，请检查 Root 授权")
                }
            }
        }
    }

    private fun setLauncherHidden(hidden: Boolean) {
        if (!hidden) {
            packageManager.setComponentEnabledSetting(
                launcher,
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP,
            )
            hiddenIcon = false
            return
        }
        val hadNotificationPermission =
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (hadNotificationPermission) {
            // Android 10+ synthesizes an App Info launcher icon when a non-system app hides its
            // launcher entry while holding runtime permissions such as POST_NOTIFICATIONS.
            revokeSelfPermissionOnKill(Manifest.permission.POST_NOTIFICATIONS)
        }
        val canInstall = runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        hiddenIcon = true
        when {
            canInstall -> Toast.makeText(
                this,
                "已隐藏图标；若仍显示应用信息图标，请关闭本应用的「安装未知应用」权限",
                Toast.LENGTH_LONG,
            ).show()
            hadNotificationPermission -> toast("已隐藏桌面图标并撤销本应用通知权限")
            else -> toast("已隐藏桌面图标")
        }
        // Omit DONT_KILL_APP so revokeSelfPermissionOnKill and ACTION_PACKAGE_CHANGED take effect immediately.
        packageManager.setComponentEnabledSetting(
            launcher,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            0,
        )
    }

    private fun saveGestures() {
        if (settings == savedGestures) return
        settings.saveLocal(this)
        savedGestures = settings
        val resolver = applicationContext.contentResolver
        module.settingsWorker.execute {
            resolver.notifyChange(GestureConfig.URI, null, 0)
        }
    }

    private fun updateWeChat(value: WeChatConfig) {
        if (value == weChat) return
        weChat = value
        value.saveLocal(this)
        syncSettings(module::syncWeChatSettings)
    }

    private fun updateQQ(value: QQConfig) {
        if (value == qq) return
        qq = value
        if (!value.saveLocal(this)) {
            toast("QQ 设置保存失败")
            return
        }
        syncSettings(module::syncQQSettings)
    }

    private fun updateLogging(value: Boolean) {
        if (value == detailedLogging) return
        detailedLogging = value
        DiagnosticSettings.saveLocal(this, value)
        syncSettings(module::syncDiagnosticSettings)
    }

    private fun syncSettings(sync: () -> Boolean) {
        module.settingsWorker.execute {
            if (!sync()) runOnUiThread {
                if (!isDestroyed) toast("设置已保存，连接 LSPosed 后同步")
            }
        }
    }

    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
}
