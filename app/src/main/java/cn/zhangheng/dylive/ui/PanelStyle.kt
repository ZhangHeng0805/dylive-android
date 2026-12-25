package cn.zhangheng.dylive.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Canvas

/**
 * PC 端「直播监听面板」的设计变量（取自 live-monitor-record/resources/index.html 的 --lml-*）：
 * primary #6366f1 / text #1f2430 / line #ecedf1 / bg #f4f5f8 / ok #16a34a / warn #d97706 / danger #dc2626。
 * 安卓这边统一走这套色，卡片一律白底 + 1dp #ecedf1 描边 + 12dp 圆角 + 零阴影。
 */
object Panel {
    val Primary = Color(0xFF6366F1)
    val PrimaryDark = Color(0xFF5457E6)
    val Text = Color(0xFF1F2430)
    val Sub = Color(0xFF5A6172)
    val Muted = Color(0xFF8A91A3)
    val Line = Color(0xFFECEDF1)
    val Bg = Color(0xFFF4F5F8)
    val Ok = Color(0xFF16A34A)
    val Warn = Color(0xFFD97706)
    val Danger = Color(0xFFDC2626)

    val SoftPrimary = Color(0xFFEFF0FE)
    val SoftOk = Color(0xFFE8F7EE)
    val SoftWarn = Color(0xFFFEF3E2)
    val SoftDanger = Color(0xFFFDECEC)
    val SoftGray = Color(0xFFF2F3F7)

    val CardShape = RoundedCornerShape(12.dp)
    val InnerShape = RoundedCornerShape(8.dp)
    val ButtonShape = RoundedCornerShape(8.dp)
}

/** 白底 + 1dp 浅灰描边 + 12dp 圆角，和 PC 的 .panel / .card 一致 */
@Composable
fun PanelCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier
            .clip(Panel.CardShape)
            .background(Color.White)
            .border(1.dp, Panel.Line, Panel.CardShape)
    ) { content() }
}

/** PC 上的小标签：浅底 + 深色字 + 全圆角，用于「抖音」「全部正常」「● 直播中」 */
@Composable
fun Tag(
    text: String,
    fg: Color,
    bg: Color,
    fontSize: Int = 10,
    modifier: Modifier = Modifier,
    dot: Color? = null
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (dot != null) {
            Box(
                Modifier
                    .size(5.dp)
                    .clip(RoundedCornerShape(50))
                    .background(dot)
            )
            Box(Modifier.size(4.dp))
        }
        Text(
            text,
            fontSize = fontSize.sp,
            color = fg,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 主按钮：PC 的紫实心（.btn-primary），高 34dp、圆角 8dp、白字 12sp */
@Composable
fun PrimaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(Panel.ButtonShape)
            .background(if (enabled) Panel.Primary else Color(0xFFC9CBE3))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Medium)
    }
}

/** 次按钮：白底 + 1dp 描边 + 灰黑字（.btn-ghost） */
@Composable
fun GhostButton(
    text: String,
    modifier: Modifier = Modifier,
    fg: Color = Panel.Sub,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(Panel.ButtonShape)
            .background(Color.White)
            .border(1.dp, Panel.Line, Panel.ButtonShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 12.sp, color = fg, fontWeight = FontWeight.Medium)
    }
}

/** 危险实心按钮：PC 的「停止录制」红底白字 */
@Composable
fun DangerButton(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(Panel.ButtonShape)
            .background(Panel.Danger)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Medium)
    }
}

/** 统计卡右侧的彩色图标：PC 那三个小方块（房间网格 / 直播圆环 / 录制实心） */
@Composable
fun StatIcon(kind: Int, fg: Color, bg: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(16.dp)) {
            val w = size.width
            val h = size.height
            val stroke = Stroke(width = maxOf(1.2f, w / 12f))
            when (kind) {
                // 房间网格：2x2 方块
                0 -> {
                    val gap = w * 0.16f
                    val cell = (w - gap) / 2f
                    for (r in 0..1) for (c in 0..1) {
                        drawRoundRect(
                            color = fg,
                            topLeft = Offset(c * (cell + gap), r * (cell + gap)),
                            size = androidx.compose.ui.geometry.Size(cell, cell),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 10f),
                            style = stroke
                        )
                    }
                }
                // 直播：圆环 + 中心点
                1 -> {
                    drawCircle(color = fg, radius = w * 0.42f, center = Offset(w / 2, h / 2), style = stroke)
                    drawCircle(color = fg, radius = w * 0.16f, center = Offset(w / 2, h / 2))
                }
                // 录制：实心点 + 环
                else -> {
                    drawRoundRect(
                        color = fg,
                        topLeft = Offset(0f, h * 0.1f),
                        size = androidx.compose.ui.geometry.Size(w, h * 0.8f),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 8f),
                        style = stroke
                    )
                    drawCircle(color = fg, radius = w * 0.18f, center = Offset(w / 2, h / 2))
                }
            }
        }
    }
}

/** 卡片里的一列指标：label 9sp 灰在上、值 11sp 深在下（PC 的 .lml-info-item 两行结构） */
@Composable
fun Metric(label: String, value: String, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Column(modifier) {
        Text(label, fontSize = 9.sp, color = Panel.Muted, maxLines = 1, lineHeight = 11.sp)
        Text(
            value,
            fontSize = 11.sp,
            color = Panel.Text,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            lineHeight = 14.sp,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 分组的横条按钮行：等宽按钮间距 6dp */
@Composable
fun ButtonRow(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    Row(
        modifier = modifier.defaultMinSize(minHeight = 34.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}
