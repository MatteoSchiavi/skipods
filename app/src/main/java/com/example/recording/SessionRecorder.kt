package com.example.recording

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import com.example.bluetooth.AirPodsConnectionManager
import com.example.bluetooth.TimestampedPacket
import com.example.calibration.CalibrationEngine
import com.example.protocol.AacpFrameReassembler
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
import java.util.concurrent.ConcurrentHashMap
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
  data class Reassembled(val f: AacpFrameReassembler.ReassembledFrame) : RecordItem()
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

  private var queue: Channel<RecordItem>? = null
  private val queueSizeApprox = AtomicInteger(0)
  private val overflowCount = AtomicLong(0)
  private val overflowReported = AtomicLong(0)

  private var writerJob: Job? = null
  private var tickerJob: Job? = null

  private var activeDir: File? = null
  private var activeMeta: SessionMetadata? = null
  private var startMonotonicNs: Long = 0L

  private val driftEstimators = ConcurrentHashMap<String, ClockDriftEstimator>()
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
        appVersion = "2.3.0",
        acquisitionProfile = samplingConfig.profile,
        operatingMode = opMode,
        samplingConfig = samplingConfig,
        dualMode = coordinator.currentDualMode()
      )).copy(
        sessionId = sessionId,
        sessionName = cleanName,
        startUtcMs = utcNow,
        startMonotonicNs = monoNow,
        acquisitionProfile = samplingConfig.profile,
        operatingMode = opMode,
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

      // Start writer thread before wiring direct sinks
      startWriterLoop(dir, ch)

      // Wire direct, overflow-checked sinks (independent of UI flows)
      coordinator.androidSensorSource.onSampleForRecorder = { s, idx ->
        enqueueSample(
          item = RecordItem.PhoneSample(s),
          source = "phone_sensor_${s.sensorType}",
          rawPacketIndex = null,
          sampleIndex = idx
        )
      }
      coordinator.onFusedForRecorder = { s ->
        val key = "airpod_${s.earbudSide.label}_conn${s.connectionSegmentId}_seg${s.segmentId}_${s.sensorId}"
        val est = driftEstimators.getOrPut(key) {
          ClockDriftEstimator(key, s.segmentId, s.connectionSegmentId)
        }
        s.sensorTimestampNs?.let { est.addObservation(it, s.hostMonotonicNs) }
        enqueueSample(
          item = RecordItem.FusedSample(s),
          source = "airpods_fused_${s.earbudSide.label}",
          rawPacketIndex = s.rawPacketIndex,
          sampleIndex = s.sampleIndex
        )
      }
      coordinator.onRawForRecorder = { r ->
        enqueueSample(
          item = RecordItem.RawSample(r),
          source = "airpods_raw_${r.streamKind}_${r.earbudSide.label}",
          rawPacketIndex = r.rawPacketIndex,
          sampleIndex = r.sampleIndex
        )
      }
      connectionManager.onRawPacketForRecorder = { p ->
        enqueueControlOrRaw(RecordItem.Packet(p), "bt_raw_packet", p.packetIndex, null)
      }
      connectionManager.onReassembledFrameForRecorder = { f ->
        enqueueControlOrRaw(RecordItem.Reassembled(f), "aacp_reassembled_frame", f.lastPacketIndex, null)
      }

      // Start Android torso IMU & barometer
      coordinator.androidSensorSource.start(samplingConfig)

      // Record initial clock anchor & SESSION_START marker
      val (anchor, _) = clockAnchorManager.recordAnchor(
        connectionManager.deviceRegistry.currentSegmentId(),
        ClockAnchorReason.SESSION_START
      )
      enqueueControlOrRaw(RecordItem.Anchor(anchor), "clock_anchor", null, null)
      addMarker(SessionMarkerType.SESSION_START, "Profile=${samplingConfig.profile.name},Mode=${opMode.name}")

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
    enqueueControlOrRaw(RecordItem.Marker(event), "marker", null, null)
    _state.value = _state.value.copy(
      markerCount = markerCount.get(),
      recentEvents = (listOf(event) + _state.value.recentEvents).take(25)
    )
  }

  fun recordClockAnchor(reason: ClockAnchorReason) {
    if (!_state.value.isRecording) return
    val seg = connectionManager.deviceRegistry.currentSegmentId()
    val (anchor, jumpMs) = clockAnchorManager.recordAnchor(seg, reason)
    enqueueControlOrRaw(RecordItem.Anchor(anchor), "clock_anchor", null, null)
    if (jumpMs != null) {
      addMarker(SessionMarkerType.CLOCK_JUMP, "Detected UTC jump ${jumpMs}ms")
    }
  }

  fun recordBatteryHealth(sample: BatteryHealthSample) {
    if (!_state.value.isRecording) return
    enqueueControlOrRaw(RecordItem.Battery(sample), "battery_health", null, null)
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

      // Detach recorder callbacks cleanly
      coordinator.androidSensorSource.onSampleForRecorder = null
      coordinator.onFusedForRecorder = null
      coordinator.onRawForRecorder = null
      connectionManager.onRawPacketForRecorder = null
      connectionManager.onReassembledFrameForRecorder = null

      val (endAnchor, _) = clockAnchorManager.recordAnchor(
        connectionManager.deviceRegistry.currentSegmentId(),
        ClockAnchorReason.SESSION_END
      )
      enqueueControlOrRaw(RecordItem.Anchor(endAnchor), "clock_anchor", null, null)
      addMarker(SessionMarkerType.SESSION_END, "")
      delay(60)

      tickerJob?.cancel()
      queue?.close()
      writerJob?.join()

      connectionManager.publishCoherentUiSnapshots()

      if (meta != null) {
        val finalMeta = meta.copy(
          endUtcMs = endUtc,
          endMonotonicNs = endMono,
          operatingMode = connectionManager.operatingMode.value,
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
        if (coordinator.unknownStats.value.sampleCount > 0) add(coordinator.unknownStats.value)
        if (coordinator.rawAccelStats.value.sampleCount > 0) add(coordinator.rawAccelStats.value)
        if (coordinator.rawGyroStats.value.sampleCount > 0) add(coordinator.rawGyroStats.value)
      }
      val missingList = buildList {
        if (coordinator.leftStats.value.sampleCount == 0L) add("imu_left_fused (not connected / unavailable)")
        if (coordinator.rightStats.value.sampleCount == 0L) add("imu_right_fused (not connected / unavailable)")
        if (coordinator.unknownStats.value.sampleCount > 0L) {
          add("imu_unknown_fused (${coordinator.unknownStats.value.sampleCount} samples recorded with unresolved earbud identity)")
        }
        inventory.filter { !it.available }.forEach { add("${it.stringType} (hardware unavailable)") }
      }
      val durationMs = ((endMono - startMonotonicNs) / 1_000_000L).coerceAtLeast(0L)
      val pipelineSnap = connectionManager.pipelineMetrics.snapshot(endMono)
      File(dir, "quality_report.json").writeText(
        JsonSerializer.qualityReportToJson(
          sessionId = dir.name,
          durationMs = durationMs,
          queueOverflows = overflowCount.get(),
          decoderErrors = connectionManager.aapSession.decoderErrors.value,
          streamStats = statsList,
          syncEstimates = driftEstimators.values.map { it.currentEstimate() },
          missingStreamsDocumented = missingList,
          operatingMode = connectionManager.operatingMode.value,
          pipelineMetrics = pipelineSnap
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

  private fun enqueueSample(
    item: RecordItem,
    source: String,
    rawPacketIndex: Long?,
    sampleIndex: Long?
  ) {
    val ch = queue ?: return
    val sent = ch.trySend(item)
    if (sent.isSuccess) {
      queueSizeApprox.incrementAndGet()
      connectionManager.pipelineMetrics.stage7SamplesAcceptedByRecorderQueue.incrementAndGet()
    } else {
      handleOverflow(source, rawPacketIndex, sampleIndex)
    }
  }

  private fun enqueueControlOrRaw(
    item: RecordItem,
    source: String,
    rawPacketIndex: Long?,
    sampleIndex: Long?
  ) {
    val ch = queue ?: return
    val sent = ch.trySend(item)
    if (sent.isSuccess) {
      queueSizeApprox.incrementAndGet()
    } else {
      handleOverflow(source, rawPacketIndex, sampleIndex)
    }
  }

  private fun handleOverflow(
    source: String,
    rawPacketIndex: Long?,
    sampleIndex: Long?
  ) {
    val ov = overflowCount.incrementAndGet()
    connectionManager.pipelineMetrics.recordRecorderOverflow(source, rawPacketIndex, sampleIndex)
    if (ov - overflowReported.get() >= 25 || ov == 1L) {
      overflowReported.set(ov)
      connectionManager.appendLog(
        "WARNING: Recorder queue overflow count=$ov source=$source rawPkt=$rawPacketIndex sampleIdx=$sampleIndex"
      )
    }
  }

  private fun startWriterLoop(dir: File, ch: Channel<RecordItem>) {
    writerJob = scope.launch(writerDispatcher) {
      val androidWriter = AndroidSensorBinaryWriter(File(dir, "android_sensor_events.bin"))
      val packetWriter = RawPacketBinaryWriter(File(dir, "raw_packets.bin"))
      var reassembledWriter: ReassembledFrameBinaryWriter? = null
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
          val bytesWritten: Long = when (item) {
            is RecordItem.PhoneSample -> {
              phoneCount.incrementAndGet()
              connectionManager.pipelineMetrics.stage8SamplesWrittenToStorage.incrementAndGet()
              androidWriter.write(item.s)
            }
            is RecordItem.FusedSample -> {
              if (airPodsWriter == null) {
                airPodsWriter = AirPodsSampleBinaryWriter(File(dir, "airpods_samples.bin"))
              }
              airPodCount.incrementAndGet()
              connectionManager.pipelineMetrics.stage8SamplesWrittenToStorage.incrementAndGet()
              airPodsWriter.writeFused(item.s)
            }
            is RecordItem.RawSample -> {
              if (airPodsWriter == null) {
                airPodsWriter = AirPodsSampleBinaryWriter(File(dir, "airpods_samples.bin"))
              }
              airPodCount.incrementAndGet()
              connectionManager.pipelineMetrics.stage8SamplesWrittenToStorage.incrementAndGet()
              airPodsWriter.writeRaw(item.s)
            }
            is RecordItem.Packet -> {
              packetCount.incrementAndGet()
              packetWriter.write(item.p)
            }
            is RecordItem.Reassembled -> {
              if (reassembledWriter == null) {
                reassembledWriter = ReassembledFrameBinaryWriter(File(dir, "reassembled_frames.bin"))
              }
              reassembledWriter.write(item.f)
            }
            is RecordItem.Marker -> {
              val line = JsonSerializer.eventToJsonLine(item.e)
              eventsWriter.write(line)
              eventsWriter.newLine()
              line.length.toLong() + 1L
            }
            is RecordItem.Anchor -> {
              val a = item.a
              val line = "${a.anchorIndex},${a.segmentId},${a.monotonicBeforeNs},${a.utcMs},${a.monotonicAfterNs},${a.estimatedUncertaintyNs},${a.reason.name}"
              anchorsWriter.write(line)
              anchorsWriter.newLine()
              line.length.toLong() + 1L
            }
            is RecordItem.Battery -> {
              val b = item.b
              val line = "${b.utcMs},${b.monotonicNs},${b.phoneBatteryPercent},${b.phoneBatteryTempC ?: ""},${b.phoneChargingState}," +
                "${b.airPodLeftBatteryPercent ?: ""},${b.airPodRightBatteryPercent ?: ""},${b.availableStorageBytes}," +
                "${String.format(Locale.US, "%.1f", b.queueUtilizationPercent)},${b.bluetoothStatus},${b.streamAvailability}"
              batteryWriter.write(line)
              batteryWriter.newLine()
              line.length.toLong() + 1L
            }
          }
          if (bytesWritten > 0L) {
            connectionManager.pipelineMetrics.storageBytesWritten.addAndGet(bytesWritten)
          }

          val nowMs = SystemClock.elapsedRealtime()
          if (nowMs - lastFlushMs >= 2000L) {
            androidWriter.flush()
            packetWriter.flush()
            reassembledWriter?.flush()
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
        runCatching { reassembledWriter?.close() }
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
