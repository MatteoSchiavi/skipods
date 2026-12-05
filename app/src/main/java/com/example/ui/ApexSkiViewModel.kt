package com.example.ui

import android.app.Application
import android.content.Intent
import android.hardware.Sensor
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ApexSkiApplication
import com.example.calibration.CalibrationPhase
import com.example.calibration.CalibrationTarget
import com.example.protocol.AapSessionState
import com.example.protocol.RemoteHidDecoder
import com.example.recording.RecordingForegroundService
import com.example.recording.SessionMarkerType
import com.example.recording.SessionMetadata
import com.example.sensors.AcquisitionProfile
import com.example.sensors.FusedMotionDecoder
import com.example.sensors.MousePodsCaptureFixtures
import com.example.sensors.SamplingConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class WaveformSnapshot(
  val torsoAccel: List<FloatArray> = emptyList(), // each [x, y, z]
  val torsoGyro: List<FloatArray> = emptyList(),
  val barometerHpa: List<Float> = emptyList(),
  val leftBootGyroX: List<Float> = emptyList(),
  val rightBootGyroX: List<Float> = emptyList(),
  val isPausedForPower: Boolean = false
)

data class ReplaySelfTestResult(
  val executed: Boolean = false,
  val deviceConnectParsed: Boolean = false,
  val fusedDecodeValid: Boolean = false,
  val summary: String = "Not run yet"
)

class ApexSkiViewModel(application: Application) : AndroidViewModel(application) {

  private val app = application as ApexSkiApplication

  val connectionManager = app.connectionManager
  val androidSensorSource = app.androidSensorSource
  val coordinator = app.coordinator
  val calibrationEngine = app.calibrationEngine
  val clockAnchorManager = app.clockAnchorManager
  val sessionRepository = app.sessionRepository
  val sessionRecorder = app.sessionRecorder
  val exportManager = app.exportManager

  val recorderState = sessionRecorder.state
  val transportDiagnostics = connectionManager.transportDiagnostics
  val aapState = connectionManager.aapSession.state
  val batteryNotification = connectionManager.aapSession.battery
  val primarySide = connectionManager.aapSession.primarySide
  val virtualDevices = connectionManager.deviceRegistry.devices
  val pairedDevices = connectionManager.pairedDevices
  val selectedDevice = connectionManager.selectedDevice
  val protocolLogs = connectionManager.protocolLogs
  val packetMonitor = connectionManager.packetMonitor
  val reconnectionHistory = connectionManager.reconnectionHistory
  val decoderErrors = connectionManager.aapSession.decoderErrors
  val aapDiagnostics = connectionManager.aapDiagnostics

  val torsoInventory = androidSensorSource.inventory
  val torsoLatest = androidSensorSource.latestByType
  val torsoStats = androidSensorSource.streamStats
  val torsoRunning = androidSensorSource.isRunning

  val leftFused = coordinator.leftFused
  val rightFused = coordinator.rightFused
  val leftStatus = coordinator.leftStatus
  val rightStatus = coordinator.rightStatus
  val leftStats = coordinator.leftStats
  val rightStats = coordinator.rightStats

  val sessions = sessionRepository.sessions
  val recoveredSessionIds = sessionRepository.recoveredSessionIds
  val clockAnchors = clockAnchorManager.anchors

  private val _samplingConfig = MutableStateFlow(SamplingConfig.forProfile(AcquisitionProfile.SCIENTIFIC_FULL))
  val samplingConfig: StateFlow<SamplingConfig> = _samplingConfig.asStateFlow()

  private val _sessionNameDraft = MutableStateFlow("")
  val sessionNameDraft: StateFlow<String> = _sessionNameDraft.asStateFlow()

