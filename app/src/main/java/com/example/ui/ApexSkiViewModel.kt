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
import com.example.BuildConfig
import com.example.bluetooth.PairedDeviceInfo
import com.example.calibration.CalibrationPhase
import com.example.calibration.CalibrationTarget
import com.example.protocol.AapSessionState
import com.example.protocol.EarbudSide
import com.example.protocol.RemoteHidDecoder
import com.example.recording.RecordingForegroundService
import com.example.recording.SessionMarkerType
import com.example.recording.SessionMetadata
import com.example.sensors.AcquisitionProfile
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.FusedMotionDecoder
import com.example.sensors.MousePodsCaptureFixtures
import com.example.sensors.OperatingMode
import com.example.sensors.SamplingConfig
import com.example.sensors.StreamSourceState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.asin
import kotlin.math.atan2

enum class AirPodsWaveformMetric(val label: String, val unit: String, val defaultRange: Float) {
  GYRO("Gyroscope XYZ", "deg/s", 250f),
  USER_ACCEL("User Accel XYZ", "g", 3f),
  GRAVITY("Gravity XYZ", "g", 1.25f),
  EULER("Euler Orientation", "deg", 180f),
  QUATERNION("Quaternion XYZ", "unitless", 1.05f)
}

data class TimestampedVecPoint(
  val hostMonoNs: Long,
  val sensorTsNs: Long?,
  val x: Float,
  val y: Float,
  val z: Float
)

data class TimestampedScalarPoint(
  val hostMonoNs: Long,
  val value: Float
)

data class EarbudWaveformData(
  val status: StreamSourceState = StreamSourceState.DISCONNECTED,
  val lastSampleAgeMs: Long? = null,
  val gyroXyz: List<TimestampedVecPoint> = emptyList(),
  val accelXyz: List<TimestampedVecPoint> = emptyList(),
  val gravityXyz: List<TimestampedVecPoint> = emptyList(),
  val eulerDegXyz: List<TimestampedVecPoint> = emptyList(),
  val quatXyz: List<TimestampedVecPoint> = emptyList()
)

data class WaveformSnapshot(
  val windowEndMonoNs: Long = 0L,
  val windowDurationNs: Long = 5_000_000_000L,
  val torsoAccel: List<TimestampedVecPoint> = emptyList(),
  val torsoGyro: List<TimestampedVecPoint> = emptyList(),
  val barometerHpa: List<TimestampedScalarPoint> = emptyList(),
  val left: EarbudWaveformData = EarbudWaveformData(),
  val right: EarbudWaveformData = EarbudWaveformData(),
  val unknown: EarbudWaveformData = EarbudWaveformData(),
  val rawAccel: List<TimestampedVecPoint> = emptyList(),
  val rawGyro: List<TimestampedVecPoint> = emptyList(),
  val rawAccelUnits: String = "RAW_INT_UNVERIFIED",
  val rawGyroUnits: String = "RAW_INT_UNVERIFIED",
  val isPausedForPower: Boolean = false
)

data class ReplaySelfTestResult(
  val executed: Boolean = false,
  val deviceConnectParsed: Boolean = false,
  val fusedDecodeValid: Boolean = false,
  val summary: String = "Not run yet"
)

class ApexSkiViewModel(application: Application) : AndroidViewModel(application) {

  companion object {
    private const val WAVEFORM_WINDOW_NS = 5_000_000_000L
    private const val MAX_RING_POINTS = 750
  }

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
  val virtualDevices = connectionManager.deviceRegistry.activeDevices
  val historicalDevices = connectionManager.deviceRegistry.historicalCatalog
  val pairedDevices = connectionManager.pairedDevices
  val selectedDevice = connectionManager.selectedDevice
  val protocolLogs = connectionManager.protocolLogs
  val packetMonitor = connectionManager.packetMonitor
  val reconnectionHistory = connectionManager.reconnectionHistory
  val decoderErrors = connectionManager.aapSession.decoderErrors
  val aapDiagnostics = connectionManager.aapDiagnostics

  val operatingMode = connectionManager.operatingMode
  val pipelineSnapshot = connectionManager.pipelineSnapshot
  val experimentSummary = connectionManager.experimentSummary
  val benchmarkResult = connectionManager.benchmarkResult

  val torsoInventory = androidSensorSource.inventory
  val torsoLatest = androidSensorSource.latestByType
  val torsoStats = androidSensorSource.streamStats
  val torsoRunning = androidSensorSource.isRunning

