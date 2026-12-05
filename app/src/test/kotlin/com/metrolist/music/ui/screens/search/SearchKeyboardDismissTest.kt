package com.metrolist.music.ui.screens.search

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchKeyboardDismissTest {
    @Test
    fun `user drag beyond threshold dismisses keyboard`() {
        assertTrue(shouldDismissKeyboardOnScroll(NestedScrollSource.UserInput, deltaY = -12f))
        assertTrue(shouldDismissKeyboardOnScroll(NestedScrollSource.UserInput, deltaY = 12f))
    }

    @Test
    fun `tiny user jitter within threshold does not dismiss keyboard`() {
        assertFalse(shouldDismissKeyboardOnScroll(NestedScrollSource.UserInput, deltaY = 0f))
        assertFalse(shouldDismissKeyboardOnScroll(NestedScrollSource.UserInput, deltaY = 4f))
        assertFalse(shouldDismissKeyboardOnScroll(NestedScrollSource.UserInput, deltaY = -4f))
    }

    @Test
    fun `programmatic or animation side-effect scroll never dismisses keyboard`() {
        assertFalse(shouldDismissKeyboardOnScroll(NestedScrollSource.SideEffect, deltaY = -200f))
        assertFalse(shouldDismissKeyboardOnScroll(NestedScrollSource.SideEffect, deltaY = 200f))
    }

    @Test
    fun `nested scroll connection hides keyboard only on real user drag without consuming delta`() {
        var hideCount = 0
        val connection = createHideKeyboardNestedScrollConnection { hideCount++ }

        // 列表重排或输入法高度变化触发的非手势滚动不应收起输入法
        val sideEffectConsumed =
            connection.onPreScroll(
                available = Offset(x = 0f, y = -80f),
                source = NestedScrollSource.SideEffect,
            )
        assertEquals(Offset.Zero, sideEffectConsumed)
        assertEquals(0, hideCount)

        // 用户真实滑动列表时应触发隐藏，且返回 Offset.Zero 保留顶栏与底栏联动滚动量
        val userDragConsumed =
            connection.onPreScroll(
                available = Offset(x = 0f, y = -24f),
                source = NestedScrollSource.UserInput,
            )
        assertEquals(Offset.Zero, userDragConsumed)
        assertEquals(1, hideCount)
    }
}
