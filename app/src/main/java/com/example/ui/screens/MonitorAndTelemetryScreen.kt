package com.example.ui.screens

import android.hardware.Sensor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.EarbudConnectionStatus
import com.example.sensors.StreamHealthStats
import com.example.ui.ApexSkiViewModel
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoMetricStyle
import com.example.ui.theme.SignalAmber
import java.util.Locale

@Composable
fun MonitorAndTelemetryScreen(
  viewModel: ApexSkiViewModel,
  modifier: Modifier = Modifier
) {
  var selectedSubTab by remember { mutableIntStateOf(0) } // 0 = Channel Cards, 1 = Live Waveforms
  BackHandler(enabled = selectedSubTab == 1) { selectedSubTab = 0 }

  DisposableEffect(selectedSubTab) {
    viewModel.setChartsVisible(selectedSubTab == 1)
    onDispose { viewModel.setChartsVisible(false) }
  }

  val torsoRunning by viewModel.torsoRunning.collectAsStateWithLifecycle()
  val torsoLatest by viewModel.torsoLatest.collectAsStateWithLifecycle()
  val torsoStats by viewModel.torsoStats.collectAsStateWithLifecycle()
  val torsoInventory by viewModel.torsoInventory.collectAsStateWithLifecycle()
  val recState by viewModel.recorderState.collectAsStateWithLifecycle()

  val leftFused by viewModel.leftFused.collectAsStateWithLifecycle()
  val rightFused by viewModel.rightFused.collectAsStateWithLifecycle()
  val leftStatus by viewModel.leftStatus.collectAsStateWithLifecycle()
  val rightStatus by viewModel.rightStatus.collectAsStateWithLifecycle()
  val leftStats by viewModel.leftStats.collectAsStateWithLifecycle()
  val rightStats by viewModel.rightStats.collectAsStateWithLifecycle()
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

              Text(
                text = "Accel (m/s²): " + formatVec(acc?.values, 3),
                style = MonoMetricStyle
              )
              Text(
                text = "Gyro (rad/s): " + formatVec(gyro?.values, 3),
                style = MonoMetricStyle
              )
              Text(
                text = "GameRV (q):   " + formatVec(torsoLatest[Sensor.TYPE_GAME_ROTATION_VECTOR]?.values, 4),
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
      } else {
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TriAxisLineChart(
              title = "Torso Accelerometer",
              unit = "m/s²",
              series = waveforms.torsoAccel,
              yRange = 25f,
              isPaused = waveforms.isPausedForPower
            )
          }
        }
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            TriAxisLineChart(
              title = "Torso Gyroscope",
              unit = "rad/s",
              series = waveforms.torsoGyro,
              yRange = 8f,
              isPaused = waveforms.isPausedForPower
            )
          }
        }
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            SingleAxisLineChart(
              title = "Torso Barometer (Raw Pressure)",
              unit = "hPa",
              values = waveforms.barometerHpa,
              color = AlpineMint
            )
          }
        }
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            val pairedComparison = remember(waveforms.leftBootGyroX, waveforms.rightBootGyroX) {
              val len = minOf(waveforms.leftBootGyroX.size, waveforms.rightBootGyroX.size)
              (0 until len).map { idx ->
                floatArrayOf(waveforms.leftBootGyroX[idx], waveforms.rightBootGyroX[idx], 0f)
              }
            }
            TriAxisLineChart(
              title = "Boot Gyro X Comparison (L=Cyan, R=Mint)",
              unit = "deg/s",
              series = pairedComparison,
              yRange = 250f,
              isPaused = waveforms.isPausedForPower
            )
          }
        }
      }
    }
  }
}

@Composable
private fun BootMonitorCard(
  title: String,
  status: EarbudConnectionStatus,
  sample: AirPodsFusedSample?,
  stats: StreamHealthStats
) {
  val statusColor = when (status) {
    EarbudConnectionStatus.DUAL_STREAM_VERIFIED -> AlpineMint
    EarbudConnectionStatus.SINGLE_STREAM_ACTIVE -> GlacierCyan
    EarbudConnectionStatus.CONNECTED_WITHOUT_IMU -> SignalAmber
    else -> MistGray
  }
  InstrumentCard {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      StatusPill(status.label, statusColor)
    }

    if (sample == null) {
      Text(
        text = "No hardware RemoteHID samples received. Connect AirPods 3 via Device & Lab (M0) to verify L2CAP 0x1001 stream availability.",
        style = MaterialTheme.typography.bodyMedium,
        color = MistGray
      )
    } else {
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MetricCell("Actual Hz", String.format(Locale.US, "%.1f Hz", stats.actualHz), Modifier.weight(1f), GlacierCyan)
        MetricCell("Samples", "${stats.sampleCount}", Modifier.weight(1f))
        MetricCell("Gaps", "${stats.dataGapCount}", Modifier.weight(1f))
      }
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
    }
  }
}

private fun formatVec(arr: FloatArray?, maxCount: Int): String {
  if (arr == null || arr.isEmpty()) return "--"
  return arr.take(maxCount).joinToString(", ") { String.format(Locale.US, "%+.3f", it) }
}
