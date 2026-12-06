package app.commonplace.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** True when the user turned animations off in the Android settings ("Remove animations"). */
@Composable
fun rememberReduceMotion(): Boolean {
    val ctx = LocalContext.current
    return remember { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/** Keys whose entrance already played in this process: an item scrolled back into view does not rise again. */
private val entered = HashSet<Any>()

/** 0 to 1 the first time [key] appears, then always 1. A null [key] or "Remove animations" skips to 1. */
@Composable
fun rememberSweep(key: Any?, delayMs: Int = 0, durationMs: Int = 420): Float {
    val reduce = rememberReduceMotion()
    val first = remember(key) { key != null && !reduce && entered.add(key) }
    val p = remember(key) { Animatable(if (first) 0f else 1f) }
    LaunchedEffect(key) {
        if (first) {
            delay(delayMs.toLong())
            p.animateTo(1f, tween(durationMs, easing = FastOutSlowInEasing))
        }
    }
    return p.value
}

/**
 * Fade in and rise by [rise] the first time an element with [key] appears, after [delayMs].
 * Only transform and alpha change, so the layout never moves.
 */
fun Modifier.riseIn(key: Any, delayMs: Int = 0, rise: Dp = 16.dp, enabled: Boolean = true): Modifier = composed {
    val reduce = rememberReduceMotion()
    val first = remember(key) { entered.add(key) }
    if (!enabled || !first || reduce) return@composed this
    val p = remember(key) { Animatable(0f) }
    LaunchedEffect(key) {
        delay(delayMs.toLong())
        p.animateTo(1f, tween(320, easing = FastOutSlowInEasing))
    }
    val px = with(LocalDensity.current) { rise.toPx() }
    graphicsLayer {
        alpha = p.value
        translationY = (1f - p.value) * px
    }
}

/**
 * A count that follows [target] frame by frame, so text that arrives in bursts appears at an even pace.
 * It starts at the target and stays about 0.2 s behind while the target grows. After [live] ends, it closes the gap fast.
 */
@Composable
fun rememberReveal(key: Any, live: Boolean, target: () -> Int): IntState {
    val reduce = rememberReduceMotion()
    val goal by rememberUpdatedState(target)
    val isLive by rememberUpdatedState(live)
    val shown = remember(key) { mutableIntStateOf(target()) }
    LaunchedEffect(key, reduce) {
        var last = 0L
        var carry = 0f
        snapshotFlow { goal() }.collectLatest { end ->
            if (reduce || end < shown.intValue) shown.intValue = end
            while (shown.intValue < end) {
                val now = withFrameNanos { it }
                val seconds = if (last == 0L) 0f else (now - last) / 1e9f
                last = now
                // Units per second: in proportion to the gap, with a floor so that the last units arrive.
                carry += maxOf(if (isLive) 20f else 200f, (end - shown.intValue) / 0.2f) * seconds
                val step = carry.toInt()
                carry -= step
                shown.intValue = minOf(end, shown.intValue + step)
            }
            last = 0L
        }
    }
    return shown
}
