package com.example.mediahub

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity

/**
 * 书架蓝色标题栏 + 白色标签区共用的折叠偏移。
 *
 * offsetPx = 0 时完整显示；等于 -heightPx 时整体移出屏幕。
 * 头部各部分读取同一个偏移，避免分别做动画时出现缝隙。
 */
@Stable
class ShelfHeaderScrollState {
    var heightPx: Int by mutableIntStateOf(0)
    var offsetPx: Float by mutableFloatStateOf(0f)
    // 每次向下滑动列表（内容是向上滚）就自增，供“搜索框没输关键字时下滑自动收起”监听。
    var downScrollTick: Int by mutableIntStateOf(0)
        private set
    // 节流用：下滑时每个滚动回调都改 tick 会让监听它的 effect 每帧重启一次，
    // 快速下滑时这个开销不小，这里最多 250ms 触发一次。
    private var lastTickUptimeMs: Long = 0L

    /** 向下滑动（内容是向上滚）时通知搜索框自动收起；250ms 节流，避免每个滚动回调都触发监听。 */
    fun bumpDownScrollTick() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTickUptimeMs > 250L) {
            lastTickUptimeMs = now
            downScrollTick++
        }
    }

    val visibleHeightPx: Float
        get() = (heightPx + offsetPx).coerceAtLeast(0f)

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (available.y < -1f) {
                bumpDownScrollTick()
            }
            val height = heightPx.toFloat()
            if (height <= 0f) return Offset.Zero

            val target = (offsetPx + available.y).coerceIn(-height, 0f)
            val consumed = target - offsetPx
            offsetPx = target
            return Offset(0f, consumed)
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            val height = heightPx.toFloat()
            if (height <= 0f || offsetPx >= 0f || offsetPx <= -height) {
                return Velocity.Zero
            }

            val shouldHide = available.y < -200f || offsetPx < -height / 2f
            val target = if (shouldHide) -height else 0f
            animate(
                initialValue = offsetPx,
                targetValue = target,
                animationSpec = tween(durationMillis = 180)
            ) { value, _ ->
                offsetPx = value
            }
            return available
        }
    }
}
