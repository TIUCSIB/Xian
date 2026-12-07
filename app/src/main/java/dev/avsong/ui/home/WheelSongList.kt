package dev.avsong.ui.home

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.avsong.domain.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 弧形系数:d = 行离弧心的归一化偏移(−1..1)。
 * - 倾角:相邻行明显可辨、两端接近侧躺,15°(30° 实测太陡,相邻行已难读);
 * - 弧线横移:正中行最靠左,越往上下越往右退,二次曲线(圆盘边缘的几何);
 * - 淡出:0.75,两端接近看不见。
 */
internal const val WHEEL_TILT_DEG = 15f
internal const val WHEEL_ARC_DP = 64f
internal const val WHEEL_FADE = 0.75f

/** 弧心在视口高度上的比例:0.5 = 正中。 */
internal const val WHEEL_PIVOT = 0.5f

/**
 * 列表首尾各镜像这么多首(前面放榜单末尾的、后面放榜单开头的)。
 * 弧心到视口边缘能显示的行数 ≈ (屏高/2) / 76dp,360×640dp 的屏约 4 行,
 * 窄长屏(20:9)约 6~7 行;取 8 留余量。太小的话首屏/滚到尽头时上方会露出空白。
 */
internal const val LOOP_MARGIN = 8

/** 弧心的 y 坐标(视口坐标系):所有「离中线多远」的计算都从这里取,别各算各的。 */
internal fun pivotOf(info: LazyListLayoutInfo): Float =
    info.viewportStartOffset +
        (info.viewportEndOffset - info.viewportStartOffset) * WHEEL_PIVOT

/** 行心到弧心的像素差(正 = 行在弧心下方,需往回滚)。 */
internal fun centerDelta(info: LazyListLayoutInfo, index: Int): Float? {
    val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return null
    return item.offset + item.size / 2f - pivotOf(info)
}

/** 离弧心最近的那一行。 */
internal fun nearestIndex(info: LazyListLayoutInfo): Int? {
    val pivot = pivotOf(info)
    return info.visibleItemsInfo.minByOrNull { abs(itemCenter(it) - pivot) }?.index
}

private fun itemCenter(item: LazyListItemInfo): Float =
    item.offset + item.size / 2f

/**
 * 循环列表的「槽位」:每个槽位对应一首真实的歌。
 * 列表实际内容 = [榜单末尾 LOOP_MARGIN 首] + [整个榜单] + [榜单开头 LOOP_MARGIN 首]。
 * 滚到镜像区后回绕到中间的同一首,保持可见位置;不能只补镜像不回绕,
 * 否则滚到镜像最前端仍会露出顶部空白。
 */
internal class LoopSlots(private val size: Int) {
    /** 槽位总数。榜单为空时为 0。 */
    val count: Int get() = if (size == 0) 0 else size + LOOP_MARGIN * 2

    /** 初始滚动位置:让真实第 0 首落在弧心上。 */
    val startIndex: Int get() = LOOP_MARGIN

    /** 槽位 → 真实下标(循环取模)。 */
    fun realIndexOf(slot: Int): Int = ((slot - LOOP_MARGIN) % size + size) % size

    /** 真实下标 → 槽位(落在中间那段,不落在镜像区)。 */
    fun slotOf(real: Int): Int = LOOP_MARGIN + real
}

/**
 * 首页「弧形滚筒」歌曲列表(2026-12-06,用户参考图:齿轮盘/圆柱面版式)。
 *
 * - 整页一个 LazyColumn,首尾各镜像 [LOOP_MARGIN] 首并回绕,没有半屏留白;
 * - 每行按离弧心的距离做弧线横移 + 侧倾 + 淡出,见 [WheelSongRow];
 * - 离弧心最近的一行是「焦点行」:摆正、最亮、圆角胶囊底 + 行尾播放键;
 * - 松手后把最近行吸附到正中(滚轮/齿轮感)。
 *
 * 与共享的 `ui/common/SongList` 分开实现:那边的 SongRow 没有 modifier 入口,
 * 且 6 个调用方都不要弧形变换。
 */
