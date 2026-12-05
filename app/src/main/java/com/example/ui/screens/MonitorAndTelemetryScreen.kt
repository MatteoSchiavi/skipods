package com.example.ui.screens

import android.hardware.Sensor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AirPodsRawSample
import com.example.sensors.StreamHealthStats
import com.example.sensors.StreamSourceState
import com.example.ui.AirPodsWaveformMetric
import com.example.ui.ApexSkiViewModel
import com.example.ui.TimestampedVecPoint
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoMetricStyle
import com.example.ui.theme.SignalAmber
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MonitorAndTelemetryScreen(
  viewModel: ApexSkiViewModel,
  modifier: Modifier = Modifier
) {
  var selectedSubTab by remember { mutableIntStateOf(0) } // 0 = Sensor Channels, 1 = Live Waveforms
  BackHandler(enabled = selectedSubTab == 1) { selectedSubTab = 0 }

  DisposableEffect(selectedSubTab) {
    viewModel.setChartsVisible(selectedSubTab == 1)
    onDispose { viewModel.setChartsVisible(false) }
  }

  var selectedMetric by remember { mutableStateOf(AirPodsWaveformMetric.GYRO) }
  var autoScale by remember { mutableStateOf(true) }
  var customYRange by remember { mutableFloatStateOf(250f) }

  val torsoRunning by viewModel.torsoRunning.collectAsStateWithLifecycle()
  val torsoLatest by viewModel.torsoLatest.collectAsStateWithLifecycle()
  val torsoStats by viewModel.torsoStats.collectAsStateWithLifecycle()
  val torsoInventory by viewModel.torsoInventory.collectAsStateWithLifecycle()
  val recState by viewModel.recorderState.collectAsStateWithLifecycle()

  val leftFused by viewModel.leftFused.collectAsStateWithLifecycle()
  val rightFused by viewModel.rightFused.collectAsStateWithLifecycle()
  val unknownFused by viewModel.unknownFused.collectAsStateWithLifecycle()
  val latestRawAccel by viewModel.latestRawAccel.collectAsStateWithLifecycle()
  val latestRawGyro by viewModel.latestRawGyro.collectAsStateWithLifecycle()

  val leftStatus by viewModel.leftStatus.collectAsStateWithLifecycle()
  val rightStatus by viewModel.rightStatus.collectAsStateWithLifecycle()
  val unknownStatus by viewModel.unknownStatus.collectAsStateWithLifecycle()

  val leftStats by viewModel.leftStats.collectAsStateWithLifecycle()
  val rightStats by viewModel.rightStats.collectAsStateWithLifecycle()
  val unknownStats by viewModel.unknownStats.collectAsStateWithLifecycle()
  val rawAccelStats by viewModel.rawAccelStats.collectAsStateWithLifecycle()
  val rawGyroStats by viewModel.rawGyroStats.collectAsStateWithLifecycle()
  val waveforms by viewModel.waveforms.collectAsStateWithLifecycle()

  Column(
    modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Spacer(Modifier.size(12.dp))
    SingleChoiceSegmentedButtonRow(modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
      SegmentedButton(
        selected = selectedSubTab == 0,
        onClick = { selectedSubTab = 0 },
        shape = SegmentedButtonDefaults.itemShape(0, 2),
        modifier = Modifier.testTag("monitor_cards_tab")
      ) { Text("Sensor Channels") }
      SegmentedButton(
        selected = selectedSubTab == 1,
        onClick = { selectedSubTab = 1 },
        shape = SegmentedButtonDefaults.itemShape(1, 2),
        modifier = Modifier.testTag("monitor_waveforms_tab")
      ) { Text("Live Waveforms") }
    }

    LazyColumn(
      modifier = Modifier.fillMaxSize(),
      contentPadding = PaddingValues(vertical = 14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      if (selectedSubTab == 0) {
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column {
                  Text("PIXEL 8 TORSO IMU & BARO", style = MaterialTheme.typography.titleMedium)
                  Text(
                    "Hardware SensorManager (${torsoInventory.count { it.available }}/${torsoInventory.size} sensors)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MistGray
                  )
                }
                StatusPill(
                  text = if (torsoRunning) "ACTIVE" else "IDLE",
                  color = if (torsoRunning) AlpineMint else MistGray
                )
              }

              if (!recState.isRecording) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  if (!torsoRunning) {
                    Button(
                      onClick = { viewModel.startPreviewTorsoSensors() },
                      modifier = Modifier.testTag("start_torso_preview_button")
                    ) { Text("Start Live Preview") }
                  } else {
                    OutlinedButton(
                      onClick = { viewModel.stopPreviewTorsoSensors() },
                      modifier = Modifier.testTag("stop_torso_preview_button")
                    ) { Text("Stop Preview") }
                  }
                }
              }

              val acc = torsoLatest[Sensor.TYPE_ACCELEROMETER]
              val gyro = torsoLatest[Sensor.TYPE_GYROSCOPE]
              val baro = torsoLatest[Sensor.TYPE_PRESSURE]
              val accStats = torsoStats[Sensor.TYPE_ACCELEROMETER]
              val gyroStats = torsoStats[Sensor.TYPE_GYROSCOPE]

              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricCell("Accel Actual Hz", accStats?.let { String.format(Locale.US, "%.1f Hz", it.actualHz) } ?: "--", Modifier.weight(1f), GlacierCyan)
                MetricCell("Gyro Actual Hz", gyroStats?.let { String.format(Locale.US, "%.1f Hz", it.actualHz) } ?: "--", Modifier.weight(1f), GlacierCyan)
                MetricCell("Baro (hPa)", baro?.values?.firstOrNull()?.let { String.format(Locale.US, "%.2f", it) } ?: "--", Modifier.weight(1f), AlpineMint)
              }

              Text("Accel (m/s²): " + formatVec(acc?.values, 3), style = MonoMetricStyle)
              Text("Gyro (rad/s): " + formatVec(gyro?.values, 3), style = MonoMetricStyle)
              Text(
                "GameRV (q):   " + formatVec(torsoLatest[Sensor.TYPE_GAME_ROTATION_VECTOR]?.values, 4),
                style = MonoMetricStyle,
                color = MistGray
              )
            }
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            BootMonitorCard(
              title = "LEFT BOOT (AIRPOD 3)",
              status = leftStatus,
              sample = leftFused,
              stats = leftStats
            )
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            BootMonitorCard(
              title = "RIGHT BOOT (AIRPOD 3)",
              status = rightStatus,
              sample = rightFused,
              stats = rightStats
            )
          }
        }

        if (unknownStatus == StreamSourceState.IDENTITY_UNKNOWN || unknownStats.sampleCount > 0L) {
          item {
            Column(modifier = Modifier.widthIn(max = 680.dp)) {
              BootMonitorCard(
                title = "UNASSIGNED AIRPOD STREAM (IDENTITY UNKNOWN)",
                status = unknownStatus,
                sample = unknownFused,
                stats = unknownStats
              )
            }
          }
        }

        if (rawAccelStats.sampleCount > 0L || rawGyroStats.sampleCount > 0L ||
          latestRawAccel != null || latestRawGyro != null
        ) {
          item {
            Column(modifier = Modifier.widthIn(max = 680.dp)) {
              RawImuMonitorCard(
                rawAccel = latestRawAccel,
                rawGyro = latestRawGyro,
                rawAccelStats = rawAccelStats,
                rawGyroStats = rawGyroStats
              )
            }
          }
        }
      } else {
        // Live Waveforms — Independent timestamped series (zero minOf pairing, zero synthetic zeros)
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text("AirPods Waveform Controls", style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  Text("Auto-scale", style = MaterialTheme.typography.labelSmall, color = MistGray)
                  Switch(
                    checked = autoScale,
                    onCheckedChange = { autoScale = it },
                    modifier = Modifier.testTag("waveform_autoscale_switch")
                  )
                }
              }

              FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                AirPodsWaveformMetric.entries.forEach { m ->
                  FilterChip(
                    selected = selectedMetric == m,
                    onClick = {
                      selectedMetric = m
                      customYRange = m.defaultRange
                    },
                    label = { Text(m.label) },
                    modifier = Modifier.testTag("metric_${m.name.lowercase(Locale.US)}")
                  )
                }
              }

              if (!autoScale) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                  Text("Fixed Axis Range (±${selectedMetric.unit})", style = MaterialTheme.typography.bodyMedium)
                  Text(String.format(Locale.US, "±%.1f", customYRange), style = MaterialTheme.typography.labelSmall, color = GlacierCyan)
                }
                val maxSlider = when (selectedMetric) {
                  AirPodsWaveformMetric.GYRO -> 1000f
                  AirPodsWaveformMetric.USER_ACCEL -> 16f
                  AirPodsWaveformMetric.GRAVITY -> 2f
                  AirPodsWaveformMetric.EULER -> 180f
                  AirPodsWaveformMetric.QUATERNION -> 1.2f
                }
                Slider(
                  value = customYRange.coerceIn(0.2f, maxSlider),
                  onValueChange = { customYRange = it },
                  valueRange = 0.2f..maxSlider
                )
              }
            }
          }
        }

        val axisLabels = when (selectedMetric) {
          AirPodsWaveformMetric.EULER -> Triple("Roll", "Pitch", "Yaw")
          else -> Triple("X", "Y", "Z")
        }

        val leftPts = selectMetricSeries(waveforms.left, selectedMetric)
        val rightPts = selectMetricSeries(waveforms.right, selectedMetric)
        val unknownPts = selectMetricSeries(waveforms.unknown, selectedMetric)

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TimestampedTriAxisChart(
              title = "Left AirPod 3 — ${selectedMetric.label}",
              unit = selectedMetric.unit,
              points = leftPts,
              windowEndMonoNs = waveforms.windowEndMonoNs,
              windowDurationNs = waveforms.windowDurationNs,
              autoScale = autoScale,
              fixedYRange = customYRange,
              sourceState = waveforms.left.status,
              lastSampleAgeMs = waveforms.left.lastSampleAgeMs,
              isPaused = waveforms.isPausedForPower,
              axisLabels = axisLabels,
              modifier = Modifier.testTag("left_waveform_chart")
            )
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TimestampedTriAxisChart(
              title = "Right AirPod 3 — ${selectedMetric.label}",
              unit = selectedMetric.unit,
              points = rightPts,
              windowEndMonoNs = waveforms.windowEndMonoNs,
              windowDurationNs = waveforms.windowDurationNs,
              autoScale = autoScale,
              fixedYRange = customYRange,
              sourceState = waveforms.right.status,
              lastSampleAgeMs = waveforms.right.lastSampleAgeMs,
              isPaused = waveforms.isPausedForPower,
              axisLabels = axisLabels,
              modifier = Modifier.testTag("right_waveform_chart")
            )
          }
        }

        if (unknownPts.isNotEmpty() || unknownStatus == StreamSourceState.IDENTITY_UNKNOWN) {
          item {
            Column(modifier = Modifier.widthIn(max = 680.dp)) {
              TimestampedTriAxisChart(
                title = "Unassigned AirPod — ${selectedMetric.label}",
                unit = selectedMetric.unit,
                points = unknownPts,
                windowEndMonoNs = waveforms.windowEndMonoNs,
                windowDurationNs = waveforms.windowDurationNs,
                autoScale = autoScale,
                fixedYRange = customYRange,
                sourceState = waveforms.unknown.status,
                lastSampleAgeMs = waveforms.unknown.lastSampleAgeMs,
                isPaused = waveforms.isPausedForPower,
                axisLabels = axisLabels,
                modifier = Modifier.testTag("unknown_waveform_chart")
              )
            }
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TimestampedComparisonChart(
              title = "Boot Overlay (${selectedMetric.label})",
              unit = selectedMetric.unit,
              leftPoints = leftPts,
              rightPoints = rightPts,
              unknownPoints = unknownPts,
              axisSelector = { it.x },
              axisName = axisLabels.first,
              windowEndMonoNs = waveforms.windowEndMonoNs,
              windowDurationNs = waveforms.windowDurationNs,
              autoScale = autoScale,
              fixedYRange = customYRange,
              isPaused = waveforms.isPausedForPower,
              modifier = Modifier.testTag("comparison_waveform_chart")
            )
          }
        }

        if (waveforms.rawAccel.isNotEmpty()) {
          item {
            Column(modifier = Modifier.widthIn(max = 680.dp)) {
              TimestampedTriAxisChart(
                title = "Raw AirPods Accelerometer",
                unit = waveforms.rawAccelUnits,
                points = waveforms.rawAccel,
                windowEndMonoNs = waveforms.windowEndMonoNs,
                windowDurationNs = waveforms.windowDurationNs,
                autoScale = true,
                fixedYRange = 32768f,
                isPaused = waveforms.isPausedForPower
              )
            }
          }
        }

        if (waveforms.rawGyro.isNotEmpty()) {
          item {
            Column(modifier = Modifier.widthIn(max = 680.dp)) {
              TimestampedTriAxisChart(
                title = "Raw AirPods Gyroscope",
                unit = waveforms.rawGyroUnits,
                points = waveforms.rawGyro,
                windowEndMonoNs = waveforms.windowEndMonoNs,
                windowDurationNs = waveforms.windowDurationNs,
                autoScale = true,
                fixedYRange = 32768f,
                isPaused = waveforms.isPausedForPower
              )
            }
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TimestampedTriAxisChart(
              title = "Torso Accelerometer (Pixel 8)",
              unit = "m/s²",
              points = waveforms.torsoAccel,
              windowEndMonoNs = waveforms.windowEndMonoNs,
              windowDurationNs = waveforms.windowDurationNs,
              autoScale = autoScale,
              fixedYRange = 25f,
              isPaused = waveforms.isPausedForPower
            )
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TimestampedTriAxisChart(
              title = "Torso Gyroscope (Pixel 8)",
              unit = "rad/s",
              points = waveforms.torsoGyro,
              windowEndMonoNs = waveforms.windowEndMonoNs,
              windowDurationNs = waveforms.windowDurationNs,
              autoScale = autoScale,
              fixedYRange = 8f,
              isPaused = waveforms.isPausedForPower
            )
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TimestampedScalarChart(
              title = "Torso Barometer (Raw Pressure)",
              unit = "hPa",
              points = waveforms.barometerHpa,
              windowEndMonoNs = waveforms.windowEndMonoNs,
              windowDurationNs = waveforms.windowDurationNs,
              color = AlpineMint
            )
          }
        }
      }
    }
  }
}

