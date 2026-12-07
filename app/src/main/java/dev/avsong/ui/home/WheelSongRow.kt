package dev.avsong.ui.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.Queue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.avsong.domain.Song
import dev.avsong.ui.common.PlayingEqualizer
import kotlin.math.abs

/** 行高:固定值,行内内容不换行,高度稳定——吸附与弧形计算都按它量。 */
internal val WHEEL_ROW_H = 76.dp

/** 圆封面直径。 */
private val COVER = 56.dp

/** 焦点行胶囊:圆角半径 + 内边距(胶囊包住「文字 + 播放键」,上下左右各留一圈)。 */
private val FOCUS_RADIUS_DP = 18.dp
private val FOCUS_PAD_DP = 14.dp

/**
 * 弧形列表的一行:圆封面 + 歌名/歌手;焦点行行尾有播放键;长按弹无损插入菜单。
 *
 * 弧形变换全在 layer 阶段读 [listState] 的 layoutInfo 现算(滚动时只重绘不重组):
 * - 整行只做弧线横移与淡出,封面保持正圆;
 * - 文字与播放键绕左缘中点侧倾,右端朝视口中线聚拢。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WheelSongRow(
    song: Song,
    index: Int,
    focused: Boolean,
    isCurrent: Boolean,
    isPlaying: Boolean,
    listState: LazyListState,
    onPlay: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPlayNext: ((Song) -> Unit)?,
    onAddToQueue: ((Song) -> Unit)?,
    onFavorite: ((Song) -> Unit)?,
    onDownload: ((Song) -> Unit)?,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    val primary = MaterialTheme.colorScheme.primary

    // 焦点行胶囊底:随焦点切换淡入淡出(滚动时硬切会闪)
    val focusBgAlpha by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = tween(180),
        label = "wheelFocusBg",
    )
    val focusBg = surfaceVariant.copy(alpha = focusBgAlpha)

    // 本行离弧心的归一化偏移(−1..1);不在可见区时按正中处理。
    // 上下分别按弧心到视口边缘的距离归一
    fun offsetOf(): Float {
        val info = listState.layoutInfo
        val d = centerDelta(info, index) ?: return 0f
        val pivot = pivotOf(info)
        // 上半区:弧心到视口顶;下半区:弧心到视口底
        val span = if (d < 0f) pivot - info.viewportStartOffset else info.viewportEndOffset - pivot
        return if (span > 0f) (d / span).coerceIn(-1f, 1f) else 0f
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(WHEEL_ROW_H)
            .padding(horizontal = 20.dp)
            // 外层只做两件事,封面和文字共享:
            // ① 沿弧线横移——正中行最靠左,越往上下越往右退(圆盘边缘的几何,二次曲线);
            // ② 越靠边越淡。
            // ⚠ 倾斜不能挂在这一层:封面在变换里会被压成椭圆/方角(参考图里封面始终是正圆)。
            .graphicsLayer {
                val f = abs(offsetOf())
                translationX = f * f * WHEEL_ARC_DP.dp.toPx()
                alpha = 1f - f * WHEEL_FADE
            }
            // ⚠ indication 必须为 null:默认涟漪是方形的,会在焦点行后面铺出一条通栏色带
            // (用户截图点名「遮罩为什么这样」);焦点行的底由下面的圆角胶囊负责
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onPlay,
                onLongClick = { menuExpanded = true },
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 圆封面:正圆,不参与倾斜,只跟着行横移/淡出
        Box(
            modifier = Modifier
                .size(COVER)
                .clip(CircleShape)
                .background(surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (song.coverUrl != null) {
                AsyncImage(
                    model = song.coverUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(COVER).clip(CircleShape),
                )
            } else {
                Icon(
                    Icons.Filled.MusicNote,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = primary,
                )
            }
            // 当前曲播放中:封面暗纱 + 白色音波条(与其它列表行同一套语义)
            if (isCurrent && isPlaying) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    PlayingEqualizer(
                        modifier = Modifier.size(width = 18.dp, height = 14.dp),
                        onArtwork = true,
                    )
                }
            }
        }

        Spacer(Modifier.width(16.dp))

        // 内层:文字 + 播放键。绕左缘中点(紧挨封面)侧倾,**右端朝视口中线聚拢**——
        // 像时钟指针指向圆心:上方行左低右高 ↗、下方行左高右低 ↘,正中行完全摆正
        // (参考图实测 drift:上方 +10/+41,下方 −18/−47,幅度随距离增大)。
        // 封面不在这层里,始终保持正圆。
        Row(
            modifier = Modifier
                .weight(1f)
                .graphicsLayer {
                    val d = offsetOf()
                    transformOrigin = TransformOrigin(0f, 0.5f)
                    rotationZ = -d * WHEEL_TILT_DEG
                }
                // 焦点行的圆角胶囊底:纯绘制层(drawBehind),不占布局、不撑高行
                .drawBehind {
                    // 淡出期间也画(alpha 渐变),完全透明后跳过
                    if (focusBgAlpha > 0.01f) {
                        drawRoundRect(
                            color = focusBg,
                            cornerRadius = CornerRadius(FOCUS_RADIUS_DP.toPx()),
                        )
                    }
                }
                .padding(horizontal = FOCUS_PAD_DP, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    song.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (focused || (isCurrent && !dark)) FontWeight.Bold else FontWeight.Medium,
                    color = if (isCurrent && dark) primary else Color.Unspecified,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val artist = song.artist.takeIf { it.isNotBlank() }
                if (artist != null) {
                    Text(
                        text = artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 播放键只在焦点行出现:当前曲 = 暂停/续播,其它曲 = 播放该曲
            if (focused) {
                Spacer(Modifier.width(8.dp))
                val playingThis = isCurrent && isPlaying
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(surfaceVariant)
                        .combinedClickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = if (isCurrent) onTogglePlayPause else onPlay,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (playingThis) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (playingThis) "暂停" else "播放",
                        tint = onSurface,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }

        if (menuExpanded) {
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                onPlayNext?.let { action ->
                    DropdownMenuItem(
                        text = { Text("下一首播放") },
                        leadingIcon = { Icon(Icons.Rounded.Queue, null) },
                        onClick = {
                            menuExpanded = false
                            action(song)
                        },
                    )
                }
                onAddToQueue?.let { action ->
                    DropdownMenuItem(
                        text = { Text("加入队列") },
                        leadingIcon = { Icon(Icons.Rounded.PlaylistAdd, null) },
                        onClick = {
                            menuExpanded = false
                            action(song)
                        },
                    )
                }
                onFavorite?.let { action ->
                    DropdownMenuItem(
                        text = { Text("收藏") },
                        leadingIcon = { Icon(Icons.Rounded.FavoriteBorder, null) },
                        onClick = {
                            menuExpanded = false
                            action(song)
                        },
                    )
                }
                onDownload?.let { action ->
                    DropdownMenuItem(
                        text = { Text("下载") },
                        leadingIcon = { Icon(Icons.Rounded.Download, null) },
                        onClick = {
                            menuExpanded = false
                            action(song)
                        },
                    )
                }
            }
        }
    }
}
