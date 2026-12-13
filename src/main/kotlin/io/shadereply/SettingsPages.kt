package io.shadereply

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val pageEasing = CubicBezierEasing(0.2f, 0.7f, 0.25f, 1f)

@Composable
internal fun <T : Any> SettingsPages(
    stack: List<T>,
    onBack: () -> Unit,
    content: @Composable (T) -> Unit,
) {
    val depth = stack.lastIndex
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val position = remember { Animatable(depth.toFloat()) }
    val scope = rememberCoroutineScope()
    var displayed by remember { mutableStateOf(stack) }
    var dragging by remember { mutableStateOf(false) }

    suspend fun settle() {
        val distance = abs(depth - position.value)
        if (distance > 0f) {
            val duration = (240 * distance).roundToInt().coerceIn(80, 240)
            position.animateTo(depth.toFloat(), tween(duration, easing = pageEasing))
        }
        displayed = stack
    }

    LaunchedEffect(stack) {
        // Retain the outgoing page until its last frame, including an interrupted push.
        if (stack.size >= displayed.size) displayed = stack
        settle()
    }
    PredictiveBackHandler(enabled = depth > 0) { events ->
        val start = position.value.coerceIn(depth - 1f, depth.toFloat())
        try {
            events.collect { event ->
                dragging = true
                position.snapTo(start - (start - depth + 1f) * event.progress.coerceIn(0f, 1f))
            }
            onBack()
        } catch (cancelled: CancellationException) {
            scope.launch { settle() }
            throw cancelled
        } finally {
            dragging = false
        }
    }

    Box(Modifier.fillMaxSize().clipToBounds()) {
        displayed.forEachIndexed { index, page ->
            if (index < depth - 1) return@forEachIndexed
            key(page) {
                val input = if (index == depth && !dragging && displayed == stack) Modifier else {
                    Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    }
                }
                Box(Modifier.fillMaxSize().graphicsLayer {
                    // Read progress only during drawing, keeping measurement out of the frame loop.
                    val offset = (index - position.value).coerceIn(-1f, 1f)
                    translationX = direction * size.width * if (offset >= 0f) offset else offset * 0.18f
                }.then(input)) {
                    content(page)
                }
            }
        }
    }
}
