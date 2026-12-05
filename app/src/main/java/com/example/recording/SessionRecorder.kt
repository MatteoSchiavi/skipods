package com.example.recording

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import com.example.bluetooth.AirPodsConnectionManager
import com.example.bluetooth.TimestampedPacket
import com.example.calibration.CalibrationEngine
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AirPodsRawSample
import com.example.sensors.AndroidSensorSample
import com.example.sensors.DualSensorCoordinator
import com.example.sensors.SamplingConfig
import com.example.storage.ExportManager
import com.example.storage.JsonSerializer
import com.example.storage.SessionRepository
import com.example.synchronization.ClockAnchor
import com.example.synchronization.ClockAnchorManager
import com.example.synchronization.ClockAnchorReason
import com.example.synchronization.ClockDriftEstimator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
  val recentEvents: List<SessionEvent> = emptyList()
)

private sealed class RecordItem {
  data class PhoneSample(val s: AndroidSensorSample) : RecordItem()
  data class FusedSample(val s: AirPodsFusedSample) : RecordItem()
  data class RawSample(val s: AirPodsRawSample) : RecordItem()
  data class Packet(val p: TimestampedPacket) : RecordItem()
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
    const val QUEUE_CAPACITY = 4096
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val writerDispatcher = Executors.newSingleThreadExecutor { r ->
    Thread(r, "ApexSkiDiskWriter")
  }.asCoroutineDispatcher()

  private val _state = MutableStateFlow(RecorderLiveState())
  val state: StateFlow<RecorderLiveState> = _state.asStateFlow()

  private var queue: Channel<RecordItem>? = null
  private val queueSizeApprox = AtomicInteger(0)
  private val overflowCount = AtomicLong(0)
  private val overflowReported = AtomicLong(0)

  private var writerJob: Job? = null
  private var collectorsJob: Job? = null
  private var tickerJob: Job? = null

  private var activeDir: File? = null
  private var activeMeta: SessionMetadata? = null
  private var startMonotonicNs: Long = 0L

  private val driftEstimators = mutableMapOf<String, ClockDriftEstimator>()
  private val phoneCount = AtomicLong(0)
  private val airPodCount = AtomicLong(0)
  private val packetCount = AtomicLong(0)
  private val markerCount = AtomicInteger(0)

  suspend fun startSession(
    sessionNameInput: String,
    samplingConfig: SamplingConfig,
    metadataDraft: SessionMetadata? = null
  ): Result<String> = withContext(Dispatchers.IO) {
    if (_state.value.isRecording) {
      return@withContext Result.failure(IllegalStateException("Recording already active"))
    }
    runCatching {
      val utcNow = System.currentTimeMillis()
      val monoNow = SystemClock.elapsedRealtimeNanos()
      val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(utcNow))
      val shortUuid = UUID.randomUUID().toString().take(8)
      val sessionId = "session_${stamp}_$shortUuid"
      val dir = File(sessionRepository.sessionsRoot, sessionId).apply { mkdirs() }
      File(dir, "active_session.lock").writeText("$utcNow\n$monoNow\n")

      val cleanName = sessionNameInput.trim().ifBlank { "Ski Run $stamp" }
      val meta = (metadataDraft ?: SessionMetadata(
        sessionId = sessionId,
        sessionName = cleanName,
        startUtcMs = utcNow,
        startMonotonicNs = monoNow,
        phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}",
        androidRelease = Build.VERSION.RELEASE ?: "unknown",
        androidBuild = Build.DISPLAY ?: "unknown",
        appVersion = "2.1.0",
        acquisitionProfile = samplingConfig.profile,
        samplingConfig = samplingConfig,
        dualMode = coordinator.currentDualMode()
      )).copy(
        sessionId = sessionId,
        sessionName = cleanName,
        startUtcMs = utcNow,
        startMonotonicNs = monoNow,
        acquisitionProfile = samplingConfig.profile,
        samplingConfig = samplingConfig,
        dualMode = coordinator.currentDualMode()
      )

      File(dir, "metadata.json").writeText(JsonSerializer.sessionMetadataToJson(meta))
      activeDir = dir
      activeMeta = meta
      startMonotonicNs = monoNow
      coordinator.activeSessionId = sessionId

