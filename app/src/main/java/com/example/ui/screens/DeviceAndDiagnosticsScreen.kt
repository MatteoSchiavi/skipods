package com.example.ui.screens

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
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.bluetooth.TransportBlocker
import com.example.bluetooth.TransportConnectionState
import com.example.bluetooth.ImuStreamStatus
import com.example.protocol.AapProtocolConstants
import com.example.protocol.ExactDiagnosticStage
import com.example.sensors.OperatingMode
import com.example.ui.ApexSkiViewModel
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.BlockerCoral
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoMetricStyle
import com.example.ui.theme.SignalAmber
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeviceAndDiagnosticsScreen(
  viewModel: ApexSkiViewModel,
  hasBluetoothPermission: Boolean,
  onRequestBluetoothPermission: () -> Unit,
  modifier: Modifier = Modifier
) {
  val subTabState = remember { mutableIntStateOf(0) } // 0 = Device & Lab, 1 = Pipeline & Diagnostics
  var subTab by subTabState
  BackHandler(enabled = subTab == 1) { subTab = 0 }

  val paired by viewModel.pairedDevices.collectAsStateWithLifecycle()
  val secondConnection by viewModel.connectionManager.secondConnection.collectAsStateWithLifecycle()
  val secondDevice = secondConnection?.selectedDevice?.collectAsStateWithLifecycle()?.value
  val secondTransport = secondConnection?.transportDiagnostics?.collectAsStateWithLifecycle()?.value
  val secondImu = secondConnection?.imuStreamStatus?.collectAsStateWithLifecycle()?.value
  val selected by viewModel.selectedDevice.collectAsStateWithLifecycle()
  val diag by viewModel.transportDiagnostics.collectAsStateWithLifecycle()
  val imuStatus by viewModel.connectionManager.imuStreamStatus.collectAsStateWithLifecycle()
  val recorder by viewModel.recorderState.collectAsStateWithLifecycle()
  val aapState by viewModel.aapState.collectAsStateWithLifecycle()
  val aapDiag by viewModel.aapDiagnostics.collectAsStateWithLifecycle()
  val battery by viewModel.batteryNotification.collectAsStateWithLifecycle()
  val primarySide by viewModel.primarySide.collectAsStateWithLifecycle()
  val activeDevices by viewModel.virtualDevices.collectAsStateWithLifecycle()
  val historicalDevices by viewModel.historicalDevices.collectAsStateWithLifecycle()
  val logs by viewModel.protocolLogs.collectAsStateWithLifecycle()
  val packets by viewModel.packetMonitor.collectAsStateWithLifecycle()
  val anchors by viewModel.clockAnchors.collectAsStateWithLifecycle()
  val replayResult by viewModel.replayResult.collectAsStateWithLifecycle()
  val decoderErrors by viewModel.decoderErrors.collectAsStateWithLifecycle()

  val operatingMode by viewModel.operatingMode.collectAsStateWithLifecycle()
  val pipe by viewModel.pipelineSnapshot.collectAsStateWithLifecycle()
  val experimentSummary by viewModel.experimentSummary.collectAsStateWithLifecycle()
  val benchmark by viewModel.benchmarkResult.collectAsStateWithLifecycle()
  val freshnessMs by viewModel.freshnessTimeoutMs.collectAsStateWithLifecycle()
  val dualNote by viewModel.dualIndependenceNote.collectAsStateWithLifecycle()

  val leftStatus by viewModel.leftStatus.collectAsStateWithLifecycle()
  val rightStatus by viewModel.rightStatus.collectAsStateWithLifecycle()
  val unknownStatus by viewModel.unknownStatus.collectAsStateWithLifecycle()
  val leftStats by viewModel.leftStats.collectAsStateWithLifecycle()
  val rightStats by viewModel.rightStats.collectAsStateWithLifecycle()
  val unknownStats by viewModel.unknownStats.collectAsStateWithLifecycle()

  val exactStage = remember(diag, aapState, aapDiag, activeDevices, imuStatus) {
    viewModel.diagnoseExactStage()
  }

  Column(
    modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Spacer(Modifier.size(12.dp))
    SingleChoiceSegmentedButtonRow(modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
      SegmentedButton(
        selected = subTab == 0,
        onClick = { subTab = 0 },
        shape = SegmentedButtonDefaults.itemShape(0, 2),
        modifier = Modifier.testTag("devices_manager_tab")
      ) { Text("BT & Lab") }
      SegmentedButton(
        selected = subTab == 1,
        onClick = { subTab = 1 },
        shape = SegmentedButtonDefaults.itemShape(1, 2),
        modifier = Modifier.testTag("devices_diagnostics_tab")
      ) { Text("Pipeline & Logs") }
    }

    LazyColumn(
      modifier = Modifier.fillMaxSize(),
      contentPadding = PaddingValues(vertical = 14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      if (subTab == 0) {
        if (!hasBluetoothPermission) {
          item {
            Column(modifier = Modifier.widthIn(max = 680.dp)) {
              InstrumentCard(borderColor = SignalAmber) {
                Text("Bluetooth Permission Required for AirPods M0", style = MaterialTheme.typography.titleMedium)
                Text(
                  "Grant BLUETOOTH_CONNECT to enumerate paired AirPods 3 and probe Classic L2CAP PSM 0x1001. Phone torso IMU recording works even without Bluetooth.",
                  style = MaterialTheme.typography.bodyMedium,
                  color = MistGray
                )
                Button(
                  onClick = onRequestBluetoothPermission,
                  modifier = Modifier.testTag("grant_bluetooth_button")
                ) { Text("Grant Bluetooth Permission") }
              }
            }
          }
        }

        // Operating Mode & Transport Connection Card
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text("Operating Mode & Transport", style = MaterialTheme.typography.titleMedium)
                val pillColor = when (diag.state) {
                  TransportConnectionState.CONNECTED -> AlpineMint
                  TransportConnectionState.BLOCKED, TransportConnectionState.ERROR -> BlockerCoral
                  TransportConnectionState.CONNECTING -> SignalAmber
                  else -> MistGray
                }
                StatusPill("Bluetooth ${diag.state.name}", pillColor)
              }

              FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OperatingMode.entries.forEach { mode ->
                  FilterChip(
                    selected = operatingMode == mode,
                    enabled = !recorder.isRecording && !recorder.isFinalizing,
                    onClick = { viewModel.setOperatingMode(mode) },
                    label = { Text(mode.label) },
                    modifier = Modifier.testTag("opmode_${mode.name.lowercase(Locale.US)}")
                  )
                }
              }
              Text(operatingMode.description, style = MaterialTheme.typography.bodyMedium, color = MistGray)

              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCell("AAP State", aapState.name, Modifier.weight(1f), GlacierCyan)
                MetricCell(
                  "RX / TX MTU",
                  "${diag.negotiatedRxMtu ?: "--"} / ${diag.negotiatedTxMtu ?: "--"}",
                  Modifier.weight(1f),
                  if ((diag.negotiatedRxMtu ?: 0) >= AapProtocolConstants.REQUIRED_RECEIVE_MTU) AlpineMint else SignalAmber
                )
                MetricCell("Primary", primarySide.label, Modifier.weight(1f))
              }

              Text(
                "IMU • ${imuStatus.label}",
                style = MaterialTheme.typography.bodyMedium,
                color = if (imuStatus == ImuStreamStatus.LIVE) AlpineMint else SignalAmber
              )
              Text(
                "Socket: ${diag.socketTypeLabel} | PSM 0x${diag.psm.toString(16)} | API: ${diag.apiMethodUsed}",
                style = MaterialTheme.typography.labelSmall,
                color = GlacierCyan
              )
              Text(
                "Pipeline Stage: ${exactStage.label} | ConnSeg=${aapDiag.connectionSegmentId} SensorSeg=${aapDiag.sensorSegmentId}",
                style = MaterialTheme.typography.labelSmall,
                color = when (exactStage) {
                  ExactDiagnosticStage.STREAMING_LIVE -> AlpineMint
                  ExactDiagnosticStage.SOCKET_BLOCKED, ExactDiagnosticStage.MTU_INSUFFICIENT,
                  ExactDiagnosticStage.MOTION_SERVICE_ABSENT, ExactDiagnosticStage.INPUT_REPORTS_REJECTED -> BlockerCoral
                  else -> SignalAmber
                }
              )

              if (diag.blocker != TransportBlocker.NONE) {
                Text(
                  "Blocker [${diag.blocker.name}]: ${diag.lastErrorMessage ?: "Unknown"}",
                  style = MaterialTheme.typography.bodyMedium,
                  color = BlockerCoral
                )
              }

              if (battery != null) {
                Text(
                  "Battery — L: ${battery?.leftPercent ?: "--"}% | R: ${battery?.rightPercent ?: "--"}% | Case: ${battery?.casePercent ?: "--"}%",
                  style = MonoMetricStyle,
                  color = AlpineMint
                )
              }

              Text(
                selected?.let { "Dispositivo selezionato · ${it.name}" } ?: "Scegli un dispositivo dall’elenco.",
                style = MaterialTheme.typography.labelSmall,
                color = MistGray
              )
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                  onClick = { viewModel.connectionManager.connectAndRunM0Diagnostic() },
                  enabled = selected != null && diag.state != TransportConnectionState.CONNECTING &&
                    (diag.state != TransportConnectionState.CONNECTED ||
                      !viewModel.connectionManager.isCurrentBluetoothTarget(selected)),
                  modifier = Modifier.testTag("run_m0_diagnostic_button")
                ) { Text("Connect L2CAP") }
                OutlinedButton(
                  onClick = { viewModel.connectionManager.disconnect() },
                  enabled = diag.state == TransportConnectionState.CONNECTED
                ) { Text("Disconnect") }
                OutlinedButton(
                  onClick = { viewModel.connectionManager.refreshPairedDevices() }
                ) { Text("Refresh") }
              }
            }
          }
        }

        // Hardware Test Interface (Section 13)
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Text("Hardware Test Lab", style = MaterialTheme.typography.titleMedium)
              FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                if (imuStatus == ImuStreamStatus.UNAVAILABLE) {
                  OutlinedButton(onClick = { viewModel.connectionManager.retryImuStream() }) { Text("Riprova IMU") }
                }
                Button(
                  onClick = { viewModel.startFusedMotion(100) },
                  enabled = diag.state == TransportConnectionState.CONNECTED,
                  modifier = Modifier.testTag("lab_start_fused_button")
                ) { Text("Start Fused 100Hz") }
                OutlinedButton(
                  onClick = { viewModel.startRawAccel(100) },
                  enabled = diag.state == TransportConnectionState.CONNECTED,
                  modifier = Modifier.testTag("lab_start_raw_accel_button")
                ) { Text("Start Raw Accel") }
                OutlinedButton(
                  onClick = { viewModel.startRawGyro(100) },
                  enabled = diag.state == TransportConnectionState.CONNECTED,
                  modifier = Modifier.testTag("lab_start_raw_gyro_button")
                ) { Text("Start Raw Gyro") }
                OutlinedButton(
                  onClick = { viewModel.stopAllStreams() },
                  enabled = diag.state == TransportConnectionState.CONNECTED,
                  modifier = Modifier.testTag("lab_stop_all_button")
                ) { Text("Stop All") }
                OutlinedButton(
                  onClick = { viewModel.testLeftEarbud() },
                  enabled = diag.state == TransportConnectionState.CONNECTED,
                  modifier = Modifier.testTag("lab_test_left_button")
                ) { Text("Test Left") }
                OutlinedButton(
                  onClick = { viewModel.testRightEarbud() },
                  enabled = diag.state == TransportConnectionState.CONNECTED,
                  modifier = Modifier.testTag("lab_test_right_button")
                ) { Text("Test Right") }
                OutlinedButton(
                  onClick = { viewModel.testSimultaneousStreams() },
                  enabled = diag.state == TransportConnectionState.CONNECTED && !recorder.isRecording && !recorder.isFinalizing,
                  modifier = Modifier.testTag("lab_test_simultaneous_button")
                ) { Text("Prova doppio IMU") }
                listOf(50, 100).forEach { hz ->
                  OutlinedButton(
                    onClick = { viewModel.runThroughputBenchmark(hz) },
                    enabled = diag.state == TransportConnectionState.CONNECTED && !benchmark.running,
                    modifier = Modifier.testTag("lab_benchmark_${hz}_button")
                  ) { Text("Prova fused $hz Hz") }
                }
                OutlinedButton(
                  onClick = { viewModel.exportDiagnosticBundle() },
                  modifier = Modifier.testTag("lab_export_bundle_button")
                ) { Text("Export Bundle") }
              }

              Text("Experiment: $experimentSummary", style = MaterialTheme.typography.labelSmall, color = GlacierCyan)
              if (benchmark.running || benchmark.completed) {
                Text("Benchmark: ${benchmark.summary}", style = MonoMetricStyle, color = AlpineMint)
              }

              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCell("L State", leftStatus.label, Modifier.weight(1f), streamSourceColor(leftStatus))
                MetricCell("R State", rightStatus.label, Modifier.weight(1f), streamSourceColor(rightStatus))
                MetricCell("Unk State", unknownStatus.label, Modifier.weight(1f), streamSourceColor(unknownStatus))
              }
              FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.Center) {
                Text("Freshness timeout:", style = MaterialTheme.typography.labelSmall, color = MistGray)
                listOf(1000L, 2000L, 5000L).forEach { ms ->
                  FilterChip(
                    selected = freshnessMs == ms,
                    onClick = { viewModel.setFreshnessTimeoutMs(ms) },
                    label = { Text("${ms / 1000}s") }
                  )
                }
                OutlinedButton(onClick = { viewModel.verifyDualIndependence() }) {
                  Text("Verify Dual")
                }
              }
              Text("Dual Check: $dualNote", style = MaterialTheme.typography.labelSmall, color = MistGray)
            }
          }
        }

        // Paired Bluetooth Devices
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Text("Paired Bluetooth Devices (${paired.size})", style = MaterialTheme.typography.titleMedium)
              if (paired.isEmpty()) {
                Text(
                  "No bonded devices visible. Pair your AirPods 3 in Android Bluetooth settings or grant Bluetooth permission.",
                  style = MaterialTheme.typography.bodyMedium,
                  color = MistGray
                )
              } else {
                if (paired.count { it.isLikelyAirPods3 } >= 2) {
                  Text("Per due scarponi, usa un sinistro di una coppia e un destro dell’altra.")
                }
                if (secondDevice != null && secondTransport?.state != TransportConnectionState.DISCONNECTED) {
                  Text("Seconda coppia · ${secondDevice.name} · ${secondDevice.maskedAddress}")
                  Text("Bluetooth ${secondTransport?.state?.name.orEmpty()} · ${secondImu?.label.orEmpty()}")
                  OutlinedButton(
                    onClick = viewModel::disconnectSecondAirPods,
                    enabled = !recorder.isRecording && !recorder.isFinalizing
                  ) { Text("Disconnetti seconda coppia") }
                }
                paired.forEach { dev ->
                  val isSel = selected?.address == dev.address
                  val isSecond = secondDevice?.address == dev.address &&
                    secondTransport?.state != TransportConnectionState.DISCONNECTED
                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                  ) {
                    Column(modifier = Modifier.weight(1f)) {
                      Text(dev.name, style = MaterialTheme.typography.bodyLarge)
                      Text(
                        "${dev.maskedAddress} • ${dev.detectionReason}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (dev.isLikelyAirPods3) AlpineMint else MistGray
                      )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                      OutlinedButton(
                        onClick = { viewModel.connectionManager.selectDevice(dev) },
                        enabled = !isSecond && !recorder.isRecording && !recorder.isFinalizing
                      ) { Text(if (isSel) "Selected" else "Select") }
                      if (dev.isLikelyAirPods3 && selected != null && !isSel && !isSecond) {
                        OutlinedButton(
                          onClick = { viewModel.connectSecondAirPods(dev) },
                          enabled = !recorder.isRecording && !recorder.isFinalizing
                        ) { Text("Seconda coppia") }
                      }
                    }
                  }
                }
              }
            }
          }
        }
      } else {
        // Tab 1: 9-Stage Pipeline, Loss Accounting, Active vs Historical Catalog, and Trace Logs
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("9-Stage Pipeline & Loss Accounting", style = MaterialTheme.typography.titleMedium)
                StatusPill(operatingMode.label, if (operatingMode == OperatingMode.SKI_ENDURANCE) AlpineMint else GlacierCyan)
              }
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCell("S1 Reads", "${pipe.stage1RawSocketReads}", Modifier.weight(1f))
                MetricCell("S3 Frames", "${pipe.stage3ReassembledAacpFrames}", Modifier.weight(1f))
                MetricCell("S4 Reports", "${pipe.stage4RemoteHidInputReports}", Modifier.weight(1f), GlacierCyan)
              }
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCell("S5 Decoded", "${pipe.stage5ValidDecodedSamples}", Modifier.weight(1f), AlpineMint)
                MetricCell("S7 Queued", "${pipe.stage7SamplesAcceptedByRecorderQueue}", Modifier.weight(1f))
                MetricCell("S8 Written", "${pipe.stage8SamplesWrittenToStorage}", Modifier.weight(1f), AlpineMint)
              }
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCell("S9 UI", "${pipe.stage9SamplesDeliveredToUi}", Modifier.weight(1f))
                MetricCell(
                  "Overflows",
                  "${pipe.recorderQueueOverflows}",
                  Modifier.weight(1f),
                  if (pipe.recorderQueueOverflows > 0) BlockerCoral else AlpineMint
                )
                MetricCell("UI Drops", "${pipe.uiTelemetryDrops}", Modifier.weight(1f), SignalAmber)
              }
              Text(
                String.format(
                  Locale.US,
                  "Host: %.2f Hz (med=%.1fms P95=%.1fms P99=%.1fms max=%.1fms) | Device: %.2f Hz (med=%.1fms)",
                  pipe.hostArrivalIntervals.actualHz, pipe.hostArrivalIntervals.medianMs,
                  pipe.hostArrivalIntervals.p95Ms, pipe.hostArrivalIntervals.p99Ms, pipe.hostArrivalIntervals.maxMs,
                  pipe.deviceTimestampIntervals.actualHz, pipe.deviceTimestampIntervals.medianMs
                ),
                style = MonoMetricStyle,
                color = GlacierCyan
              )
              val ca = pipe.counterAnalysis
              Text(
                "Counter u16: nominalStep=${ca.nominalStepObserved ?: "--"} | | " +
                  "wraps=${ca.wrapCount} | dups=${ca.duplicateCounterCount} | hist=${ca.stepHistogram}",
                style = MaterialTheme.typography.labelSmall,
                color = if (ca.discontinuityCount > 0) SignalAmber else AlpineMint
              )
              Text(
                "Reassembly: frames=${aapDiag.reassembledAacpFrames} (frag=${aapDiag.fragmentedAacpFrames}, coal=${aapDiag.coalescedAacpFrames}, resync=${aapDiag.reassemblyResyncEvents}) | Switches=${aapDiag.primarySwitchCount}",
                style = MaterialTheme.typography.labelSmall,
                color = MistGray
              )
              if (pipe.overflowBySource.isNotEmpty()) {
                pipe.overflowBySource.values.forEach { ov ->
                  Text(
                    "OVERFLOW ${ov.source}: count=${ov.overflowCount} pkt=[${ov.firstMissedRawPacketIndex}..${ov.lastMissedRawPacketIndex}] sample=[${ov.firstMissedSampleIndex}..${ov.lastMissedSampleIndex}]",
                    style = MaterialTheme.typography.labelSmall,
                    color = BlockerCoral
                  )
                }
              }
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                  onClick = { viewModel.runOfflineProtocolReplaySelfTest() },
                  modifier = Modifier.testTag("run_replay_selftest_button")
                ) { Text("Replay Self-Test") }
                OutlinedButton(
                  onClick = { viewModel.exportDiagnosticBundle() },
                  modifier = Modifier.testTag("export_diagnostics_button")
                ) { Text("Export Bundle") }
              }
              if (replayResult.executed) {
                Text(
                  replayResult.summary,
                  style = MaterialTheme.typography.labelSmall,
                  color = if (replayResult.deviceConnectParsed && replayResult.fusedDecodeValid) AlpineMint else BlockerCoral
                )
              }
            }
          }
        }

        // Active vs Historical Registry Separation
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Text(
                "Active RemoteHID Services (${activeDevices.size}) vs Historical (${historicalDevices.size})",
                style = MaterialTheme.typography.titleMedium
              )
              if (activeDevices.isEmpty()) {
                Text("No currently active RemoteHID services in segment ${aapDiag.sensorSegmentId}.", style = MaterialTheme.typography.bodyMedium, color = MistGray)
              } else {
                activeDevices.forEach { d ->
                  val descMeta = d.parsedDescriptor?.let { p ->
                    val l = p.defaultInputLayout
                    val unitLbl = l?.fields?.firstOrNull { it.verifiedUnitLabel != null }?.verifiedUnitLabel ?: "RAW_INT"
                    "hidFields=${l?.fields?.size ?: 0} verified=${l?.hasVerifiedUnits ?: false} $unitLbl"
                  } ?: "no_hid"
                  Text(
                    "ACTIVE id=${d.deviceId}(bit6=${d.rawSideBit}) | ${d.accessoryService ?: d.serviceName} | " +
                      "LocID=${d.locationId ?: "--"} -> ${d.side.label} | ${d.descriptorFormat} | $descMeta",
                    style = MonoMetricStyle,
                    color = AlpineMint
                  )
                }
              }
              if (historicalDevices.isNotEmpty()) {
                Text("Historical Catalog (read-only audit, never used for active routing):", style = MaterialTheme.typography.labelSmall, color = MistGray)
                historicalDevices.takeLast(6).forEach { h ->
                  Text(
                    "[conn=${h.connectionSegmentId} seg=${h.segmentId}] wire=${h.deviceId} ${h.accessoryService ?: h.serviceName} loc=${h.locationId} side=${h.side.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MistGray
                  )
                }
              }
            }
          }
        }

        // InputReport Trace & Errors
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("InputReport Trace", style = MaterialTheme.typography.titleMedium)
                Text("Decoder errs: $decoderErrors", style = MaterialTheme.typography.labelSmall, color = MistGray)
              }
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCell("Total RX", "${aapDiag.totalInputReportsReceived}", Modifier.weight(1f), GlacierCyan)
                MetricCell("Propagated", "${aapDiag.decodedPropagatedInputReports}", Modifier.weight(1f), AlpineMint)
                MetricCell("Unchanged", "${aapDiag.decodedUnchangedInputReports}", Modifier.weight(1f), SignalAmber)
                MetricCell("Rejected", "${aapDiag.rejectedInputReports}", Modifier.weight(1f), BlockerCoral)
              }
              Text(
                String.format(
                  Locale.US,
                  "Rates — L: %.1f Hz | R: %.1f Hz | Unk: %.1f Hz",
                  leftStats.actualHz, rightStats.actualHz, unknownStats.actualHz
                ),
                style = MonoMetricStyle,
                color = AlpineMint
              )
              if (aapDiag.firstTenRawInputReports.isNotEmpty()) {
                Text("First ${aapDiag.firstTenRawInputReports.size} Raw InputReports:", style = MaterialTheme.typography.labelSmall, color = GlacierCyan)
                aapDiag.firstTenRawInputReports.forEach { r ->
                  Text(
                    "#${r.sequenceIndex} pkt=${r.rawPacketIndex}.${r.subPacketIndex} dev=${r.deviceId}(bit6=${r.rawSideBit}) " +
                      "side=${r.sideLabel}(${r.identitySource}) len=${r.payloadLength}B: ${r.payloadHex.take(40)}…",
                    style = MonoMetricStyle,
                    color = MistGray
                  )
                }
              }
              if (aapDiag.recentDecoderErrors.isNotEmpty()) {
                Text("Recent Decoder / Reassembly Notes:", style = MaterialTheme.typography.labelSmall, color = BlockerCoral)
                aapDiag.recentDecoderErrors.takeLast(5).forEach { err ->
                  Text(err, style = MaterialTheme.typography.labelSmall, color = BlockerCoral)
                }
              }
            }
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Text("Clock Anchors (${anchors.size}) & TX/RX Packets (${packets.size})", style = MaterialTheme.typography.titleMedium)
              anchors.takeLast(3).forEach { a ->
                Text(
                  "#${a.anchorIndex} ${a.reason.name}: utc=${a.utcMs}ms err<=±${a.estimatedUncertaintyNs / 1000}us",
                  style = MaterialTheme.typography.labelSmall,
                  color = GlacierCyan
                )
              }
              packets.take(10).forEach { p ->
                Text("${p.summary} | mono=${p.monotonicNs} | ${p.hexPreview}", style = MaterialTheme.typography.labelSmall, color = MistGray)
              }
            }
          }
        }

        items(logs.takeLast(25).reversed()) { line ->
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            Text(line, style = MaterialTheme.typography.labelSmall, color = MistGray)
          }
        }
      }
    }
  }
}
