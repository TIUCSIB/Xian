package dev.avsong.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.avsong.data.ReplyRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 热评弹幕:热评从右往左飘过播放页上半区。
 *
 * ⚠ 调用方不要给本层横向 padding(全幅):弹幕要贴着真正的屏幕边缘游入游出;
 * 若被内边距框住,clip 边界落在半路,弹幕字符会被"切"在离屏边 16dp 的 invisible 边界上
 * (用户实测:看着像被限定范围,应该像游出屏幕)。
 *
 * 轨道铺满整个上层区域(weight 三等分),不用固定 160dp 居中带(上下留大段空白,用户反馈)。
 *
 * 轨道调度借鉴 B 站弹幕:同轨允许**多条共存**,新弹幕不再等上一条完全飘出,
 * 只要上一条的右缘已离开屏幕右缘(留安全间距)就立即发车;每轨固定速度(按屏宽折算基准时长,
 * 轨间随机微差),按实际 chip 宽度算时长,宽弹幕飘得久但不会追尾窄弹幕。
 * ⚠ 不能用固定间隔盲目发车(旧版踩过重叠),也不能严格串行(一次最多三条、批次感重,用户反馈)。
 */
@Composable
fun ReplyDanmaku(
    replies: List<ReplyRepository.HotReply>,
    modifier: Modifier = Modifier,
    /** 详情弹窗内点赞(翻转 action/likeCount 由调用方在数据层做);null=不显示点赞钮。 */
    onLikeReply: ((ReplyRepository.HotReply) -> Unit)? = null,
    /** 轨道数:封面态铺满上半区用 3 轨;MV+歌词同屏的视频条高度有限,调用方传 2 轨。 */
    lanes: Int = 3,
) {
    if (replies.isEmpty()) return
    val laneCount = lanes.coerceAtLeast(1)
    // 点中的弹幕(非空时弹详情 Modal 看全文);状态提在根级,chip 与弹窗解耦
    var selectedReply by remember { mutableStateOf<ReplyRepository.HotReply?>(null) }
    // 全量热评按序轮流分轨,每轨独立循环播放自己的队列。
    // 只按 rpid 列表作 key:点赞翻转会生成新 HotReply 对象,若按 replies 引用重建队列,
    // 正在飘的弹幕和发车节奏会被重置(轨道内用 replies 实时回查最新赞数/状态)。
    val laneKeys = replies.map { it.rpid }
    val laneQueues = remember(laneKeys, laneCount) {
        List(laneCount) { lane ->
            replies.withIndex().filter { it.index % laneCount == lane }.map { it.value }
        }
    }
    Column(
        modifier
            .fillMaxSize()
            .clipToBounds(),
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        laneQueues.forEachIndexed { lane, queue ->
            if (queue.isNotEmpty()) {
                DanmakuLane(
                    queue = queue,
                    replies = replies,
                    onReplyClick = { selectedReply = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }
    }

    // 弹幕详情:点弹幕看全文(用户要求);Dialog 居中卡片,点遮罩/返回关闭
    // selectedReply 每次 recompose 从 replies 里找最新版(点赞翻转后赞数/高亮同步)
    selectedReply = selectedReply?.let { sel -> replies.firstOrNull { it.rpid == sel.rpid } ?: sel }
    selectedReply?.let { reply ->
        Dialog(onDismissRequest = { selectedReply = null }) {
            Column(
                Modifier
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(24.dp))
                    .padding(horizontal = 24.dp, vertical = 20.dp)
                    .widthIn(max = 320.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        reply.uname,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 右上角赞数 = 点赞入口(与热评抽屉行内赞钮同款操作):
                    // 点按翻转赞态,已赞 primary 高亮;onLikeReply=null 时退化为纯展示
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = if (onLikeReply != null) {
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable { onLikeReply(reply) }
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                        } else Modifier,
                    ) {
                        Icon(
                            Icons.Filled.ThumbUp,
                            contentDescription = if (reply.action == 1) "取消点赞" else "点赞",
                            modifier = Modifier.size(14.dp),
                            tint = if (reply.action == 1) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "${reply.likeCount}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (reply.action == 1) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                // 长评限高滚动:歌词全文这类超长热评会把弹窗撑出屏幕(用户实测),
                // 正文限 55% 屏高、超出滚动;头部(用户名/点赞)固定不动
                Text(
                    reply.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .heightIn(max = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.55).dp)
                        .verticalScroll(rememberScrollState()),
                )
            }
        }
    }
}

/** 一条正在飘的弹幕:宽度由 chip 测量后回填,调度器据此计算同轨下一条的入场时机。 */
private class ActiveDanmaku(
    val id: Int,
    val reply: ReplyRepository.HotReply,
    val yJitterDp: Int,
) {
    val widthPx = mutableIntStateOf(0)
}

@Composable
private fun DanmakuLane(
    queue: List<ReplyRepository.HotReply>,
    replies: List<ReplyRepository.HotReply>,
    onReplyClick: (ReplyRepository.HotReply) -> Unit,
    modifier: Modifier = Modifier,
) {
    var containerWidth by remember { mutableIntStateOf(0) }
    var nextId by remember { mutableIntStateOf(0) }
    var index by remember(queue) { mutableIntStateOf(0) }
    var firstLaunch by remember(queue) { mutableStateOf(true) }
    val active = remember(queue) { mutableStateListOf<ActiveDanmaku>() }
    // 每轨固定速度:以「穿过一个屏宽所需基准时长」表达(轨间随机 5.2–6.6s)。
    // 同轨所有弹幕共用同一速度 → 间距恒定、不会追尾;宽弹幕按 (屏宽+弹幕宽)/速度 自然飘得更久
    val baseCrossMs = remember(queue) { Random.Default.nextLong(5_200, 6_600) }
    val density = LocalDensity.current
    val gapPx = with(density) { 22.dp.roundToPx() }
    val speedPxPerMs = if (containerWidth > 0) containerWidth / baseCrossMs.toFloat() else 0f

    Box(
        modifier
            .clipToBounds()
            .onSizeChanged { containerWidth = it.width },
        contentAlignment = Alignment.CenterStart,
    ) {
        LaunchedEffect(containerWidth, queue) {
            if (containerWidth <= 0 || queue.isEmpty()) return@LaunchedEffect
            active.clear()
            if (firstLaunch) {
                firstLaunch = false
                // 首条随机入场(0.2–3.8s):三轨别同时出现
                delay(Random.Default.nextLong(200, 3_800))
            }
            val speed = containerWidth / baseCrossMs.toFloat()
            while (true) {
                val chip = ActiveDanmaku(
                    id = nextId++,
                    reply = queue[index % queue.size],
                    // 纵向抖动 ±6dp:轨道等距太机械(用户反馈),chip 最多两行,防触邻轨
                    yJitterDp = Random.Default.nextInt(-6, 7),
                )
                active += chip
                val width = withTimeoutOrNull(2_000L) {
                    snapshotFlow { chip.widthPx.intValue }.first { it > 0 }
                }
                if (width == null) {
                    active.remove(chip)
                    continue
                }
                // 前一条右缘离开屏幕右缘 + gap 后才发下一条:同轨可多条共存且不重叠。
                // 不需要等上一条完全飘出左缘(旧版严格串行导致一次最多三条、批次感重)。
                val clearMs = ((width + gapPx) / speed).toLong()
                delay((clearMs + Random.Default.nextLong(0, 500)).coerceAtLeast(120))
                index = (index + 1) % queue.size
            }
        }

        active.forEach { chip ->
            val liveReply = replies.firstOrNull { it.rpid == chip.reply.rpid } ?: chip.reply
            key(chip.id) {
                DanmakuChipItem(
                    reply = liveReply,
                    chip = chip,
                    containerWidth = containerWidth,
                    speedPxPerMs = speedPxPerMs,
                    onReplyClick = onReplyClick,
                    onFinished = { active.removeAll { it.id == chip.id } },
                )
            }
        }
    }
}

@Composable
private fun DanmakuChipItem(
    reply: ReplyRepository.HotReply,
    chip: ActiveDanmaku,
    containerWidth: Int,
    speedPxPerMs: Float,
    onReplyClick: (ReplyRepository.HotReply) -> Unit,
    onFinished: () -> Unit,
) {
    var chipWidth by remember { mutableIntStateOf(0) }
    var travelWidth by remember { mutableIntStateOf(0) }
    val progress = remember { Animatable(0f) }

    LaunchedEffect(containerWidth, speedPxPerMs) {
        if (containerWidth <= 0 || speedPxPerMs <= 0f) return@LaunchedEffect
        val measured = snapshotFlow { chipWidth }.first { it > 0 }
        travelWidth = measured
        val durationMs = ((containerWidth + measured) / speedPxPerMs).toInt().coerceAtLeast(1)
        progress.snapTo(0f)
        progress.animateTo(1f, tween(durationMs, easing = LinearEasing))
        onFinished()
    }

    // 外层占满轨道宽(供轨道 Box 垂直居中),内层按弹幕实际宽度包裹、靠 offset 移动
    Box(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .offset {
                    val w = if (travelWidth > 0) travelWidth else chipWidth
                    IntOffset(
                        // progress=0 → 整体在右缘外;progress=1 → 完全出左缘
                        (containerWidth - progress.value * (containerWidth + w)).roundToInt(),
                        chip.yJitterDp.dp.roundToPx(),
                    )
                }
                .onSizeChanged {
                    chipWidth = it.width
                    chip.widthPx.intValue = it.width
                },
        ) {
            DanmakuChip(reply, onReplyClick)
        }
    }
}

@Composable
private fun DanmakuChip(
    reply: ReplyRepository.HotReply,
    onReplyClick: (ReplyRepository.HotReply) -> Unit,
) {
    // 宽度上限 = 屏宽 − 24dp(左右各留 12dp 呼吸);内容两行,绝大多数热评可完整显示,
    // 只有超长评(>2 行)才省略——此前单行+固定 320dp,多数热评被切得只剩半句(用户反馈「字幕有点短」)
    val maxChipWidth = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp - 24).dp
    Column(
        Modifier
            // 点击弹幕看全文(用户要求):只点 chip 本体,chip 外空白不消费——
            // 封面点击切歌词/歌词 seek 的手势不受影响
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onReplyClick(reply) }
            .widthIn(max = maxChipWidth)
            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = "${reply.uname} · ${reply.likeCount} 赞",
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFFE8E8E8),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = reply.message,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            fontWeight = FontWeight.Medium,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