      phoneCount.set(0)
      airPodCount.set(0)
      packetCount.set(0)
      markerCount.set(0)
      queueSizeApprox.set(0)
      overflowCount.set(0)
      overflowReported.set(0)
      driftEstimators.clear()
      clockAnchorManager.reset()

      val ch = Channel<RecordItem>(QUEUE_CAPACITY)
      queue = ch

      // Start writer thread
      startWriterLoop(dir, ch)

      // Start Android torso IMU & barometer
      coordinator.androidSensorSource.start(samplingConfig)

      // Record initial clock anchor & SESSION_START marker
      val (anchor, _) = clockAnchorManager.recordAnchor(
        connectionManager.deviceRegistry.currentSegmentId(),
        ClockAnchorReason.SESSION_START
      )
      enqueue(RecordItem.Anchor(anchor))
      addMarker(SessionMarkerType.SESSION_START, "Profile=${samplingConfig.profile.name}")

      // Collect streams into bounded queue
      collectorsJob = scope.launch {
        launch {
          coordinator.androidSensorSource.samples.collect { s ->
            enqueue(RecordItem.PhoneSample(s))
          }
        }
        launch {
          coordinator.fusedSamples.collect { s ->
            val key = "airpod_${s.earbudSide.label}"
            val est = driftEstimators.getOrPut(key) { ClockDriftEstimator(key, s.segmentId) }
            s.sensorTimestampNs?.let { est.addObservation(it, s.hostMonotonicNs) }
            enqueue(RecordItem.FusedSample(s))
          }
        }
        launch {
          coordinator.rawSamples.collect { r ->
            enqueue(RecordItem.RawSample(r))
          }
        }
        launch {
          connectionManager.rawPackets.collect { p ->
            enqueue(RecordItem.Packet(p))
          }
        }
      }

      // Live UI telemetry ticker (1 Hz, negligible overhead)
      tickerJob = scope.launch {
        while (isActive) {
          val nowNs = SystemClock.elapsedRealtimeNanos()
          val durMs = (nowNs - startMonotonicNs) / 1_000_000L
          val dirSize = dir.listFiles()?.sumOf { it.length() } ?: 0L
          _state.value = _state.value.copy(
            isRecording = true,
            activeSessionId = sessionId,
            sessionName = cleanName,
            durationMs = durMs,
            phoneSamplesWritten = phoneCount.get(),
            airPodSamplesWritten = airPodCount.get(),
            rawPacketsWritten = packetCount.get(),
            markerCount = markerCount.get(),
            queueDepth = queueSizeApprox.get().coerceAtLeast(0),
            queueOverflows = overflowCount.get(),
            storageUsedBytes = dirSize,
            availableStorageBytes = queryAvailableStorageBytes(dir)
          )
          delay(1000L)
        }
      }

