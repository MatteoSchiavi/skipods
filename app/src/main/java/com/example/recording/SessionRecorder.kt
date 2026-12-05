package com.example.recording

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import com.example.BuildConfig
import com.example.bluetooth.AirPodsConnectionManager
import com.example.bluetooth.PacketDirection
import com.example.bluetooth.TimestampedPacket
import com.example.calibration.CalibrationEngine
import com.example.protocol.AacpFrameReassembler
import com.example.sensors.AcquisitionPipelineMetrics
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AirPodsRawSample
import com.example.sensors.AndroidSensorDescriptor
import com.example.sensors.AndroidSensorSample
import com.example.sensors.CircularIntervalTracker
import com.example.sensors.DualSensorCoordinator
import com.example.sensors.SamplingConfig
import com.example.storage.ExportManager
import com.example.storage.JsonSerializer
import com.example.storage.SessionRepository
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
  val isFinalizing: Boolean = false,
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

  fun record(timestampNs: Long?) {
    count++
    if (timestampNs != null && timestampNs > 0) {
      timestampCount++
      intervals.record(timestampNs)
    }
  }
}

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

  private val lifecycleMutex = Mutex()
  private val ingressLock = Any()
  private var queue: Channel<RecordItem>? = null
  private var closingQueue: Channel<RecordItem>? = null
  private val sessionMetrics = AcquisitionPipelineMetrics()
  private val writtenStreams = linkedMapOf<WrittenStreamKey, WrittenStream>()
  private var firstWrittenRxIndex: Long? = null
  private var framesWithPreSessionBytes = 0L
  private val queueSizeApprox = AtomicInteger(0)
  private val overflowCount = AtomicLong(0)
  private val overflowReported = AtomicLong(0)

  private var writerJob: Deferred<Unit>? = null
  private var tickerJob: Job? = null

  private var activeDir: File? = null
  private var activeMeta: SessionMetadata? = null
  private var startMonotonicNs: Long = 0L

  private val driftEstimators = mutableMapOf<WrittenStreamKey, ClockDriftEstimator>()
  private val phoneCount = AtomicLong(0)
  private val airPodCount = AtomicLong(0)
  private val packetCount = AtomicLong(0)
  private val markerCount = AtomicInteger(0)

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
      File(dir, "metadata.json").writeText(JsonSerializer.sessionMetadataToJson(meta))
      startMonotonicNs = monoNow

      phoneCount.set(0)
      airPodCount.set(0)
      packetCount.set(0)
      markerCount.set(0)
      queueSizeApprox.set(0)
      overflowCount.set(0)
      overflowReported.set(0)
      driftEstimators.clear()
      writtenStreams.clear()
      firstWrittenRxIndex = null
      framesWithPreSessionBytes = 0
      sessionMetrics.resetAll(monoNow)

      val ch = Channel<RecordItem>(QUEUE_CAPACITY)
      val writerReady = CompletableDeferred<Unit>()
      startWriterLoop(dir, ch, samplingConfig, writerReady)
      writerReady.await()

      connectionManager.betweenPackets {
        synchronized(ingressLock) {
          queue = ch
          enqueueControlOrRaw(RecordItem.Anchor(anchor), "clock_anchor", null, null)
          enqueueMarker(SessionEvent(
            utcNow, monoNow, SessionMarkerType.SESSION_START, anchor.segmentId,
            "Profile=${samplingConfig.profile.name},Mode=${opMode.name}"
          ))
          coordinator.activeSessionId = sessionId
          connectionManager.onRawPacketForRecorder = { p ->
            enqueueControlOrRaw(RecordItem.Packet(p), "bt_raw_packet", p.packetIndex, null)
          }
          connectionManager.onReassembledFrameForRecorder = { f ->
            enqueueControlOrRaw(RecordItem.Reassembled(f), "aacp_reassembled_frame", f.lastPacketIndex, null)
          }
          coordinator.onFusedForRecorder = { sample ->
            enqueueSample(
              RecordItem.FusedSample(sample), "airpods_fused_${sample.earbudSide.label}",
              sample.rawPacketIndex, sample.sampleIndex
            )
          }
          coordinator.onRawForRecorder = { sample ->
            enqueueSample(
              RecordItem.RawSample(sample), "airpods_raw_${sample.streamKind}_${sample.earbudSide.label}",
              sample.rawPacketIndex, sample.sampleIndex
            )
          }
          coordinator.androidSensorSource.onSampleForRecorder = { sample, index ->
            synchronized(ingressLock) {
              if (queue === ch && sample.eventTimestampNs >= monoNow) {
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
          availableStorageBytes = queryAvailableStorageBytes(dir)
        )
      }
      coordinator.androidSensorSource.start(samplingConfig)
      check(_state.value.recordingError == null) { _state.value.recordingError.orEmpty() }

      // Live UI telemetry ticker (1 Hz)
      tickerJob = scope.launch {
        while (isActive) {
          val nowNs = SystemClock.elapsedRealtimeNanos()
          val durMs = (nowNs - startMonotonicNs) / 1_000_000L
          val dirSize = dir.listFiles()?.sumOf { it.length() } ?: 0L
          _state.update { state -> state.copy(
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
          ) }
          delay(1000L)
        }
      }

      sessionId
    }.onFailure { error ->
      cleanupSession(error)
    }
  }

  fun addMarker(type: SessionMarkerType, notes: String = "") = synchronized(ingressLock) {
    if (!_state.value.isRecording || type == SessionMarkerType.SESSION_START ||
      type == SessionMarkerType.SESSION_END) return@synchronized
    enqueueMarker(SessionEvent(
      System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos(),
      type, connectionManager.deviceRegistry.currentSegmentId(), notes.trim()
    ))
  }

  private fun enqueueMarker(event: SessionEvent) {
    if (enqueueControlOrRaw(RecordItem.Marker(event), "marker", null, null)) {
      markerCount.incrementAndGet()
      _state.update { state ->
        state.copy(markerCount = markerCount.get(), recentEvents = (listOf(event) + state.recentEvents).take(25))
      }
    }
  }

  fun recordClockAnchor(reason: ClockAnchorReason) = synchronized(ingressLock) {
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

  private suspend fun stopLocked(): Result<String?> {
    val dir = activeDir ?: return Result.success(null)
    val meta = activeMeta
    _state.update { it.copy(isFinalizing = true) }

    return runCatching {
      val fifoDrained = coordinator.androidSensorSource.flushHardwareFifo()
      coordinator.androidSensorSource.stop()
      val (anchor, endMono, ch) = connectionManager.betweenPackets {
        synchronized(ingressLock) {
          val (anchor, _) = clockAnchorManager.recordAnchor(
            connectionManager.deviceRegistry.currentSegmentId(), ClockAnchorReason.SESSION_END
          )
          val endMono = anchor.monotonicBeforeNs + (anchor.monotonicAfterNs - anchor.monotonicBeforeNs) / 2
          val ch = detachIngress()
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
          timestampCount = stream.timestampCount, timestampBasis = key.timestampBasis
        )
      }
      val missingList = buildList {
        for (side in listOf("left", "right")) {
          val name = "imu_${side}_fused"
          if (statsList.none { it.streamName == name }) add("$name (no samples written)")
        }
        inventory.filter { !it.available }.forEach { add("${it.stringType} (hardware unavailable)") }
      }
      val pipelineSnap = sessionMetrics.snapshot(endMono)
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
          pipelineMetrics = pipelineSnap,
          framesWithPreSessionBytes = framesWithPreSessionBytes,
          phoneFifoDrained = fifoDrained,
          rawPacketsWritten = packetCount.get()
        )
      )

      exportManager.writeManifest(dir)
      File(dir, "active_session.lock").delete()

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
      val meta = activeMeta
      if (dir != null && meta != null) {
        runCatching {
          File(dir, "metadata.json").writeText(JsonSerializer.sessionMetadataToJson(
            meta.copy(recoveredFromUncleanExit = true)
          ))
          File(dir, "active_session.lock").delete()
        }
      }
    }
    tickerJob?.cancelAndJoin()
    closingQueue = null
    writerJob = null
    tickerJob = null
    activeDir = null
    activeMeta = null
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
    val requestedAirPodsHz = connectionManager.requestedStreamHz.toDouble()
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
    val batteryWriter = files.text(File(dir, "battery_log.csv")).apply {
      write(
        "utc_ms,monotonic_ns,phone_battery_pct,phone_temp_c,phone_charging_state," +
          "airpod_left_pct,airpod_right_pct,available_storage_bytes,queue_util_pct,bt_status,stream_availability"
      )
      newLine()
    }

    var lastFlushMs = SystemClock.elapsedRealtime()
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
          bytes
        }
        is RecordItem.FusedSample -> {
          val sample = item.s
          val bytes = airPodsWriter.value.writeFused(sample)
          val key = WrittenStreamKey("imu_${sample.earbudSide.label.lowercase(Locale.ROOT)}_fused", "airpod_device",
            sample.sensorId, sample.connectionSegmentId, sample.segmentId)
          recordWrittenSample(key, requestedAirPodsHz, sample.sensorTimestampNs)
          sample.sensorTimestampNs?.let { timestamp ->
            driftEstimators.getOrPut(key) {
              ClockDriftEstimator("${sample.sensorId}_conn${sample.connectionSegmentId}_seg${sample.segmentId}",
                sample.segmentId, sample.connectionSegmentId)
            }.addObservation(timestamp, sample.hostMonotonicNs)
          }
          airPodCount.incrementAndGet()
          bytes
        }
        is RecordItem.RawSample -> {
          val sample = item.s
          val bytes = airPodsWriter.value.writeRaw(sample)
          val key = WrittenStreamKey("imu_${sample.earbudSide.label.lowercase(Locale.ROOT)}_raw_${sample.streamKind}", "host_receive",
            sample.sensorId, sample.connectionSegmentId, sample.segmentId)
          recordWrittenSample(key, requestedAirPodsHz, sample.hostMonotonicNs)
          airPodCount.incrementAndGet()
          bytes
        }
        is RecordItem.Packet -> {
          val bytes = packetWriter.write(item.p)
          if (item.p.direction == PacketDirection.RX) {
            if (firstWrittenRxIndex == null) firstWrittenRxIndex = item.p.packetIndex
            sessionMetrics.stage1RawSocketReads.incrementAndGet()
            sessionMetrics.stage2RawBytesReceived.addAndGet(item.p.payload.size.toLong())
          }
          packetCount.incrementAndGet()
          bytes
        }
        is RecordItem.Reassembled -> {
          val bytes = reassembledWriter.value.write(item.f)
          if (item.f.firstPacketIndex < (firstWrittenRxIndex ?: Long.MAX_VALUE)) framesWithPreSessionBytes++
          sessionMetrics.stage3ReassembledAacpFrames.incrementAndGet()
          bytes
        }
        is RecordItem.Marker -> eventsWriter.appendLineAndCount(JsonSerializer.eventToJsonLine(item.e))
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
      if (nowMs - lastFlushMs >= 2000L) {
        androidWriter.flush()
        packetWriter.flush()
        if (airPodsWriter.isInitialized()) airPodsWriter.value.flush()
        if (reassembledWriter.isInitialized()) reassembledWriter.value.flush()
        anchorsWriter.flush()
        eventsWriter.flush()
        batteryWriter.flush()
        lastFlushMs = nowMs
      }
    }
  }

  private fun recordWrittenSample(key: WrittenStreamKey, requestedHz: Double, timestampNs: Long?) {
    writtenStreams.getOrPut(key) { WrittenStream(requestedHz) }.record(timestampNs)
    sessionMetrics.stage8SamplesWrittenToStorage.incrementAndGet()
    connectionManager.pipelineMetrics.stage8SamplesWrittenToStorage.incrementAndGet()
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
