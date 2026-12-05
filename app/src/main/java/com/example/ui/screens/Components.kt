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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.sensors.StreamSourceState
import com.example.ui.TimestampedScalarPoint
import com.example.ui.TimestampedVecPoint
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.BlockerCoral
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoMetricStyle
import com.example.ui.theme.SignalAmber
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateCard
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

fun streamSourceColor(state: StreamSourceState): Color = when (state) {
  StreamSourceState.STREAM_ACTIVE,
  StreamSourceState.DUAL_VERIFIED -> AlpineMint
  StreamSourceState.DUAL_CANDIDATE,
  StreamSourceState.DISCOVERED,
  StreamSourceState.STREAM_REQUESTED -> GlacierCyan
  StreamSourceState.STREAM_STALE,
  StreamSourceState.IDENTITY_UNKNOWN -> SignalAmber
  StreamSourceState.DISCONNECTED,
  StreamSourceState.UNAVAILABLE -> MistGray
}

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

/**
 * Renders real timestamped 3-axis sensor samples (X/Y/Z) across a shared monotonic time window.
 * Uses min/max per-pixel envelope bucketing on dense series and never fabricates missing points.
 */
@Composable
fun TimestampedTriAxisChart(
  title: String,
  unit: String,
  points: List<TimestampedVecPoint>,
  windowEndMonoNs: Long,
  windowDurationNs: Long,
  autoScale: Boolean,
  fixedYRange: Float,
  sourceState: StreamSourceState? = null,
  lastSampleAgeMs: Long? = null,
  isPaused: Boolean = false,
  axisLabels: Triple<String, String, String> = Triple("X", "Y", "Z"),
  modifier: Modifier = Modifier
) {
  InstrumentCard(modifier = modifier) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
      Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(unit, style = MaterialTheme.typography.labelSmall, color = MistGray)
        if (sourceState != null) {
          StatusPill(sourceState.label, streamSourceColor(sourceState))
        }
        if (isPaused) {
          StatusPill("PAUSED", SignalAmber)
        }
      }
    }

    if (sourceState == StreamSourceState.STREAM_STALE && lastSampleAgeMs != null) {
      Text(
        text = String.format(Locale.US, "STALE: last sample %.1fs ago (no synthetic zero padding)", lastSampleAgeMs / 1000.0),
        style = MaterialTheme.typography.labelSmall,
        color = SignalAmber
      )
    } else if (sourceState == StreamSourceState.IDENTITY_UNKNOWN) {
      Text(
        text = "Physical earbud side unresolved — awaiting fresh DeviceConnect after switch.",
        style = MaterialTheme.typography.labelSmall,
        color = SignalAmber
      )
    }

    if (points.size < 2) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(110.dp),
        contentAlignment = Alignment.Center
      ) {
        val waitText = when (sourceState) {
          StreamSourceState.DISCONNECTED -> "Disconnected — waiting for transport"
          StreamSourceState.UNAVAILABLE -> "Stream unavailable in current session"
          else -> "Waiting for live timestamped samples..."
        }
        Text(waitText, style = MaterialTheme.typography.bodyMedium, color = MistGray)
      }
    } else {
      val effectiveRange = if (autoScale) {
        var peak = 0.05f
        for (p in points) {
          if (p.x.isFinite()) peak = max(peak, abs(p.x))
          if (p.y.isFinite()) peak = max(peak, abs(p.y))
          if (p.z.isFinite()) peak = max(peak, abs(p.z))
        }
        (peak * 1.15f).coerceAtLeast(0.05f)
      } else {
        fixedYRange.coerceAtLeast(0.05f)
      }

      val winEnd = if (windowEndMonoNs > 0L) windowEndMonoNs else points.last().hostMonoNs
      val winSpan = windowDurationNs.coerceAtLeast(1_000_000L)
      val winStart = winEnd - winSpan

      Canvas(
        modifier = Modifier
          .fillMaxWidth()
          .height(136.dp)
      ) {
        val w = size.width
        val h = size.height
        val midY = h / 2f

        drawLine(SlateBorder, Offset(0f, midY), Offset(w, midY), strokeWidth = 1.5f)
        drawLine(SlateBorder.copy(alpha = 0.5f), Offset(0f, h * 0.25f), Offset(w, h * 0.25f), strokeWidth = 1f)
        drawLine(SlateBorder.copy(alpha = 0.5f), Offset(0f, h * 0.75f), Offset(w, h * 0.75f), strokeWidth = 1f)

        drawTimestampedSeries(points, winStart, winSpan, effectiveRange, GlacierCyan) { it.x }
        drawTimestampedSeries(points, winStart, winSpan, effectiveRange, AlpineMint) { it.y }
        drawTimestampedSeries(points, winStart, winSpan, effectiveRange, SignalAmber) { it.z }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        LegendDot(axisLabels.first, GlacierCyan)
        LegendDot(axisLabels.second, AlpineMint)
        LegendDot(axisLabels.third, SignalAmber)
        Text(
          text = String.format(Locale.US, "±%.2f %s", effectiveRange, unit),
          style = MaterialTheme.typography.labelSmall,
          color = MistGray
        )
        Spacer(Modifier.weight(1f))
        val last = points.last()
        Text(
          text = String.format(Locale.US, "%.2f, %.2f, %.2f", last.x, last.y, last.z),
          style = MaterialTheme.typography.labelSmall,
          color = MistGray
        )
      }
    }
  }
}

