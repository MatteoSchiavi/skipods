package com.example.recording

import android.content.Context
import android.hardware.Sensor
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import com.example.BuildConfig
import com.example.bluetooth.AirPodsConnectionManager
import com.example.bluetooth.ImuStreamStatus
import com.example.bluetooth.PacketDirection
import com.example.bluetooth.TimestampedPacket
import com.example.bluetooth.TransportConnectionState
import com.example.diagnostics.UsbDiagnostics
import com.example.calibration.CalibrationEngine
import com.example.protocol.AacpFrameReassembler
import com.example.protocol.EarbudSide
import com.example.sensors.AcquisitionPipelineMetrics
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AirPodsRawSample
import com.example.sensors.AndroidSensorDescriptor
import com.example.sensors.AndroidSensorSample
import com.example.sensors.CircularIntervalTracker
import com.example.sensors.DualSensorCoordinator
import com.example.sensors.DualAcquisitionMode
import com.example.sensors.AirPodsSensorEpoch
import com.example.sensors.DualAirPodsEpochs
import com.example.sensors.FusedSampleContinuity
import com.example.sensors.OperatingMode
import com.example.sensors.SamplingConfig
import com.example.storage.ExportManager
import com.example.storage.JsonSerializer
import com.example.storage.SessionRepository
import com.example.storage.writeSessionText
import com.example.synchronization.ClockAnchor
import com.example.synchronization.ClockAnchorManager
import com.example.synchronization.ClockAnchorReason
import com.example.synchronization.ClockDriftEstimator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.IOException
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class RecorderLiveState(
  val isRecording: Boolean = false,
  val activeSessionId: String? = null,
  val sessionName: String = "",
  val durationMs: Long = 0L,
  val phoneSamplesWritten: Long = 0L,
  val airPodSamplesWritten: Long = 0L,
  val rawPacketsWritten: Long = 0L,
  val markerCount: Int = 0,
  val queueDepth: Int = 0,
  val queueCapacity: Int = SessionRecorder.QUEUE_CAPACITY,
  val queueOverflows: Long = 0L,
  val storageUsedBytes: Long = 0L,
  val availableStorageBytes: Long = 0L,
  val isFinalizing: Boolean = false,
  val isPaused: Boolean = false,
  val expectsAirPods: Boolean = false,
  val expectedAirPodSides: Set<EarbudSide> = emptySet(),
  val lastPhoneWriteNs: Long = 0L,
  val lastAirPodWriteNs: Long = 0L,
  val lastLeftWriteNs: Long = 0L,
  val lastRightWriteNs: Long = 0L,
  val recordingError: String? = null,
  val recentEvents: List<SessionEvent> = emptyList()
)

private data class WrittenStreamKey(
  val name: String,
  val timestampBasis: String,
  val sensorId: String? = null,
  val connectionSegmentId: Int? = null,
  val segmentId: Int? = null
)

private class WrittenStream(val requestedHz: Double) {
  val intervals = CircularIntervalTracker(expectedIntervalMs = 1000.0 / requestedHz.coerceAtLeast(1.0))
  var count = 0L
    private set
  var timestampCount = 0L
    private set
  var continuity: FusedSampleContinuity? = null
    private set
  var firstTimedArrivalNs = Long.MAX_VALUE
    private set
  var lastTimedArrivalNs = Long.MIN_VALUE
    private set

  fun record(timestampNs: Long?, fused: AirPodsFusedSample?, timedArrivalNs: Long?) {
    count++
    if (timestampNs != null && timestampNs > 0) {
      timestampCount++
      intervals.record(timestampNs)
    }
    if (fused != null) {
      val tracker = continuity ?: FusedSampleContinuity(requestedHz).also { continuity = it }
      tracker.observe(timestampNs, fused.sampleCounter)
    }
    if (timedArrivalNs != null) {
      firstTimedArrivalNs = minOf(firstTimedArrivalNs, timedArrivalNs)
      lastTimedArrivalNs = maxOf(lastTimedArrivalNs, timedArrivalNs)
    }
  }
}

private sealed class RecordItem {
  data class PhoneSample(val s: AndroidSensorSample) : RecordItem()
  data class FusedSample(val s: AirPodsFusedSample) : RecordItem()
  data class RawSample(val s: AirPodsRawSample) : RecordItem()
  data class Packet(val p: TimestampedPacket) : RecordItem()
  data class Reassembled(val f: AacpFrameReassembler.ReassembledFrame, val connectionSegment: Int) : RecordItem()
  data class Marker(val e: SessionEvent) : RecordItem()
  data class Anchor(val a: ClockAnchor) : RecordItem()
  data class Battery(val b: BatteryHealthSample) : RecordItem()
}