      _state.value = RecorderLiveState(
        isRecording = true,
        activeSessionId = sessionId,
        sessionName = cleanName,
        availableStorageBytes = queryAvailableStorageBytes(dir)
      )
      sessionId
    }
  }

  fun addMarker(type: SessionMarkerType, notes: String = "") {
    if (!_state.value.isRecording && type != SessionMarkerType.SESSION_END) return
    val event = SessionEvent(
      utcMs = System.currentTimeMillis(),
      monotonicNs = SystemClock.elapsedRealtimeNanos(),
      type = type,
      segmentId = connectionManager.deviceRegistry.currentSegmentId(),
      notes = notes.trim()
    )
    markerCount.incrementAndGet()
    enqueue(RecordItem.Marker(event))
    _state.value = _state.value.copy(
      markerCount = markerCount.get(),
      recentEvents = (listOf(event) + _state.value.recentEvents).take(25)
    )
  }

  fun recordClockAnchor(reason: ClockAnchorReason) {
    if (!_state.value.isRecording) return
    val seg = connectionManager.deviceRegistry.currentSegmentId()
    val (anchor, jumpMs) = clockAnchorManager.recordAnchor(seg, reason)
    enqueue(RecordItem.Anchor(anchor))
    if (jumpMs != null) {
      addMarker(SessionMarkerType.CLOCK_JUMP, "Detected UTC jump ${jumpMs}ms")
    }
  }

  fun recordBatteryHealth(sample: BatteryHealthSample) {
    if (!_state.value.isRecording) return
    enqueue(RecordItem.Battery(sample))
  }

  suspend fun stopSession(): Result<String?> = withContext(Dispatchers.IO) {
    if (!_state.value.isRecording) return@withContext Result.success(null)
    val dir = activeDir ?: return@withContext Result.success(null)
    val meta = activeMeta

    runCatching {
      val endUtc = System.currentTimeMillis()
      val endMono = SystemClock.elapsedRealtimeNanos()

      // Flush sensor batching FIFO before stopping listeners
      coordinator.androidSensorSource.flushHardwareFifo()
      delay(80)
      coordinator.androidSensorSource.stop()

      val (endAnchor, _) = clockAnchorManager.recordAnchor(
        connectionManager.deviceRegistry.currentSegmentId(),
        ClockAnchorReason.SESSION_END
      )
      enqueue(RecordItem.Anchor(endAnchor))
      addMarker(SessionMarkerType.SESSION_END, "")
      delay(60)

      collectorsJob?.cancel()
      tickerJob?.cancel()
      queue?.close()
      writerJob?.join()

      // Save updated metadata, sensor inventory, calibration profiles, protocol log, quality report
      if (meta != null) {
        val finalMeta = meta.copy(
          endUtcMs = endUtc,
          endMonotonicNs = endMono,
          dualMode = coordinator.currentDualMode()
        )
        File(dir, "metadata.json").writeText(JsonSerializer.sessionMetadataToJson(finalMeta))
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
      if (calibrationEngine.rawCalibrationSamples.isNotEmpty()) {
        CalibrationBinaryWriter(File(dir, "calibration_samples.bin")).use { w ->
          w.writeAll(calibrationEngine.rawCalibrationSamples.toList())
        }
      }

      val logs = connectionManager.protocolLogs.value
      File(dir, "protocol_log.txt").writeText(logs.joinToString("\n"))

      val statsList = buildList {
        addAll(coordinator.androidSensorSource.publishStatsSnapshot().values)
        if (coordinator.leftStats.value.sampleCount > 0) add(coordinator.leftStats.value)
        if (coordinator.rightStats.value.sampleCount > 0) add(coordinator.rightStats.value)
      }
      val missingList = buildList {
        if (coordinator.leftStats.value.sampleCount == 0L) add("imu_left_fused (not connected / unavailable)")
        if (coordinator.rightStats.value.sampleCount == 0L) add("imu_right_fused (not connected / unavailable)")
        inventory.filter { !it.available }.forEach { add("${it.stringType} (hardware unavailable)") }
      }
      val durationMs = ((endMono - startMonotonicNs) / 1_000_000L).coerceAtLeast(0L)
      File(dir, "quality_report.json").writeText(
        JsonSerializer.qualityReportToJson(
          sessionId = dir.name,
          durationMs = durationMs,
          queueOverflows = overflowCount.get(),
          decoderErrors = connectionManager.aapSession.decoderErrors.value,
          streamStats = statsList,
          syncEstimates = driftEstimators.values.map { it.currentEstimate() },
          missingStreamsDocumented = missingList
        )
      )

      exportManager.writeManifest(dir)
      File(dir, "active_session.lock").delete()

      val completedId = dir.name
      activeDir = null
      activeMeta = null
      queue = null
      _state.value = RecorderLiveState(isRecording = false)
      sessionRepository.refreshSessions()
      completedId
    }
  }

  private fun enqueue(item: RecordItem) {
    val ch = queue ?: return
    val sent = ch.trySend(item)
    if (sent.isSuccess) {
      queueSizeApprox.incrementAndGet()
    } else {
      val ov = overflowCount.incrementAndGet()
      if (ov - overflowReported.get() >= 25 || ov == 1L) {
        overflowReported.set(ov)
        // Best-effort log without recursing into full queue
        connectionManager.appendLog("WARNING: Recorder queue overflow count=$ov")
      }
    }
  }

  private fun startWriterLoop(dir: File, ch: Channel<RecordItem>) {
    writerJob = scope.launch(writerDispatcher) {
      val androidWriter = AndroidSensorBinaryWriter(File(dir, "android_sensor_events.bin"))
      val packetWriter = RawPacketBinaryWriter(File(dir, "raw_packets.bin"))
      var airPodsWriter: AirPodsSampleBinaryWriter? = null

      val anchorsWriter = BufferedWriter(FileWriter(File(dir, "clock_anchors.csv"), false), 8192).apply {
        write("anchor_index,segment_id,monotonic_before_ns,utc_ms,monotonic_after_ns,estimated_uncertainty_ns,reason")
        newLine()
      }
      val eventsWriter = BufferedWriter(FileWriter(File(dir, "events.jsonl"), false), 8192)
      val batteryWriter = BufferedWriter(FileWriter(File(dir, "battery_log.csv"), false), 8192).apply {
        write(
          "utc_ms,monotonic_ns,phone_battery_pct,phone_temp_c,phone_charging_state," +
            "airpod_left_pct,airpod_right_pct,available_storage_bytes,queue_util_pct,bt_status,stream_availability"
        )
        newLine()
      }

      var lastFlushMs = SystemClock.elapsedRealtime()
      try {
        for (item in ch) {
          queueSizeApprox.decrementAndGet()
          when (item) {
            is RecordItem.PhoneSample -> {
              androidWriter.write(item.s)
              phoneCount.incrementAndGet()
            }
            is RecordItem.FusedSample -> {
              if (airPodsWriter == null) {
                airPodsWriter = AirPodsSampleBinaryWriter(File(dir, "airpods_samples.bin"))
              }
              airPodsWriter.writeFused(item.s)
              airPodCount.incrementAndGet()
            }
            is RecordItem.RawSample -> {
              if (airPodsWriter == null) {
                airPodsWriter = AirPodsSampleBinaryWriter(File(dir, "airpods_samples.bin"))
              }
              airPodsWriter.writeRaw(item.s)
              airPodCount.incrementAndGet()
            }
            is RecordItem.Packet -> {
              packetWriter.write(item.p)
              packetCount.incrementAndGet()
            }
            is RecordItem.Marker -> {
              eventsWriter.write(JsonSerializer.eventToJsonLine(item.e))
              eventsWriter.newLine()
            }
            is RecordItem.Anchor -> {
              val a = item.a
              anchorsWriter.write(
                "${a.anchorIndex},${a.segmentId},${a.monotonicBeforeNs},${a.utcMs},${a.monotonicAfterNs},${a.estimatedUncertaintyNs},${a.reason.name}"
              )
              anchorsWriter.newLine()
            }
            is RecordItem.Battery -> {
              val b = item.b
              batteryWriter.write(
                "${b.utcMs},${b.monotonicNs},${b.phoneBatteryPercent},${b.phoneBatteryTempC ?: ""},${b.phoneChargingState}," +
                  "${b.airPodLeftBatteryPercent ?: ""},${b.airPodRightBatteryPercent ?: ""},${b.availableStorageBytes}," +
                  "${String.format(Locale.US, "%.1f", b.queueUtilizationPercent)},${b.bluetoothStatus},${b.streamAvailability}"
              )
              batteryWriter.newLine()
            }
          }

          val nowMs = SystemClock.elapsedRealtime()
          if (nowMs - lastFlushMs >= 2000L) {
            androidWriter.flush()
            packetWriter.flush()
            airPodsWriter?.flush()
            anchorsWriter.flush()
            eventsWriter.flush()
            batteryWriter.flush()
            lastFlushMs = nowMs
          }
        }
      } finally {
        runCatching { androidWriter.close() }
        runCatching { packetWriter.close() }
        runCatching { airPodsWriter?.close() }
        runCatching { anchorsWriter.flush(); anchorsWriter.close() }
        runCatching { eventsWriter.flush(); eventsWriter.close() }
        runCatching { batteryWriter.flush(); batteryWriter.close() }
      }
    }
  }

  fun queryAvailableStorageBytes(dir: File = sessionRepository.sessionsRoot): Long {
    return runCatching {
      val stat = StatFs(dir.absolutePath)
      stat.availableBytes
    }.getOrDefault(0L)
  }
}