/**
 * Plots Left, Right, and Unassigned (UNKNOWN) AirPods streams independently on a shared
 * monotonic time axis. Any single stream displays cleanly even when the others are absent.
 */
@Composable
fun TimestampedComparisonChart(
  title: String,
  unit: String,
  leftPoints: List<TimestampedVecPoint>,
  rightPoints: List<TimestampedVecPoint>,
  unknownPoints: List<TimestampedVecPoint>,
  axisSelector: (TimestampedVecPoint) -> Float,
  axisName: String,
  windowEndMonoNs: Long,
  windowDurationNs: Long,
  autoScale: Boolean,
  fixedYRange: Float,
  isPaused: Boolean,
  modifier: Modifier = Modifier
) {
  InstrumentCard(modifier = modifier) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text("$title ($axisName)", style = MaterialTheme.typography.titleMedium)
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(unit, style = MaterialTheme.typography.labelSmall, color = MistGray)
        if (isPaused) StatusPill("PAUSED", SignalAmber)
      }
    }

    val anyHasData = leftPoints.size >= 2 || rightPoints.size >= 2 || unknownPoints.size >= 2
    if (!anyHasData) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(110.dp),
        contentAlignment = Alignment.Center
      ) {
        Text("Waiting for at least one AirPods motion stream...", style = MaterialTheme.typography.bodyMedium, color = MistGray)
      }
    } else {
      val effectiveRange = if (autoScale) {
        var peak = 0.05f
        for (p in leftPoints) peak = max(peak, abs(axisSelector(p)))
        for (p in rightPoints) peak = max(peak, abs(axisSelector(p)))
        for (p in unknownPoints) peak = max(peak, abs(axisSelector(p)))
        (peak * 1.15f).coerceAtLeast(0.05f)
      } else {
        fixedYRange.coerceAtLeast(0.05f)
      }
      val maxEnd = listOfNotNull(
        windowEndMonoNs.takeIf { it > 0L },
        leftPoints.lastOrNull()?.hostMonoNs,
        rightPoints.lastOrNull()?.hostMonoNs,
        unknownPoints.lastOrNull()?.hostMonoNs
      ).maxOrNull() ?: 0L
      val winSpan = windowDurationNs.coerceAtLeast(1_000_000L)
      val winStart = maxEnd - winSpan

      Canvas(
        modifier = Modifier
          .fillMaxWidth()
          .height(136.dp)
      ) {
        val w = size.width
        val h = size.height
        val midY = h / 2f
        drawLine(SlateBorder, Offset(0f, midY), Offset(w, midY), strokeWidth = 1.5f)
        drawLine(SlateBorder.copy(alpha = 0.5f), Offset(0f, h * 0.25f), Offset(w, h * 0.25f), strokeWidth = 1f)
        drawLine(SlateBorder.copy(alpha = 0.5f), Offset(0f, h * 0.75f), Offset(w, h * 0.75f), strokeWidth = 1f)

        if (leftPoints.size >= 2) drawTimestampedSeries(leftPoints, winStart, winSpan, effectiveRange, GlacierCyan, axisSelector)
        if (rightPoints.size >= 2) drawTimestampedSeries(rightPoints, winStart, winSpan, effectiveRange, AlpineMint, axisSelector)
        if (unknownPoints.size >= 2) drawTimestampedSeries(unknownPoints, winStart, winSpan, effectiveRange, SignalAmber, axisSelector)
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        if (leftPoints.isNotEmpty()) LegendDot("Left (${leftPoints.size})", GlacierCyan)
        if (rightPoints.isNotEmpty()) LegendDot("Right (${rightPoints.size})", AlpineMint)
        if (unknownPoints.isNotEmpty()) LegendDot("Unassigned (${unknownPoints.size})", SignalAmber)
        Spacer(Modifier.weight(1f))
        Text(
          text = String.format(Locale.US, "±%.2f %s", effectiveRange, unit),
          style = MaterialTheme.typography.labelSmall,
          color = MistGray
        )
      }
    }
  }
}

