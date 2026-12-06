package dev.avsong.ui.common

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * 骨架屏:加载中的灰色占位块列表。
 * 设计规范「纯色扁平:禁渐变、禁阴影」,故不用 shimmer 扫光,改纯 alpha 呼吸
 * (0.45↔1.0,整列表同步明暗,无位移无渐变)。
 * 骨架行结构与 SongRow 对齐(52dp 封面 + 两行文字 + 时长块),数据到达换屏不跳版。
 */
@Composable
fun SkeletonList(
    rows: Int = 8,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "skeleton")
    // 整列表一个 alpha 驱动,所有块同步呼吸;比每块独立动画便宜,观感也更稳
    val alpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "skeletonAlpha",
    )
    val blockColor = MaterialTheme.colorScheme.surfaceVariant
    val shape = RoundedCornerShape(8.dp)

    Column(modifier = modifier.padding(top = 8.dp)) {
        repeat(rows) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(blockColor.copy(alpha = alpha)),
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Box(
                        Modifier
                            .fillMaxWidth(0.7f)
                            .height(16.dp)
                            .clip(shape)
                            .background(blockColor.copy(alpha = alpha)),
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth(0.4f)
                            .height(12.dp)
                            .clip(shape)
                            .background(blockColor.copy(alpha = alpha)),
                    )
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier
                        .width(36.dp)
                        .height(12.dp)
                        .clip(shape)
                        .background(blockColor.copy(alpha = alpha)),
                )
            }
        }
    }
}

// 实际卡片和骨架共用竖版比例,图片加载完成后不会突然变高。
internal const val PLAYLIST_COVER_ASPECT_RATIO = 0.74f

/** 固定姿态让骨架也像桌上散落的书,重组和滚动不会随机跳动。 */
internal fun playlistBookPose(index: Int): Triple<Float, Float, Float> {
    val rotation = floatArrayOf(-4.5f, 2.8f, -1.8f, 4.2f, -3.2f, 1.6f)[index % 6]
    val x = floatArrayOf(-4f, 3f, 2f, -3f, 4f, -2f)[index % 6]
    val y = floatArrayOf(2f, -3f, 3f, -2f, 1f, -1f)[index % 6]
    return Triple(rotation, x, y)
}

/** 两列竖版封面;内部用普通 Row,避免嵌入外层网格后双重滚动。 */
@Composable
fun SkeletonPlaylistGrid(
    modifier: Modifier = Modifier,
    count: Int = 6,
) {
    val transition = rememberInfiniteTransition(label = "skeleton")
    val alpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "skeletonAlpha",
    )
    val blockColor = MaterialTheme.colorScheme.surfaceVariant

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        repeat((count + 1) / 2) { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                repeat(2) { column ->
                    if (row * 2 + column < count) {
                        val pose = playlistBookPose(row * 2 + column)
                        Column(
                            Modifier
                                .weight(1f)
                                .graphicsLayer {
                                    rotationZ = pose.first
                                    translationX = pose.second.dp.toPx()
                                    translationY = pose.third.dp.toPx()
                                }
                                .zIndex((count - (row * 2 + column)).toFloat()),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(PLAYLIST_COVER_ASPECT_RATIO)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(blockColor.copy(alpha = alpha)),
                            )
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
