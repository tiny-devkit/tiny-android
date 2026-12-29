package com.tinydevkit.tinykit.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Lightweight Compose vector glyphs replacing `material-icons-extended`
 * (~35 MB raw DEX savings across debug and release builds).
 */
@Composable
fun CapsuleDotsGlyph(
    color: Color,
    recording: Boolean,
    modifier: Modifier = Modifier.size(18.dp),
) {
    val dotColor = if (recording) Color(0xFFD93025) else color
    Canvas(modifier = modifier) {
        val cy = size.height / 2f
        val smallR = size.minDimension * 0.09f
        val bigR = size.minDimension * 0.135f
        drawCircle(dotColor, radius = smallR, center = Offset(size.width * 0.22f, cy))
        drawCircle(dotColor, radius = bigR, center = Offset(size.width * 0.50f, cy))
        drawCircle(dotColor, radius = smallR, center = Offset(size.width * 0.78f, cy))
    }
}

@Composable
fun CapsuleRingGlyph(
    color: Color,
    modifier: Modifier = Modifier.size(17.dp),
) {
    Canvas(modifier = modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val outerR = size.minDimension * 0.40f
        val innerR = size.minDimension * 0.16f
        drawCircle(
            color = color,
            radius = outerR,
            center = center,
            style = Stroke(width = size.minDimension * 0.095f),
        )
        drawCircle(color = color, radius = innerR, center = center)
    }
}

@Composable
fun SparkleGlyph(
    color: Color,
    size: Dp = 15.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val r = this.size.minDimension * 0.45f
        val inner = r * 0.30f
        val path = Path().apply {
            moveTo(cx, cy - r)
            quadraticTo(cx + inner, cy - inner, cx + r, cy)
            quadraticTo(cx + inner, cy + inner, cx, cy + r)
            quadraticTo(cx - inner, cy + inner, cx - r, cy)
            quadraticTo(cx - inner, cy - inner, cx, cy - r)
            close()
        }
        drawPath(path, color = color)
    }
}

@Composable
fun LinkGlyph(
    color: Color,
    size: Dp = 22.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val stroke = Stroke(width = this.size.minDimension * 0.10f, cap = StrokeCap.Round)
        val h = this.size.height * 0.36f
        val w = this.size.width * 0.44f
        val top = (this.size.height - h) / 2f
        val corner = CornerRadius(h / 2f, h / 2f)
        drawRoundRect(
            color = color,
            topLeft = Offset(this.size.width * 0.08f, top),
            size = Size(w, h),
            cornerRadius = corner,
            style = stroke,
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(this.size.width * 0.48f, top),
            size = Size(w, h),
            cornerRadius = corner,
            style = stroke,
        )
        drawLine(
            color = color,
            start = Offset(this.size.width * 0.34f, this.size.height / 2f),
            end = Offset(this.size.width * 0.66f, this.size.height / 2f),
            strokeWidth = stroke.width,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun WaveformGlyph(
    color: Color,
    size: Dp = 22.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val sw = this.size.minDimension * 0.11f
        val heights = listOf(0.28f, 0.58f, 0.86f, 0.48f, 0.24f)
        val xs = listOf(0.14f, 0.32f, 0.50f, 0.68f, 0.86f)
        val cy = this.size.height / 2f
        for (i in heights.indices) {
            val half = this.size.height * heights[i] / 2f
            val x = this.size.width * xs[i]
            drawLine(
                color = color,
                start = Offset(x, cy - half),
                end = Offset(x, cy + half),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun StopCircleGlyph(
    color: Color,
    size: Dp = 22.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val center = Offset(this.size.width / 2f, this.size.height / 2f)
        drawCircle(color = color, radius = this.size.minDimension * 0.44f, center = center)
        val sq = this.size.minDimension * 0.30f
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(center.x - sq / 2f, center.y - sq / 2f),
            size = Size(sq, sq),
            cornerRadius = CornerRadius(sq * 0.18f, sq * 0.18f),
        )
    }
}

@Composable
fun QrScannerGlyph(
    color: Color,
    size: Dp = 22.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val sw = this.size.minDimension * 0.10f
        val pad = this.size.minDimension * 0.14f
        val arm = this.size.minDimension * 0.24f
        val w = this.size.width
        val h = this.size.height
        // 4 corner brackets
        val corners = listOf(
            Pair(Offset(pad, pad + arm), Offset(pad, pad)),
            Pair(Offset(pad, pad), Offset(pad + arm, pad)),
            Pair(Offset(w - pad - arm, pad), Offset(w - pad, pad)),
            Pair(Offset(w - pad, pad), Offset(w - pad, pad + arm)),
            Pair(Offset(pad, h - pad - arm), Offset(pad, h - pad)),
            Pair(Offset(pad, h - pad), Offset(pad + arm, h - pad)),
            Pair(Offset(w - pad - arm, h - pad), Offset(w - pad, h - pad)),
            Pair(Offset(w - pad, h - pad), Offset(w - pad, h - pad - arm)),
        )
        for ((s, e) in corners) {
            drawLine(color = color, start = s, end = e, strokeWidth = sw, cap = StrokeCap.Round)
        }
        // Center scan bar
        drawLine(
            color = color,
            start = Offset(pad + arm * 0.4f, h / 2f),
            end = Offset(w - pad - arm * 0.4f, h / 2f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun LayersGlyph(
    color: Color,
    size: Dp = 24.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val topDiamond = Path().apply {
            moveTo(w * 0.50f, h * 0.16f)
            lineTo(w * 0.86f, h * 0.40f)
            lineTo(w * 0.50f, h * 0.64f)
            lineTo(w * 0.14f, h * 0.40f)
            close()
        }
        drawPath(topDiamond, color = color)
        val bottomChevron = Path().apply {
            moveTo(w * 0.18f, h * 0.58f)
            lineTo(w * 0.50f, h * 0.80f)
            lineTo(w * 0.82f, h * 0.58f)
        }
        drawPath(
            bottomChevron,
            color = color.copy(alpha = 0.85f),
            style = Stroke(width = this.size.minDimension * 0.10f, cap = StrokeCap.Round),
        )
    }
}

@Composable
fun ChipGlyph(
    color: Color,
    size: Dp = 15.dp,
) {
    Canvas(modifier = Modifier.size(size)) {
        val sw = this.size.minDimension * 0.10f
        val pad = this.size.minDimension * 0.24f
        val boxSize = this.size.minDimension - pad * 2f
        drawRoundRect(
            color = color,
            topLeft = Offset(pad, pad),
            size = Size(boxSize, boxSize),
            cornerRadius = CornerRadius(boxSize * 0.20f, boxSize * 0.20f),
            style = Stroke(width = sw),
        )
        val inner = boxSize * 0.42f
        drawRect(
            color = color,
            topLeft = Offset((this.size.width - inner) / 2f, (this.size.height - inner) / 2f),
            size = Size(inner, inner),
        )
    }
}