@Composable
fun TimestampedScalarChart(
  title: String,
  unit: String,
  points: List<TimestampedScalarPoint>,
  windowEndMonoNs: Long,
  windowDurationNs: Long,
  color: Color = AlpineMint,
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
        text = points.lastOrNull()?.let { String.format(Locale.US, "%.2f %s", it.value, unit) } ?: "-- $unit",
        style = MonoMetricStyle,
        color = color
      )
    }

    if (points.size < 2) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(90.dp),
        contentAlignment = Alignment.Center
      ) {
        Text("Waiting for barometer samples...", style = MaterialTheme.typography.bodyMedium, color = MistGray)
      }
    } else {
      val winEnd = if (windowEndMonoNs > 0L) windowEndMonoNs else points.last().hostMonoNs
      val winSpan = windowDurationNs.coerceAtLeast(1_000_000L)
      val winStart = winEnd - winSpan
      Canvas(
        modifier = Modifier
          .fillMaxWidth()
          .height(96.dp)
      ) {
        val w = size.width
        val h = size.height
        val minV = points.minOfOrNull { it.value } ?: 0f
        val maxV = points.maxOfOrNull { it.value } ?: 1f
        val spanV = (maxV - minV).coerceAtLeast(0.05f)
        val path = Path()
        var started = false
        for (pt in points) {
          val x = (((pt.hostMonoNs - winStart).toDouble() / winSpan.toDouble()).coerceIn(0.0, 1.0) * w).toFloat()
          val y = h - ((pt.value - minV) / spanV) * (h * 0.8f) - h * 0.1f
          if (!started) {
            path.moveTo(x, y)
            started = true
          } else {
            path.lineTo(x, y)
          }
        }
        drawLine(SlateBorder, Offset(0f, h / 2f), Offset(w, h / 2f), strokeWidth = 1f)
        drawPath(path, color = color, style = Stroke(width = 3f, cap = StrokeCap.Round))
      }
    }
  }
}

private fun DrawScope.drawTimestampedSeries(
  points: List<TimestampedVecPoint>,
  winStartNs: Long,
  winSpanNs: Long,
  yRange: Float,
  color: Color,
  selector: (TimestampedVecPoint) -> Float
) {
  val w = size.width
  val h = size.height
  val midY = h / 2f
  val halfHeight = h * 0.44f

  fun toY(v: Float): Float {
    val norm = (v / yRange).coerceIn(-1f, 1f)
    return midY - norm * halfHeight
  }

  val path = Path()
  if (points.size <= 160) {
    var started = false
    for (pt in points) {
      val v = selector(pt)
      if (!v.isFinite()) continue
      val x = (((pt.hostMonoNs - winStartNs).toDouble() / winSpanNs.toDouble()).coerceIn(0.0, 1.0) * w).toFloat()
      val y = toY(v)
      if (!started) {
        path.moveTo(x, y)
        started = true
      } else {
        path.lineTo(x, y)
      }
    }
  } else {
    // Per-pixel-bucket min/max envelope preservation to avoid high-frequency peak loss
    val bucketCount = min(240, max(60, (w / 3f).toInt()))
    val minVals = FloatArray(bucketCount) { Float.POSITIVE_INFINITY }
    val maxVals = FloatArray(bucketCount) { Float.NEGATIVE_INFINITY }
    val hasBucket = BooleanArray(bucketCount)
    for (pt in points) {
      val v = selector(pt)
      if (!v.isFinite()) continue
      val frac = ((pt.hostMonoNs - winStartNs).toDouble() / winSpanNs.toDouble()).coerceIn(0.0, 0.999999)
      val b = (frac * bucketCount).toInt().coerceIn(0, bucketCount - 1)
      hasBucket[b] = true
      if (v < minVals[b]) minVals[b] = v
      if (v > maxVals[b]) maxVals[b] = v
    }
    var started = false
    for (b in 0 until bucketCount) {
      if (!hasBucket[b]) continue
      val x = (b.toFloat() / (bucketCount - 1).coerceAtLeast(1)) * w
      val yMax = toY(maxVals[b])
      val yMin = toY(minVals[b])
      if (!started) {
        path.moveTo(x, yMax)
        started = true
      } else {
        path.lineTo(x, yMax)
      }
      if (abs(yMin - yMax) > 0.75f) {
        path.lineTo(x, yMin)
      }
    }
  }

  drawPath(
    path = path,
    color = color,
    style = Stroke(width = 2.6f, cap = StrokeCap.Round)
  )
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
    String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
  } else {
    String.format(Locale.US, "%02d:%02d", mins, secs)
  }
}
