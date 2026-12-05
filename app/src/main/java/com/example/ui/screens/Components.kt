package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.BlockerCoral
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoMetricStyle
import com.example.ui.theme.SignalAmber
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateCard

@Composable
fun InstrumentCard(
  modifier: Modifier = Modifier,
  borderColor: Color = SlateBorder,
  containerColor: Color = SlateCard,
  content: @Composable ColumnScope.() -> Unit
) {
  Card(
    modifier = modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(containerColor = containerColor),
    border = BorderStroke(1.dp, borderColor)
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
      content = content
    )
  }
}

@Composable
fun StatusPill(
  text: String,
  color: Color,
  modifier: Modifier = Modifier
) {
  Surface(
    modifier = modifier,
    shape = CircleShape,
    color = color.copy(alpha = 0.16f),
    border = BorderStroke(1.dp, color.copy(alpha = 0.55f))
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      Box(
        modifier = Modifier
          .size(7.dp)
          .clip(CircleShape)
          .background(color)
      )
      Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

@Composable
fun MetricCell(
  label: String,
  value: String,
  modifier: Modifier = Modifier,
  valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodyMedium,
      color = MistGray,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
    Text(
      text = value,
      style = MonoMetricStyle,
      color = valueColor,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
  }
}

@Composable
fun TriAxisLineChart(
  title: String,
  unit: String,
  series: List<FloatArray>,
  yRange: Float,
  isPaused: Boolean,
  modifier: Modifier = Modifier
) {
  InstrumentCard(modifier = modifier) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(unit, style = MaterialTheme.typography.labelSmall, color = MistGray)
        if (isPaused) {
          StatusPill("PAUSED", SignalAmber)
        }
      }
    }

    if (series.size < 2) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(120.dp),
        contentAlignment = Alignment.Center
      ) {
        Text(
          text = "Waiting for live sensor samples...",
          style = MaterialTheme.typography.bodyMedium,
          color = MistGray
        )
      }
    } else {
      Canvas(
        modifier = Modifier
          .fillMaxWidth()
          .height(130.dp)
      ) {
        val w = size.width
        val h = size.height
        val midY = h / 2f
        val safeRange = yRange.coerceAtLeast(0.01f)

        // Zero centerline and +/-50% grid lines
        drawLine(SlateBorder, Offset(0f, midY), Offset(w, midY), strokeWidth = 1.5f)
        drawLine(SlateBorder.copy(alpha = 0.5f), Offset(0f, h * 0.25f), Offset(w, h * 0.25f), strokeWidth = 1f)
        drawLine(SlateBorder.copy(alpha = 0.5f), Offset(0f, h * 0.75f), Offset(w, h * 0.75f), strokeWidth = 1f)

        val axisColors = listOf(GlacierCyan, AlpineMint, SignalAmber)
        val count = series.size
        val stepX = w / (count - 1).coerceAtLeast(1)

        for (axis in 0..2) {
          val path = Path()
          series.forEachIndexed { idx, vec ->
            val v = vec.getOrElse(axis) { 0f }
            val norm = (v / safeRange).coerceIn(-1f, 1f)
            val x = idx * stepX
            val y = midY - norm * (h * 0.45f)
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
          }
          drawPath(
            path = path,
            color = axisColors[axis],
            style = Stroke(width = 3f, cap = StrokeCap.Round)
          )
        }
      }
      Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        LegendDot("X", GlacierCyan)
        LegendDot("Y", AlpineMint)
        LegendDot("Z", SignalAmber)
        Spacer(Modifier.weight(1f))
        val last = series.last()
        Text(
          text = String.format(java.util.Locale.US, "%.2f, %.2f, %.2f", last[0], last[1], last[2]),
          style = MaterialTheme.typography.labelSmall,
          color = MistGray
        )
      }
    }
  }
}

@Composable
fun SingleAxisLineChart(
  title: String,
  unit: String,
  values: List<Float>,
  color: Color = GlacierCyan,
  modifier: Modifier = Modifier
) {
  InstrumentCard(modifier = modifier) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      Text(
        text = values.lastOrNull()?.let { String.format(java.util.Locale.US, "%.2f %s", it, unit) } ?: "-- $unit",
        style = MonoMetricStyle,
        color = color
      )
    }

    if (values.size < 2) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(90.dp),
        contentAlignment = Alignment.Center
      ) {
        Text("No barometer / scalar samples yet", style = MaterialTheme.typography.bodyMedium, color = MistGray)
      }
    } else {
      Canvas(
        modifier = Modifier
          .fillMaxWidth()
          .height(96.dp)
      ) {
        val w = size.width
        val h = size.height
        val minV = values.minOrNull() ?: 0f
        val maxV = values.maxOrNull() ?: 1f
        val span = (maxV - minV).coerceAtLeast(0.05f)
        val stepX = w / (values.size - 1).coerceAtLeast(1)
        val path = Path()
        values.forEachIndexed { idx, v ->
          val x = idx * stepX
          val y = h - ((v - minV) / span) * (h * 0.8f) - h * 0.1f
          if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawLine(SlateBorder, Offset(0f, h / 2f), Offset(w, h / 2f), strokeWidth = 1f)
        drawPath(path, color = color, style = Stroke(width = 3f, cap = StrokeCap.Round))
      }
    }
  }
}

@Composable
private fun LegendDot(label: String, color: Color) {
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    Box(
      modifier = Modifier
        .size(8.dp)
        .clip(CircleShape)
        .background(color)
    )
    Text(label, style = MaterialTheme.typography.labelSmall, color = color)
  }
}

fun formatDuration(ms: Long): String {
  val totalSec = ms / 1000L
  val hrs = totalSec / 3600L
  val mins = (totalSec % 3600L) / 60L
  val secs = totalSec % 60L
  return if (hrs > 0) {
    String.format(java.util.Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
  } else {
    String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
  }
}
