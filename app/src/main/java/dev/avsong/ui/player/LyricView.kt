package dev.avsong.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.avsong.data.lyric.LyricLine
import dev.avsong.ui.LyricUiState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** 歌词交互状态机:FOLLOW 跟随播放 → DRAGGING 拖拽浏览 → SELECTED 松手选中 → RESTORING 恢复动画。 */
private enum class LyricMode { FOLLOW, DRAGGING, SELECTED, RESTORING }

/** ms → mm:ss(歌词定位时间戳) */
private fun lyricClock(ms: Long): String {
    val totalSec = ms / 1000
    return "%02d:%02d".format(totalSec / 60, totalSec % 60)
}

/**
 * 歌词视图:当前行高亮放大,自动滚动居中;点击某行 seek 到该时间点。
 * [onArtwork] = 歌词坐在封面黑纱上(播放页统一背景),文字用白色系;
 * 无封面时退回主题纯色底,用主题 onSurface 系。
 *
 * 滚动带「圆柱弧度」:离中心越远的行 rotationX 越大、越透明、略缩小
 * (graphicsLayer 里读 layoutInfo,只重绘不重组;用户要求的弧形观感,
 * 边缘透明即「还没滚进来先淡着」)。
 *
 * 网易云式拖拽选词(2026-11-28):拖拽浏览时视口中心显示「时间戳—细线—播放键」
 * 定位指示(无背景框);松手后选中行吸附居中并出现半透明圆角背景;选中行若正是
 * 播放进度所在行则轻微弹性回弹对齐,否则保留用户选择;5s 无操作平滑滚回播放行。
 */
@Composable
fun LyricView(
    lyric: LyricUiState,
    positionMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onArtwork: Boolean = false,
) {
    // 高亮行用品牌黄:白 vs 灰的对比在弧度衰减(圆柱透明度)下不够醒目,
    // MV 同屏小视口里几乎看不出高亮(用户实测);黄=播放键/进度条的品牌语义,黑纱上对比最强
    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor = if (onArtwork) Color.White.copy(alpha = 0.55f)
    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
    val subActiveColor = if (onArtwork) MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
    else MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
    val subInactiveColor = if (onArtwork) Color.White.copy(alpha = 0.4f)
    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    val hintColor = if (onArtwork) Color.White.copy(alpha = 0.7f)
    else MaterialTheme.colorScheme.onSurfaceVariant
    // 拖拽/选中态的定位行与指示控件用纯白高亮(不缩放,见 LyricLines);黑纱上白=最高亮度
    val brightColor = if (onArtwork) Color.White else MaterialTheme.colorScheme.onSurface
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (lyric) {
            LyricUiState.None -> Text(
                "暂无歌词",
                style = MaterialTheme.typography.bodyLarge,
                color = hintColor,
            )

            LyricUiState.Loading -> Text(
                "歌词加载中…",
                style = MaterialTheme.typography.bodyMedium,
                color = hintColor,
            )

            is LyricUiState.Ready -> LyricLines(
                lyric.lines, positionMs, onSeek,
                activeColor, inactiveColor, subActiveColor, subInactiveColor, brightColor,
            )
        }
    }
}