class SessionRecorder(
  private val context: Context,
  private val coordinator: DualSensorCoordinator,
  private val connectionManager: AirPodsConnectionManager,
  private val calibrationEngine: CalibrationEngine,
  private val clockAnchorManager: ClockAnchorManager,
  private val sessionRepository: SessionRepository,
  private val exportManager: ExportManager
) {
  companion object {
    const val QUEUE_CAPACITY = 16384
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val writerDispatcher = Executors.newSingleThreadExecutor { r ->
    Thread(r, "ApexSkiDiskWriter")
  }.asCoroutineDispatcher()

  private val _state = MutableStateFlow(RecorderLiveState())
  val state: StateFlow<RecorderLiveState> = _state.asStateFlow()

  private val lifecycleMutex = Mutex()
  private val ingressLock = Any()
  private var queue: Channel<RecordItem>? = null
  private var closingQueue: Channel<RecordItem>? = null
  private val sessionMetrics = AcquisitionPipelineMetrics()
  private val writtenStreams = linkedMapOf<WrittenStreamKey, WrittenStream>()
  private val signalObservationCounts = linkedMapOf<String, Long>()
  private val firstWrittenRxIndices = mutableMapOf<Int, Long>()
  private var framesWithPreSessionBytes = 0L
  private var prerollChunks = 0
  private var pendingBytesAtStop = 0
  private var decoderErrorsAtStart = 0L
  @Volatile private var capturePaused = false
  private val queueSizeApprox = AtomicInteger(0)
  private val overflowCount = AtomicLong(0)
  private val overflowReported = AtomicLong(0)

  private var writerJob: Deferred<Unit>? = null
  private var tickerJob: Job? = null

  private var activeDir: File? = null
  private var activeMeta: SessionMetadata? = null
  private var activeDiagnostics: UsbDiagnostics.SessionCapture? = null
  private var startMonotonicNs: Long = 0L

  private val driftEstimators = mutableMapOf<WrittenStreamKey, ClockDriftEstimator>()
  private val verifiedDualSegments = mutableSetOf<DualAirPodsEpochs>()
  private val phoneCount = AtomicLong(0)
  private val airPodCount = AtomicLong(0)
  private val packetCount = AtomicLong(0)
  private val markerCount = AtomicInteger(0)
  private val lastPhoneAccelWriteNs = AtomicLong(0)
  private val lastPhoneGyroWriteNs = AtomicLong(0)
  private val lastAirPodWriteNs = AtomicLong(0)
  private val lastLeftWriteNs = AtomicLong(0)
  private val lastRightWriteNs = AtomicLong(0)

  fun setOperatingMode(mode: OperatingMode): Boolean {
    if (!lifecycleMutex.tryLock()) return false
    try {
      if (activeDir != null) return false
      connectionManager.setOperatingMode(mode)
      return true
    } finally {
      lifecycleMutex.unlock()
    }
  }

  suspend fun startSession(
    sessionNameInput: String,
    samplingConfig: SamplingConfig,
    metadataDraft: SessionMetadata? = null
  ): Result<String> = withContext(Dispatchers.IO + NonCancellable) {
    lifecycleMutex.withLock { startLocked(sessionNameInput, samplingConfig, metadataDraft) }
  }

  private suspend fun startLocked(
    sessionNameInput: String,
    samplingConfig: SamplingConfig,
    metadataDraft: SessionMetadata?
  ): Result<String> {
    if (activeDir != null) return Result.failure(IllegalStateException("Recording already active"))
    _state.value = RecorderLiveState()
    return runCatching {
      // Stop any preview listener before attaching the recorder.
      coordinator.androidSensorSource.stop()
      sessionRepository.scanAndRecoverInterruptedSessions()
      clockAnchorManager.reset()
      val (anchor, _) = clockAnchorManager.recordAnchor(
        connectionManager.deviceRegistry.currentSegmentId(), ClockAnchorReason.SESSION_START
      )
      val utcNow = anchor.utcMs
      val monoNow = anchor.monotonicBeforeNs + (anchor.monotonicAfterNs - anchor.monotonicBeforeNs) / 2
      val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(utcNow))
      val shortUuid = UUID.randomUUID().toString().take(8)
      val sessionId = "session_${stamp}_$shortUuid"
      val dir = File(sessionRepository.sessionsRoot, sessionId).apply { mkdirs() }
      File(dir, "active_session.lock").writeText("$utcNow\n$monoNow\n")

      val opMode = connectionManager.operatingMode.value
      val cleanName = sessionNameInput.trim().ifBlank { "Ski Run $stamp" }
      val meta = (metadataDraft ?: SessionMetadata(
        sessionId = sessionId,
        sessionName = cleanName,
        startUtcMs = utcNow,
        startMonotonicNs = monoNow,
        phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}",
        androidRelease = Build.VERSION.RELEASE ?: "unknown",
        androidBuild = Build.DISPLAY ?: "unknown",
        appVersion = BuildConfig.VERSION_NAME,
        acquisitionProfile = samplingConfig.profile,
        operatingMode = opMode,
        samplingConfig = samplingConfig,
        dualMode = coordinator.currentDualMode()
      )).copy(
        sessionId = sessionId,
        sessionName = cleanName,
        startUtcMs = utcNow,
        startMonotonicNs = monoNow,
        appVersion = BuildConfig.VERSION_NAME,
        acquisitionProfile = samplingConfig.profile,
        operatingMode = opMode,
        samplingConfig = samplingConfig,
        dualMode = coordinator.currentDualMode()
      )

      activeDir = dir
      activeMeta = meta
      File(dir, "metadata.json").writeSessionText(JsonSerializer.sessionMetadataToJson(meta))
      startMonotonicNs = monoNow

      phoneCount.set(0)
      airPodCount.set(0)
      packetCount.set(0)
      markerCount.set(0)
      queueSizeApprox.set(0)
      overflowCount.set(0)
      overflowReported.set(0)
      driftEstimators.clear()
      verifiedDualSegments.clear()
      writtenStreams.clear()
      signalObservationCounts.clear()
      capturePaused = false
      lastPhoneAccelWriteNs.set(0)
      lastPhoneGyroWriteNs.set(0)
      lastAirPodWriteNs.set(0)
      lastLeftWriteNs.set(0)
      lastRightWriteNs.set(0)
      firstWrittenRxIndices.clear()
      framesWithPreSessionBytes = 0
      pendingBytesAtStop = 0
      sessionMetrics.resetAll(monoNow)

      val ch = Channel<RecordItem>(QUEUE_CAPACITY)
      val writerReady = CompletableDeferred<Unit>()
      startWriterLoop(dir, ch, samplingConfig, writerReady)
      writerReady.await()
      activeDiagnostics = UsbDiagnostics.beginSession(dir)

      connectionManager.betweenPackets {
        synchronized(ingressLock) {
          UsbDiagnostics.record("session_source_snapshot") {
            val transport = connectionManager.transportDiagnostics.value
            mapOf(
              "session_id" to sessionId, "operating_mode" to opMode.name,
              "packet_detail" to if (opMode == OperatingMode.SKI_ENDURANCE) "binary_with_anomalies_in_journal" else "full",
              "transport_state" to transport.state.name, "rx_mtu" to transport.negotiatedRxMtu,
              "tx_mtu" to transport.negotiatedTxMtu, "imu" to connectionManager.imuStreamStatus.value.name,
              "primary" to connectionManager.aapSession.primarySide.value.name,
              "second_connection_segment" to connectionManager.secondConnection.value?.deviceRegistry?.currentSegmentId(),
              "connection_segment" to connectionManager.deviceRegistry.currentSegmentId(),
              "sensor_segment" to connectionManager.deviceRegistry.currentSensorSegmentId(),
              "airpods_target_hz" to samplingConfig.airPodsTargetHz,
              "airpods_include_raw" to samplingConfig.airPodsIncludeRaw
            )
          }
          decoderErrorsAtStart = connectionManager.aapSession.totalDecoderErrors
          queue = ch
          enqueueControlOrRaw(RecordItem.Anchor(anchor), "clock_anchor", null, null)
          enqueueMarker(SessionEvent(
            utcNow, monoNow, SessionMarkerType.SESSION_START, anchor.segmentId,
            "Profile=${samplingConfig.profile.name},Mode=${opMode.name}"
          ))
          val preroll = connectionManager.capturePreroll()
          prerollChunks = preroll.size
          for (packet in preroll) enqueueControlOrRaw(RecordItem.Packet(packet), "bt_preroll_packet", packet.packetIndex, null)
          coordinator.activeSessionId = sessionId
          connectionManager.onRawPacketForRecorder = { p ->
            enqueueControlOrRaw(RecordItem.Packet(p), "bt_raw_packet", p.packetIndex, null)
          }
          connectionManager.onReassembledFrameForRecorder = { f, connection ->
            enqueueControlOrRaw(RecordItem.Reassembled(f, connection), "aacp_reassembled_frame", f.lastPacketIndex, null)
          }
          coordinator.onFusedForRecorder = { sample ->
            if (!capturePaused) enqueueSample(
              RecordItem.FusedSample(sample), "airpods_fused_${sample.earbudSide.label}",
              sample.rawPacketIndex, sample.sampleIndex
            )
          }
          coordinator.onRawForRecorder = { sample ->
            if (!capturePaused) enqueueSample(
              RecordItem.RawSample(sample), "airpods_raw_${sample.streamKind}_${sample.earbudSide.label}",
              sample.rawPacketIndex, sample.sampleIndex
            )
          }
          coordinator.androidSensorSource.onSampleForRecorder = { sample, index ->
            synchronized(ingressLock) {
              if (!capturePaused && queue === ch && sample.eventTimestampNs >= monoNow) {
                enqueueSample(RecordItem.PhoneSample(sample), "phone_sensor_${sample.sensorType}", null, index)
              }
            }
          }
        }
      }

      _state.update { state ->
        state.copy(
          isRecording = state.recordingError == null,
          activeSessionId = sessionId,
          sessionName = cleanName,
          expectsAirPods = connectionManager.hasConnectedAirPods() || connectionManager.hasIndependentPairSelection(),
          expectedAirPodSides = expectedAirPodSides(),
          availableStorageBytes = queryAvailableStorageBytes(dir)
        )
      }
      coordinator.androidSensorSource.start(samplingConfig)
      check(_state.value.recordingError == null) { _state.value.recordingError.orEmpty() }
      connectionManager.applyRecordingImuRate(samplingConfig.airPodsTargetHz, samplingConfig.airPodsIncludeRaw)

      // Live UI telemetry ticker (1 Hz)
      tickerJob = scope.launch {
        var previousConnection = connectionManager.transportDiagnostics.value.state
        var previousSegment = connectionManager.deviceRegistry.currentSegmentId()
        var previousPrimary = connectionManager.aapSession.primarySide.value
        var previousImu = connectionManager.imuStreamStatus.value
        while (isActive) {
          val nowNs = SystemClock.elapsedRealtimeNanos()
          val durMs = (nowNs - startMonotonicNs) / 1_000_000L
          val dirSize = dir.listFiles()?.sumOf { it.length() } ?: 0L
          val connection = connectionManager.transportDiagnostics.value.state
          val segment = connectionManager.deviceRegistry.currentSegmentId()
          val primary = connectionManager.aapSession.primarySide.value
          val imu = connectionManager.imuStreamStatus.value
          val verifiedDual = coordinator.verifiedDualEpochs()
          verifiedDual?.let { verifiedDualSegments.add(it) }
          if (connection != previousConnection || segment != previousSegment) {
            val marker = when {
              connection == TransportConnectionState.CONNECTED -> SessionMarkerType.SOURCE_CONNECTED
              previousConnection == TransportConnectionState.CONNECTED -> SessionMarkerType.SOURCE_DISCONNECTED
              else -> null
            }
            marker?.let { addMarker(it, "AirPods connection_segment=$segment, state=$connection") }
            if (marker != null) recordClockAnchor(ClockAnchorReason.SOURCE_CHANGE)
            previousConnection = connection
            previousSegment = segment
          }
          if (primary != previousPrimary) {
            addMarker(SessionMarkerType.PRIMARY_CHANGED, "${previousPrimary.label} -> ${primary.label}")
            previousPrimary = primary
          }
          if (imu == ImuStreamStatus.STALE && previousImu != ImuStreamStatus.STALE) {
            addMarker(SessionMarkerType.STREAM_GAP, "AirPods connection_segment=$segment, primary=${primary.label}")
          }
          previousImu = imu
          _state.update { state -> state.copy(
            activeSessionId = sessionId,
            sessionName = cleanName,
            durationMs = durMs,
            phoneSamplesWritten = phoneCount.get(),
            airPodSamplesWritten = airPodCount.get(),
            rawPacketsWritten = packetCount.get(),
            expectsAirPods = state.expectsAirPods || connectionManager.hasConnectedAirPods(),
            expectedAirPodSides = expectedAirPodSides(),
            lastPhoneWriteNs = minOf(lastPhoneAccelWriteNs.get(), lastPhoneGyroWriteNs.get()),
            lastAirPodWriteNs = lastAirPodWriteNs.get(),
            lastLeftWriteNs = lastLeftWriteNs.get(),
            lastRightWriteNs = lastRightWriteNs.get(),
            markerCount = markerCount.get(),
            queueDepth = queueSizeApprox.get().coerceAtLeast(0),
            queueOverflows = overflowCount.get(),
            storageUsedBytes = dirSize,
            availableStorageBytes = queryAvailableStorageBytes(dir)
          ) }
          delay(1000L)
        }
      }

      sessionId
    }.onFailure { error ->
      cleanupSession(error)
    }
  }

  fun addMarker(type: SessionMarkerType, notes: String = ""): Unit = synchronized(ingressLock) {
    if (!_state.value.isRecording || type == SessionMarkerType.SESSION_START ||
      type == SessionMarkerType.SESSION_END) return@synchronized
    enqueueMarker(SessionEvent(
      System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos(),
      type, connectionManager.deviceRegistry.currentSegmentId(), notes.trim()
    ))
    if (type == SessionMarkerType.REMOUNT) recordClockAnchor(ClockAnchorReason.SOURCE_CHANGE)
  }

  private fun enqueueMarker(event: SessionEvent) {
    if (enqueueControlOrRaw(RecordItem.Marker(event), "marker", null, null)) {
      markerCount.incrementAndGet()
      _state.update { state ->
        state.copy(markerCount = markerCount.get(), recentEvents = (listOf(event) + state.recentEvents).take(25))
      }
    }
  }

  fun recordClockAnchor(reason: ClockAnchorReason): Unit = synchronized(ingressLock) {
    if (!_state.value.isRecording) return@synchronized
    val seg = connectionManager.deviceRegistry.currentSegmentId()
    val (anchor, jumpMs) = clockAnchorManager.recordAnchor(seg, reason)
    enqueueControlOrRaw(RecordItem.Anchor(anchor), "clock_anchor", null, null)
    if (jumpMs != null) {
      addMarker(SessionMarkerType.CLOCK_JUMP, "Detected UTC jump ${jumpMs}ms")
    }
  }

  fun recordBatteryHealth(sample: BatteryHealthSample): Unit = synchronized(ingressLock) {
    if (!_state.value.isRecording) return@synchronized
    enqueueControlOrRaw(RecordItem.Battery(sample), "battery_health", null, null)
  }

  suspend fun stopSession(): Result<String?> = withContext(Dispatchers.IO + NonCancellable) {
    lifecycleMutex.withLock { stopLocked() }
  }

  suspend fun setLunchPaused(paused: Boolean): Result<Unit> = withContext(Dispatchers.IO + NonCancellable) {
    lifecycleMutex.withLock {
      runCatching {
        val metadata = checkNotNull(activeMeta) { "Avvia prima una registrazione" }
        if (capturePaused == paused) return@runCatching
        if (paused) {
          val drained = coordinator.androidSensorSource.flushHardwareFifo()
          coordinator.androidSensorSource.stop()
          connectionManager.betweenPackets { capturePaused = true }
          addMarker(SessionMarkerType.LUNCH_PAUSE, "phone_fifo_drained=$drained")
          recordClockAnchor(ClockAnchorReason.PAUSE)
          _state.update { it.copy(isPaused = true) }
          connectionManager.stopImuStream()
        } else {
          lastPhoneAccelWriteNs.set(0)
          lastPhoneGyroWriteNs.set(0)
          lastAirPodWriteNs.set(0)
          lastLeftWriteNs.set(0)
          lastRightWriteNs.set(0)
          addMarker(SessionMarkerType.LUNCH_RESUME)
          recordClockAnchor(ClockAnchorReason.RESUME)
          connectionManager.betweenPackets { capturePaused = false }
          try {
            coordinator.androidSensorSource.start(metadata.samplingConfig)
          } catch (error: Exception) {
            connectionManager.betweenPackets { capturePaused = true }
            addMarker(SessionMarkerType.LUNCH_PAUSE, "Ripresa telefono fallita")
            throw error
          }
          _state.update { it.copy(isPaused = false, lastPhoneWriteNs = 0, lastAirPodWriteNs = 0, lastLeftWriteNs = 0, lastRightWriteNs = 0) }
          if (_state.value.expectsAirPods) connectionManager.applyRecordingImuRate(
            metadata.samplingConfig.airPodsTargetHz, metadata.samplingConfig.airPodsIncludeRaw
          )
        }
        Unit
      }
    }
  }

  private suspend fun stopLocked(): Result<String?> {
    val dir = activeDir ?: return Result.success(null)
    val meta = activeMeta
    _state.update { it.copy(isFinalizing = true) }

    return runCatching {
      val fifoDrained = coordinator.androidSensorSource.flushHardwareFifo()
      coordinator.androidSensorSource.stop()
      var sessionDecoderErrors = 0L
      val (anchor, endMono, ch) = connectionManager.betweenPackets {
        synchronized(ingressLock) {
          val (anchor, _) = clockAnchorManager.recordAnchor(
            connectionManager.deviceRegistry.currentSegmentId(), ClockAnchorReason.SESSION_END
          )
          val endMono = anchor.monotonicBeforeNs + (anchor.monotonicAfterNs - anchor.monotonicBeforeNs) / 2
          val ch = detachIngress()
          pendingBytesAtStop = connectionManager.pendingReassemblyBytes()
          sessionDecoderErrors = connectionManager.aapSession.totalDecoderErrors - decoderErrorsAtStart
          ch?.let { closingQueue = it }
          _state.update { it.copy(isRecording = false) }
          Triple(anchor, endMono, ch)
        }
      }
      val endUtc = anchor.utcMs
      // Ingress is closed. Suspending sends let boundary records survive a full queue.
      ch?.send(RecordItem.Anchor(anchor))
      ch?.send(RecordItem.Marker(SessionEvent(
        endUtc, endMono, SessionMarkerType.SESSION_END, anchor.segmentId, ""
      )))
      ch?.close()
      writerJob?.await()
      tickerJob?.cancelAndJoin()
      UsbDiagnostics.finishSession(dir, activeDiagnostics)
      activeDiagnostics = null
      coordinator.verifiedDualEpochs()?.let { verifiedDualSegments.add(it) }

      connectionManager.publishCoherentUiSnapshots()

      if (meta != null) {
        val finalMeta = meta.copy(
          endUtcMs = endUtc,
          endMonotonicNs = endMono,
          dualMode = recordedAirPodMode()
        )
        File(dir, "metadata.json").writeSessionText(JsonSerializer.sessionMetadataToJson(finalMeta))
      }

      val inventory = coordinator.androidSensorSource.inventory.value
      File(dir, "sensor_inventory.json").writeText(JsonSerializer.sensorInventoryToJson(inventory))

      calibrationEngine.torsoProfile.value?.let {
        File(dir, "calibration_torso.json").writeText(JsonSerializer.calibrationProfileToJson(it))
      }
      calibrationEngine.leftProfile.value?.let {
        File(dir, "calibration_left.json").writeText(JsonSerializer.calibrationProfileToJson(it))
      }
      calibrationEngine.rightProfile.value?.let {
        File(dir, "calibration_right.json").writeText(JsonSerializer.calibrationProfileToJson(it))
      }
      val calibrationSamples = calibrationEngine.snapshotRawCalibrationSamples()
      if (calibrationSamples.isNotEmpty()) {
        CalibrationBinaryWriter(File(dir, "calibration_samples.bin")).use { w ->
          w.writeAll(calibrationSamples)
        }
      }

      val logs = connectionManager.protocolLogs.value
      File(dir, "protocol_log.txt").writeText(logs.joinToString("\n"))

      val durationMs = ((endMono - startMonotonicNs) / 1_000_000L).coerceAtLeast(0L)
      val statsList = writtenStreams.map { (key, stream) ->
        stream.intervals.snapshotHealth(
          streamName = key.name,
          requestedHz = stream.requestedHz,
          isAvailable = true,
          isActive = true,
          uptimeMs = 0L
        ).copy(
          sampleCount = stream.count, sensorId = key.sensorId,
          connectionSegmentId = key.connectionSegmentId, segmentId = key.segmentId,
          timestampCount = stream.timestampCount, timestampBasis = key.timestampBasis,
          deviceCounterConfirmedGapCount = stream.continuity?.gapCount,
          estimatedMissingSensorSlots = stream.continuity?.missingSlots
        )
      }
      val missingList = buildList {
        val state = _state.value
        for (side in state.expectedAirPodSides) {
          val prefix = "imu_${side.label.lowercase(Locale.ROOT)}_"
          if (statsList.none { it.streamName.startsWith(prefix) }) add("$prefix (no samples written)")
        }
        if (state.expectsAirPods && state.expectedAirPodSides.isEmpty() &&
          statsList.none { it.streamName.startsWith("imu_") && it.streamName.endsWith("_fused") }) {
          add("airpods_fused (no samples written)")
        }
        if (state.expectsAirPods && meta?.samplingConfig?.airPodsIncludeRaw == true) {
          for (kind in listOf("accel", "gyro")) {
            if (state.expectedAirPodSides.isEmpty()) {
              if (statsList.none { it.streamName.endsWith("_raw_$kind") }) add("airpods_raw_$kind (no samples written)")
            } else {
              for (side in state.expectedAirPodSides) {
                val stream = "imu_${side.label.lowercase(Locale.ROOT)}_raw_$kind"
                if (statsList.none { it.streamName == stream }) add("$stream (no samples written)")
              }
            }
          }
        }
        inventory.filter { !it.available }.forEach { add("${it.stringType} (hardware unavailable)") }
        inventory.filter { it.available && it.requestedHz > 0 }.forEach { sensor ->
          val filename = AndroidSensorDescriptor.csvFileNameForType(sensor.sensorType)
          if (statsList.none { it.streamName == filename }) add("${sensor.stringType} (no samples written)")
        }
      }
      val pipelineSnap = sessionMetrics.snapshot(endMono)
      File(dir, "quality_report.json").writeText(
        JsonSerializer.qualityReportToJson(
          sessionId = dir.name,
          durationMs = durationMs,
          queueOverflows = overflowCount.get(),
          decoderErrors = sessionDecoderErrors,
          streamStats = statsList,
          syncEstimates = driftEstimators.values.map { it.currentEstimate() },
          missingStreamsDocumented = missingList,
          operatingMode = meta?.operatingMode ?: connectionManager.operatingMode.value,
          pipelineMetrics = pipelineSnap,
          framesWithPreSessionBytes = framesWithPreSessionBytes,
          phoneFifoDrained = fifoDrained,
          rawPacketsWritten = packetCount.get(),
          prerollChunks = prerollChunks,
          pendingBytesAtStop = pendingBytesAtStop,
          signalObservationCounts = signalObservationCounts
        )
      )

      exportManager.writeManifest(dir)
      check(File(dir, "active_session.lock").delete()) { "Impossibile chiudere il registro di sessione" }

      dir.name
    }.also { result ->
      cleanupSession(result.exceptionOrNull(), chAlreadyClosed = result.isSuccess)
    }
  }

  // Called with both the dispatch and ingress locks held.
  private fun detachIngress(): Channel<RecordItem>? {
    coordinator.androidSensorSource.onSampleForRecorder = null
    coordinator.onFusedForRecorder = null
    coordinator.onRawForRecorder = null
    coordinator.activeSessionId = "unassigned"
    connectionManager.onRawPacketForRecorder = null
    connectionManager.onReassembledFrameForRecorder = null
    return queue.also { queue = null }
  }

  private suspend fun cleanupSession(error: Throwable?, chAlreadyClosed: Boolean = false) {
    if (!chAlreadyClosed) {
      connectionManager.betweenPackets {
        synchronized(ingressLock) { detachIngress()?.close() }
      }
      closingQueue?.close()
      writerJob?.cancelAndJoin()
      runCatching { coordinator.androidSensorSource.stop() }
      val dir = activeDir
      if (dir != null) {
        activeDiagnostics?.let { UsbDiagnostics.finishSession(dir, it, interrupted = true) }
        runCatching { sessionRepository.markInterrupted(dir) }
      }
    }
    tickerJob?.cancelAndJoin()
    connectionManager.finishRecordingRaw()
    closingQueue = null
    writerJob = null
    tickerJob = null
    activeDir = null
    activeMeta = null
    activeDiagnostics = null
    _state.value = RecorderLiveState(recordingError = error?.message ?: error?.javaClass?.simpleName)
    sessionRepository.refreshSessions()
  }

  private fun enqueueSample(
    item: RecordItem,
    source: String,
    rawPacketIndex: Long?,
    sampleIndex: Long?
  ) {
    if (enqueueControlOrRaw(item, source, rawPacketIndex, sampleIndex)) {
      sessionMetrics.stage7SamplesAcceptedByRecorderQueue.incrementAndGet()
      connectionManager.pipelineMetrics.stage7SamplesAcceptedByRecorderQueue.incrementAndGet()
    }
  }

  private fun enqueueControlOrRaw(
    item: RecordItem,
    source: String,
    rawPacketIndex: Long?,
    sampleIndex: Long?
  ): Boolean = synchronized(ingressLock) {
    val ch = queue ?: return@synchronized false
    val sent = ch.trySend(item)
    if (sent.isSuccess) {
      queueSizeApprox.incrementAndGet()
    } else if (!sent.isClosed) {
      handleOverflow(source, rawPacketIndex, sampleIndex)
    }
    sent.isSuccess
  }

  private fun handleOverflow(
    source: String,
    rawPacketIndex: Long?,
    sampleIndex: Long?
  ) {
    val ov = overflowCount.incrementAndGet()
    sessionMetrics.recordRecorderOverflow(source, rawPacketIndex, sampleIndex)
    connectionManager.pipelineMetrics.recordRecorderOverflow(source, rawPacketIndex, sampleIndex)
    if (ov - overflowReported.get() >= 25 || ov == 1L) {
      overflowReported.set(ov)
      connectionManager.appendLog(
        "WARNING: Recorder queue overflow count=$ov source=$source rawPkt=$rawPacketIndex sampleIdx=$sampleIndex"
      )
    }
  }

  private fun startWriterLoop(
    dir: File,
    ch: Channel<RecordItem>,
    config: SamplingConfig,
    ready: CompletableDeferred<Unit>
  ) {
    val requestedAirPodsHz = config.airPodsTargetHz.toDouble()
    writerJob = scope.async(writerDispatcher) {
      try {
        writeRecords(dir, ch, config, requestedAirPodsHz, ready)
      } catch (error: Exception) {
        ready.completeExceptionally(error)
        ch.close(error)
        if (error !is CancellationException) {
          _state.update { it.copy(isRecording = false, recordingError = error.message ?: error.javaClass.simpleName) }
          scope.launch(Dispatchers.IO) {
            lifecycleMutex.withLock {
              if (activeDir == dir) cleanupSession(error)
            }
          }
        }
        throw error
      }
    }
  }

  private suspend fun writeRecords(
    dir: File,
    ch: Channel<RecordItem>,
    config: SamplingConfig,
    requestedAirPodsHz: Double,
    ready: CompletableDeferred<Unit>
  ) = WriterResources().use { files ->
    val androidWriter = files.track(AndroidSensorBinaryWriter(File(dir, "android_sensor_events.bin")))
    val androidRanges = coordinator.androidSensorSource.inventory.value.associate { it.sensorType to it.maximumRange }
    val packetWriter = files.track(RawPacketBinaryWriter(File(dir, "raw_packets.bin")))
    val reassembledWriter = lazy {
      files.track(ReassembledFrameBinaryWriter(File(dir, "reassembled_frames.bin")))
    }
    val airPodsWriter = lazy {
      files.track(AirPodsSampleBinaryWriter(File(dir, "airpods_samples.bin")))
    }
    val anchorsWriter = files.text(File(dir, "clock_anchors.csv")).apply {
      write("anchor_index,segment_id,monotonic_before_ns,utc_ms,monotonic_after_ns,estimated_uncertainty_ns,reason")
      newLine()
    }
    val eventsWriter = files.text(File(dir, "events.jsonl"))
    val stationaryWriter = lazy { files.text(File(dir, "stationary_windows.jsonl")) }
    val torsoWindow = StationaryWindow()
    val airPodWindows = mutableMapOf<WrittenStreamKey, StationaryWindow>()
    fun writeWindow(source: String, candidate: StationaryWindow.Candidate) {
      stationaryWriter.value.appendLineAndCount(
        "{\"source\":${JsonSerializer.escape(source)},\"start_host_ns\":${candidate.startNs}," +
          "\"end_host_ns\":${candidate.endNs},\"accel_count\":${candidate.accelCount},\"gyro_count\":${candidate.gyroCount}}"
      )
    }
    val batteryWriter = files.text(File(dir, "battery_log.csv")).apply {
      write(
        "utc_ms,monotonic_ns,phone_battery_pct,phone_temp_c,phone_charging_state," +
          "airpod_left_pct,airpod_right_pct,available_storage_bytes,queue_util_pct,bt_status,stream_availability"
      )
      newLine()
    }

    var lastFlushMs = SystemClock.elapsedRealtime()
    var lastCheckpointMs = lastFlushMs
    fun flushWriters() {
      androidWriter.flush()
      packetWriter.flush()
      if (airPodsWriter.isInitialized()) airPodsWriter.value.flush()
      if (reassembledWriter.isInitialized()) reassembledWriter.value.flush()
      anchorsWriter.flush()
      eventsWriter.flush()
      batteryWriter.flush()
      if (stationaryWriter.isInitialized()) stationaryWriter.value.flush()
    }
    fun checkpoint() {
      flushWriters()
      val durableFiles = listOf(
        "android_sensor_events.bin", "raw_packets.bin", "reassembled_frames.bin", "airpods_samples.bin",
        "clock_anchors.csv", "events.jsonl", "battery_log.csv", "stationary_windows.jsonl"
      ).map { File(dir, it) }.filter { it.isFile }
      for (file in durableFiles) FileOutputStream(file, true).use { it.fd.sync() }
      val lengths = durableFiles.joinToString(",") { "${JsonSerializer.escape(it.name)}:${it.length()}" }
      val now = SystemClock.elapsedRealtimeNanos()
      val utc = System.currentTimeMillis()
      File(dir, "writer_checkpoint.json").writeSessionText(
        "{\"monotonic_ns\":$now,\"utc_ms\":$utc,\"file_lengths\":{$lengths}}\n"
      )
      UsbDiagnostics.record("writer_checkpoint") { mapOf(
        "session_id" to dir.name, "checkpoint_monotonic_ns" to now,
        "phone_samples" to phoneCount.get(), "airpods_samples" to airPodCount.get(),
        "raw_packets" to packetCount.get(), "durable_bytes" to durableFiles.sumOf { it.length() }
      ) }
      lastCheckpointMs = now / 1_000_000L
      lastFlushMs = lastCheckpointMs
    }
    ready.complete(Unit)
    for (item in ch) {
      queueSizeApprox.decrementAndGet()
      val bytesWritten = when (item) {
        is RecordItem.PhoneSample -> {
          val sample = item.s
          val bytes = androidWriter.write(sample)
          val name = AndroidSensorDescriptor.csvFileNameForType(sample.sensorType) ?: "phone_sensor_${sample.sensorType}"
          val hz = AndroidSensorDescriptor.requestedHzForType(sample.sensorType, config).toDouble()
          recordWrittenSample(WrittenStreamKey(name, "android_sensor_event"), hz, sample.eventTimestampNs)
          phoneCount.incrementAndGet()
          val accel = sample.sensorType == Sensor.TYPE_ACCELEROMETER
          val gyro = sample.sensorType == Sensor.TYPE_GYROSCOPE
          if (accel) lastPhoneAccelWriteNs.set(sample.arrivalElapsedNs)
          if (gyro) lastPhoneGyroWriteNs.set(sample.arrivalElapsedNs)
          if ((accel || gyro) && sample.values.size >= 3) {
            val (x, y, z) = sample.values
            val range = androidRanges[sample.sensorType]
            if (range != null && range > 0 && maxOf(abs(x), abs(y), abs(z)) >= range * 0.98f) {
              val name = if (accel) "phone_accel_near_max_range" else "phone_gyro_near_max_range"
              signalObservationCounts[name] = (signalObservationCounts[name] ?: 0L) + 1L
            }
            torsoWindow.observe(sample.eventTimestampNs, null, x / 9.80665f, y / 9.80665f, z / 9.80665f, accel,
              x * 57.29578f, y * 57.29578f, z * 57.29578f, gyro)?.let { writeWindow("phone_imu", it) }
          }
          if (sample.sensorType == Sensor.TYPE_MAGNETIC_FIELD && sample.values.size >= 3) {
            val (x, y, z) = sample.values
            if (x * x + y * y + z * z > 100f * 100f) {
              val name = "phone_magnetic_field_over_100_ut"
              signalObservationCounts[name] = (signalObservationCounts[name] ?: 0L) + 1L
            }
          }
          bytes
        }
        is RecordItem.FusedSample -> {
          val sample = item.s
          val bytes = airPodsWriter.value.writeFused(sample)
          val key = WrittenStreamKey("imu_${sample.earbudSide.label.lowercase(Locale.ROOT)}_fused", "airpod_device",
            sample.sensorId, sample.connectionSegmentId, sample.segmentId)
          recordWrittenSample(key, requestedAirPodsHz, sample.sensorTimestampNs, sample)
          driftEstimators.getOrPut(key) {
            ClockDriftEstimator("${sample.sensorId}_conn${sample.connectionSegmentId}_seg${sample.segmentId}",
              sample.segmentId, sample.connectionSegmentId)
          }.addObservation(sample.sensorTimestampNs ?: 0L, sample.hostMonotonicNs)
          airPodCount.incrementAndGet()
          recordAirPodArrival(sample.earbudSide, sample.hostMonotonicNs)
          sample.sensorTimestampNs?.let { sensorNs ->
            airPodWindows.getOrPut(key) { StationaryWindow() }.observe(
              sample.hostMonotonicNs, sensorNs,
              sample.gravityXG + sample.userAccelXG, sample.gravityYG + sample.userAccelYG,
              sample.gravityZG + sample.userAccelZG, true,
              sample.gyroXDps, sample.gyroYDps, sample.gyroZDps, true
            )?.let { writeWindow("${sample.sensorId}/${sample.connectionSegmentId}:${sample.segmentId}", it) }
          }
          bytes
        }
        is RecordItem.RawSample -> {
          val sample = item.s
          val bytes = airPodsWriter.value.writeRaw(sample)
          val deviceTimestamp = sample.sensorTimestampNs
          val key = WrittenStreamKey("imu_${sample.earbudSide.label.lowercase(Locale.ROOT)}_raw_${sample.streamKind}",
            if (deviceTimestamp != null) "airpod_device" else "host_receive",
            sample.sensorId, sample.connectionSegmentId, sample.segmentId)
          recordWrittenSample(key, requestedAirPodsHz, deviceTimestamp ?: sample.hostMonotonicNs,
            timedArrivalNs = sample.hostMonotonicNs.takeIf { deviceTimestamp != null })
          airPodCount.incrementAndGet()
          recordAirPodArrival(sample.earbudSide, sample.hostMonotonicNs)
          bytes
        }
        is RecordItem.Packet -> {
          val bytes = packetWriter.write(item.p)
          if (item.p.direction == PacketDirection.RX) {
            firstWrittenRxIndices.putIfAbsent(item.p.segmentId, item.p.packetIndex)
            sessionMetrics.stage1RawSocketReads.incrementAndGet()
            sessionMetrics.stage2RawBytesReceived.addAndGet(item.p.payload.size.toLong())
          }
          packetCount.incrementAndGet()
          bytes
        }
        is RecordItem.Reassembled -> {
          val bytes = reassembledWriter.value.write(item.f)
          if (item.f.firstPacketIndex < (firstWrittenRxIndices[item.connectionSegment] ?: Long.MAX_VALUE)) {
            framesWithPreSessionBytes++
          }
          sessionMetrics.stage3ReassembledAacpFrames.incrementAndGet()
          bytes
        }
        is RecordItem.Marker -> {
          val marker = item.e
          if (marker.type == SessionMarkerType.LUNCH_PAUSE) {
            writtenStreams.values.forEach { it.continuity?.breakContinuity() }
          }
          UsbDiagnostics.record("session_marker") { mapOf(
            "session_id" to dir.name, "marker" to marker.type.name, "notes" to marker.notes,
            "marker_monotonic_ns" to marker.monotonicNs, "segment" to marker.segmentId
          ) }
          eventsWriter.appendLineAndCount(JsonSerializer.eventToJsonLine(marker))
        }
        is RecordItem.Anchor -> {
          val a = item.a
          anchorsWriter.appendLineAndCount(
            "${a.anchorIndex},${a.segmentId},${a.monotonicBeforeNs},${a.utcMs},${a.monotonicAfterNs},${a.estimatedUncertaintyNs},${a.reason.name}"
          )
        }
        is RecordItem.Battery -> {
          val b = item.b
          batteryWriter.appendLineAndCount(
            "${b.utcMs},${b.monotonicNs},${b.phoneBatteryPercent},${b.phoneBatteryTempC ?: ""},${b.phoneChargingState}," +
              "${b.airPodLeftBatteryPercent ?: ""},${b.airPodRightBatteryPercent ?: ""},${b.availableStorageBytes}," +
              "${String.format(Locale.US, "%.1f", b.queueUtilizationPercent)},${b.bluetoothStatus},${b.streamAvailability}"
          )
        }
      }
      sessionMetrics.storageBytesWritten.addAndGet(bytesWritten)
      connectionManager.pipelineMetrics.storageBytesWritten.addAndGet(bytesWritten)

      val nowMs = SystemClock.elapsedRealtime()
      if (nowMs - lastCheckpointMs >= 15_000L ||
        (item is RecordItem.Marker && item.e.type == SessionMarkerType.SESSION_START)) {
        checkpoint()
      } else if (nowMs - lastFlushMs >= 2000L) {
        flushWriters()
        lastFlushMs = nowMs
      }
    }
    checkpoint()
  }

  private fun recordWrittenSample(
    key: WrittenStreamKey,
    requestedHz: Double,
    timestampNs: Long?,
    fused: AirPodsFusedSample? = null,
    timedArrivalNs: Long? = fused?.hostMonotonicNs?.takeIf { (timestampNs ?: 0L) > 0L }
  ) {
    writtenStreams.getOrPut(key) { WrittenStream(requestedHz) }.record(timestampNs, fused, timedArrivalNs)
    sessionMetrics.stage8SamplesWrittenToStorage.incrementAndGet()
    connectionManager.pipelineMetrics.stage8SamplesWrittenToStorage.incrementAndGet()
  }

  // A single stream can hand off to either earbud. Only verified dual acquisition requires both.
  private val verifiedDualSides = setOf(EarbudSide.LEFT, EarbudSide.RIGHT)
  private fun expectedAirPodSides(): Set<EarbudSide> =
    if (connectionManager.hasIndependentPairSelection() || coordinator.verifiedDualEpochs() != null) verifiedDualSides
    else emptySet()

  private fun recordedAirPodMode(): DualAcquisitionMode {
    val left = writtenStreams.filterKeys { it.name.startsWith("imu_left_") }
    val right = writtenStreams.filterKeys { it.name.startsWith("imu_right_") }
    if (left.isEmpty() || right.isEmpty()) return when {
      left.isNotEmpty() -> DualAcquisitionMode.PHONE_PLUS_LEFT
      right.isNotEmpty() -> DualAcquisitionMode.PHONE_PLUS_RIGHT
      writtenStreams.keys.any { it.name.startsWith("imu_") } -> DualAcquisitionMode.PHONE_PLUS_UNKNOWN
      else -> DualAcquisitionMode.PHONE_ONLY
    }

    var overlapping = false
    for ((lKey, l) in left) {
      val leftEpoch = lKey.epoch() ?: continue
      for ((rKey, r) in right) {
        val rightEpoch = rKey.epoch() ?: continue
        if ((leftEpoch.connection == rightEpoch.connection && leftEpoch != rightEpoch) ||
          maxOf(l.firstTimedArrivalNs, r.firstTimedArrivalNs) >=
          minOf(l.lastTimedArrivalNs, r.lastTimedArrivalNs)) continue
        if (DualAirPodsEpochs(leftEpoch, rightEpoch) in verifiedDualSegments) return DualAcquisitionMode.PHONE_PLUS_DUAL
        overlapping = true
      }
    }
    return if (overlapping) DualAcquisitionMode.PHONE_PLUS_DUAL_CANDIDATE else DualAcquisitionMode.PHONE_PLUS_ALTERNATING
  }

  private fun WrittenStreamKey.epoch(): AirPodsSensorEpoch? {
    val conn = connectionSegmentId ?: return null
    return AirPodsSensorEpoch(conn, segmentId ?: return null)
  }

  private fun recordAirPodArrival(side: EarbudSide, hostNs: Long) {
    lastAirPodWriteNs.accumulateAndGet(hostNs, ::maxOf)
    when (side) {
      EarbudSide.LEFT -> lastLeftWriteNs.accumulateAndGet(hostNs, ::maxOf)
      EarbudSide.RIGHT -> lastRightWriteNs.accumulateAndGet(hostNs, ::maxOf)
      EarbudSide.UNKNOWN -> Unit
    }
  }

  private fun BufferedWriter.appendLineAndCount(line: String): Long {
    write(line)
    newLine()
    return line.toByteArray(Charsets.UTF_8).size.toLong() + 1L
  }

  private class WriterResources : AutoCloseable {
    private val openFiles = ArrayDeque<AutoCloseable>()

    fun <T : AutoCloseable> track(file: T): T = file.also { openFiles.addFirst(it) }

    fun text(file: File): BufferedWriter = track(BufferedWriter(FileWriter(file, false), 8192))

    override fun close() {
      var failure: IOException? = null
      for (file in openFiles) {
        try {
          file.close()
        } catch (error: Exception) {
          val first = failure ?: IOException("Unable to close recording files").also { failure = it }
          first.addSuppressed(error)
        }
      }
      failure?.let { throw it }
    }
  }

  fun queryAvailableStorageBytes(dir: File = sessionRepository.sessionsRoot): Long {
    return runCatching {
      val stat = StatFs(dir.absolutePath)
      stat.availableBytes
    }.getOrDefault(0L)
  }
}
