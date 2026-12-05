package com.example.ui.screens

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
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.bluetooth.TransportBlocker
import com.example.bluetooth.TransportConnectionState
import com.example.protocol.AapProtocolConstants
import com.example.protocol.ExactDiagnosticStage
import com.example.ui.ApexSkiViewModel
import com.example.ui.theme.AlpineMint
import com.example.ui.theme.BlockerCoral
import com.example.ui.theme.GlacierCyan
import com.example.ui.theme.MistGray
import com.example.ui.theme.MonoMetricStyle
import com.example.ui.theme.SignalAmber
import kotlinx.coroutines.launch

@Composable
fun DeviceAndDiagnosticsScreen(
  viewModel: ApexSkiViewModel,
  hasBluetoothPermission: Boolean,
  onRequestBluetoothPermission: () -> Unit,
  modifier: Modifier = Modifier
) {
  var subTab by remember { mutableIntStateOf(0) } // 0 = Device Manager (Screen A), 1 = Diagnostics (Screen G)
  BackHandler(enabled = subTab == 1) { subTab = 0 }

  val scope = rememberCoroutineScope()
  val paired by viewModel.pairedDevices.collectAsStateWithLifecycle()
  val selected by viewModel.selectedDevice.collectAsStateWithLifecycle()
  val diag by viewModel.transportDiagnostics.collectAsStateWithLifecycle()
  val aapState by viewModel.aapState.collectAsStateWithLifecycle()
  val aapDiag by viewModel.aapDiagnostics.collectAsStateWithLifecycle()
  val battery by viewModel.batteryNotification.collectAsStateWithLifecycle()
  val primarySide by viewModel.primarySide.collectAsStateWithLifecycle()
  val virtualDevices by viewModel.virtualDevices.collectAsStateWithLifecycle()
  val logs by viewModel.protocolLogs.collectAsStateWithLifecycle()
  val packets by viewModel.packetMonitor.collectAsStateWithLifecycle()
  val anchors by viewModel.clockAnchors.collectAsStateWithLifecycle()
  val replayResult by viewModel.replayResult.collectAsStateWithLifecycle()
  val decoderErrors by viewModel.decoderErrors.collectAsStateWithLifecycle()
  val leftStats by viewModel.leftStats.collectAsStateWithLifecycle()
  val rightStats by viewModel.rightStats.collectAsStateWithLifecycle()

  val exactStage = remember(diag, aapState, aapDiag, virtualDevices) {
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
      ) { Text("AirPods BT (M0)") }
      SegmentedButton(
        selected = subTab == 1,
        onClick = { subTab = 1 },
        shape = SegmentedButtonDefaults.itemShape(1, 2),
        modifier = Modifier.testTag("devices_diagnostics_tab")
      ) { Text("Diagnostics") }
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

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text("M0 Transport & AAP Status", style = MaterialTheme.typography.titleMedium)
                val pillColor = when (diag.state) {
                  TransportConnectionState.CONNECTED -> AlpineMint
                  TransportConnectionState.BLOCKED, TransportConnectionState.ERROR -> BlockerCoral
                  TransportConnectionState.CONNECTING -> SignalAmber
                  else -> MistGray
                }
                StatusPill(diag.state.name, pillColor)
              }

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
                "Socket: ${diag.socketTypeLabel} | PSM 0x${diag.psm.toString(16)} | isConnected=${diag.socketConnected}",
                style = MaterialTheme.typography.labelSmall,
                color = GlacierCyan
              )
              Text("API Probe: ${diag.apiMethodUsed}", style = MaterialTheme.typography.labelSmall, color = MistGray)
              Text("Constructor: ${diag.selectedConstructorSignature}", style = MaterialTheme.typography.labelSmall, color = MistGray)
              Text(
                "Pipeline Stage: ${exactStage.label}",
                style = MaterialTheme.typography.labelSmall,
                color = when (exactStage) {
                  ExactDiagnosticStage.STREAMING_LIVE -> AlpineMint
                  ExactDiagnosticStage.SOCKET_BLOCKED, ExactDiagnosticStage.MTU_INSUFFICIENT,
                  ExactDiagnosticStage.MTU_LIMITED_SERVICES, ExactDiagnosticStage.INPUT_REPORTS_REJECTED -> BlockerCoral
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

              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                  onClick = { viewModel.connectionManager.connectAndRunM0Diagnostic() },
                  enabled = selected != null,
                  modifier = Modifier.testTag("run_m0_diagnostic_button")
                ) { Text("Run M0 Connect") }
                OutlinedButton(
                  onClick = { viewModel.connectionManager.disconnect() },
                  enabled = diag.state == TransportConnectionState.CONNECTED
                ) { Text("Disconnect") }
                OutlinedButton(
                  onClick = { viewModel.connectionManager.refreshPairedDevices() }
                ) { Text("Refresh") }
              }

              if (diag.state == TransportConnectionState.CONNECTED) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  Button(onClick = { scope.launch { viewModel.connectionManager.startImuStream(100) } }) {
                    Text("Activate devmotion6")
                  }
                  OutlinedButton(onClick = { scope.launch { viewModel.connectionManager.startRawAccelGyroFallback(100) } }) {
                    Text("Raw Accel/Gyro")
                  }
                  OutlinedButton(onClick = { scope.launch { viewModel.connectionManager.stopImuStream() } }) {
                    Text("Stop IMU")
                  }
                }
              }
            }
          }
        }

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
                paired.forEach { dev ->
                  val isSel = selected?.address == dev.address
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
                    OutlinedButton(onClick = { viewModel.connectionManager.selectDevice(dev) }) {
                      Text(if (isSel) "Selected" else "Select")
                    }
                  }
                }
              }
            }
          }
        }
      } else {
        // Screen G — Diagnostics (Tasks 1–9)
        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text("RemoteHID Acquisition Diagnosis", style = MaterialTheme.typography.titleMedium)
                StatusPill(
                  exactStage.name,
                  when (exactStage) {
                    ExactDiagnosticStage.STREAMING_LIVE -> AlpineMint
                    ExactDiagnosticStage.SOCKET_BLOCKED, ExactDiagnosticStage.MTU_INSUFFICIENT,
                    ExactDiagnosticStage.MTU_LIMITED_SERVICES, ExactDiagnosticStage.INPUT_REPORTS_REJECTED -> BlockerCoral
                    else -> SignalAmber
                  }
                )
              }
              Text(exactStage.label, style = MaterialTheme.typography.bodyMedium, color = GlacierCyan)
              Text(
                "Build: ${diag.androidBuildSummary.ifBlank { "Not connected yet" }}",
                style = MaterialTheme.typography.labelSmall,
                color = MistGray
              )
              Text(
                "Socket: ${diag.socketTypeLabel} | PSM=0x${diag.psm.toString(16)} | RX=${diag.negotiatedRxMtu ?: "--"}B | TX=${diag.negotiatedTxMtu ?: "--"}B",
                style = MonoMetricStyle
              )
              Text(
                "Ctor: ${diag.selectedConstructorSignature}",
                style = MaterialTheme.typography.labelSmall,
                color = MistGray
              )
              Text(
                "HandshakeACK=${aapDiag.handshakeAckReceived} | SetFeat=${if (aapDiag.setFeaturesSentHex != null) "14B TX" else "--"} | HostConnGen=${aapDiag.hostConnectGeneration ?: "--"}",
                style = MaterialTheme.typography.labelSmall,
                color = MistGray
              )
              Text(
                "SetReport TX: ${aapDiag.lastSetReportTxHex ?: "--"}",
                style = MaterialTheme.typography.labelSmall,
                color = MistGray
              )
              Text(
                "SetReport Resp (${aapDiag.setReportResponseCount}): ${aapDiag.lastSetReportResponseHex ?: "--"}",
                style = MaterialTheme.typography.labelSmall,
                color = if (aapDiag.setReportResponseCount > 0) AlpineMint else MistGray
              )
              Text(
                "GetReport TX: ${aapDiag.lastGetReportTxHex ?: "--"} | Resp (${aapDiag.getReportResponseCount}): interval=${aapDiag.lastGetReportVerifiedIntervalUs ?: "--"}us",
                style = MaterialTheme.typography.labelSmall,
                color = if (aapDiag.lastGetReportVerifiedIntervalUs != null) AlpineMint else MistGray
              )
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                  onClick = { viewModel.runOfflineProtocolReplaySelfTest() },
                  modifier = Modifier.testTag("run_replay_selftest_button")
                ) { Text("Run Replay Self-Test") }
                OutlinedButton(
                  onClick = { viewModel.exportDiagnosticBundle() },
                  modifier = Modifier.testTag("export_diagnostics_button")
                ) { Text("Export Report") }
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
                "Actual Hz — L: ${"%.1f".format(leftStats.actualHz)} Hz | R: ${"%.1f".format(rightStats.actualHz)} Hz",
                style = MonoMetricStyle,
                color = AlpineMint
              )
              if (aapDiag.firstTenRawInputReports.isEmpty()) {
                Text("0 RemoteHID InputReports received.", style = MaterialTheme.typography.bodyMedium, color = MistGray)
              } else {
                Text("First ${aapDiag.firstTenRawInputReports.size} Raw InputReports:", style = MaterialTheme.typography.labelSmall, color = GlacierCyan)
                aapDiag.firstTenRawInputReports.forEach { r ->
                  Text(
                    "#${r.sequenceIndex} dev=${r.deviceId}(${r.sideLabel}) rpt=${r.reportId} len=${r.payloadLength}B: ${r.payloadHex.take(48)}…",
                    style = MonoMetricStyle,
                    color = MistGray
                  )
                }
              }
              if (aapDiag.recentDecoderErrors.isNotEmpty()) {
                Text("Recent Rejected / Decoder Errors:", style = MaterialTheme.typography.labelSmall, color = BlockerCoral)
                aapDiag.recentDecoderErrors.takeLast(4).forEach { err ->
                  Text(err, style = MaterialTheme.typography.labelSmall, color = BlockerCoral)
                }
              }
            }
          }
        }

        item {
          Column(modifier = Modifier.widthIn(max = 680.dp)) {
            InstrumentCard {
              Text("RemoteHID DeviceConnect Catalog (${virtualDevices.size})", style = MaterialTheme.typography.titleMedium)
              if (virtualDevices.isEmpty()) {
                Text("No RemoteHID DeviceConnect announcements received yet.", style = MaterialTheme.typography.bodyMedium, color = MistGray)
              } else {
                virtualDevices.forEach { d ->
                  Text(
                    "id=${d.deviceId} (raw=${d.rawDeviceId}) | AccSvc=${d.accessoryService ?: d.serviceName} | " +
                      "LocID=${d.locationId ?: "--"} (${d.side.label}) | SideFlag=0x${d.headerSideFlag.toString(16)} | " +
                      "DescLen=${d.descriptorLength}B | MaxRpt=${d.maxReportSize ?: "--"} | ${d.descriptorFormat}",
                    style = MonoMetricStyle
                  )
                }
              }
              if (aapDiag.unrecognizedDescriptors.isNotEmpty()) {
                Text("Unrecognized Descriptors Preserved:", style = MaterialTheme.typography.labelSmall, color = SignalAmber)
                aapDiag.unrecognizedDescriptors.forEach { u ->
                  Text(u, style = MaterialTheme.typography.labelSmall, color = SignalAmber)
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
