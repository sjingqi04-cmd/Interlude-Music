/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.player

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player

/**
 * 判断本地播放器当前是否处于缓冲拉流状态（投屏模式除外）。
 */
internal fun isBufferingPlayback(
    playbackState: Int,
    isCasting: Boolean = false,
): Boolean = !isCasting && playbackState == Player.STATE_BUFFERING

/**
 * 检测系统是否启用“减弱动态效果”（Animator duration scale <= 0）。
 */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) { isReducedMotionEnabled(context) }
}

private fun isReducedMotionEnabled(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) <= 0f
    }.getOrDefault(false)

/**
 * 在缓冲期间驱动 60fps 旋转角度；非缓冲期与 Reduced Motion 环境下不产生额外动画开销。
 */
@Composable
internal fun rememberBufferingSweepAngle(isBuffering: Boolean): Float {
    val reducedMotion = rememberReducedMotion()
    if (!isBuffering || reducedMotion) {
        return 0f
    }
    val transition = rememberInfiniteTransition(label = "playback_buffering_sweep")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
            ),
        label = "buffering_angle",
    )
    return angle
}

/**
 * 固定槽位尺寸的播放/暂停按钮核心视觉组件：
 * 在 [Player.STATE_BUFFERING] 状态时于同一尺寸 Box 内绘制细腻缓冲圆环，避免任何布局抖动。
 */
@Composable
internal fun PlayPauseButtonContentWithBuffer(
    iconRes: Int,
    iconSize: Dp,
    iconTint: Color,
    isBuffering: Boolean,
    modifier: Modifier = Modifier,
    indicatorColor: Color = iconTint,
    showIconWhileBuffering: Boolean = true,
) {
    val sweepAngle = rememberBufferingSweepAngle(isBuffering)
    val reducedMotion = rememberReducedMotion()
    val strokeWidth = remember(iconSize) { (iconSize.value * 0.085f).coerceIn(2.2f, 3.2f).dp }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(iconSize),
    ) {
        if (!isBuffering || showIconWhileBuffering) {
            val effectiveIconSize = if (isBuffering) iconSize * 0.62f else iconSize
            val effectiveTint = if (isBuffering) iconTint.copy(alpha = iconTint.alpha * 0.84f) else iconTint
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = effectiveTint,
                modifier = Modifier.size(effectiveIconSize),
            )
        }

        if (isBuffering) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
                drawArc(
                    color = indicatorColor.copy(alpha = 0.22f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = stroke,
                )
                drawArc(
                    color = indicatorColor,
                    startAngle = sweepAngle - 90f,
                    sweepAngle = if (reducedMotion) 240f else 115f,
                    useCenter = false,
                    style = stroke,
                )
            }
        }
    }
}
