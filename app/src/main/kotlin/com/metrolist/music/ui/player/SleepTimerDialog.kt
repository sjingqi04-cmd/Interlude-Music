/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.player

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.metrolist.music.R
import com.metrolist.music.constants.SleepTimerDefaultKey
import com.metrolist.music.constants.SleepTimerFadeOutKey
import com.metrolist.music.constants.SleepTimerStopAfterCurrentSongKey
import com.metrolist.music.playback.PlayerConnection
import com.metrolist.music.ui.theme.LocalFrostedUi
import com.metrolist.music.ui.theme.glass
import com.metrolist.music.utils.makeTimeString
import com.metrolist.music.utils.rememberPreference
import com.metrolist.music.utils.safeDataStoreEdit
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val SLEEP_TIMER_PRESETS = listOf(15, 30, 45, 60, 90)

/**
 * 现代统一设计的睡眠定时器配置弹窗：
 * - 运行状态脉冲徽章与大字号等宽倒计时展示；
 * - 一键预设时间胶囊（含“播完当前曲”）与滑块精确微调；
 * - 弹窗内集成“播放结束后停止当前曲”与“音量渐弱淡出”选项；
 * - 统一复用于全屏播放器与队列页，消除双份样式割裂。
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SleepTimerDialog(
    onDismiss: () -> Unit,
    playerConnection: PlayerConnection,
    sleepTimerEnabled: Boolean,
    sleepTimerTimeLeft: Long,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val frosted = LocalFrostedUi.current

    val sleepTimerDefaultSetTemplate = stringResource(R.string.sleep_timer_default_set)
    val sleepTimerDefault by rememberPreference(SleepTimerDefaultKey, 30f)
    var sleepTimerStopAfterCurrentSong by rememberPreference(SleepTimerStopAfterCurrentSongKey, false)
    var sleepTimerFadeOut by rememberPreference(SleepTimerFadeOutKey, false)

    var selectedMinutes by remember { mutableFloatStateOf(sleepTimerDefault.coerceIn(5f, 120f)) }
    var endOfSongSelected by remember {
        mutableStateOf(playerConnection.service.sleepTimer?.pauseWhenSongEnd == true)
    }
    var dialogTimerOn by remember { mutableStateOf(sleepTimerEnabled) }

    LaunchedEffect(sleepTimerDefault) {
        selectedMinutes = sleepTimerDefault.coerceIn(5f, 120f)
    }
    LaunchedEffect(sleepTimerEnabled) {
        dialogTimerOn = sleepTimerEnabled
        endOfSongSelected = playerConnection.service.sleepTimer?.pauseWhenSongEnd == true
    }

    val roundedMinutes by remember {
        derivedStateOf { selectedMinutes.roundToInt().coerceIn(5, 120) }
    }
    val isAtDefault by remember {
        derivedStateOf { !endOfSongSelected && roundedMinutes == sleepTimerDefault.roundToInt() }
    }

    val durationDisplay =
        if (endOfSongSelected) {
            stringResource(R.string.end_of_song)
        } else if (roundedMinutes >= 60 && roundedMinutes % 60 != 0) {
            stringResource(
                R.string.sleep_timer_hours_minutes_value,
                roundedMinutes / 60,
                roundedMinutes % 60,
            )
        } else {
            stringResource(R.string.sleep_timer_minutes_value, roundedMinutes)
        }

    val badgeContainerColor by animateColorAsState(
        targetValue =
            if (dialogTimerOn) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
        label = "sleepTimerBadgeContainer",
    )
    val badgeContentColor by animateColorAsState(
        targetValue =
            if (dialogTimerOn) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        label = "sleepTimerBadgeContent",
    )

    val dialogShape = RoundedCornerShape(28.dp)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .widthIn(max = 420.dp)
                    .then(if (frosted) Modifier.glass(dialogShape, tintAlpha = 0.62f) else Modifier),
            shape = dialogShape,
            color = if (frosted) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = if (frosted) 0.dp else 6.dp,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 22.dp),
            ) {
                // 标题与实时运行状态徽章
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier =
                                Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.bedtime),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Text(
                            text = stringResource(R.string.sleep_timer),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    Box(
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(badgeContainerColor)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text =
                                if (dialogTimerOn) {
                                    makeTimeString(sleepTimerTimeLeft.coerceAtLeast(0L))
                                } else {
                                    stringResource(R.string.sleep_timer_not_running)
                                },
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = if (dialogTimerOn) FontFamily.Monospace else FontFamily.Default,
                            fontWeight = FontWeight.Medium,
                            color = badgeContentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // 主时间读数展示卡片
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(
                                Brush.linearGradient(
                                    colors =
                                        listOf(
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.08f),
                                        ),
                                ),
                            ).border(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                shape = RoundedCornerShape(20.dp),
                            ).padding(horizontal = 18.dp, vertical = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = durationDisplay,
                            style = MaterialTheme.typography.headlineMedium,
                            fontFamily = if (endOfSongSelected) FontFamily.Default else FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text =
                                when {
                                    dialogTimerOn -> {
                                        stringResource(
                                            R.string.sleep_timer_running,
                                            makeTimeString(sleepTimerTimeLeft.coerceAtLeast(0L)),
                                        )
                                    }
                                    endOfSongSelected -> stringResource(R.string.sleep_timer_subtitle_end_of_song)
                                    else -> stringResource(R.string.sleep_timer_subtitle_idle)
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // 快捷预设时长胶囊组
                Text(
                    text = stringResource(R.string.sleep_timer_presets),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SLEEP_TIMER_PRESETS.forEach { preset ->
                        val isSelected = !endOfSongSelected && roundedMinutes == preset
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                endOfSongSelected = false
                                selectedMinutes = preset.toFloat()
                            },
                            label = {
                                Text(
                                    text = stringResource(R.string.sleep_timer_minutes_value, preset),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            },
                            shape = RoundedCornerShape(50),
                            colors =
                                FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                        )
                    }
                    FilterChip(
                        selected = endOfSongSelected,
                        onClick = { endOfSongSelected = true },
                        label = {
                            Text(
                                text = stringResource(R.string.end_of_song),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        },
                        shape = RoundedCornerShape(50),
                        colors =
                            FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            ),
                    )
                }

                Spacer(Modifier.height(14.dp))

                // 微调滑块
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.sleep_timer_custom_duration),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        enabled = !isAtDefault && !endOfSongSelected,
                        onClick = {
                            val minutes = roundedMinutes
                            scope.launch {
                                context.safeDataStoreEdit { settings ->
                                    settings[SleepTimerDefaultKey] = minutes.toFloat()
                                }
                            }
                            Toast.makeText(
                                context,
                                String.format(sleepTimerDefaultSetTemplate, minutes),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ) {
                        Text(text = stringResource(R.string.set_as_default))
                    }
                }

                val sliderInteractionSource = remember { MutableInteractionSource() }
                val isSliderDragged by sliderInteractionSource.collectIsDraggedAsState()
                val isSliderPressed by sliderInteractionSource.collectIsPressedAsState()
                val thumbSize by animateDpAsState(
                    targetValue = if (isSliderDragged || isSliderPressed) 24.dp else 20.dp,
                    label = "sleepTimerThumbSize",
                )

                val sliderState =
                    remember {
                        SliderState(
                            value = selectedMinutes,
                            steps = (120 - 5) / 5 - 1,
                            trackRange = 5f..120f,
                        )
                    }
                sliderState.value = selectedMinutes

                Slider(
                    state = sliderState,
                    onValueChange = { newValue ->
                        endOfSongSelected = false
                        selectedMinutes = ((newValue / 5f).roundToInt() * 5).toFloat().coerceIn(5f, 120f)
                    },
                    interactionSource = sliderInteractionSource,
                    thumb = {
                        Box(
                            modifier =
                                Modifier
                                    .size(thumbSize)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surface)
                                    .border(
                                        width = 3.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                        shape = CircleShape,
                                    ),
                        )
                    },
                    track = { trackState ->
                        val activeFraction = ((trackState.value - 5f) / 115f).coerceIn(0f, 1f)
                        val activeColor = MaterialTheme.colorScheme.primary
                        val inactiveColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
                        val activeDotColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.92f)
                        val inactiveDotColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                        Canvas(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(12.dp),
                        ) {
                            val trackHeightPx = 8.dp.toPx()
                            val centerY = size.height / 2f
                            val startX = 0f
                            val endX = size.width.coerceAtLeast(1f)
                            val span = endX - startX
                            val activeEndX = startX + span * activeFraction

                            drawLine(
                                color = inactiveColor,
                                start = Offset(startX, centerY),
                                end = Offset(endX, centerY),
                                strokeWidth = trackHeightPx,
                                cap = StrokeCap.Round,
                            )
                            if (activeFraction > 0f) {
                                drawLine(
                                    color = activeColor,
                                    start = Offset(startX, centerY),
                                    end = Offset(activeEndX, centerY),
                                    strokeWidth = trackHeightPx,
                                    cap = StrokeCap.Round,
                                )
                            }

                            // 每隔 15 分钟绘制高对比度圆形节点，确保浅深色模式下均清晰可见
                            val dotRadiusPx = 2.2.dp.toPx()
                            for (minute in 15..105 step 15) {
                                val fraction = (minute - 5f) / 115f
                                val dotX = startX + span * fraction
                                val isPassed = dotX <= activeEndX
                                drawCircle(
                                    color = if (isPassed) activeDotColor else inactiveDotColor,
                                    radius = dotRadiusPx,
                                    center = Offset(dotX, centerY),
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    listOf(5, 30, 60, 90, 120).forEach { mark ->
                        Text(
                            text = "${mark}m",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color =
                                if (!endOfSongSelected && roundedMinutes == mark) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                                },
                        )
                    }
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                )

                // 就地可调扩展选项：结束后播放完当前曲 + 音量渐弱淡出
                if (!endOfSongSelected) {
                    SleepTimerOptionRow(
                        title = stringResource(R.string.sleep_timer_stop_after_current_song_title),
                        subtitle = stringResource(R.string.sleep_timer_stop_after_current_song_description),
                        checked = sleepTimerStopAfterCurrentSong,
                        onCheckedChange = { sleepTimerStopAfterCurrentSong = it },
                    )
                    Spacer(Modifier.height(6.dp))
                }
                SleepTimerOptionRow(
                    title = stringResource(R.string.sleep_timer_fade_out_title),
                    subtitle = stringResource(R.string.sleep_timer_fade_out_description),
                    checked = sleepTimerFadeOut,
                    onCheckedChange = { sleepTimerFadeOut = it },
                )

                Spacer(Modifier.height(18.dp))

                // 底部动作区
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (dialogTimerOn) {
                        OutlinedButton(
                            onClick = {
                                playerConnection.service.sleepTimer?.clear()
                                dialogTimerOn = false
                                onDismiss()
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            colors =
                                ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                        ) {
                            Text(
                                text = stringResource(R.string.sleep_timer_off),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                text = stringResource(android.R.string.cancel),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Button(
                        onClick = {
                            val targetMinute = if (endOfSongSelected) -1 else roundedMinutes
                            val started =
                                runCatching {
                                    playerConnection.service.sleepTimer?.start(
                                        minute = targetMinute,
                                        stopAfterCurrentSong = sleepTimerStopAfterCurrentSong,
                                        fadeOut = sleepTimerFadeOut,
                                    )
                                }.isSuccess
                            if (started) {
                                dialogTimerOn = true
                                onDismiss()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(
                            text = stringResource(android.R.string.ok),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SleepTimerOptionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
