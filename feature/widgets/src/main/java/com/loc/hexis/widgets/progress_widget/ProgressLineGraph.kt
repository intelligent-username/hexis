/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.loc.hexis.widgets.progress_widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.layout.ContentScale
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.unit.ColorProvider
import com.loc.hexis.core.habits.WeeklyPoints
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Bar+line hybrid chart.
 *
 * @param weeklyData weekly point totals and week-start dates (up to 8 bars).
 * @param bestWeek best week, used to scale bars (0 = auto-scale from data).
 * The last bar is the current, in-progress week. The line connects weekly totals.
 */
@Composable
fun ProgressLineGraph(
    weeklyData: List<WeeklyPoints>,
    bestWeek: Int = 0,
    modifier: GlanceModifier = GlanceModifier,
    graphHeight: Dp = 80.dp,
    lineColor: ColorProvider = GlanceTheme.colors.primary,
    surfaceColor: ColorProvider = GlanceTheme.colors.widgetBackground,
) {
    val bars = weeklyData.takeLast(8)
    if (bars.isEmpty()) return

    val context = LocalContext.current
    val size = LocalSize.current
    val resolvedLine = lineColor.getColor(context)
    val resolvedSurface = surfaceColor.getColor(context)

    fun colorToInt(c: androidx.compose.ui.graphics.Color): Int =
        ((c.alpha * 255f).roundToInt() shl 24) or
            ((c.red * 255f).roundToInt() shl 16) or
            ((c.green * 255f).roundToInt() shl 8) or
            ((c.blue * 255f).roundToInt())

    val lineColorInt = colorToInt(resolvedLine)
    val surfaceColorInt = colorToInt(resolvedSurface)

    // Calculate actual pixel dimensions using screen density for sharp 1:1 rendering
    val density = context.resources.displayMetrics.density
    val scale = 1.2f
    val w = max((size.width.value * density * scale).roundToInt(), 120)
    val h = max((graphHeight.value * density * scale).roundToInt(), 60)

    val bitmap =
        remember(bars, lineColorInt, surfaceColorInt, bestWeek, w, h) {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG)

            // Virtual canvas matches the bitmap's aspect ratio so uniform
            // scaling fills the entire space without distortion.
            val virtualW = 1200f
            val virtualH = virtualW * h.toFloat() / w.toFloat()
            val s = w.toFloat() / virtualW // same as h / virtualH
            canvas.scale(s, s)

            // Dynamic padding proportional to the virtual space.
            val padL = 8f
            val padR = 8f
            val padT = virtualH * (90f / 400f)
            val padB = max(virtualH * (85f / 400f), 42f)
            val gW = virtualW - padL - padR
            val gH = virtualH - padT - padB
            val barMax = max(bestWeek, bars.maxOf { it.pointsEarned }).coerceAtLeast(1)
            val barCount = bars.size
            val totalGap = gW * 0.25f
            val gap = totalGap / (barCount + 1)
            val barW = (gW - totalGap) / barCount

            // Calculate trend line points matching the center top of each weekly bar
            val pts =
                bars.mapIndexed { i, week ->
                    val x = padL + gap * (i + 1) + barW * i
                    val barCenterX = x + barW / 2f
                    val frac = (week.pointsEarned.toFloat() / barMax).coerceIn(0f, 1f)
                    val y = virtualH - padB - frac * gH
                    Offset(barCenterX, y)
                }

            // bars
            bars.forEachIndexed { i, week ->
                val isLast = i == barCount - 1
                val frac = (week.pointsEarned.toFloat() / barMax).coerceIn(0f, 1f)
                val barH = (frac * gH).coerceAtLeast(4f)
                val x = padL + gap * (i + 1) + barW * i
                val top = virtualH - padB - barH
                val rect = RectF(x, top, x + barW, virtualH - padB)
                val radius = barW * 0.25f

                if (isLast) {
                    // In-progress: striped / translucent with dashed border
                    paint.color = lineColorInt and 0x28FFFFFF.toInt()
                    paint.style = Paint.Style.FILL
                    canvas.drawRoundRect(rect, radius, radius, paint)
                    paint.color = lineColorInt and 0x60FFFFFF.toInt()
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 3f
                    paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(12f, 8f), 0f)
                    canvas.drawRoundRect(rect, radius, radius, paint)
                    paint.pathEffect = null
                } else {
                    // Solid bar with vertical gradient from primary to primary@40%
                    val gradient =
                        LinearGradient(
                            x,
                            top,
                            x,
                            virtualH - padB,
                            intArrayOf(
                                lineColorInt and 0x90FFFFFF.toInt(),
                                lineColorInt and 0x30FFFFFF.toInt(),
                            ),
                            null,
                            Shader.TileMode.CLAMP,
                        )
                    paint.shader = gradient
                    paint.style = Paint.Style.FILL
                    canvas.drawRoundRect(rect, radius, radius, paint)
                    paint.shader = null
                }
            }

            // trend line
            fun buildSmoothPath(): Path =
                Path().apply {
                    moveTo(pts[0].x, pts[0].y)
                    for (i in 0 until pts.size - 1) {
                        val p0 = if (i > 0) pts[i - 1] else pts[i]
                        val p1 = pts[i]
                        val p2 = pts[i + 1]
                        val p3 = if (i < pts.size - 2) pts[i + 2] else pts[i + 1]
                        cubicTo(
                            p1.x + (p2.x - p0.x) / 6f,
                            p1.y + (p2.y - p0.y) / 6f,
                            p2.x - (p3.x - p1.x) / 6f,
                            p2.y - (p3.y - p1.y) / 6f,
                            p2.x,
                            p2.y,
                        )
                    }
                }

            val smoothPath = buildSmoothPath()

            // Subtle area fill under line
            paint.style = Paint.Style.FILL
            val areaGradient =
                LinearGradient(
                    0f,
                    padT,
                    0f,
                    virtualH - padB,
                    intArrayOf(
                        lineColorInt and 0x22FFFFFF.toInt(),
                        lineColorInt and 0x00FFFFFF.toInt(),
                    ),
                    null,
                    Shader.TileMode.CLAMP,
                )
            paint.shader = areaGradient
            val fillPath =
                Path(smoothPath).apply {
                    lineTo(pts.last().x, virtualH - padB)
                    lineTo(pts.first().x, virtualH - padB)
                    close()
                }
            canvas.drawPath(fillPath, paint)
            paint.shader = null

            // Subtle horizontal baseline
            paint.color = lineColorInt and 0x24FFFFFF.toInt()
            paint.strokeWidth = 2f
            paint.style = Paint.Style.STROKE
            canvas.drawLine(padL, virtualH - padB, virtualW - padR, virtualH - padB, paint)

            paint.style = Paint.Style.FILL
            paint.color = lineColorInt
            paint.textSize = 28f
            paint.typeface = Typeface.DEFAULT
            paint.textAlign = Paint.Align.CENTER
            bars.forEachIndexed { i, week ->
                canvas.drawText(
                    week.weekStart.toString().takeLast(5),
                    pts[i].x,
                    virtualH - padB + paint.textSize + 8f,
                    paint,
                )
            }
            paint.textAlign = Paint.Align.LEFT

            // main stroke
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 6f
            paint.color = lineColorInt
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            canvas.drawPath(smoothPath, paint)

            // Accent dot on last point only (center of current week's bar)
            val last = pts.last()
            paint.style = Paint.Style.FILL
            paint.color = surfaceColorInt
            canvas.drawCircle(last.x, last.y, 14f, paint)
            paint.color = lineColorInt
            canvas.drawCircle(last.x, last.y, 9f, paint)

            // value label above last dot
            paint.textSize = 28f
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.isAntiAlias = true
            paint.color = lineColorInt
            val lastLabel = "${bars.last().pointsEarned}"
            val labelW = paint.measureText(lastLabel)
            val labelX = (last.x - labelW / 2f).coerceIn(padL, virtualW - padR - labelW)
            val labelY = (last.y - 22f).coerceAtLeast(padT + paint.textSize)
            canvas.drawText(lastLabel, labelX, labelY, paint)

            bmp
        }

    Image(
        provider = ImageProvider(bitmap),
        contentDescription =
            bars.joinToString(
                prefix = "Weekly points: ",
                separator = "; ",
            ) { "week of ${it.weekStart}: ${it.pointsEarned}" },
        contentScale = ContentScale.FillBounds,
        modifier = modifier.fillMaxWidth().height(graphHeight),
    )
}

private data class Offset(val x: Float, val y: Float)