  private val _metadataDraft = MutableStateFlow(
    SessionMetadata(
      sessionId = "",
      sessionName = "",
      startUtcMs = 0L,
      startMonotonicNs = 0L,
      phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}",
      androidRelease = Build.VERSION.RELEASE ?: "",
      androidBuild = Build.DISPLAY ?: "",
      appVersion = "2.1.0"
    )
  )
  val metadataDraft: StateFlow<SessionMetadata> = _metadataDraft.asStateFlow()

  private val _markerNoteDraft = MutableStateFlow("")
  val markerNoteDraft: StateFlow<String> = _markerNoteDraft.asStateFlow()

  private val _statusBanner = MutableStateFlow<String?>(null)
  val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

  private val _waveforms = MutableStateFlow(WaveformSnapshot())
  val waveforms: StateFlow<WaveformSnapshot> = _waveforms.asStateFlow()

  private val _chartsEnabled = MutableStateFlow(false)
  private val _replayResult = MutableStateFlow(ReplaySelfTestResult())
  val replayResult: StateFlow<ReplaySelfTestResult> = _replayResult.asStateFlow()

  private val _calibrationTarget = MutableStateFlow(CalibrationTarget.TORSO)
  val calibrationTarget: StateFlow<CalibrationTarget> = _calibrationTarget.asStateFlow()

  private val _calMountingLocation = MutableStateFlow("Chest / Jacket Inner Pocket")
  val calMountingLocation: StateFlow<String> = _calMountingLocation.asStateFlow()

  private val _calPhoneOrientation = MutableStateFlow("Portrait Upright, Screen Facing Chest")
  val calPhoneOrientation: StateFlow<String> = _calPhoneOrientation.asStateFlow()

  private val _calNotes = MutableStateFlow("")
  val calNotes: StateFlow<String> = _calNotes.asStateFlow()

  private val accelRing = ArrayDeque<FloatArray>(80)
  private val gyroRing = ArrayDeque<FloatArray>(80)
  private val baroRing = ArrayDeque<Float>(80)
  private val leftGyroRing = ArrayDeque<Float>(80)
  private val rightGyroRing = ArrayDeque<Float>(80)

  init {
    viewModelScope.launch {
      sessionRepository.refreshSessions()
      connectionManager.refreshPairedDevices()
    }

    // Forward Android sensor samples to CalibrationEngine only while calibration wizard is active
    viewModelScope.launch {
      androidSensorSource.samples.collect { s ->
        val ph = calibrationEngine.phase.value
        if (ph != CalibrationPhase.IDLE && ph != CalibrationPhase.COMPLETED) {
          calibrationEngine.ingestSample(
            sample = s,
            isAccel = s.sensorType == Sensor.TYPE_ACCELEROMETER,
            isGyro = s.sensorType == Sensor.TYPE_GYROSCOPE
          )
        }
      }
    }

    // Throttled 12 Hz waveform sampler that automatically pauses when screen is off or charts tab is hidden
    viewModelScope.launch {
      while (isActive) {
        val canRender = _chartsEnabled.value && app.isScreenInteractive.value
        if (canRender) {
          val latest = androidSensorSource.latestByType.value
          latest[Sensor.TYPE_ACCELEROMETER]?.values?.let { v ->
            if (v.size >= 3) pushRing(accelRing, floatArrayOf(v[0], v[1], v[2]))
          }
          latest[Sensor.TYPE_GYROSCOPE]?.values?.let { v ->
            if (v.size >= 3) pushRing(gyroRing, floatArrayOf(v[0], v[1], v[2]))
          }
          latest[Sensor.TYPE_PRESSURE]?.values?.firstOrNull()?.let { p ->
            if (baroRing.size >= 80) baroRing.removeFirst()
            baroRing.addLast(p)
          }
          coordinator.leftFused.value?.let { lf ->
            if (leftGyroRing.size >= 80) leftGyroRing.removeFirst()
            leftGyroRing.addLast(lf.gyroXDps)
          }
          coordinator.rightFused.value?.let { rf ->
            if (rightGyroRing.size >= 80) rightGyroRing.removeFirst()
            rightGyroRing.addLast(rf.gyroXDps)
          }
          _waveforms.value = WaveformSnapshot(
            torsoAccel = accelRing.toList(),
            torsoGyro = gyroRing.toList(),
            barometerHpa = baroRing.toList(),
            leftBootGyroX = leftGyroRing.toList(),
            rightBootGyroX = rightGyroRing.toList(),
            isPausedForPower = false
          )
        } else if (!_waveforms.value.isPausedForPower) {
          _waveforms.value = _waveforms.value.copy(isPausedForPower = true)
        }
        delay(80L)
      }
    }

    // Periodic stats refresh during live preview or recording
    viewModelScope.launch {
      while (isActive) {
        if (androidSensorSource.isRunning.value) {
          androidSensorSource.publishStatsSnapshot()
        }
        delay(1000L)
      }
    }
  }

  private fun pushRing(ring: ArrayDeque<FloatArray>, v: FloatArray) {
    if (ring.size >= 80) ring.removeFirst()
    ring.addLast(v)
  }

  fun setChartsVisible(visible: Boolean) {
    _chartsEnabled.value = visible
  }

  fun selectProfile(profile: AcquisitionProfile) {
    _samplingConfig.value = SamplingConfig.forProfile(profile)
  }

  fun updateCustomConfig(transform: (SamplingConfig) -> SamplingConfig) {
    _samplingConfig.value = transform(_samplingConfig.value).copy(profile = AcquisitionProfile.CUSTOM)
  }

  fun updateSessionName(name: String) {
    _sessionNameDraft.value = name
  }

  fun updateMetadataDraft(transform: (SessionMetadata) -> SessionMetadata) {
    _metadataDraft.value = transform(_metadataDraft.value)
  }

  fun updateMarkerNote(note: String) {
    _markerNoteDraft.value = note
  }

  fun startPreviewTorsoSensors() {
    viewModelScope.launch {
      if (!androidSensorSource.isRunning.value) {
        androidSensorSource.start(_samplingConfig.value)
        _statusBanner.value = "Torso IMU live preview started (not recording)."
      }
    }
  }

  fun stopPreviewTorsoSensors() {
    viewModelScope.launch {
      if (!recorderState.value.isRecording && androidSensorSource.isRunning.value) {
        androidSensorSource.stop()
        _statusBanner.value = "Torso IMU preview stopped."
      }
    }
  }

  fun startRecording() {
    viewModelScope.launch {
      val res = sessionRecorder.startSession(
        sessionNameInput = _sessionNameDraft.value,
        samplingConfig = _samplingConfig.value,
        metadataDraft = _metadataDraft.value
      )
      res.onSuccess { sessionId ->
        val svcIntent = Intent(app, RecordingForegroundService::class.java).apply {
          action = RecordingForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(app, svcIntent)
        _statusBanner.value = "Recording started: $sessionId"
      }.onFailure { err ->
        _statusBanner.value = "Failed to start recording: ${err.message}"
      }
    }
  }

  fun stopRecording() {
    viewModelScope.launch {
      val res = sessionRecorder.stopSession()
      app.stopService(Intent(app, RecordingForegroundService::class.java))
      res.onSuccess { id ->
        _statusBanner.value = if (id != null) "Session saved: $id" else "Recording stopped."
      }.onFailure { err ->
        _statusBanner.value = "Stop failed: ${err.message}"
      }
    }
  }

  fun addManualMarker(type: SessionMarkerType) {
    val note = _markerNoteDraft.value
    sessionRecorder.addMarker(type, note)
    if (note.isNotBlank()) _markerNoteDraft.value = ""
  }

  fun setCalibrationTarget(target: CalibrationTarget) {
    _calibrationTarget.value = target
    when (target) {
      CalibrationTarget.TORSO -> {
        _calMountingLocation.value = "Chest / Jacket Inner Pocket"
        _calPhoneOrientation.value = "Portrait Upright, Screen Facing Chest"
      }
      CalibrationTarget.LEFT_BOOT -> {
        _calMountingLocation.value = "Left Ski Boot Cuff (3D Printed Mount)"
        _calPhoneOrientation.value = "Stem Downward, Speaker Outward"
      }
      CalibrationTarget.RIGHT_BOOT -> {
        _calMountingLocation.value = "Right Ski Boot Cuff (3D Printed Mount)"
        _calPhoneOrientation.value = "Stem Downward, Speaker Outward"
      }
    }
  }

  fun updateCalibrationFields(location: String, orientation: String, notes: String) {
    _calMountingLocation.value = location
    _calPhoneOrientation.value = orientation
    _calNotes.value = notes
  }

  fun startCalibrationWizard() {
    viewModelScope.launch {
      if (!androidSensorSource.isRunning.value) {
        androidSensorSource.start(_samplingConfig.value)
      }
      if (recorderState.value.isRecording) {
        sessionRecorder.addMarker(SessionMarkerType.CALIBRATION_START, _calibrationTarget.value.label)
      }
      calibrationEngine.beginWizard()
    }
  }

  fun advanceCalibrationWizard() {
    val profile = calibrationEngine.advancePhase(
      target = _calibrationTarget.value,
      mountingLocation = _calMountingLocation.value,
      phoneOrientation = _calPhoneOrientation.value,
      mountingNotes = _calNotes.value,
      utcMs = System.currentTimeMillis(),
      monotonicNs = SystemClock.elapsedRealtimeNanos()
    )
    if (profile != null) {
      if (recorderState.value.isRecording) {
        sessionRecorder.addMarker(
          SessionMarkerType.CALIBRATION_END,
          "${profile.target.label} quality=${profile.calibrationQuality.name}"
        )
      }
      _statusBanner.value = "Saved ${profile.target.label} calibration (${profile.calibrationQuality.name})."
    }
  }

  fun runOfflineProtocolReplaySelfTest() {
    val dcFrame = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 2)
    val dcDecoded = RemoteHidDecoder.decodeAacpFrame(dcFrame)
    val dcOk = dcDecoded is com.example.protocol.RemoteHidDecodeResult.Success &&
      dcDecoded.subPackets.firstOrNull()?.let { RemoteHidDecoder.parseDeviceConnect(it)?.serviceName == "devmotion6" } == true

    val reportFrame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(
      deviceId = 7,
      gyroXDpsRaw = 100,
      gravZMg = -1000
    )
    val reportDecoded = RemoteHidDecoder.decodeAacpFrame(reportFrame)
    val fusedOk = if (reportDecoded is com.example.protocol.RemoteHidDecodeResult.Success) {
      val sub = reportDecoded.subPackets.firstOrNull()
      val sample = sub?.let {
        FusedMotionDecoder.decode(
          payload = it.payload,
          sessionId = "replay_self_test",
          sensorId = "replay_ap3",
          earbudSide = com.example.protocol.EarbudSide.LEFT,
          segmentId = 1,
          sampleIndex = 1,
          subPacketTimestampRaw = it.deviceTimestampRaw,
          hostMonotonicNs = SystemClock.elapsedRealtimeNanos(),
          hostUtcMs = System.currentTimeMillis(),
          rawPacketIndex = 1
        )
      }
      sample != null && kotlin.math.abs(sample.gyroXDps - 12.2f) < 0.05f && kotlin.math.abs(sample.gravityZG + 1.0f) < 0.01f
    } else false

    _replayResult.value = ReplaySelfTestResult(
      executed = true,
      deviceConnectParsed = dcOk,
      fusedDecodeValid = fusedOk,
      summary = if (dcOk && fusedOk) {
        "PASS: MousePods DeviceConnect XML plist & 58-byte devmotion6 decoder verified offline."
      } else {
        "FAIL: dcOk=$dcOk, fusedOk=$fusedOk"
      }
    )
  }

  fun exportSession(sessionId: String) {
    viewModelScope.launch {
      _statusBanner.value = "Exporting CSVs & ZIP for $sessionId..."
      val res = sessionRepository.exportSession(sessionId)
      res.onSuccess { zip ->
        _statusBanner.value = "Exported ${zip.name} (${zip.length() / 1024} KB)"
      }.onFailure { err ->
        _statusBanner.value = "Export failed: ${err.message}"
      }
    }
  }

  fun shareSessionZip(sessionId: String) {
    viewModelScope.launch {
      val existing = sessionRepository.getExportedZipFile(sessionId)
      val zipFile = if (existing.exists()) {
        existing
      } else {
        sessionRepository.exportSession(sessionId).getOrNull()
      }
      if (zipFile == null || !zipFile.exists()) {
        _statusBanner.value = "ZIP not available to share."
        return@launch
      }
      val shareIntent = Intent.createChooser(exportManager.shareZipIntent(zipFile), "Share Apex Ski Dataset").apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      app.startActivity(shareIntent)
    }
  }

  fun attachGarminReference(sessionId: String, garminRef: String, goproRef: String) {
    viewModelScope.launch {
      sessionRepository.attachGarminReference(sessionId, garminRef, goproRef)
        .onSuccess { _statusBanner.value = "Updated Garmin/GoPro references on $sessionId." }
        .onFailure { _statusBanner.value = "Failed to attach reference: ${it.message}" }
    }
  }

  fun deleteSession(sessionId: String) {
    viewModelScope.launch {
      sessionRepository.deleteSession(sessionId)
      _statusBanner.value = "Deleted session $sessionId."
    }
  }

  fun diagnoseExactStage() = connectionManager.diagnoseExactFailureStage()

  fun exportDiagnosticBundle() {
    viewModelScope.launch {
      val diagDir = File(app.cacheDir, "diagnostics").apply { mkdirs() }
      val outFile = File(diagDir, "apex_ski_m0_diagnostics.txt")
      val td = transportDiagnostics.value
      val ad = aapDiagnostics.value
      val stage = connectionManager.diagnoseExactFailureStage()
      val text = buildString {
        appendLine("APEX SKI — AIRPODS 3 REMOTEHID DIAGNOSTIC REPORT")
        appendLine("1. SOCKET & BUILD:")
        appendLine("   Android Build: ${td.androidBuildSummary.ifBlank { "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY})" }}")
        appendLine("   Transport: ${td.transportId} | API: ${td.apiMethodUsed}")
        appendLine("   Selected Constructor: ${td.selectedConstructorSignature}")
        appendLine("   Socket Type: ${td.socketTypeLabel} (code=${td.socketTypeCode}) | PSM: 0x${td.psm.toString(16)} | isConnected=${td.socketConnected} | State=${td.state}")
        appendLine("   Blocker: ${td.blocker} | Last Error: ${td.lastErrorMessage ?: "NONE"}")
        appendLine("2. NEGOTIATED MTU:")
        appendLine("   RX MTU (getMaxReceivePacketSize): ${td.negotiatedRxMtu ?: "--"} B (MousePods Required: ${td.requiredRxMtu} B)")
        appendLine("   TX MTU (getMaxTransmitPacketSize): ${td.negotiatedTxMtu ?: "--"} B")
        appendLine("3. AACP INITIALIZATION:")
        appendLine("   AAP State: ${aapState.value} | Primary Earbud: ${primarySide.value.label}")
        appendLine("   Handshake TX: ${ad.handshakeSentHex ?: "--"}")
        appendLine("   Handshake ACK RX: ${ad.handshakeAckReceived} (${ad.handshakeAckHex ?: "--"})")
        appendLine("   SetFeatures TX (14B): ${ad.setFeaturesSentHex ?: "--"}")
        appendLine("   EnableNotifications TX: ${ad.enableNotificationsSentHex ?: "--"}")
        appendLine("4. HOSTCONNECT PACKET:")
        appendLine("   TX HostConnect (gen=${ad.hostConnectGeneration ?: "--"}): ${ad.hostConnectSentHex ?: "--"}")
        appendLine("5. DEVICECONNECT SERVICES (${virtualDevices.value.size}):")
        virtualDevices.value.forEach { d ->
          appendLine(
            "   id=${d.deviceId} rawId=${d.rawDeviceId} AccessoryService=${d.accessoryService ?: d.serviceName} " +
              "Product=${d.product ?: "--"} LocationID=${d.locationId ?: "--"} Side=${d.side.label} " +
              "SideFlag=0x${d.headerSideFlag.toString(16)} DescLen=${d.descriptorLength}B " +
              "MaxReportSize=${d.maxReportSize ?: "--"} Format=${d.descriptorFormat}"
          )
        }
        if (ad.unrecognizedDescriptors.isNotEmpty()) {
          appendLine("   Unrecognized Descriptors:")
          ad.unrecognizedDescriptors.forEach { appendLine("     $it") }
        }
        appendLine("6. SETREPORT PACKET & RESPONSE:")
        appendLine("   Target: ${ad.lastSetReportTarget ?: "--"}")
        appendLine("   TX SetReport: ${ad.lastSetReportTxHex ?: "--"}")
        appendLine("   Responses (${ad.setReportResponseCount}): ${ad.lastSetReportResponseHex ?: "--"} (status=${ad.lastSetReportStatusByte ?: "--"})")
        appendLine("7. GETREPORT PACKET & RESPONSE:")
        appendLine("   TX GetReport: ${ad.lastGetReportTxHex ?: "--"}")
        appendLine("   Responses (${ad.getReportResponseCount}): ${ad.lastGetReportResponseHex ?: "--"} | VerifiedIntervalUs=${ad.lastGetReportVerifiedIntervalUs ?: "--"}")
        appendLine("8. INPUTREPORT DIAGNOSTICS & FIRST 10 RAW REPORTS:")
        appendLine(
          "   TotalReceived=${ad.totalInputReportsReceived} | Propagated=${ad.decodedPropagatedInputReports} | " +
            "Unchanged=${ad.decodedUnchangedInputReports} | Rejected=${ad.rejectedInputReports}"
        )
        ad.firstTenRawInputReports.forEach { r ->
          appendLine(
            "   #${r.sequenceIndex} mono=${r.monotonicNs} devId=${r.deviceId}(raw=${r.rawDeviceId}) side=${r.sideLabel} " +
              "hasTs=${r.hasTimestamp} rptId=${r.reportId} len=${r.payloadLength}B hex=${r.payloadHex}"
          )
        }
        appendLine("9. DECODER ERRORS (${decoderErrors.value}):")
        ad.recentDecoderErrors.forEach { appendLine("   $it") }
        appendLine("10. MEASURED STREAM FREQUENCY:")
        appendLine("   Left AirPod: ${"%.2f".format(leftStats.value.actualHz)} Hz (samples=${leftStats.value.sampleCount}, status=${leftStatus.value.label})")
        appendLine("   Right AirPod: ${"%.2f".format(rightStats.value.actualHz)} Hz (samples=${rightStats.value.sampleCount}, status=${rightStatus.value.label})")
        appendLine("11. EXACT STAGE OF FAILURE / STATUS:")
        appendLine("   ${stage.name}: ${stage.label}")
        appendLine("--- Probe History ---")
        td.probeHistory.forEach { appendLine(it) }
        appendLine("12. FULL RAW TX/RX PACKET CAPTURE (${packetMonitor.value.size} newest packets):")
        packetMonitor.value.reversed().forEach { p ->
          appendLine("#${p.index} [${p.direction.name}] mono=${p.monotonicNs} len=${p.length}B (${p.summary}) hex=${p.fullHex}")
        }
        appendLine("--- Protocol Log ---")
        protocolLogs.value.forEach { appendLine(it) }
      }
      outFile.writeText(text)
      val shareIntent = Intent.createChooser(
        Intent(Intent.ACTION_SEND).apply {
          type = "text/plain"
          putExtra(
            Intent.EXTRA_STREAM,
            androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", outFile)
          )
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        },
        "Export M0 Diagnostics"
      ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
      app.startActivity(shareIntent)
    }
  }

  fun dismissBanner() {
    _statusBanner.value = null
  }
}
