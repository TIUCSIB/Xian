package dev.avsong.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 底部导航的顶级 tab。
 *
 * [iconSize] 是光学尺寸:Material 图标都画在 24dp 网格里,但各图形在网格内的占比不同
 * (Home 几乎占满、Person 只有头+肩一小块),统一 size 会让四个图标看起来一大一小。
 * 实测统一 26dp 时的包围盒宽:Home 86px / Search 67 / QueueMusic 83 / Person 68,
 * 按此逐个微调让四者视觉体量接近。
 */
enum class TopTab(
    val route: String,
    val label: String,
    val outlined: ImageVector,
    val filled: ImageVector,
    val iconSize: Dp,
) {
    HOME("home", "首页", Icons.Outlined.Home, Icons.Filled.Home, 24.dp),
    SEARCH("search", "搜索", Icons.Outlined.Search, Icons.Filled.Search, 27.dp),
    PLAYLIST(
        "playlist",
        "歌单",
        Icons.AutoMirrored.Outlined.QueueMusic,
        Icons.AutoMirrored.Filled.QueueMusic,
        26.dp,
    ),
    MINE("mine", "我的", Icons.Outlined.Person, Icons.Filled.Person, 28.dp),
}

/**
 * 底部四 tab 导航:悬浮圆角条,纯图标无文字。
 * 选中态 = 填充图标 + 品牌色;未选中 = 镂空图标 + onSurfaceVariant
 * (没有文字可依托,选中与否全靠线框/实心这一处差异传达;[TopTab.label] 只作无障碍描述)。
 * 点击无按压涟漪(indication=null),纯色扁平。
 *
 * [shape]/[outerPadding] 供与 MiniPlayerBar 熔接:迷你条同屏时调用方传下圆角形状 +
 * 顶边距 0,拼成一个整块;单独出现时保持默认全圆角。
 */
@Composable
fun AppBottomBar(
    current: TopTab?,
    onSelect: (TopTab) -> Unit,
    shape: Shape = RoundedCornerShape(24.dp),
    outerPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .padding(outerPadding),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                // 四格等宽铺满:图标间距 = 胶囊宽/4,两端留白 = 半格。
                // 别退回旧版的 Arrangement.SpaceEvenly:360dp 窄屏上用户实测
                // 「分布很奇怪」,等宽 weight 格子才均匀。
                .height(44.dp),
        ) {
            TopTab.entries.forEach { tab ->
                TabItem(
                    tab = tab,
                    selected = tab == current,
                    // 等宽格子必须用 Row 作用域的 weight(1f)。别用 fillMaxWidth(1f/N):
                    // 实测四个子项各带 fillMaxWidth(0.25f) 时并不等分,而是逐个变窄、
                    // 整体挤向左侧(实测图标间距 281/224/158px 递减,右侧空出 547px)
                    modifier = Modifier.weight(1f),
                    onClick = { onSelect(tab) },
                )
            }
        }
    }
}

@Composable
private fun RowScope.TabItem(
    tab: TopTab,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(16.dp))
            // 按压无高亮:空 interactionSource + indication=null
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (selected) tab.filled else tab.outlined,
            contentDescription = tab.label,
            // 与迷你条熔接后下圆角 + 导航栏留白让图标视觉重心偏低(用户反馈),
            // 胶囊高度不变,图标本身上移 3dp 修正
            modifier = Modifier.size(tab.iconSize).offset(y = (-3).dp),
            tint = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