  val leftFused = coordinator.leftFused
  val rightFused = coordinator.rightFused
  val unknownFused = coordinator.unknownFused
  val latestRawAccel = coordinator.latestRawAccel
  val latestRawGyro = coordinator.latestRawGyro

  val leftStatus = coordinator.leftStatus
  val rightStatus = coordinator.rightStatus
  val unknownStatus = coordinator.unknownStatus
  val leftStats = coordinator.leftStats
  val rightStats = coordinator.rightStats
  val unknownStats = coordinator.unknownStats
  val rawAccelStats = coordinator.rawAccelStats
  val rawGyroStats = coordinator.rawGyroStats
  val freshnessTimeoutMs = coordinator.freshnessTimeoutMs
  val dualIndependenceNote = coordinator.dualIndependenceNote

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
      appVersion = BuildConfig.VERSION_NAME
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

  // Timestamped real-sample UI rings (guarded by ringLock; independent per source, zero index pairing)
  private val ringLock = Any()
  private val torsoAccelRing = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
  private val torsoGyroRing = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
  private val baroRing = ArrayDeque<TimestampedScalarPoint>(256)

  private inner class SideRings {
    val gyro = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
    val accel = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
    val gravity = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
    val euler = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
    val quat = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
    var lastArrivalNs: Long = 0L

    fun add(s: AirPodsFusedSample) {
      val host = s.hostMonotonicNs
      val dev = s.sensorTimestampNs
      lastArrivalNs = host
      appendVec(gyro, TimestampedVecPoint(host, dev, s.gyroXDps, s.gyroYDps, s.gyroZDps))
      appendVec(accel, TimestampedVecPoint(host, dev, s.userAccelXG, s.userAccelYG, s.userAccelZG))
      appendVec(gravity, TimestampedVecPoint(host, dev, s.gravityXG, s.gravityYG, s.gravityZG))
      val eulerDeg = quaternionToEulerDeg(s.qw, s.qx, s.qy, s.qz)
      appendVec(euler, TimestampedVecPoint(host, dev, eulerDeg[0], eulerDeg[1], eulerDeg[2]))
      appendVec(quat, TimestampedVecPoint(host, dev, s.qx, s.qy, s.qz))
    }

    fun snapshot(nowMonoNs: Long, status: StreamSourceState): EarbudWaveformData {
      val minMono = nowMonoNs - WAVEFORM_WINDOW_NS
      trimVec(gyro, minMono)
      trimVec(accel, minMono)
      trimVec(gravity, minMono)
      trimVec(euler, minMono)
      trimVec(quat, minMono)
      val ageMs = if (lastArrivalNs > 0L && nowMonoNs >= lastArrivalNs) {
        (nowMonoNs - lastArrivalNs) / 1_000_000L
      } else null
      return EarbudWaveformData(
        status = status,
        lastSampleAgeMs = ageMs,
        gyroXyz = gyro.toList(),
        accelXyz = accel.toList(),
        gravityXyz = gravity.toList(),
        eulerDegXyz = euler.toList(),
        quatXyz = quat.toList()
      )
    }
  }

  private val leftRings = SideRings()
  private val rightRings = SideRings()
  private val unknownRings = SideRings()
  private val rawAccelRing = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
  private val rawGyroRing = ArrayDeque<TimestampedVecPoint>(MAX_RING_POINTS)
  @Volatile private var rawAccelUnitsLabel = "RAW_INT_UNVERIFIED"
  @Volatile private var rawGyroUnitsLabel = "RAW_INT_UNVERIFIED"

