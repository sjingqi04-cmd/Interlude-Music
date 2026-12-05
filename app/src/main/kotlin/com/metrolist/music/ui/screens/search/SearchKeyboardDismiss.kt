package com.metrolist.music.ui.screens.search

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.SoftwareKeyboardController
import kotlin.math.abs

/**
 * 判断列表滚动事件是否应触发收起软键盘。
 *
 * 仅在来源为用户主动触摸拖动（[NestedScrollSource.UserInput]）且纵向位移超过阈值时返回 `true`，
 * 避免输入法高度变化或搜索结果增删引发列表重排补偿滚动时误将软键盘收起。
 */
internal fun shouldDismissKeyboardOnScroll(
    source: NestedScrollSource,
    deltaY: Float,
    thresholdPx: Float = 4f,
): Boolean = source == NestedScrollSource.UserInput && abs(deltaY) > thresholdPx

/**
 * 构建仅响应用户主动拖动并回调隐藏软键盘的 [NestedScrollConnection]。
 *
 * `onPreScroll` 始终返回 [Offset.Zero]，不消费任何滚动距离，
 * 确保父级 TopAppBar 与底部导航栏的滑动折叠联动继续正常工作。
 */
internal fun createHideKeyboardNestedScrollConnection(
    onHideKeyboard: () -> Unit,
): NestedScrollConnection =
    object : NestedScrollConnection {
        override fun onPreScroll(
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            if (shouldDismissKeyboardOnScroll(source, available.y)) {
                onHideKeyboard()
            }
            return Offset.Zero
        }
    }

/**
 * 记住并复用当前 [SoftwareKeyboardController] 对应的防误关软键盘滚动监听器。
 */
@Composable
internal fun rememberHideKeyboardOnDragConnection(
    keyboardController: SoftwareKeyboardController?,
): NestedScrollConnection =
    remember(keyboardController) {
        createHideKeyboardNestedScrollConnection {
            keyboardController?.hide()
        }
    }
