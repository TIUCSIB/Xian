package dev.avsong.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.MusicOff
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import dev.avsong.domain.Song
import dev.avsong.ui.MainUiState
import dev.avsong.ui.common.FlatRefreshIndicator
import dev.avsong.ui.common.SkeletonList
import dev.avsong.ui.common.StateHint

/**
 * 首页(底部 tab「首页」):整页一个「弧形滚筒」歌曲列表(热歌榜)。
 * 行沿弧线排布——正中那行摆正高亮、越靠边越倾斜越淡,点歌自动居中,
 * 见 [WheelSongList]。下拉刷新;右下角「定位当前播放」圆钮把当前曲滚到正中。
 *
 * 旧的黄色精选轮播 + 榜单列表两段式版式已移除(2026-12-06 改版)。
 * 五源切换已从 UI 摘除(VM 里的 HomeSource 机制保留,当前恒为 RANKING)。
 */
@Composable
fun HomeScreen(
    state: MainUiState,
    onPlay: (List<Song>, Int) -> Unit,
    onPlayPause: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onLogin: () -> Unit,
    onPlayNext: (Song) -> Unit = {},
    onAddToQueue: (Song) -> Unit = {},
    onFavorite: (Song) -> Unit = {},
    onDownload: (Song) -> Unit = {},
    /** 「定位当前播放」:返回该曲在榜单中的下标,null = 当前榜里没有这首歌。 */
    onLocate: suspend () -> Int? = { null },
) {
    val listState = rememberLazyListState()
    // 定位序号:自增一次触发一次滚动(同一个目标连点也重新定位)。
    // 初值 −1:WheelSongList 以它为 key,0 会在每次进首页时白跑一次 onLocate()
    var locateRequest by remember { mutableIntStateOf(-1) }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding(),
        ) {
            val pullState = rememberPullToRefreshState()
            PullToRefreshBox(
                // 已有内容时下拉才显示转圈;首次加载的空白交给 LoadingHint,避免两个加载态打架
                isRefreshing = state.homeLoading && state.homeSongs.isNotEmpty(),
                onRefresh = onRefresh,
                state = pullState,
                modifier = Modifier.fillMaxSize(),
                indicator = {
                    FlatRefreshIndicator(
                        pullState,
                        state.homeLoading && state.homeSongs.isNotEmpty(),
                        Modifier.align(Alignment.TopCenter),
                    )
                },
            ) {
                when {
                    state.homeNeedsLogin -> LoginRequiredList(onLogin)
                    state.homeLoading && state.homeSongs.isEmpty() ->
                        // 首载骨架:占满整页,数据到达换屏不跳版
                        SkeletonList(rows = 8)
                    // 加载失败(断网/-412 风控等)区别于空态:明确报错 + 重试按钮(下拉刷新同样可用)
                    state.homeError != null && state.homeSongs.isEmpty() ->
                        ErrorHomeList(state.homeError, onRetry = onRefresh)
                    state.homeSongs.isEmpty() -> EmptyHomeList()
                    else -> WheelSongList(
                        songs = state.homeSongs,
                        onPlay = onPlay,
                        currentMediaId = state.player.currentMediaId,
                        isPlaying = state.player.isPlaying,
                        onPlayNext = onPlayNext,
                        onAddToQueue = onAddToQueue,
                        onFavorite = onFavorite,
                        onDownload = onDownload,
                        onTogglePlayPause = onPlayPause,
                        hasMore = state.homeHasMore,
                        loadingMore = state.homeLoadingMore,
                        onLoadMore = onLoadMore,
                        listState = listState,
                        locateRequest = locateRequest,
                        onLocate = onLocate,
                    )
                }
            }
        }

        // 「定位当前播放」悬浮圆钮:压在列表右下角(迷你条上方),半透明底不抢列表内容。
        // 榜内没有当前曲时不出现——点了也没得定位,不做无用交互。
        if (state.player.currentMediaId != null &&
            state.homeSongs.any { it.mediaId == state.player.currentMediaId }
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 30.dp, bottom = 20.dp)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { locateRequest++ },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.MyLocation,
                    contentDescription = "定位当前播放",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * 「最近」未登录态:整块可点,直接去登录页(比让用户自己找「我的」页少两步)。
 * 和其他空态一样必须由可滚动容器承载,否则下拉手势收不到 nested scroll。
 */
@Composable
private fun LoginRequiredList(onLogin: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Box(Modifier.fillParentMaxSize().clickable(onClick = onLogin)) {
                StateHint(
                    Icons.Rounded.AccountCircle,
                    "最近播放需要登录",
                    "点这里扫码登录,登录后同步你的播放记录",
                )
            }
        }
    }
}

/**
 * 加载失败态(区别于空态):给出服务端/网络的真实错误信息 + 显式重试按钮。
 * 和其他空态一样必须由可滚动容器承载,否则下拉手势收不到 nested scroll。
 */
@Composable
private fun ErrorHomeList(message: String, onRetry: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Box(Modifier.fillParentMaxSize()) {
                StateHint(
                    Icons.Rounded.CloudOff,
                    "加载失败",
                    message.ifBlank { "网络开小差了,请检查连接后重试" },
                    onRetry = onRetry,
                )
            }
        }
    }
}

/**
 * 内容失败/为空空态。必须套一层可滚动容器:下拉手势经 nested scroll 从子级逐级上传,
 * 纯静态 Column 不产生滚动事件,「下拉重试」就会是摆设。
 * fillParentMaxSize 让 StateHint 铺满视口,内容仍居中。
 */
@Composable
private fun EmptyHomeList() {
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Box(Modifier.fillParentMaxSize()) {
                StateHint(
                    Icons.Rounded.MusicOff,
                    "这里还没有内容",
                    "下拉重试,或切到搜索页找歌",
                )
            }
        }
    }
}