  init {
    viewModelScope.launch {
      sessionRepository.refreshSessions()
      connectionManager.refreshPairedDevices()
    }

    // Collect Android torso samples for CalibrationEngine + timestamped waveform rings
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
        if (_chartsEnabled.value && app.isScreenInteractive.value) {
          when (s.sensorType) {
            Sensor.TYPE_ACCELEROMETER -> if (s.values.size >= 3) {
              synchronized(ringLock) {
                appendVec(torsoAccelRing, TimestampedVecPoint(s.arrivalElapsedNs, s.eventTimestampNs, s.values[0], s.values[1], s.values[2]))
              }
            }
            Sensor.TYPE_GYROSCOPE -> if (s.values.size >= 3) {
              synchronized(ringLock) {
                appendVec(torsoGyroRing, TimestampedVecPoint(s.arrivalElapsedNs, s.eventTimestampNs, s.values[0], s.values[1], s.values[2]))
              }
            }
            Sensor.TYPE_PRESSURE -> if (s.values.isNotEmpty()) {
              synchronized(ringLock) {
                if (baroRing.size >= 256) baroRing.removeFirst()
                baroRing.addLast(TimestampedScalarPoint(s.arrivalElapsedNs, s.values[0]))
              }
            }
          }
        }
      }
    }

    // Collect AirPods fused UI telemetry independently per physical/unassigned identity
    viewModelScope.launch {
      coordinator.uiFusedFlow.collect { s ->
        calibrationEngine.ingestBootSample(s)
        if (!_chartsEnabled.value || !app.isScreenInteractive.value) return@collect
        synchronized(ringLock) {
          when (s.earbudSide) {
            EarbudSide.LEFT -> leftRings.add(s)
            EarbudSide.RIGHT -> rightRings.add(s)
            EarbudSide.UNKNOWN -> unknownRings.add(s)
          }
        }
      }
    }

    // Collect AirPods raw accel/gyro UI telemetry
    viewModelScope.launch {
      coordinator.uiRawFlow.collect { r ->
        if (!_chartsEnabled.value || !app.isScreenInteractive.value) return@collect
        val vx = if (r.unitsVerifiedFromDescriptor && !r.physicalX.isNaN()) r.physicalX else r.rawX.toFloat()
        val vy = if (r.unitsVerifiedFromDescriptor && !r.physicalY.isNaN()) r.physicalY else r.rawY.toFloat()
        val vz = if (r.unitsVerifiedFromDescriptor && !r.physicalZ.isNaN()) r.physicalZ else r.rawZ.toFloat()
        val pt = TimestampedVecPoint(r.hostMonotonicNs, r.sensorTimestampRaw, vx, vy, vz)
        synchronized(ringLock) {
          if (r.streamKind == "accel") {
            rawAccelUnitsLabel = r.units
            appendVec(rawAccelRing, pt)
          } else if (r.streamKind == "gyro") {
            rawGyroUnitsLabel = r.units
            appendVec(rawGyroRing, pt)
          }
        }
      }
    }

    // 12.5 Hz (80ms) UI snapshot publisher when charts tab is visible & screen interactive
    viewModelScope.launch {
      while (isActive) {
        val canRender = _chartsEnabled.value && app.isScreenInteractive.value
        if (canRender) {
          val nowMono = SystemClock.elapsedRealtimeNanos()
          val minMono = nowMono - WAVEFORM_WINDOW_NS
          val lStat = coordinator.leftStatus.value
          val rStat = coordinator.rightStatus.value
          val uStat = coordinator.unknownStatus.value
          _waveforms.value = synchronized(ringLock) {
            trimVec(torsoAccelRing, minMono)
            trimVec(torsoGyroRing, minMono)
            while (baroRing.isNotEmpty() && baroRing.first().hostMonoNs < minMono) baroRing.removeFirst()
            trimVec(rawAccelRing, minMono)
            trimVec(rawGyroRing, minMono)
            WaveformSnapshot(
              windowEndMonoNs = nowMono,
              windowDurationNs = WAVEFORM_WINDOW_NS,
              torsoAccel = torsoAccelRing.toList(),
              torsoGyro = torsoGyroRing.toList(),
              barometerHpa = baroRing.toList(),
              left = leftRings.snapshot(nowMono, lStat),
              right = rightRings.snapshot(nowMono, rStat),
              unknown = unknownRings.snapshot(nowMono, uStat),
              rawAccel = rawAccelRing.toList(),
              rawGyro = rawGyroRing.toList(),
              rawAccelUnits = rawAccelUnitsLabel,
              rawGyroUnits = rawGyroUnitsLabel,
              isPausedForPower = false
            )
          }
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

  fun setChartsVisible(visible: Boolean) {
    _chartsEnabled.value = visible
  }

  fun setOperatingMode(mode: OperatingMode) {
    if (sessionRecorder.setOperatingMode(mode)) {
      _statusBanner.value = "Operating mode: ${mode.label}"
    }
  }

  fun setFreshnessTimeoutMs(ms: Long) {
    coordinator.setFreshnessTimeoutMs(ms)
  }

  fun startFusedMotion(hz: Int = 100) {
    viewModelScope.launch {
      val res = connectionManager.startImuStream(hz)
      _statusBanner.value = res.fold(
        onSuccess = { "Sent devmotion6 ${hz}Hz SetReport to $it device(s)." },
        onFailure = { "Start fused motion failed: ${it.message}" }
      )
    }
  }

  fun startRawAccel(hz: Int = 100) {
    viewModelScope.launch {
      val res = connectionManager.startRawAccelStream(hz)
      _statusBanner.value = res.fold(
        onSuccess = { "Sent raw accel ${hz}Hz SetReport to $it service(s)." },
        onFailure = { "Start raw accel failed: ${it.message}" }
      )
    }
  }

  fun startRawGyro(hz: Int = 100) {
    viewModelScope.launch {
      val res = connectionManager.startRawGyroStream(hz)
      _statusBanner.value = res.fold(
        onSuccess = { "Sent raw gyro ${hz}Hz SetReport to $it service(s)." },
        onFailure = { "Start raw gyro failed: ${it.message}" }
      )
    }
  }

  fun stopAllStreams() {
    viewModelScope.launch {
      connectionManager.stopImuStream()
      _statusBanner.value = connectionManager.experimentSummary.value
    }
  }

  fun testLeftEarbud() {
    viewModelScope.launch {
      connectionManager.runSingleEarbudTest(EarbudSide.LEFT)
    }
  }

  fun testRightEarbud() {
    viewModelScope.launch {
      connectionManager.runSingleEarbudTest(EarbudSide.RIGHT)
    }
  }

  fun testSimultaneousStreams() {
    if (recorderState.value.isRecording || recorderState.value.isFinalizing) return
    if (connectionManager.hasIndependentPairSelection()) {
      verifyDualIndependence()
      return
    }
    coordinator.resetPhysicalIndependenceVerification()
    viewModelScope.launch {
      connectionManager.runSimultaneousStreamsExperiment(50)
    }
  }

  fun connectSecondAirPods(device: PairedDeviceInfo) {
    if (recorderState.value.isRecording || recorderState.value.isFinalizing) return
    if (!connectionManager.connectSecondPair(device)) {
      _statusBanner.value = "Seleziona due coppie di AirPods con indirizzi Bluetooth distinti."
    }
  }

  fun disconnectSecondAirPods() {
    if (!recorderState.value.isRecording && !recorderState.value.isFinalizing) {
      connectionManager.secondConnection.value?.disconnect()
    }
  }

  fun runThroughputBenchmark(targetHz: Int) {
    if (recorderState.value.isRecording || recorderState.value.isFinalizing) return
    connectionManager.runThroughputBenchmark(durationSec = 60, targetHz = targetHz)
  }

  fun verifyDualIndependence() {
    val ok = coordinator.markDualIndependenceVerifiedIfOverlapping()
    _statusBanner.value = if (ok) "Dual physical independence verified!" else "Dual verification needs active overlapping L+R motion."
  }

  fun resetDualIndependence() {
    coordinator.resetPhysicalIndependenceVerification()
  }

  fun selectProfile(profile: AcquisitionProfile) {
    _samplingConfig.update { SamplingConfig.forProfile(profile).copy(airPodsIncludeRaw = it.airPodsIncludeRaw) }
  }

  fun setAirPodsRawEnabled(enabled: Boolean) {
    _samplingConfig.update { it.copy(airPodsIncludeRaw = enabled) }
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
      if (connectionManager.benchmarkResult.value.running) {
        _statusBanner.value = "Attendi la conclusione della prova AirPods."
        return@launch
      }
      val res = sessionRecorder.startSession(
        sessionNameInput = _sessionNameDraft.value,
        samplingConfig = _samplingConfig.value,
        metadataDraft = _metadataDraft.value
      )
      res.onSuccess { sessionId ->
        val svcIntent = Intent(app, RecordingForegroundService::class.java).apply {
          action = RecordingForegroundService.ACTION_START
        }
        runCatching { ContextCompat.startForegroundService(app, svcIntent) }
          .onSuccess { _statusBanner.value = "Recording started: $sessionId" }
          .onFailure { error ->
            sessionRecorder.stopSession()
            _statusBanner.value = "Servizio di registrazione non avviato. ${error.message.orEmpty()}"
          }
      }.onFailure { err ->
        _statusBanner.value = "Failed to start recording: ${err.message}"
      }
    }
  }

  fun toggleLunchPause() {
    viewModelScope.launch {
      val pause = !recorderState.value.isPaused
      sessionRecorder.setLunchPaused(pause).onSuccess {
        _statusBanner.value = if (pause) "Pausa pranzo registrata" else "Acquisizione ripresa"
      }.onFailure { error -> _statusBanner.value = error.message }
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
    if (target != _calibrationTarget.value) calibrationEngine.resetWizard()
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
      val target = _calibrationTarget.value
      if (recorderState.value.isPaused || (target != CalibrationTarget.TORSO && !recorderState.value.isRecording)) {
        _statusBanner.value = "Avvia l’acquisizione prima di calibrare lo scarpone."
        return@launch
      }
      if (target == CalibrationTarget.TORSO && !androidSensorSource.isRunning.value) {
        androidSensorSource.start(_samplingConfig.value)
      }
      if (recorderState.value.isRecording) {
        sessionRecorder.addMarker(SessionMarkerType.CALIBRATION_START, _calibrationTarget.value.label)
      }
      calibrationEngine.beginWizard(target, SystemClock.elapsedRealtimeNanos())
    }
  }

  fun advanceCalibrationWizard() {
    val previousPhase = calibrationEngine.phase.value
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
    } else if (calibrationEngine.phase.value == previousPhase) {
      _statusBanner.value = "Dati insufficienti per questo passaggio. Ripeti il movimento o riavvia la calibrazione se hai cambiato sensore."
    }
  }

  fun runOfflineProtocolReplaySelfTest() {
    val dcFrame = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 2)
    val dcDecoded = RemoteHidDecoder.decodeAacpFrame(dcFrame, rawPacketIndex = 1L)
    val dcOk = dcDecoded is com.example.protocol.RemoteHidDecodeResult.Success &&
      dcDecoded.subPackets.firstOrNull()?.let { RemoteHidDecoder.parseDeviceConnect(it)?.serviceName == "devmotion6" } == true

    val reportFrame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(
      deviceId = 7,
      gyroXDpsRaw = 100,
      gravZMg = -1000
    )
    val reportDecoded = RemoteHidDecoder.decodeAacpFrame(reportFrame, rawPacketIndex = 2L)
    val fusedOk = if (reportDecoded is com.example.protocol.RemoteHidDecodeResult.Success) {
      val sub = reportDecoded.subPackets.firstOrNull()
      val sample = sub?.let {
        FusedMotionDecoder.decode(
          payload = it.payload,
          sessionId = "replay_self_test",
          sensorId = "replay_ap3",
          earbudSide = EarbudSide.LEFT,
          segmentId = 1,
          sampleIndex = 1,
          subPacketTimestampRaw = it.deviceTimestampRaw,
          hostMonotonicNs = SystemClock.elapsedRealtimeNanos(),
          hostUtcMs = System.currentTimeMillis(),
          rawPacketIndex = it.rawPacketIndex
        )
      }
      sample != null && kotlin.math.abs(sample.gyroXDps - 12.2f) < 0.05f && kotlin.math.abs(sample.gravityZG + 1.0f) < 0.01f
    } else false

    _replayResult.value = ReplaySelfTestResult(
      executed = true,
      deviceConnectParsed = dcOk,
      fusedDecodeValid = fusedOk,
      summary = if (dcOk && fusedOk) {
        "PASS: MousePods DeviceConnect XML plist & strict 58-byte devmotion6 decoder verified offline."
      } else {
        "FAIL: dcOk=$dcOk, fusedOk=$fusedOk"
      }
    )
  }

  fun exportSession(sessionId: String, includeCsv: Boolean = true) {
    viewModelScope.launch {
      _statusBanner.value = if (includeCsv) "Esporto CSV e ZIP" else "Esporto i dati binari"
      val res = sessionRepository.exportSession(sessionId, includeCsv)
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
      connectionManager.publishCoherentUiSnapshots()
      val diagDir = File(app.cacheDir, "diagnostics").apply { mkdirs() }
      val outFile = File(diagDir, "apex_ski_v23_diagnostics.txt")
      val td = transportDiagnostics.value
      val ad = aapDiagnostics.value
      val pipe = pipelineSnapshot.value
      val stage = connectionManager.diagnoseExactFailureStage()
      val bench = benchmarkResult.value
      val text = buildString {
        appendLine("APEX SKI ${com.example.BuildConfig.VERSION_NAME} — DIAGNOSTIC & PIPELINE BUNDLE")
        appendLine("IMU stream: ${connectionManager.imuStreamStatus.value}")
        appendLine("OperatingMode: ${operatingMode.value.name} | ConnSeg=${ad.connectionSegmentId} | SensorSeg=${ad.sensorSegmentId} | PrimarySwitches=${ad.primarySwitchCount}")
        appendLine("1. SOCKET & BUILD:")
        appendLine("   Android Build: ${td.androidBuildSummary.ifBlank { "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY})" }}")
        appendLine("   Transport: ${td.transportId} | API: ${td.apiMethodUsed}")
        appendLine("   Selected Constructor: ${td.selectedConstructorSignature}")
        appendLine("   Socket Type: ${td.socketTypeLabel} (code=${td.socketTypeCode}) | PSM: 0x${td.psm.toString(16)} | isConnected=${td.socketConnected} | State=${td.state}")
        appendLine("   Blocker: ${td.blocker} | Last Error: ${td.lastErrorMessage ?: "NONE"}")
        appendLine("2. NEGOTIATED MTU:")
        appendLine("   RX MTU (getMaxReceivePacketSize): ${td.negotiatedRxMtu ?: "--"} B (Required >= ${td.requiredRxMtu} B)")
        appendLine("   TX MTU (getMaxTransmitPacketSize): ${td.negotiatedTxMtu ?: "--"} B")
        appendLine("3. AACP INITIALIZATION & REASSEMBLY:")
        appendLine("   AAP State: ${aapState.value} | Primary Earbud: ${primarySide.value.label}")
        appendLine("   Handshake TX: ${ad.handshakeSentHex ?: "--"} | ACK RX: ${ad.handshakeAckReceived} (${ad.handshakeAckHex ?: "--"})")
        appendLine("   SetFeatures TX: ${ad.setFeaturesSentHex ?: "--"} | EnableNotif TX: ${ad.enableNotificationsSentHex ?: "--"}")
        appendLine("   ReassembledFrames=${ad.reassembledAacpFrames} (fragmented=${ad.fragmentedAacpFrames}, coalesced=${ad.coalescedAacpFrames}, resyncs=${ad.reassemblyResyncEvents})")
        appendLine("4. ACTIVE REMOTEHID SERVICES (${virtualDevices.value.size}):")
        virtualDevices.value.forEach { d ->
          val descSummary = d.parsedDescriptor?.let { p ->
            val l = p.defaultInputLayout
            val unitLbl = l?.fields?.firstOrNull { it.verifiedUnitLabel != null }?.verifiedUnitLabel ?: "RAW_INT"
            "fields=${l?.fields?.size ?: 0} verifiedUnits=${l?.hasVerifiedUnits ?: false} $unitLbl (${p.parseNotes})"
          } ?: "no_hid_desc"
          appendLine(
            "   id=${d.deviceId} rawId=${d.rawDeviceId} bit6=${d.rawSideBit} AccSvc=${d.accessoryService ?: d.serviceName} " +
              "Product=${d.product ?: "--"} LocID=${d.locationId ?: "--"} Side=${d.side.label} SideFlag=0x${d.headerSideFlag.toString(16)} " +
              "DescLen=${d.descriptorLength}B MaxRpt=${d.maxReportSize ?: "--"} Format=${d.descriptorFormat} | $descSummary"
          )
        }
        appendLine("   HISTORICAL SERVICE CATALOG (${historicalDevices.value.size} entries):")
        historicalDevices.value.forEach { d ->
          appendLine("   [conn=${d.connectionSegmentId} seg=${d.segmentId}] wire=${d.deviceId} raw=${d.rawDeviceId} svc=${d.accessoryService ?: d.serviceName} loc=${d.locationId} side=${d.side.label} (${d.descriptorFormat})")
        }
        if (ad.unrecognizedDescriptors.isNotEmpty()) {
          appendLine("   Unrecognized Descriptors:")
          ad.unrecognizedDescriptors.forEach { appendLine("     $it") }
        }
        appendLine("5. SETREPORT / GETREPORT:")
        appendLine("   Last SetReport Target=${ad.lastSetReportTarget ?: "--"} TX=${ad.lastSetReportTxHex ?: "--"}")
        appendLine("   Responses (${ad.setReportResponseCount}): ${ad.lastSetReportResponseHex ?: "--"} status=${ad.lastSetReportStatusByte ?: "--"}")
        appendLine("   Last GetReport TX=${ad.lastGetReportTxHex ?: "--"} Resp(${ad.getReportResponseCount}) VerifiedIntervalUs=${ad.lastGetReportVerifiedIntervalUs ?: "--"}")
        appendLine("6. 9-STAGE PIPELINE & LOSS ACCOUNTING:")
        appendLine("   S1 raw_socket_reads           = ${pipe.stage1RawSocketReads}")
        appendLine("   S2 raw_bytes_received         = ${pipe.stage2RawBytesReceived}")
        appendLine("   S3 reassembled_aacp_frames    = ${pipe.stage3ReassembledAacpFrames}")
        appendLine("   S4 remote_hid_input_reports   = ${pipe.stage4RemoteHidInputReports}")
        appendLine("   S5 valid_decoded_samples      = ${pipe.stage5ValidDecodedSamples}")
        appendLine("   S6 samples_dispatched         = ${pipe.stage6SamplesDispatched}")
        appendLine("   S7 recorder_queue_accepted    = ${pipe.stage7SamplesAcceptedByRecorderQueue}")
        appendLine("   S8 written_to_storage         = ${pipe.stage8SamplesWrittenToStorage} (${pipe.storageBytesWritten} B)")
        appendLine("   S9 delivered_to_ui            = ${pipe.stage9SamplesDeliveredToUi}")
        appendLine("   Overflows=${pipe.recorderQueueOverflows} | UI_Drops=${pipe.uiTelemetryDrops} | ParserErr=${pipe.parserErrors} | Duplicates=${pipe.duplicateReports} | Stale=${pipe.staleEvents} | Reconnects=${pipe.reconnectCount}")
        appendLine("   Throughput: ${String.format(Locale.US, "%.1f", pipe.recordingThroughputSamplesPerSec)} samples/s | ${String.format(Locale.US, "%.1f", pipe.recordingThroughputBytesPerSec)} B/s")
        appendLine("   Host Arrival Intervals: actualHz=${String.format(Locale.US, "%.2f", pipe.hostArrivalIntervals.actualHz)} mean=${String.format(Locale.US, "%.2f", pipe.hostArrivalIntervals.meanMs)}ms median=${String.format(Locale.US, "%.2f", pipe.hostArrivalIntervals.medianMs)}ms p95=${String.format(Locale.US, "%.2f", pipe.hostArrivalIntervals.p95Ms)}ms p99=${String.format(Locale.US, "%.2f", pipe.hostArrivalIntervals.p99Ms)}ms max=${String.format(Locale.US, "%.2f", pipe.hostArrivalIntervals.maxMs)}ms")
        appendLine("   Device Timestamp Intervals: actualHz=${String.format(Locale.US, "%.2f", pipe.deviceTimestampIntervals.actualHz)} mean=${String.format(Locale.US, "%.2f", pipe.deviceTimestampIntervals.meanMs)}ms median=${String.format(Locale.US, "%.2f", pipe.deviceTimestampIntervals.medianMs)}ms p95=${String.format(Locale.US, "%.2f", pipe.deviceTimestampIntervals.p95Ms)}ms p99=${String.format(Locale.US, "%.2f", pipe.deviceTimestampIntervals.p99Ms)}ms max=${String.format(Locale.US, "%.2f", pipe.deviceTimestampIntervals.maxMs)}ms")
        val ca = pipe.counterAnalysis
        appendLine("   Empirical Counter Step: nominalStep=${ca.nominalStepObserved ?: "--"} transitions=${ca.totalTransitions} discontinuities=${ca.discontinuityCount} wraps=${ca.wrapCount} dupCounters=${ca.duplicateCounterCount} histogram=${ca.stepHistogram}")
        if (pipe.overflowBySource.isNotEmpty()) {
          appendLine("   Queue Overflows by Source:")
          pipe.overflowBySource.values.forEach { ov ->
            appendLine("     ${ov.source}: count=${ov.overflowCount} pktRange=[${ov.firstMissedRawPacketIndex}..${ov.lastMissedRawPacketIndex}] sampleRange=[${ov.firstMissedSampleIndex}..${ov.lastMissedSampleIndex}]")
          }
        }
        appendLine("7. STREAM STATES & FREQUENCIES:")
        appendLine("   LEFT    [${leftStatus.value.label}]: hz=${String.format(Locale.US, "%.2f", leftStats.value.actualHz)} samples=${leftStats.value.sampleCount}")
        appendLine("   RIGHT   [${rightStatus.value.label}]: hz=${String.format(Locale.US, "%.2f", rightStats.value.actualHz)} samples=${rightStats.value.sampleCount}")
        appendLine("   UNKNOWN [${unknownStatus.value.label}]: hz=${String.format(Locale.US, "%.2f", unknownStats.value.actualHz)} samples=${unknownStats.value.sampleCount}")
        appendLine("   RAW_ACC: hz=${String.format(Locale.US, "%.2f", rawAccelStats.value.actualHz)} samples=${rawAccelStats.value.sampleCount} | RAW_GYRO: hz=${String.format(Locale.US, "%.2f", rawGyroStats.value.actualHz)} samples=${rawGyroStats.value.sampleCount}")
        appendLine("   Dual Independence: ${dualIndependenceNote.value}")
        appendLine("8. BENCHMARK / EXPERIMENT:")
        appendLine("   Experiment: ${experimentSummary.value}")
        appendLine("   Benchmark: ${bench.summary}")
        appendLine("9. FIRST 10 RAW INPUT REPORTS:")
        ad.firstTenRawInputReports.forEach { r ->
          appendLine("   #${r.sequenceIndex} pkt=${r.rawPacketIndex}.${r.subPacketIndex} mono=${r.monotonicNs} dev=${r.deviceId}(raw=${r.rawDeviceId},bit6=${r.rawSideBit}) side=${r.sideLabel}(${r.identitySource}) rpt=${r.reportId} len=${r.payloadLength}B hex=${r.payloadHex}")
        }
        appendLine("10. DECODER ERRORS (${decoderErrors.value}):")
        ad.recentDecoderErrors.forEach { appendLine("   $it") }
        appendLine("11. EXACT STAGE: ${stage.name} (${stage.label})")
        appendLine("--- Probe History ---")
        td.probeHistory.forEach { appendLine(it) }
        appendLine("--- Recent TX/RX Packets (${packetMonitor.value.size}) ---")
        packetMonitor.value.reversed().take(40).forEach { p ->
          appendLine("#${p.index} [${p.direction.name}] mono=${p.monotonicNs} len=${p.length}B (${p.summary}) hex=${p.fullHex}")
        }
        appendLine("--- Protocol Log (newest 80) ---")
        protocolLogs.value.takeLast(80).forEach { appendLine(it) }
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
        "Export Apex Ski v2.3 Diagnostics"
      ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
      app.startActivity(shareIntent)
    }
  }

  fun dismissBanner() {
    _statusBanner.value = null
  }

  private fun appendVec(ring: ArrayDeque<TimestampedVecPoint>, pt: TimestampedVecPoint) {
    if (ring.size >= MAX_RING_POINTS) ring.removeFirst()
    ring.addLast(pt)
  }

  private fun trimVec(ring: ArrayDeque<TimestampedVecPoint>, minMonoNs: Long) {
    while (ring.isNotEmpty() && ring.first().hostMonoNs < minMonoNs) {
      ring.removeFirst()
    }
  }

  private fun quaternionToEulerDeg(qw: Float, qx: Float, qy: Float, qz: Float): FloatArray {
    val sinrCosp = 2.0 * (qw * qx + qy * qz)
    val cosrCosp = 1.0 - 2.0 * (qx * qx + qy * qy)
    val roll = Math.toDegrees(atan2(sinrCosp, cosrCosp)).toFloat()

    val sinp = 2.0 * (qw * qy - qz * qx)
    val pitch = if (kotlin.math.abs(sinp) >= 1.0) {
      Math.toDegrees(kotlin.math.sign(sinp) * (Math.PI / 2.0)).toFloat()
    } else {
      Math.toDegrees(asin(sinp)).toFloat()
    }

    val sinyCosp = 2.0 * (qw * qz + qx * qy)
    val cosyCosp = 1.0 - 2.0 * (qy * qy + qz * qz)
    val yaw = Math.toDegrees(atan2(sinyCosp, cosyCosp)).toFloat()
    return floatArrayOf(roll, pitch, yaw)
  }
}