@Composable
private fun LyricLines(
    lines: List<LyricLine>,
    positionMs: Long,
    onSeek: (Long) -> Unit,
    activeColor: Color,
    inactiveColor: Color,
    subActiveColor: Color,
    subInactiveColor: Color,
    brightColor: Color,
) {
    val listState = rememberLazyListState()
    // LazyListState.interactionSource(foundation 1.8 公开)= LazyColumn 内部 scrollable 的
    // 交互源:拖拽起/停从这里上报。行点击 seek 不发 Drag 事件,互不干扰;
    // 不另挂 scrollable(嵌套双 scrollable 会双重消费拖拽)
    val dragSource = listState.interactionSource
    val scope = rememberCoroutineScope()

    // ---- 交互状态机 ----
    var mode by remember { mutableStateOf(LyricMode.FOLLOW) }
    // 播放进度所在行(时间 ≤ position 的最后一行)
    var playingIndex by remember { mutableIntStateOf(0) }
    // ⚠ 不能用 derivedStateOf 包 positionMs —— 它是普通参数不是 State,
    // derivedStateOf 感知不到它的变化,activeIndex 会永远停在首帧值(踩过:歌词完全不滚)。
    LaunchedEffect(lines, positionMs) {
        var idx = 0
        for (i in lines.indices) {
            if (lines[i].timeMs <= positionMs) idx = i else break
        }
        playingIndex = idx
    }
    // 用户定位的行(拖拽中=定位线穿过的行;选中=松手时那一行)
    var selectedLine by remember { mutableIntStateOf(-1) }
    var restoreJob by remember { mutableStateOf<Job?>(null) } // 5s 无操作恢复计时(单实例,先 cancel 再起)
    var dragEndJob by remember { mutableStateOf<Job?>(null) } // 松手后等惯性滚停的等待器(同上)

    // 换歌:交互态与计时器全部作废(旧 Job 若挂着会在新歌上误触发恢复)
    LaunchedEffect(lines) {
        dragEndJob?.cancel()
        restoreJob?.cancel()
        dragEndJob = null
        restoreJob = null
        mode = LyricMode.FOLLOW
        selectedLine = -1
    }

    // 定位行 = 视口竖直中心落在其 bounds 内的行(滚到列表上下边缘时中心落在 padding 区,
    // 回落到离中线最近的行)。与「圆柱弧度」用的是同一套视口中心公式。
    fun centerLine(info: LazyListLayoutInfo): Int? {
        val mid = (info.viewportStartOffset + info.viewportEndOffset) / 2
        val hit = info.visibleItemsInfo
            .firstOrNull { mid >= it.offset && mid < it.offset + it.size }
        return (hit ?: info.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2 - mid) })?.index
    }

    // 轻微弹性回弹:欠阻尼略过冲再稳住(iOS spring 观感,不抖动)。
    // LazyListState.animateScrollToItem 只有内置固定 spring,自定义弹性/时长须手写逐帧滚动。
    val settleSpec = spring<Float>(dampingRatio = 0.75f, stiffness = 380f)
    // 吸附(选中行≠播放行)与恢复:平滑缓动,不弹
    val settleTween = tween<Float>(durationMillis = 320)
    val restoreTween = tween<Float>(durationMillis = 550)
    // 行高估算(reveal 平滑跳跃用):56dp,组合上下文先换算好像素
    val estRowPx = with(androidx.compose.ui.platform.LocalDensity.current) { 56.dp.roundToPx() }

    // 行心到视口中线的像素差(正=行在下方,需往回滚)。行高不可预算(长句换行/有无译文),现量现算。
    fun centerDelta(index: Int): Float? {
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return null
        val vpCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2
        return item.offset + item.size / 2f - vpCenter
    }

    // 目标行不在可见区:平滑滚到它的粗略位置(估算行高 56dp),不瞬跳 ——
    // 5s 恢复时播放行常在视口外,scrollToItem 会闪跳(违例「不要突然重置」)
    suspend fun reveal(index: Int) {
        val visible = listState.layoutInfo.visibleItemsInfo.any { it.index == index }
        if (!visible) {
            val info = listState.layoutInfo
            val est = estRowPx
            val jump = if (index < listState.firstVisibleItemIndex) {
                // 目标在上方:粗算偏移量往上滚
                -((listState.firstVisibleItemIndex - index) * est + (info.viewportEndOffset - info.viewportStartOffset) / 2)
            } else {
                (index - listState.firstVisibleItemIndex) * est - (info.viewportEndOffset - info.viewportStartOffset) / 2
            }
            listState.animateScrollBy(jump.toFloat(), tween(320))
        }
    }

    // 显式动画的居中:animateScrollBy 直接吃自定义 AnimationSpec(spring 弹性/缓动都行),
    // 滚动距离=行心到中线的实时 delta。
    // ⚠ 残余补齐必须走短动画:用 dispatchRawDelta 瞬时跳变会在「主动画行程≈0」时裸露
    // —— 单行歌词行高小,松手时行心几乎贴中线,spring 一瞬间结束,那几像素的原始
    // 跳变就是肉眼可见的「顿一下」(多行行高行程大,同样误差比例上不可见,用户实测点名)。
    suspend fun animateCenter(index: Int, spec: AnimationSpec<Float>) {
        reveal(index)
        // 量 delta 前等一帧:松手时惯性刚停,layoutInfo 可能还是滚停前一帧的过时值,
        // 按它起动画会把偏差留在结尾(补齐循环又要兜更大的底,顿感放大)
        withFrameNanos { }
        val d = centerDelta(index) ?: return
        listState.animateScrollBy(d, spec)
        // 补齐:布局中途重排(时长刷新等)留下的残余,短 tween 收尾(不瞬时跳)
        var guard = 0
        while (guard++ < 8) {
            val rest = centerDelta(index) ?: break
            if (abs(rest) <= 0.5f) break
            listState.animateScrollBy(rest, tween(90))
        }
    }

    // 行居中滚动:先量行高再滚;目标不可见时先顶过来再量。
    // [spec] 为 null 时用内置 spring(跟随态常规居中);传显式动画走手写逐帧。
    suspend fun centerOn(index: Int, spec: AnimationSpec<Float>? = null) {
        if (spec == null) {
            suspend fun itemSize(): Int? =
                listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size

            var h = itemSize()
            if (h == null) {
                listState.scrollToItem(index)
                h = withTimeoutOrNull(400) {
                    snapshotFlow { listState.layoutInfo }
                        .first { info -> info.visibleItemsInfo.any { it.index == index } }
                        .visibleItemsInfo.first { it.index == index }.size
                }
            }
            if (h != null) {
                listState.animateScrollToItem(index, h / 2)
                // 高亮行字号更大:切换瞬间量到的可能还是「未激活」高度,布局落地后再校一次
                itemSize()?.let { real ->
                    if (real != h) listState.animateScrollToItem(index, real / 2)
                }
            }
        } else {
            animateCenter(index, spec)
        }
    }

    fun startRestoreTimer() {
        restoreJob?.cancel()
        restoreJob = scope.launch {
            delay(5000)
            restoreJob = null
            mode = LyricMode.RESTORING
            // 平滑滚回播放行(不突然重置);恢复完成后 FOLLOW 效果自动接管精调
            centerOn(playingIndex, restoreTween)
            mode = LyricMode.FOLLOW
        }
    }

    // 松手落选中态:立刻切态(背景贴住惯性滑动中的行一起淡入,网易云同款观感),
    // 不等惯性滚停 —— 旧实现那段等待期里定位线已淡出、背景还没出现,300~500ms 空窗
    // 就是松手后「顿一下」的主体。惯性自然停止后再做一次居中校正(选中行=播放行
    // 用弹性回弹,否则平滑吸附),并启动 5s 无操作计时。
    fun settleFromDrag() {
        if (mode != LyricMode.DRAGGING) return // 已被行点击等路径接管,别二次落态
        val idx = selectedLine
        if (idx !in lines.indices) {
            mode = LyricMode.FOLLOW
            return
        }
        mode = LyricMode.SELECTED
        dragEndJob?.cancel()
        dragEndJob = scope.launch {
            // 惯性滑动期间持续校正选中行:框要贴住还在滑的行(与拖拽态同一跟踪逻辑)
            snapshotFlow { listState.isScrollInProgress }.first { !it }
            withFrameNanos { }
            val target = selectedLine.takeIf { it in lines.indices } ?: idx
            centerOn(target, if (target == playingIndex) settleSpec else settleTween)
            startRestoreTimer()
        }
    }

    fun onRowTap(index: Int) {
        onSeek(lines[index].timeMs)
        if (mode != LyricMode.FOLLOW) {
            // 非跟随态点行/点播放键 = 从此句开始播:立即退出选中态回跟随,
            // 圆角背景马上淡出(用户点名「点了播放不该还挂着选中框」);
            // seek 经 positionMs 回流后 FOLLOW 效果自动居中新的播放行
            dragEndJob?.cancel()
            restoreJob?.cancel()
            dragEndJob = null
            restoreJob = null
            selectedLine = -1
            mode = LyricMode.FOLLOW
        }
    }

    // 拖拽手势:拖起进 DRAGGING;松手立即落选中态(不等惯性)。
    LaunchedEffect(dragSource) {
        dragSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    dragEndJob?.cancel()
                    restoreJob?.cancel()
                    mode = LyricMode.DRAGGING
                    centerLine(listState.layoutInfo)?.let { selectedLine = it }
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    if (mode != LyricMode.DRAGGING) return@collect
                    settleFromDrag()
                }
                else -> {}
            }
        }
    }

    // 拖拽态持续跟踪:定位线穿过的行就是用户定位的行(惯性滚动期间同样跟踪)
    LaunchedEffect(mode) {
        if (mode == LyricMode.DRAGGING) {
            snapshotFlow { listState.layoutInfo }.collect { info ->
                centerLine(info)?.let { hit -> if (hit != selectedLine) selectedLine = hit }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 当前行变化时把它滚到视口正中(仅 FOLLOW 态;选中/拖拽/恢复态不抢滚动)。
        // ⚠ scrollOffset 是「滚动距离」,不是「上移量」:正值=继续往前滚(内容上移)、
        // 负值=往回滚(目标行在屏上更靠下)。contentPadding 已经是视口半高,offset=0 时
        // 目标行「顶边」正落在视口中线;传 -maxHeight/2 会把它一路推到视口下缘之外
        // (整条高亮看不见,实测踩过;半行高 40dp 那版只是沉到下半,方向也是错的)。
        // 要让行心对齐中线,offset 只能是「目标行实测行高的一半」——行高不可预算(长句换行/有无译文),
        // 所以先量再滚。⚠ 必须在 BoxWithConstraints 内:maxHeight 是它的作用域属性。
        LaunchedEffect(playingIndex, lines, maxHeight, mode) {
            if (mode != LyricMode.FOLLOW) return@LaunchedEffect
            centerOn(playingIndex)
        }
        // 拖拽定位指示(图1):时间戳—细线—播放键,钉在视口竖直中心;
        // 画在文字层下面(细线从文字后方穿过,控件靠左右边缘不与居中文本冲突)
        AnimatedVisibility(
            visible = mode == LyricMode.DRAGGING,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(200)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            val sel = selectedLine.takeIf { it in lines.indices }
            Row(
                Modifier
                    .fillMaxWidth()
                    // 与选中态行内控件同一贴边几何(外 4dp+内 8dp=12dp):
                    // 拖拽→松手切换时时间戳/播放键位置不动,只是「细线→圆角背景」的形态变化
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = sel?.let { lyricClock(lines[it].timeMs) } ?: "",
                    style = MaterialTheme.typography.labelMedium,
                    color = brightColor.copy(alpha = 0.8f),
                    modifier = Modifier.width(52.dp),
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(1.dp)
                        .background(brightColor.copy(alpha = 0.18f)),
                )
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = "播放此句",
                    tint = brightColor.copy(alpha = 0.9f),
                    modifier = Modifier
                        .size(26.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { sel?.let { onRowTap(it) } },
                )
            }
        }
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(vertical = maxHeight / 2),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(lines) { index, line ->
                val playingHere = index == playingIndex
                // 字号/加粗放大只在跟随态:非跟随态播放行只变色不变形 —— 拖拽/选中中途
                // 行高突变会打断滚动动画,也会造成重排卡顿(用户点名)
                val active = mode == LyricMode.FOLLOW && playingHere
                val positioned = index == displayIndexFor(mode, selectedLine, playingIndex) &&
                    (mode == LyricMode.DRAGGING || mode == LyricMode.SELECTED)
                // 选中态圆角背景(图2):纯透明度驱动,不改布局(无跳变、无残留)
                val showRowControls = mode == LyricMode.SELECTED && index == selectedLine
                val rowBgAlpha by animateFloatAsState(
                    targetValue = if (showRowControls) 1f else 0f,
                    animationSpec = tween(220),
                    label = "lyricRowBg",
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            // 距视口中心的归一化偏移(-1..1):越远越斜、越淡、越小 → 圆柱感。
                            // ⚠ 播放行/定位行豁免:即使还没滚到正中也保持全亮 —— 衰减压在
                            // 黄色高亮上会暗得像有遮罩(用户实测);高亮是语义,不能被吃掉
                            if (playingHere || positioned) {
                                alpha = 1f
                                return@graphicsLayer
                            }
                            val info = listState.layoutInfo
                            val vpCenter =
                                (info.viewportStartOffset + info.viewportEndOffset) / 2f
                            val half =
                                (info.viewportEndOffset - info.viewportStartOffset) / 2f
                            val item =
                                info.visibleItemsInfo.firstOrNull { it.index == index }
                            if (item != null && half > 0f) {
                                val d =
                                    ((item.offset + item.size / 2f) - vpCenter) / half
                                rotationX = (d * 26f).coerceIn(-40f, 40f)
                                // 透视相机距离:graphicsLayer 的 lambda 是 Density,直接换算 dp
                                cameraDistance = 12.dp.toPx()
                                val f = abs(d).coerceIn(0f, 1f)
                                alpha = 1f - f * 0.72f
                                scaleX = 1f - f * 0.08f
                                scaleY = scaleX
                            } else {
                                alpha = 0.28f
                            }
                        }
                        // 选中背景胶囊:几乎全宽(屏缘只留 4dp)、薄胶囊(上下外扩 3dp)、22dp 圆角。
                        // ⚠ 背景不用 .background():恒定参与布局会把行高撑大(用户观感「行变高」),
                        // 改 drawBehind 纯绘制层。⚠ drawBehind 必须在所有 horizontal padding 之前:
                        // 挂在 padding 后面坐标系已缩进,左右各再缩 4/8dp 会画出不对称短胶囊
                        // (右端明显短一截,用户截图点名「宽度不生效」)
                        .drawBehind {
                            if (rowBgAlpha > 0f) {
                                drawRoundRect(
                                    color = brightColor.copy(alpha = 0.12f * rowBgAlpha),
                                    cornerRadius = CornerRadius(22.dp.toPx()),
                                    topLeft = Offset(x = 4.dp.toPx(), y = -3.dp.toPx()),
                                    size = Size(
                                        width = size.width - 8.dp.toPx(),
                                        height = size.height + 6.dp.toPx(),
                                    ),
                                )
                            }
                        }
                        // 行间纵向间距:每行恒定 8dp(与选中背景完全解耦 ——
                        // 上一版删掉恒定纵向 padding 后行距归零,整页歌词挤成半屏,用户截图点名)
                        .padding(vertical = 8.dp)
                        // 行内控件距屏缘 12dp:与拖拽定位线(12dp)同一缩进 ——
                        // 两个态切换时时间戳/播放键纹丝不动(用户点名统一)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    // 点击仍落在文字块上。⚠ 文字宽度三态恒定(常驻 56dp 两侧让位=时间戳/播放键
                    // 槽位+呼吸):松手切换状态时零重排,长句不会在落选中态瞬间换行抖一下;
                    // 间距不够会显得时间戳/播放键贴着字(用户点名调大)
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .padding(horizontal = 56.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onRowTap(index) },
                    ) {
                        Text(
                            text = line.text,
                            textAlign = TextAlign.Center,
                            // 尺寸放大只在 FOLLOW 态:拖拽/选中态只变色不缩放,
                            // 否则中线行反复变大变小,拖拽滚动会一跳一跳
                            fontSize = if (active) 20.sp else 15.sp,
                            lineHeight = if (active) 28.sp else 21.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            // 播放行高亮最高优先:选中行恰为播放行时仍保持品牌黄
                            // (此前 positioned 白色优先,选中播放行反而丢了高亮,用户报的 bug)
                            color = when {
                                playingHere -> activeColor
                                positioned -> brightColor
                                else -> inactiveColor
                            },
                        )
                        // 双语:翻译行(小一号、更淡)
                        line.sub?.let { sub ->
                            Text(
                                text = sub,
                                textAlign = TextAlign.Center,
                                fontSize = if (active) 15.sp else 12.sp,
                                lineHeight = if (active) 21.sp else 16.sp,
                                color = when {
                                    playingHere -> subActiveColor
                                    positioned -> brightColor.copy(alpha = 0.85f)
                                    else -> subInactiveColor
                                },
                            )
                        }
                    }
                    // 选中态行内控件(图2):时间戳靠左、播放键靠右,随背景一起淡入淡出
                    if (rowBgAlpha > 0f) {
                        Text(
                            text = lyricClock(line.timeMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = brightColor.copy(alpha = 0.75f * rowBgAlpha),
                            modifier = Modifier.align(Alignment.CenterStart),
                        )
                        Icon(
                            Icons.Rounded.PlayArrow,
                            contentDescription = "从此句播放",
                            tint = brightColor.copy(alpha = 0.9f * rowBgAlpha),
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .size(28.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { onRowTap(index) },
                        )
                    }
                }
            }
        }

    }
}

/** 展示层定位行:跟随/恢复态听播放进度,拖拽/选中态听用户(未定位时回退播放行)。 */
private fun displayIndexFor(mode: LyricMode, selectedLine: Int, playingIndex: Int): Int =
    when (mode) {
        LyricMode.FOLLOW, LyricMode.RESTORING -> playingIndex
        else -> if (selectedLine >= 0) selectedLine else playingIndex
    }
