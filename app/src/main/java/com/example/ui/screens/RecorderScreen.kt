package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.recording.SessionMarkerType
import com.example.sensors.AcquisitionProfile
import com.example.sensors.OperatingMode
import com.example.sensors.StreamSourceState
import com.example.ui.ApexSkiViewModel
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.BlockerCoral
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoLargeStyle
import com.example.ui.theme.SignalAmber
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecorderScreen(
  viewModel: ApexSkiViewModel,
  modifier: Modifier = Modifier
) {
  val rec by viewModel.recorderState.collectAsStateWithLifecycle()
  val sampling by viewModel.samplingConfig.collectAsStateWithLifecycle()
  val operatingMode by viewModel.operatingMode.collectAsStateWithLifecycle()
  val sessionName by viewModel.sessionNameDraft.collectAsStateWithLifecycle()
  val metaDraft by viewModel.metadataDraft.collectAsStateWithLifecycle()
  val markerNote by viewModel.markerNoteDraft.collectAsStateWithLifecycle()
  val leftStatus by viewModel.leftStatus.collectAsStateWithLifecycle()
  val rightStatus by viewModel.rightStatus.collectAsStateWithLifecycle()
  val unknownStatus by viewModel.unknownStatus.collectAsStateWithLifecycle()
  val torsoInventory by viewModel.torsoInventory.collectAsStateWithLifecycle()

  var showCustomRates by remember { mutableStateOf(false) }
  var showEquipmentMeta by remember { mutableStateOf(false) }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    item {
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        // Hero Acquisition Status Card
        InstrumentCard(
          borderColor = if (rec.isRecording) AlpineMint else MaterialTheme.colorScheme.outline
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column {
              Text(
                text = when {
                  rec.recordingError != null -> "REGISTRAZIONE INTERROTTA"
                  rec.isFinalizing -> "SALVATAGGIO IN CORSO"
                  rec.isPaused -> "PAUSA PRANZO"
                  rec.isRecording -> "ACQUISITION ACTIVE"
                  else -> "STANDBY INSTRUMENT"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (rec.isRecording) AlpineMint else MistGray
              )
              Text(
                text = formatDuration(rec.durationMs),
                style = MonoLargeStyle,
                color = MaterialTheme.colorScheme.onSurface
              )
            }
            StatusPill(
              text = viewModel.coordinator.currentDualMode().label,
              color = if (leftStatus == StreamSourceState.DUAL_VERIFIED) AlpineMint else GlacierCyan
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
          ) {
            MetricCell(
              label = "Torso IMU",
              value = "${rec.phoneSamplesWritten}",
              modifier = Modifier.weight(1f),
              valueColor = GlacierCyan
            )
            MetricCell(
              label = "AirPods IMU",
              value = "${rec.airPodSamplesWritten}",
              modifier = Modifier.weight(1f),
              valueColor = if (rec.airPodSamplesWritten > 0) AlpineMint else MistGray
            )
            MetricCell(
              label = "Disk Used",
              value = "${rec.storageUsedBytes / 1024} KB",
              modifier = Modifier.weight(1f)
            )
          }

          rec.recordingError?.let { error ->
            Text(error, style = MaterialTheme.typography.bodyMedium, color = BlockerCoral)
          }

          if (rec.isRecording) {
            val qRatio = (rec.queueDepth.toFloat() / rec.queueCapacity.coerceAtLeast(1)).coerceIn(0f, 1f)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("I/O Queue: ${rec.queueDepth}/${rec.queueCapacity}", style = MaterialTheme.typography.labelSmall, color = MistGray)
                Text(
                  "Overflows: ${rec.queueOverflows}",
                  style = MaterialTheme.typography.labelSmall,
                  color = if (rec.queueOverflows > 0) BlockerCoral else AlpineMint
                )
              }
              LinearProgressIndicator(
                progress = { qRatio },
                modifier = Modifier.fillMaxWidth().height(5.dp),
                color = if (qRatio > 0.7f) SignalAmber else GlacierCyan
              )
            }
          }

          if (!rec.isRecording) {
            OutlinedTextField(
              value = sessionName,
              onValueChange = viewModel::updateSessionName,
              label = { Text("Session Label (optional)") },
              placeholder = { Text("e.g., Cortina Run 01 - Carving") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth().testTag("session_name_input")
            )
          }

          Button(
            onClick = { if (rec.isRecording) viewModel.stopRecording() else viewModel.startRecording() },
            enabled = !rec.isFinalizing,
            modifier = Modifier
              .fillMaxWidth()
              .height(54.dp)
              .testTag("record_toggle_button"),
            colors = ButtonDefaults.buttonColors(
              containerColor = if (rec.isRecording) BlockerCoral else GlacierCyan,
              contentColor = MaterialTheme.colorScheme.onPrimary
            )
          ) {
            Icon(
              imageVector = if (rec.isRecording) Icons.Filled.Stop else Icons.Filled.FiberManualRecord,
              contentDescription = null,
              modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.size(8.dp))
            Text(
              text = if (rec.isRecording) "STOP & FINALIZE DATASET" else "START ACQUISITION",
              style = MaterialTheme.typography.labelLarge
            )
          }

          if (rec.isRecording && !rec.isFinalizing) {
            OutlinedButton(onClick = viewModel::toggleLunchPause) {
              Text(if (rec.isPaused) "Riprendi acquisizione" else "Pausa pranzo")
            }
          }

          Text(
            text = "GNSS disabled per Spec v2.1 (sync offline with Garmin FIT via UTC anchors). Torso IMU operates independently of AirPods.",
            style = MaterialTheme.typography.bodyMedium,
            color = MistGray
          )
        }
      }
    }

    // Source Readiness Summary & Operating Mode
    item {
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        InstrumentCard {
          Text("Active Sensor Readiness & Operating Mode", style = MaterialTheme.typography.titleMedium)
          val availableCount = torsoInventory.count { it.available }
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            StatusPill("Torso: $availableCount/${torsoInventory.size}", AlpineMint)
            StatusPill("L: ${leftStatus.label}", streamSourceColor(leftStatus))
            StatusPill("R: ${rightStatus.label}", streamSourceColor(rightStatus))
            if (unknownStatus == StreamSourceState.IDENTITY_UNKNOWN) {
              StatusPill("Unk: ${unknownStatus.label}", SignalAmber)
            }
          }
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperatingMode.entries.forEach { mode ->
              FilterChip(
                selected = operatingMode == mode,
                enabled = !rec.isRecording && !rec.isFinalizing,
                onClick = { viewModel.setOperatingMode(mode) },
                label = { Text(mode.label) }
              )
            }
          }
        }
      }
    }

    // Sampling Profile Card
    item {
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        InstrumentCard {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text("Sampling Profile", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(
              onClick = { showCustomRates = !showCustomRates },
              enabled = !rec.isRecording,
              modifier = Modifier.testTag("toggle_custom_rates_button")
            ) {
              Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
              Spacer(Modifier.size(6.dp))
              Text(if (showCustomRates) "Hide Rates" else "Configure Hz")
            }
          }

          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            AcquisitionProfile.entries.forEach { profile ->
              FilterChip(
                selected = sampling.profile == profile,
                onClick = { if (!rec.isRecording) viewModel.selectProfile(profile) },
                enabled = !rec.isRecording,
                label = { Text(profile.displayName) },
                modifier = Modifier.testTag("profile_${profile.name.lowercase(Locale.US)}")
              )
            }
          }
          Text(
            text = sampling.profile.description,
            style = MaterialTheme.typography.bodyMedium,
            color = MistGray
          )
          FilterChip(
            selected = sampling.airPodsIncludeRaw,
            enabled = !rec.isRecording && !rec.isFinalizing,
            onClick = { viewModel.setAirPodsRawEnabled(!sampling.airPodsIncludeRaw) },
            label = { Text("Registra anche accel e gyro raw") }
          )

          AnimatedVisibility(visible = showCustomRates) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
              RateSliderRow("Accelerometer & Gyroscope", sampling.accelerometerHz, 25..200) { hz ->
                viewModel.updateCustomConfig {
                  it.copy(
                    accelerometerHz = hz,
                    gyroscopeHz = hz,
                    accelerometerUncalibratedHz = hz,
                    gyroscopeUncalibratedHz = hz,
                    gameRotationVectorHz = hz
                  )
                }
              }
              RateSliderRow("Rotation Vector / Gravity / LinAcc", sampling.rotationVectorHz, 10..100) { hz ->
                viewModel.updateCustomConfig {
                  it.copy(rotationVectorHz = hz, gravityHz = hz, linearAccelerationHz = hz)
                }
              }
              RateSliderRow("Magnetometer", sampling.magneticFieldHz, 5..50) { hz ->
                viewModel.updateCustomConfig { it.copy(magneticFieldHz = hz, magneticFieldUncalibratedHz = hz) }
              }
              RateSliderRow("Barometer (hPa)", sampling.pressureHz, 1..25) { hz ->
                viewModel.updateCustomConfig { it.copy(pressureHz = hz) }
              }
              RateSliderRow("Hardware FIFO Batch Latency (ms)", sampling.maxBatchLatencyMs, 0..1000) { ms ->
                viewModel.updateCustomConfig { it.copy(maxBatchLatencyMs = ms) }
              }
            }
          }
        }
      }
    }

    // Manual Timestamped Event Markers (v2.1 Section 9)
    item {
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        InstrumentCard {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Icon(Icons.Filled.Flag, contentDescription = null, tint = SignalAmber)
              Text("Session Event Markers", style = MaterialTheme.typography.titleMedium)
            }
            Text("Logged: ${rec.markerCount}", style = MaterialTheme.typography.labelSmall, color = MistGray)
          }

          OutlinedTextField(
            value = markerNote,
            onValueChange = viewModel::updateMarkerNote,
            label = { Text("Optional marker note") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("marker_note_input")
          )

          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            SessionMarkerType.entries.filter { it.isManual }.forEach { marker ->
              OutlinedButton(
                onClick = { viewModel.addManualMarker(marker) },
                enabled = rec.isRecording,
                modifier = Modifier.testTag("marker_${marker.name.lowercase(Locale.US)}")
              ) {
                Text(marker.label, style = MaterialTheme.typography.labelSmall)
              }
            }
          }

          if (rec.recentEvents.isNotEmpty()) {
            val latest = rec.recentEvents.first()
            Text(
              text = "Last: ${latest.type.name} @ ${latest.utcMs} ms ${if (latest.notes.isNotBlank()) "(${latest.notes})" else ""}",
              style = MaterialTheme.typography.labelSmall,
              color = AlpineMint
            )
          }
        }
      }
    }

    // Optional Session Metadata (v2.1 Section 10 - never required to start)
    item {
      Column(modifier = Modifier.widthIn(max = 680.dp)) {
        InstrumentCard {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text("Optional Ski & Condition Metadata", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(
              onClick = { showEquipmentMeta = !showEquipmentMeta },
              modifier = Modifier.testTag("toggle_session_metadata_button")
            ) {
              Icon(
                if (showEquipmentMeta) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null
              )
              Spacer(Modifier.size(4.dp))
              Text(if (showEquipmentMeta) "Collapse" else "Edit")
            }
          }

          AnimatedVisibility(visible = showEquipmentMeta) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                  value = metaDraft.skiModel,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(skiModel = v) } },
                  label = { Text("Ski Model") },
                  modifier = Modifier.weight(1f),
                  singleLine = true
                )
                OutlinedTextField(
                  value = metaDraft.skiLengthCm,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(skiLengthCm = v) } },
                  label = { Text("Length (cm)") },
                  modifier = Modifier.weight(0.6f),
                  singleLine = true
                )
              }
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                  value = metaDraft.skiSidecutRadiusM,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(skiSidecutRadiusM = v) } },
                  label = { Text("Radius (m)") },
                  modifier = Modifier.weight(0.6f),
                  singleLine = true
                )
                OutlinedTextField(
                  value = metaDraft.bootModel,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(bootModel = v) } },
                  label = { Text("Boot Model") },
                  modifier = Modifier.weight(1f),
                  singleLine = true
                )
              }
              OutlinedTextField(
                value = metaDraft.mountingConfiguration,
                onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(mountingConfiguration = v) } },
                label = { Text("Mounting Config") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
              )
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                  value = metaDraft.snowCondition,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(snowCondition = v) } },
                  label = { Text("Snow Condition") },
                  modifier = Modifier.weight(1f),
                  singleLine = true
                )
                OutlinedTextField(
                  value = metaDraft.weatherCondition,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(weatherCondition = v) } },
                  label = { Text("Weather") },
                  modifier = Modifier.weight(1f),
                  singleLine = true
                )
              }
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                  value = metaDraft.skiResort,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(skiResort = v) } },
                  label = { Text("Ski Resort") },
                  modifier = Modifier.weight(1f),
                  singleLine = true
                )
                OutlinedTextField(
                  value = metaDraft.trainingExercise,
                  onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(trainingExercise = v) } },
                  label = { Text("Training Exercise") },
                  modifier = Modifier.weight(1f),
                  singleLine = true
                )
              }
              OutlinedTextField(
                value = metaDraft.userNotes,
                onValueChange = { v -> viewModel.updateMetadataDraft { it.copy(userNotes = v) } },
                label = { Text("Session Notes") },
                modifier = Modifier.fillMaxWidth()
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun RateSliderRow(
  label: String,
  value: Int,
  range: IntRange,
  onChange: (Int) -> Unit
) {
  Column {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text(label, style = MaterialTheme.typography.bodyMedium)
      Text("$value", style = MaterialTheme.typography.labelSmall, color = GlacierCyan)
    }
    Slider(
      value = value.toFloat(),
      onValueChange = { onChange(it.toInt()) },
      valueRange = range.first.toFloat()..range.last.toFloat()
    )
  }
}