private fun selectMetricSeries(
  data: com.example.ui.EarbudWaveformData,
  metric: AirPodsWaveformMetric
): List<TimestampedVecPoint> = when (metric) {
  AirPodsWaveformMetric.GYRO -> data.gyroXyz
  AirPodsWaveformMetric.USER_ACCEL -> data.accelXyz
  AirPodsWaveformMetric.GRAVITY -> data.gravityXyz
  AirPodsWaveformMetric.EULER -> data.eulerDegXyz
  AirPodsWaveformMetric.QUATERNION -> data.quatXyz
}

@Composable
private fun BootMonitorCard(
  title: String,
  status: StreamSourceState,
  sample: AirPodsFusedSample?,
  stats: StreamHealthStats
) {
  val statusColor = streamSourceColor(status)
  InstrumentCard {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
      StatusPill(status.label, statusColor)
    }

    if (sample == null) {
      Text(
        text = "No samples received for this stream. Status tracks live transport & RemoteHID announcements independently.",
        style = MaterialTheme.typography.bodyMedium,
        color = MistGray
      )
    } else {
      if (!stats.isActive) {
        Text("Ultimo campione ricevuto", style = MaterialTheme.typography.labelSmall, color = MistGray)
      }
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MetricCell(
          "Actual Hz", if (stats.isActive) String.format(Locale.US, "%.1f Hz", stats.actualHz) else "--",
          Modifier.weight(1f), GlacierCyan
        )
        MetricCell("Historical", "${stats.sampleCount}", Modifier.weight(1f))
        MetricCell("Gaps", "${stats.dataGapCount}", Modifier.weight(1f))
      }
      Text(
        text = "ID: ${sample.identitySource.name} | wire=${sample.wireDeviceId} bit6=${sample.rawSideBit} | connSeg=${sample.connectionSegmentId} seg=${sample.segmentId}",
        style = MaterialTheme.typography.labelSmall,
        color = if (sample.identitySource.name == "UNRESOLVED") SignalAmber else GlacierCyan
      )
      Text(
        text = String.format(
          Locale.US,
          "Quat: [%.3f, %.3f, %.3f, %.3f]",
          sample.qw, sample.qx, sample.qy, sample.qz
        ),
        style = MonoMetricStyle
      )
      Text(
        text = String.format(
          Locale.US,
          "Gyro: [%.1f, %.1f, %.1f] °/s | Acc: [%.2f, %.2f, %.2f] g",
          sample.gyroXDps, sample.gyroYDps, sample.gyroZDps,
          sample.userAccelXG, sample.userAccelYG, sample.userAccelZG
        ),
        style = MonoMetricStyle,
        color = MistGray
      )
      Text(
        text = String.format(
          Locale.US,
          "Grav: [%.2f, %.2f, %.2f] g | Cnt(u16)=%s | pkt=#%d.%d",
          sample.gravityXG, sample.gravityYG, sample.gravityZG,
          sample.sampleCounter?.toString() ?: "--",
          sample.rawPacketIndex, sample.subPacketIndex
        ),
        style = MaterialTheme.typography.labelSmall,
        color = MistGray
      )
    }
  }
}