@Composable
fun WheelSongList(
    songs: List<Song>,
    onPlay: (List<Song>, Int) -> Unit,
    currentMediaId: String? = null,
    isPlaying: Boolean = false,
    onPlayNext: ((Song) -> Unit)? = null,
    onAddToQueue: ((Song) -> Unit)? = null,
    onFavorite: ((Song) -> Unit)? = null,
    onDownload: ((Song) -> Unit)? = null,
    onTogglePlayPause: () -> Unit = {},
    hasMore: Boolean = false,
    loadingMore: Boolean = false,
    onLoadMore: () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    /** 「定位当前播放」:每次自增触发一次;负值不触发(初值给 −1,避免进页面白跑一次)。 */
    locateRequest: Int = -1,
    /** 返回要定位到的歌在榜单里的**真实下标**,null = 榜里没有。 */
    onLocate: suspend () -> Int? = { null },
) {
    val slots = remember(songs.size) { LoopSlots(songs.size) }
    val density = LocalDensity.current
    // onLocate 是 lambda 参数,放进 rememberUpdatedState,下面的 LaunchedEffect 才不会捕获旧值
    val currentOnLocate by rememberUpdatedState(onLocate)
    Box(Modifier.fillMaxSize()) {
        var positioned by remember { mutableStateOf(false) }
        var locating by remember { mutableStateOf(false) }
        var snapping by remember { mutableStateOf(false) }
        var requestedSongId by remember { mutableStateOf<String?>(null) }
        var focusRequest by remember { mutableIntStateOf(0) }

        fun requestFocus(mediaId: String) {
            requestedSongId = mediaId
            focusRequest++
        }

        // 焦点行 = 离弧心最近的槽位。derivedStateOf 只在结果变化时触发重组
        val focusSlot by remember(listState) {
            derivedStateOf { nearestIndex(listState.layoutInfo) }
        }

        // 初次进入:滚到「真实第 0 首」所在槽位(它上方是镜像的末尾几首,不是空白),
        // 按视口和行高算出首个可见槽位与正偏移,一次定位到居中位置,
        // 再锁定第 0 首精修;初始化完成前不启动普通吸附监听。
        // 只在还没滚过时执行一次;加载更多改变了槽位数也不重跑(否则会把用户甩回顶部)
        LaunchedEffect(slots.count > 0) {
            if (slots.count == 0 || positioned) return@LaunchedEffect
            if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) {
                withFrameNanos { }
                val rowPx = with(density) { WHEEL_ROW_H.roundToPx() }
                val targetTop = pivotOf(listState.layoutInfo) - rowPx / 2f
                val leadingRows = ceil(targetTop / rowPx).toInt().coerceAtLeast(0)
                listState.scrollToItem(
                    (slots.startIndex - leadingRows).coerceAtLeast(0),
                    (leadingRows * rowPx - targetTop).toInt().coerceAtLeast(0),
                )
                withFrameNanos { }
                centerIndex(listState, slots.startIndex)
            }
            positioned = true
        }

        // 接近「真实段」的底部时加载下一页(与 SongList 同一触发条件)。
        // ⚠ 只看真实段内最后可见的槽位;镜像区是为了首屏/循环视觉,永远不能触发分页。
        LaunchedEffect(listState, hasMore, loadingMore, slots.count, positioned) {
            if (!positioned) return@LaunchedEffect
            var previousIndex = listState.firstVisibleItemIndex
            var previousOffset = listState.firstVisibleItemScrollOffset
            snapshotFlow {
                val info = listState.layoutInfo
                val realStart = LOOP_MARGIN
                val realEnd = LOOP_MARGIN + songs.size
                val lastRealSlot = info.visibleItemsInfo
                    .asSequence()
                    .map { it.index }
                    .filter { it in realStart until realEnd }
                    .maxOrNull() ?: -1
                val focus = nearestIndex(info)
                Triple(
                    listState.firstVisibleItemIndex,
                    listState.firstVisibleItemScrollOffset,
                    hasMore && !loadingMore && !locating && !snapping && listState.isScrollInProgress &&
                        focus != null && focus in realStart until realEnd &&
                        lastRealSlot >= realEnd - 4,
                )
            }.collect { (index, offset, nearEnd) ->
                // 只有向后浏览真实段才翻页。停在镜像区、回绕或接口失败后原地不动,
                // 都不能因为 loadingMore 变回 false 就继续请求下一页。
                val movingForward = index > previousIndex ||
                    (index == previousIndex && offset > previousOffset)
                previousIndex = index
                previousOffset = offset
                if (movingForward && nearEnd) onLoadMore()
            }
        }

        // 吸附:滚动停止后把离弧心最近的行滚到正中。
        // ⚠ 不能用 animateScrollToItem:那是把行顶对齐到视口上缘,这里要的是「行心对齐弧心」
        LaunchedEffect(listState, positioned, slots.count) {
            if (!positioned) return@LaunchedEffect
            snapshotFlow { listState.isScrollInProgress || locating }
                .distinctUntilChanged()
                .collect { scrolling ->
                    if (scrolling) return@collect
                    // 等一帧:松手瞬间 layoutInfo 可能还是滚停前的过时值
                    withFrameNanos { }
                    if (listState.isScrollInProgress || locating) return@collect
                    snapping = true
                    try {
                        var target = nearestIndex(listState.layoutInfo) ?: return@collect
                        if (target !in 0 until slots.count) return@collect
                        val realSlot = slots.slotOf(slots.realIndexOf(target))
                        if (target != realSlot) {
                            // 保留行在屏幕上的位置,只换成真实段里同一首的槽位。
                            // 初始居中与此 effect 串行,避免两个吸附互相打断。
                            listState.scrollToItem(
                                listState.firstVisibleItemIndex + realSlot - target,
                                listState.firstVisibleItemScrollOffset,
                            )
                            withFrameNanos { }
                            target = realSlot
                        }
                        centerIndex(listState, target)
                    } catch (_: CancellationException) {
                        // 用户再次拖动会打断吸附,但不能让吸附监听永久退出。
                        currentCoroutineContext().ensureActive()
                    } finally {
                        snapping = false
                    }
                }
        }

        // 切歌(包括迷你条/媒体键切歌)也让正在播放的歌成为焦点。
        // 点行已经发过同一首的请求时不重复启动动画。
        val containsCurrent = currentMediaId != null && songs.any { it.mediaId == currentMediaId }
        LaunchedEffect(currentMediaId, positioned, containsCurrent) {
            if (positioned && containsCurrent && currentMediaId != requestedSongId) {
                requestFocus(currentMediaId!!)
            }
        }

        // 定位钮与点歌统一交给下面的居中动画,不能各自起一个互相打断的滚动。
        LaunchedEffect(locateRequest, positioned) {
            if (locateRequest < 0 || !positioned || slots.count == 0) return@LaunchedEffect
            val real = currentOnLocate() ?: return@LaunchedEffect
            if (real !in songs.indices) return@LaunchedEffect
            requestFocus(songs[real].mediaId)
        }

        LaunchedEffect(focusRequest, positioned) {
            if (!positioned) return@LaunchedEffect
            val real = songs.indexOfFirst { it.mediaId == requestedSongId }
            if (real < 0) return@LaunchedEffect
            // 点镜像里的歌优先用正在屏幕上的那个槽位,避免绕远路跳到另一端。
            val slot = listState.layoutInfo.visibleItemsInfo
                .filter { it.index in 0 until slots.count && slots.realIndexOf(it.index) == real }
                .minByOrNull { abs(itemCenter(it) - pivotOf(listState.layoutInfo)) }
                ?.index ?: slots.slotOf(real)
            locating = true
            try {
                // 用实际视口高度定位,最后锁定目标行精修,不能再选一次「最近行」。
                val info = listState.layoutInfo
                val rowPx = with(density) { WHEEL_ROW_H.roundToPx() }
                listState.animateScrollToItem(slot, (rowPx / 2f - pivotOf(info)).toInt())
                withFrameNanos { }
                centerIndex(listState, slot)
            } finally {
                locating = false
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
        ) {
            // 同一首在多个槽位出现,key 用槽位号,不分配一份槽位列表。
            items(count = slots.count, key = { it }) { slot ->
                val real = slots.realIndexOf(slot)
                val song = songs[real]
                WheelSongRow(
                    song = song,
                    index = slot,
                    focused = slot == focusSlot,
                    isCurrent = song.mediaId == currentMediaId,
                    isPlaying = isPlaying,
                    listState = listState,
                    // 点镜像区里的行 = 点它对应的那首真实歌(整榜入列,下标用真实下标)
                    onPlay = {
                        requestFocus(song.mediaId)
                        onPlay(songs, real)
                    },
                    onTogglePlayPause = {
                        requestFocus(song.mediaId)
                        onTogglePlayPause()
                    },
                    onPlayNext = onPlayNext,
                    onAddToQueue = onAddToQueue,
                    onFavorite = onFavorite,
                    onDownload = onDownload,
                )
            }
        }
        if (loadingMore) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
        }
    }
}

/**
 * 将指定可见槽位精确吸附到弧心,并补齐动画中途布局变化留下的残余。
 * ⚠ 目标行必须在循环外锁定一次:每轮重新选「最近行」的话,两行离弧心几乎等距时
 * 目标会在相邻行之间来回跳(实测稳定偏 30dp 停在两行中间),补齐轮只对同一行精修。
 */
private suspend fun centerIndex(listState: LazyListState, target: Int) {
    var guard = 0
    while (guard++ < 4) {
        val delta = centerDelta(listState.layoutInfo, target) ?: return
        if (abs(delta) <= 0.5f) return
        listState.animateScrollBy(delta)
    }
}
