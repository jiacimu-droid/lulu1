package com.jiacimu.lulu.study

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.COMPANION_MINI_WINDOW_DP
import com.jiacimu.lulu.design.LocalLuluAppearance
import kotlin.math.roundToInt

/**
 * Compact edge-docked timer window, matching the in-app phone window. It is Compose-owned:
 * no overlay permission is required, and it remains visible while navigating around Lulu. Returning
 * from this window reopens the same active timer rather than starting another Pomodoro session.
 */
@Composable
internal fun PomodoroMiniWindow(
    companion: PomodoroCompanionPreferences,
    onOpen: () -> Unit,
    onPauseResume: () -> Unit,
    onEnd: () -> Unit,
) {
    val density = LocalDensity.current
    var horizontalFraction by rememberSaveable { mutableFloatStateOf(1f) }
    var verticalFraction by rememberSaveable { mutableFloatStateOf(0f) }
    val legacyPalette = remember(companion.skin) { miniPalette(companion.skin) }
    val appearance = LocalLuluAppearance.current
    val colors = MaterialTheme.colorScheme
    val palette = if (appearance.id == "paper") legacyPalette else MiniPalette(
        surface = colors.surface.copy(alpha = .97f),
        text = colors.onSurface,
        muted = colors.onSurfaceVariant,
        accent = colors.primary,
        border = colors.outline,
        stop = colors.error,
    )
    val windowShape = RoundedCornerShape(if (appearance.id == "paper") 19.dp else appearance.corner.dp)
    val running = if (companion.timerMode == PomodoroTimerMode.CountUp) {
        companion.countUpRunning
    } else {
        companion.countdownRunning
    }
    val displaySeconds = if (companion.timerMode == PomodoroTimerMode.CountUp) {
        companion.countUpElapsedSeconds.coerceAtLeast(0)
    } else {
        companion.countdownRemainingSeconds.coerceAtLeast(0)
    }

    BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        // Fractions keep the whole card inside the safe area across rotation and resizing.
        // Focus starts in the top-right safe area.
        val windowSize = minOf(COMPANION_MINI_WINDOW_DP.dp, maxWidth, maxHeight)
        val windowPx = with(density) { windowSize.roundToPx() }
        val maxX = (constraints.maxWidth - windowPx).coerceAtLeast(0)
        val maxY = (constraints.maxHeight - windowPx).coerceAtLeast(0)

        Surface(
            modifier = Modifier
                .offset {
                    IntOffset((horizontalFraction * maxX).roundToInt(), (verticalFraction * maxY).roundToInt())
                }
                .size(windowSize)
                .pointerInput(maxX, maxY) {
                    detectDragGestures(
                        onDragEnd = {
                            horizontalFraction = if (horizontalFraction < .5f) 0f else 1f
                        },
                        onDrag = { change, amount ->
                            change.consume()
                            if (maxX > 0) horizontalFraction =
                                (horizontalFraction + amount.x / maxX).coerceIn(0f, 1f)
                            if (maxY > 0) verticalFraction =
                                (verticalFraction + amount.y / maxY).coerceIn(0f, 1f)
                        },
                    )
                }
                .clickable(onClickLabel = "返回专注计时", onClick = onOpen),
            shape = windowShape,
            color = palette.surface,
            contentColor = palette.text,
            border = BorderStroke(1.dp, palette.border),
            shadowElevation = 10.dp,
            tonalElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    when {
                        !running -> "已暂停"
                        companion.microRestRemainingSeconds > 0 -> "微休息"
                        else -> "专注中"
                    },
                    fontSize = 11.sp,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    formatPomodoroClock(displaySeconds),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = if (displaySeconds >= 3600) 17.sp else 23.sp,
                    color = palette.accent,
                    maxLines = 1,
                    softWrap = false,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    IconButton(onClick = onPauseResume, modifier = Modifier.size(44.dp)) {
                        Icon(
                            if (running) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            if (running) "暂停" else "继续",
                            tint = palette.text,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    IconButton(onClick = onEnd, modifier = Modifier.size(44.dp)) {
                        Icon(
                            Icons.Outlined.StopCircle,
                            "结束专注",
                            tint = palette.stop,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }
        }
    }
}

private data class MiniPalette(
    val surface: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    val border: Color,
    val stop: Color,
)

private fun miniPalette(skin: PomodoroSkin): MiniPalette = when (skin) {
    PomodoroSkin.Light -> MiniPalette(
        surface = Color(0xFFF7F8FA).copy(alpha = 0.97f),
        text = Color(0xFF22252B),
        muted = Color(0xFF7A8089),
        accent = Color(0xFF667D92),
        border = Color(0xFFE1E4E8),
        stop = Color(0xFFA25E65),
    )
    PomodoroSkin.Dark -> MiniPalette(
        surface = Color(0xFF171B22).copy(alpha = 0.98f),
        text = Color(0xFFF2F4F7),
        muted = Color(0xFF9BA5B1),
        accent = Color(0xFF9DB6CB),
        border = Color(0xFF303844),
        stop = Color(0xFFD88B91),
    )
}

internal fun formatPomodoroClock(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    val rest = safe % 60
    return if (hours > 0) "%02d:%02d:%02d".format(hours, minutes, rest) else "%02d:%02d".format(minutes, rest)
}

internal fun formatPomodoroElapsed(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    val rest = safe % 60
    return when {
        hours > 0 -> "${hours}小时${minutes}分${rest}秒"
        minutes > 0 -> "${minutes}分${rest}秒"
        else -> "${rest}秒"
    }
}