@Composable
private fun RawImuMonitorCard(
  rawAccel: AirPodsRawSample?,
  rawGyro: AirPodsRawSample?,
  rawAccelStats: StreamHealthStats,
  rawGyroStats: StreamHealthStats
) {
  InstrumentCard {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text("RAW AIRPODS IMU STREAMS", style = MaterialTheme.typography.titleMedium)
      StatusPill("RAW", GlacierCyan)
    }
    rawAccel?.let { a ->
      Text(
        text = "ACCEL [${a.earbudSide.label}, ${a.units}] ${String.format(Locale.US, "%.1f Hz", rawAccelStats.actualHz)} | " +
          "raw=(${a.rawX}, ${a.rawY}, ${a.rawZ}) | verified=${a.unitsVerifiedFromDescriptor} (${a.layoutSource})",
        style = MonoMetricStyle,
        color = if (a.unitsVerifiedFromDescriptor) AlpineMint else SignalAmber
      )
    }
    rawGyro?.let { g ->
      Text(
        text = "GYRO [${g.earbudSide.label}, ${g.units}] ${String.format(Locale.US, "%.1f Hz", rawGyroStats.actualHz)} | " +
          "raw=(${g.rawX}, ${g.rawY}, ${g.rawZ}) | verified=${g.unitsVerifiedFromDescriptor} (${g.layoutSource})",
        style = MonoMetricStyle,
        color = if (g.unitsVerifiedFromDescriptor) AlpineMint else SignalAmber
      )
    }
  }
}

private fun formatVec(arr: FloatArray?, maxCount: Int): String {
  if (arr == null || arr.isEmpty()) return "--"
  return arr.take(maxCount).joinToString(", ") { String.format(Locale.US, "%+.3f", it) }
}
