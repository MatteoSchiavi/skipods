package com.example.sensors

import com.example.diagnostics.UsbDiagnostics

import android.os.SystemClock
import com.example.bluetooth.AirPodsConnectionManager
import com.example.protocol.DispatchedRemoteHidReport
import com.example.protocol.EarbudSide
import com.example.protocol.InputReportOutcome
import com.example.protocol.RemoteHidKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

internal data class AirPodsSensorEpoch(val connection: Int, val sensor: Int)
internal data class DualAirPodsEpochs(val left: AirPodsSensorEpoch, val right: AirPodsSensorEpoch)
private data class TimedAirPodsSource(val epoch: AirPodsSensorEpoch, val sensorId: String)

/**
 * Coordinates independent Left, Right, and Identity-Unknown AirPods RemoteHID streams alongside
 * AndroidSensorSource.
 *
 * Key invariants:
 * - Zero unchecked tryEmit() calls: scientific recorder sinks use checked bounded channels separate
 *   from UI telemetry channels.
 * - Uses reception-time resolved EarbudSide from DispatchedRemoteHidReport; never routes UNKNOWN to RIGHT.
 * - Uses per-source lastSampleArrivalNs and configurable freshnessTimeoutMs to transition active
 *   streams to STREAM_STALE without leaving disconnected/switched earbuds marked active.
 * - Declares DUAL_VERIFIED only after overlapping independent motion streams are verified.
 */
class DualSensorCoordinator(
  private val connectionManager: AirPodsConnectionManager,
  val androidSensorSource: AndroidSensorSource,
  private val monoClockNs: () -> Long = { SystemClock.elapsedRealtimeNanos() },
  private val utcClockMs: () -> Long = { System.currentTimeMillis() }
) {
  companion object {
    const val DEFAULT_FRESHNESS_TIMEOUT_MS = 2000L
    const val UI_TELEMETRY_CHANNEL_CAPACITY = 512
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  private val _leftFused = MutableStateFlow<AirPodsFusedSample?>(null)
  val leftFused: StateFlow<AirPodsFusedSample?> = _leftFused.asStateFlow()

  private val _rightFused = MutableStateFlow<AirPodsFusedSample?>(null)
  val rightFused: StateFlow<AirPodsFusedSample?> = _rightFused.asStateFlow()

  private val _unknownFused = MutableStateFlow<AirPodsFusedSample?>(null)
  val unknownFused: StateFlow<AirPodsFusedSample?> = _unknownFused.asStateFlow()

  private val _latestRawAccel = MutableStateFlow<AirPodsRawSample?>(null)
  val latestRawAccel: StateFlow<AirPodsRawSample?> = _latestRawAccel.asStateFlow()

  private val _latestRawGyro = MutableStateFlow<AirPodsRawSample?>(null)
  val latestRawGyro: StateFlow<AirPodsRawSample?> = _latestRawGyro.asStateFlow()

  private val _leftStatus = MutableStateFlow(StreamSourceState.DISCONNECTED)
  val leftStatus: StateFlow<StreamSourceState> = _leftStatus.asStateFlow()

  private val _rightStatus = MutableStateFlow(StreamSourceState.DISCONNECTED)
  val rightStatus: StateFlow<StreamSourceState> = _rightStatus.asStateFlow()

  private val _unknownStatus = MutableStateFlow(StreamSourceState.DISCONNECTED)
  val unknownStatus: StateFlow<StreamSourceState> = _unknownStatus.asStateFlow()

  private val _leftStats = MutableStateFlow(StreamHealthStats("imu_left_fused"))
  val leftStats: StateFlow<StreamHealthStats> = _leftStats.asStateFlow()

  private val _rightStats = MutableStateFlow(StreamHealthStats("imu_right_fused"))
  val rightStats: StateFlow<StreamHealthStats> = _rightStats.asStateFlow()

  private val _unknownStats = MutableStateFlow(StreamHealthStats("imu_unknown_fused"))
  val unknownStats: StateFlow<StreamHealthStats> = _unknownStats.asStateFlow()

  private val _rawAccelStats = MutableStateFlow(StreamHealthStats("imu_raw_accel"))
  val rawAccelStats: StateFlow<StreamHealthStats> = _rawAccelStats.asStateFlow()

  private val _rawGyroStats = MutableStateFlow(StreamHealthStats("imu_raw_gyro"))
  val rawGyroStats: StateFlow<StreamHealthStats> = _rawGyroStats.asStateFlow()

  private val _freshnessTimeoutMs = MutableStateFlow(DEFAULT_FRESHNESS_TIMEOUT_MS)
  val freshnessTimeoutMs: StateFlow<Long> = _freshnessTimeoutMs.asStateFlow()

  private val _dualIndependenceNote = MutableStateFlow("Not verified")
  val dualIndependenceNote: StateFlow<String> = _dualIndependenceNote.asStateFlow()

  /** Bounded UI-only telemetry channels (never drop silently; recorder uses separate sink!). */
  private val _uiFusedChannel = Channel<AirPodsFusedSample>(UI_TELEMETRY_CHANNEL_CAPACITY)
  val uiFusedFlow: Flow<AirPodsFusedSample> = _uiFusedChannel.receiveAsFlow()

  private val _uiRawChannel = Channel<AirPodsRawSample>(UI_TELEMETRY_CHANNEL_CAPACITY)
  val uiRawFlow: Flow<AirPodsRawSample> = _uiRawChannel.receiveAsFlow()

  /** Reliable direct sinks wired by SessionRecorder (independent of UI telemetry). */
  @Volatile var onFusedForRecorder: ((AirPodsFusedSample) -> Unit)? = null
  @Volatile var onRawForRecorder: ((AirPodsRawSample) -> Unit)? = null

  /** Separate historical sample counters (never used by themselves to claim active or dual mode). */
  val leftHistoricalCount = AtomicLong(0)
  val rightHistoricalCount = AtomicLong(0)
  val unknownHistoricalCount = AtomicLong(0)
  val rawAccelHistoricalCount = AtomicLong(0)
  val rawGyroHistoricalCount = AtomicLong(0)

  private val leftTracker = CircularIntervalTracker(512, 10.0)
  private val rightTracker = CircularIntervalTracker(512, 10.0)
  private val unknownTracker = CircularIntervalTracker(512, 10.0)
  private val rawAccelTracker = CircularIntervalTracker(512, 10.0)
  private val rawGyroTracker = CircularIntervalTracker(512, 10.0)
  private val liveFusedStates = setOf(
    StreamSourceState.STREAM_ACTIVE, StreamSourceState.DUAL_CANDIDATE, StreamSourceState.DUAL_VERIFIED
  )

  @Volatile private var lastLeftArrivalNs = 0L
  @Volatile private var lastRightArrivalNs = 0L
  @Volatile private var lastUnknownArrivalNs = 0L
  @Volatile private var lastLeftSensorSeg = -1
  @Volatile private var lastRightSensorSeg = -1
  @Volatile private var requestedLeftInSeg = -1
  @Volatile private var requestedRightInSeg = -1
  @Volatile private var dualPhysicalVerified = false

  @Volatile private var latestLeftForUi: AirPodsFusedSample? = null
  @Volatile private var latestRightForUi: AirPodsFusedSample? = null
  @Volatile private var latestUnknownForUi: AirPodsFusedSample? = null
  @Volatile private var latestRawAccelForUi: AirPodsRawSample? = null
  @Volatile private var latestRawGyroForUi: AirPodsRawSample? = null

  // Track recent overlapping Left vs Right differences for controlled physical independence verification
  private var leftOnlyMotionPairs = 0
  private var rightOnlyMotionPairs = 0
  private var verifiedEpochs: DualAirPodsEpochs? = null
  private var evidenceEpochs: DualAirPodsEpochs? = null
  private var lastOverlapCheckNs = 0L
  private var lastPairedLeftNs = 0L
  private var lastPairedRightNs = 0L

  @Volatile
  var activeSessionId: String = "unassigned"

  init {
    connectionManager.onReportDispatched = { report ->
      processDispatchedReport(report)
    }

    connectionManager.onStreamRequested = { side, _ ->
      val curSeg = connectionManager.deviceRegistry.currentSensorSegmentId()
      when (side) {
        EarbudSide.LEFT -> requestedLeftInSeg = curSeg
        EarbudSide.RIGHT -> requestedRightInSeg = curSeg
        EarbudSide.UNKNOWN -> {
          requestedLeftInSeg = curSeg
          requestedRightInSeg = curSeg
        }
      }
      refreshStatuses(monoClockNs())
    }

    connectionManager.onStreamStopped = {
      resetPhysicalIndependenceVerification()
      lastLeftArrivalNs = 0L
      lastRightArrivalNs = 0L
      lastUnknownArrivalNs = 0L
      requestedLeftInSeg = -1
      requestedRightInSeg = -1
      refreshStatuses(monoClockNs())
    }

    connectionManager.aapSession.onPrimarySideChanged = { _, _, _ ->
      resetPhysicalIndependenceVerification()
    }

    // 1 Hz stats snapshot + stale freshness watchdog
    scope.launch {
      while (isActive) {
        val now = monoClockNs()
        refreshStatuses(now)
        publishStatsAndLatestUi(now)
        delay(500L)
      }
    }
  }

  fun setFreshnessTimeoutMs(ms: Long) {
    _freshnessTimeoutMs.value = ms.coerceIn(500L, 15_000L)
    refreshStatuses(monoClockNs())
  }

  fun resetPhysicalIndependenceVerification() = connectionManager.betweenPackets {
    dualPhysicalVerified = false
    verifiedEpochs = null
    evidenceEpochs = null
    leftOnlyMotionPairs = 0
    rightOnlyMotionPairs = 0
    lastOverlapCheckNs = 0
    lastPairedLeftNs = 0
    lastPairedRightNs = 0
    _dualIndependenceNote.value = "Reset — run controlled H3/H4/H5 movement test with both active"
    refreshStatuses(monoClockNs())
  }

  fun markDualIndependenceVerifiedIfOverlapping(): Boolean = connectionManager.betweenPackets {
    val now = monoClockNs()
    val epochs = independentEpochs(now, 500_000_000L) ?: overlappingFusedEpochs(now, 500_000_000L)
    val verified = epochs != null && (epochs.left.connection != epochs.right.connection ||
      (evidenceEpochs == epochs && leftOnlyMotionPairs >= 5 && rightOnlyMotionPairs >= 5))
    dualPhysicalVerified = verified
    verifiedEpochs = epochs.takeIf { verified }
    if (verified) {
      _dualIndependenceNote.value = "Campioni distinti e simultanei a sinistra e a destra"
    } else {
      _dualIndependenceNote.value = "Muovi un auricolare alla volta e tieni fermo l'altro. Sinistra: $leftOnlyMotionPairs · Destra: $rightOnlyMotionPairs"
    }
    UsbDiagnostics.record("dual_verification") {
      mapOf(
        "verified" to verified, "left_connection_segment" to epochs?.left?.connection,
        "right_connection_segment" to epochs?.right?.connection,
        "left_sensor_segment" to epochs?.left?.sensor, "right_sensor_segment" to epochs?.right?.sensor,
        "left_only_motion_pairs" to leftOnlyMotionPairs, "right_only_motion_pairs" to rightOnlyMotionPairs
      )
    }
    refreshStatuses(now)
    verified
  }

  internal fun verifiedDualEpochs(): DualAirPodsEpochs? = connectionManager.betweenPackets {
    val now = monoClockNs()
    val freshness = _freshnessTimeoutMs.value * 1_000_000L
    independentEpochs(now, freshness) ?: overlappingFusedEpochs(now, freshness)
      ?.takeIf { dualPhysicalVerified && verifiedEpochs == it }
  }

  private fun freshFusedSource(sample: AirPodsFusedSample?, nowNs: Long, freshnessNs: Long): TimedAirPodsSource? {
    if (sample == null || (sample.sensorTimestampNs ?: 0L) <= 0L ||
      nowNs - sample.hostMonotonicNs !in 0..freshnessNs ||
      !connectionManager.hasActiveSensorSegment(sample.connectionSegmentId, sample.segmentId)) return null
    val devices = connectionManager.connectionForSegment(sample.connectionSegmentId)?.deviceRegistry
    if (devices?.resolveActiveDevice(sample.wireDeviceId, sample.headerSideFlag)?.side != sample.earbudSide) return null
    return TimedAirPodsSource(AirPodsSensorEpoch(sample.connectionSegmentId, sample.segmentId), sample.sensorId)
  }

  private fun independentEpochs(now: Long, freshness: Long): DualAirPodsEpochs? {
    if (!connectionManager.hasIndependentPairSelection()) return null
    fun source(side: EarbudSide, fused: AirPodsFusedSample?) =
      freshFusedSource(fused, now, freshness) ?: connectionManager.freshRawMotion(side, now, freshness)?.let {
        TimedAirPodsSource(AirPodsSensorEpoch(it.connectionSegmentId, it.segmentId), it.sensorId)
      }
    val left = source(EarbudSide.LEFT, latestLeftForUi) ?: return null
    val right = source(EarbudSide.RIGHT, latestRightForUi) ?: return null
    return if (left.epoch.connection != right.epoch.connection && left.sensorId != right.sensorId) {
      DualAirPodsEpochs(left.epoch, right.epoch)
    } else null
  }

  private fun overlappingFusedEpochs(now: Long, freshness: Long): DualAirPodsEpochs? {
    val left = latestLeftForUi ?: return null
    val right = latestRightForUi ?: return null
    val leftSource = freshFusedSource(left, now, freshness) ?: return null
    val rightSource = freshFusedSource(right, now, freshness) ?: return null
    if (leftSource.epoch != rightSource.epoch || leftSource.sensorId == rightSource.sensorId ||
      (left.wireDeviceId == right.wireDeviceId && (left.headerSideFlag and 2) == (right.headerSideFlag and 2))) return null
    return DualAirPodsEpochs(leftSource.epoch, rightSource.epoch)
  }

  fun processDispatchedReport(report: DispatchedRemoteHidReport) {
    val sub = report.subPacket
    if (sub.kind != RemoteHidKind.INPUT_REPORT) return

    val arrivalNs = report.arrivalMonotonicNs
    val utcMs = utcClockMs()
    val side = report.resolvedSide
    val dev = report.activeDevice
    val segId = report.sensorSegmentId
    val connSegId = report.connectionSegmentId
    val sourceConnection = connectionManager.connectionForSegment(connSegId) ?: return
    val metrics = sourceConnection.pipelineMetrics

    when {
      dev == null || (!dev.isDevmotion6 && !dev.isRawAccel && !dev.isRawGyro) -> {
        metrics.parserErrors.incrementAndGet()
        sourceConnection.aapSession.recordInputReportOutcome(
          InputReportOutcome.REJECTED,
          "Unclassified or non-IMU service '${dev?.accessoryService ?: dev?.serviceName}' (wireId=${sub.deviceId}, len=${sub.payload.size})"
        )
      }

      dev.isDevmotion6 -> {
        val sampleIndex = when (side) {
          EarbudSide.LEFT -> leftHistoricalCount.incrementAndGet()
          EarbudSide.RIGHT -> rightHistoricalCount.incrementAndGet()
          EarbudSide.UNKNOWN -> unknownHistoricalCount.incrementAndGet()
        }
        val decoded = FusedMotionDecoder.decode(
          payload = sub.payload,
          sessionId = activeSessionId,
          sensorId = report.sensorId,
          earbudSide = side,
          identitySource = report.identitySource,
          connectionSegmentId = connSegId,
          segmentId = segId,
          sampleIndex = sampleIndex,
          subPacketTimestampRaw = sub.deviceTimestampRaw,
          hostMonotonicNs = arrivalNs,
          hostUtcMs = utcMs,
          rawPacketIndex = sub.rawPacketIndex,
          subPacketIndex = sub.subPacketIndex,
          generationCounter = sub.generationCounter,
          wireDeviceId = sub.deviceId,
          rawSideBit = sub.rawSideBit,
          headerSideFlag = sub.headerSideFlag
        )

        if (decoded == null) {
          metrics.parserErrors.incrementAndGet()
          sourceConnection.aapSession.recordInputReportOutcome(
            InputReportOutcome.REJECTED,
            "FusedMotionDecoder rejected pkt=#${sub.rawPacketIndex}.${sub.subPacketIndex} (wireId=${sub.deviceId}, len=${sub.payload.size})"
          )
          return
        }

        sourceConnection.observeMotion(arrivalNs, decoded)
        metrics.stage5ValidDecodedSamples.incrementAndGet()
        metrics.hostIntervalTracker.record(arrivalNs)
        decoded.sensorTimestampNs?.takeIf { it > 0L }?.let { metrics.deviceIntervalTracker.record(it) }

        val counterInt = decoded.sampleCounter?.toInt()
        val isCounterDup = side == sourceConnection.aapSession.primarySide.value &&
          metrics.counterTracker.record(counterInt, segId)
        if (isCounterDup) {
          metrics.duplicateReports.incrementAndGet()
        }

        val prev = when (side) {
          EarbudSide.LEFT -> latestLeftForUi
          EarbudSide.RIGHT -> latestRightForUi
          EarbudSide.UNKNOWN -> latestUnknownForUi
        }
        val unchanged = prev != null && isFusedSampleUnchanged(prev, decoded)
        sourceConnection.aapSession.recordInputReportOutcome(
          if (unchanged) InputReportOutcome.UNCHANGED else InputReportOutcome.PROPAGATED
        )

        // Stage 6: Direct reliable dispatch to recorder (overflow-checked)
        metrics.stage6SamplesDispatched.incrementAndGet()
        onFusedForRecorder?.invoke(decoded)

        // Stage 9: Checked UI telemetry channel (zero silent drops!)
        val uiSend = _uiFusedChannel.trySend(decoded)
        if (uiSend.isSuccess) {
          metrics.stage9SamplesDeliveredToUi.incrementAndGet()
        } else {
          metrics.uiTelemetryDrops.incrementAndGet()
        }

        val repeatedTimestamp = prev != null && prev.connectionSegmentId == connSegId && prev.segmentId == segId &&
          decoded.sensorTimestampNs != null && decoded.sensorTimestampNs > 0L &&
          decoded.sensorTimestampNs == prev.sensorTimestampNs && unchanged
        val anomalousSample = isCounterDup || repeatedTimestamp || side == EarbudSide.UNKNOWN ||
          decoded.qualityFlags and (FusedMotionDecoder.FLAG_NON_STANDARD_LENGTH or
            FusedMotionDecoder.FLAG_QUAT_CLAMPED or FusedMotionDecoder.FLAG_ZERO_SENSOR_TIMESTAMP) != 0
        if (connectionManager.logPacketDetails || anomalousSample) UsbDiagnostics.record("fused_sample") { mapOf(
          "session_id" to decoded.sessionId, "sensor_id" to decoded.sensorId, "side" to decoded.earbudSide.name,
          "connection_segment" to decoded.connectionSegmentId, "sensor_segment" to decoded.segmentId,
          "packet_index" to decoded.rawPacketIndex, "sub_packet_index" to decoded.subPacketIndex,
          "sample_index" to decoded.sampleIndex, "sensor_timestamp_ns" to decoded.sensorTimestampNs,
          "host_monotonic_ns" to decoded.hostMonotonicNs, "sample_counter" to decoded.sampleCounter,
          "quality_flags" to decoded.qualityFlags, "counter_duplicate" to isCounterDup,
          "repeated_timestamp" to repeatedTimestamp, "qw" to decoded.qw, "qx" to decoded.qx,
          "qy" to decoded.qy, "qz" to decoded.qz,
          "gyro_x" to decoded.gyroXDps, "gyro_y" to decoded.gyroYDps, "gyro_z" to decoded.gyroZDps,
          "accel_x" to decoded.userAccelXG, "accel_y" to decoded.userAccelYG, "accel_z" to decoded.userAccelZG,
          "gravity_x" to decoded.gravityXG, "gravity_y" to decoded.gravityYG, "gravity_z" to decoded.gravityZG
        ) }
        if (repeatedTimestamp) return
        sourceConnection.observeFusedStream(decoded)
        when (side) {
          EarbudSide.LEFT -> {
            latestLeftForUi = decoded
            lastLeftArrivalNs = arrivalNs
            lastLeftSensorSeg = segId
            leftTracker.record(arrivalNs)
            if (connectionManager.operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS) {
              _leftFused.value = decoded
            }
          }
          EarbudSide.RIGHT -> {
            latestRightForUi = decoded
            lastRightArrivalNs = arrivalNs
            lastRightSensorSeg = segId
            rightTracker.record(arrivalNs)
            if (connectionManager.operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS) {
              _rightFused.value = decoded
            }
          }
          EarbudSide.UNKNOWN -> {
            latestUnknownForUi = decoded
            lastUnknownArrivalNs = arrivalNs
            unknownTracker.record(arrivalNs)
            if (connectionManager.operatingMode.value == OperatingMode.DEEP_DIAGNOSTICS) {
              _unknownFused.value = decoded
            }
          }
        }

        checkOverlappingIndependence(arrivalNs)
      }

      dev.isRawAccel -> {
        val sampleIndex = rawAccelHistoricalCount.incrementAndGet()
        val raw = AccelerometerDecoder.decode(
          payload = sub.payload,
          parsedDescriptor = dev.parsedDescriptor,
          reportIdHint = sub.reportId,
          sessionId = activeSessionId,
          sensorId = report.sensorId,
          earbudSide = side,
          identitySource = report.identitySource,
          connectionSegmentId = connSegId,
          segmentId = segId,
          sampleIndex = sampleIndex,
          sensorTimestampRaw = sub.deviceTimestampRaw,
          hostMonotonicNs = arrivalNs,
          hostUtcMs = utcMs,
          statusFlags = sub.statusByte,
          rawPacketIndex = sub.rawPacketIndex,
          subPacketIndex = sub.subPacketIndex,
          generationCounter = sub.generationCounter,
          wireDeviceId = sub.deviceId
        )
        if (raw == null) {
          metrics.parserErrors.incrementAndGet()
          sourceConnection.aapSession.recordInputReportOutcome(
            InputReportOutcome.REJECTED,
            "AccelerometerDecoder rejected payloadLen=${sub.payload.size}"
          )
          return
        }
        metrics.stage5ValidDecodedSamples.incrementAndGet()
        rawAccelTracker.record(arrivalNs)
        latestRawAccelForUi = raw
        sourceConnection.aapSession.recordInputReportOutcome(InputReportOutcome.PROPAGATED)
        metrics.stage6SamplesDispatched.incrementAndGet()
        sourceConnection.observeMotion(arrivalNs)
        sourceConnection.observeRawStream(raw)
        logRawSample(raw)
        onRawForRecorder?.invoke(raw)
        if (_uiRawChannel.trySend(raw).isSuccess) {
          metrics.stage9SamplesDeliveredToUi.incrementAndGet()
        } else {
          metrics.uiTelemetryDrops.incrementAndGet()
        }
        when (side) {
          EarbudSide.LEFT -> lastLeftArrivalNs = arrivalNs
          EarbudSide.RIGHT -> lastRightArrivalNs = arrivalNs
          EarbudSide.UNKNOWN -> lastUnknownArrivalNs = arrivalNs
        }
      }

      dev.isRawGyro -> {
        val sampleIndex = rawGyroHistoricalCount.incrementAndGet()
        val raw = GyroscopeDecoder.decode(
          payload = sub.payload,
          parsedDescriptor = dev.parsedDescriptor,
          reportIdHint = sub.reportId,
          sessionId = activeSessionId,
          sensorId = report.sensorId,
          earbudSide = side,
          identitySource = report.identitySource,
          connectionSegmentId = connSegId,
          segmentId = segId,
          sampleIndex = sampleIndex,
          sensorTimestampRaw = sub.deviceTimestampRaw,
          hostMonotonicNs = arrivalNs,
          hostUtcMs = utcMs,
          statusFlags = sub.statusByte,
          rawPacketIndex = sub.rawPacketIndex,
          subPacketIndex = sub.subPacketIndex,
          generationCounter = sub.generationCounter,
          wireDeviceId = sub.deviceId
        )
        if (raw == null) {
          metrics.parserErrors.incrementAndGet()
          sourceConnection.aapSession.recordInputReportOutcome(
            InputReportOutcome.REJECTED,
            "GyroscopeDecoder rejected payloadLen=${sub.payload.size}"
          )
          return
        }
        metrics.stage5ValidDecodedSamples.incrementAndGet()
        rawGyroTracker.record(arrivalNs)
        latestRawGyroForUi = raw
        sourceConnection.aapSession.recordInputReportOutcome(InputReportOutcome.PROPAGATED)
        metrics.stage6SamplesDispatched.incrementAndGet()
        sourceConnection.observeMotion(arrivalNs)
        sourceConnection.observeRawStream(raw)
        logRawSample(raw)
        onRawForRecorder?.invoke(raw)
        if (_uiRawChannel.trySend(raw).isSuccess) {
          metrics.stage9SamplesDeliveredToUi.incrementAndGet()
        } else {
          metrics.uiTelemetryDrops.incrementAndGet()
        }
        when (side) {
          EarbudSide.LEFT -> lastLeftArrivalNs = arrivalNs
          EarbudSide.RIGHT -> lastRightArrivalNs = arrivalNs
          EarbudSide.UNKNOWN -> lastUnknownArrivalNs = arrivalNs
        }
      }
    }
  }

  private fun logRawSample(sample: AirPodsRawSample) {
    if (!connectionManager.logPacketDetails && sample.sensorTimestampNs != null &&
      sample.earbudSide != EarbudSide.UNKNOWN) return
    UsbDiagnostics.record("raw_sample") { mapOf(
      "session_id" to sample.sessionId, "sensor_id" to sample.sensorId, "side" to sample.earbudSide.name,
      "stream" to sample.streamKind, "connection_segment" to sample.connectionSegmentId,
      "sensor_segment" to sample.segmentId, "packet_index" to sample.rawPacketIndex,
      "sub_packet_index" to sample.subPacketIndex, "sample_index" to sample.sampleIndex,
      "sensor_timestamp_raw" to sample.sensorTimestampRaw, "sensor_timestamp_ns" to sample.sensorTimestampNs,
      "host_monotonic_ns" to sample.hostMonotonicNs,
      "raw_x" to sample.rawX, "raw_y" to sample.rawY, "raw_z" to sample.rawZ,
      "physical_x" to sample.physicalX, "physical_y" to sample.physicalY, "physical_z" to sample.physicalZ,
      "units" to sample.units, "units_verified" to sample.unitsVerifiedFromDescriptor,
      "layout" to sample.layoutSource, "status" to sample.statusFlags
    ) }
  }

  private fun checkOverlappingIndependence(nowNs: Long) {
    val l = latestLeftForUi ?: return
    val r = latestRightForUi ?: return
    if (l.connectionSegmentId != r.connectionSegmentId || l.segmentId != r.segmentId ||
      l.sensorId == r.sensorId || (l.wireDeviceId == r.wireDeviceId &&
        (l.headerSideFlag and 2) == (r.headerSideFlag and 2)) ||
      (l.sensorTimestampNs ?: 0L) <= 0L || (r.sensorTimestampNs ?: 0L) <= 0L ||
      abs(l.hostMonotonicNs - r.hostMonotonicNs) > 40_000_000L) return
    val epoch = AirPodsSensorEpoch(l.connectionSegmentId, l.segmentId)
    val epochs = DualAirPodsEpochs(epoch, epoch)
    if (evidenceEpochs != epochs) {
      evidenceEpochs = epochs
      leftOnlyMotionPairs = 0
      rightOnlyMotionPairs = 0
      lastOverlapCheckNs = 0
      lastPairedLeftNs = 0
      lastPairedRightNs = 0
    }
    if (nowNs - lastOverlapCheckNs < 25_000_000L ||
      l.hostMonotonicNs <= lastPairedLeftNs || r.hostMonotonicNs <= lastPairedRightNs) return
    lastOverlapCheckNs = nowNs
    lastPairedLeftNs = l.hostMonotonicNs
    lastPairedRightNs = r.hostMonotonicNs
    val leftSpeed = abs(l.gyroXDps) + abs(l.gyroYDps) + abs(l.gyroZDps)
    val rightSpeed = abs(r.gyroXDps) + abs(r.gyroYDps) + abs(r.gyroZDps)
    if (leftSpeed > 30f && rightSpeed < 8f) leftOnlyMotionPairs++
    if (rightSpeed > 30f && leftSpeed < 8f) rightOnlyMotionPairs++

  }

  fun refreshStatuses(nowNs: Long = monoClockNs()) {
    if (!connectionManager.hasConnectedAirPods()) {
      _leftStatus.value = StreamSourceState.DISCONNECTED
      _rightStatus.value = StreamSourceState.DISCONNECTED
      _unknownStatus.value = StreamSourceState.DISCONNECTED
      return
    }

    val timeoutNs = _freshnessTimeoutMs.value * 1_000_000L
    val activeDevices = connectionManager.connectedMotionDevices()
    val curSeg = connectionManager.deviceRegistry.currentSensorSegmentId()

    fun current(sample: AirPodsFusedSample?) = sample != null &&
      connectionManager.hasActiveSensorSegment(sample.connectionSegmentId, sample.segmentId)
    val leftCurrent = current(latestLeftForUi)
    val rightCurrent = current(latestRightForUi)
    val unknownCurrent = current(latestUnknownForUi)
    val leftActive = (leftCurrent && lastLeftArrivalNs > 0 && nowNs - lastLeftArrivalNs in 0..timeoutNs) ||
      connectionManager.freshRawMotion(EarbudSide.LEFT, nowNs, timeoutNs) != null
    val rightActive = (rightCurrent && lastRightArrivalNs > 0 && nowNs - lastRightArrivalNs in 0..timeoutNs) ||
      connectionManager.freshRawMotion(EarbudSide.RIGHT, nowNs, timeoutNs) != null
    val unknownActive = unknownCurrent && lastUnknownArrivalNs > 0 && nowNs - lastUnknownArrivalNs in 0..timeoutNs
    val verified = verifiedDualEpochs() != null

    val prevLeft = _leftStatus.value
    val prevRight = _rightStatus.value

    val newLeft = when {
      leftActive && rightActive ->
        if (verified) StreamSourceState.DUAL_VERIFIED else StreamSourceState.DUAL_CANDIDATE
      leftActive -> StreamSourceState.STREAM_ACTIVE
      leftCurrent && lastLeftArrivalNs > 0L -> StreamSourceState.STREAM_STALE
      requestedLeftInSeg == curSeg -> StreamSourceState.STREAM_REQUESTED
      activeDevices.any { it.side == EarbudSide.LEFT && (it.isDevmotion6 || it.isRawGyro) } -> StreamSourceState.DISCOVERED
      else -> StreamSourceState.UNAVAILABLE
    }

    val newRight = when {
      leftActive && rightActive ->
        if (verified) StreamSourceState.DUAL_VERIFIED else StreamSourceState.DUAL_CANDIDATE
      rightActive -> StreamSourceState.STREAM_ACTIVE
      rightCurrent && lastRightArrivalNs > 0L -> StreamSourceState.STREAM_STALE
      requestedRightInSeg == curSeg -> StreamSourceState.STREAM_REQUESTED
      activeDevices.any { it.side == EarbudSide.RIGHT && (it.isDevmotion6 || it.isRawGyro) } -> StreamSourceState.DISCOVERED
      else -> StreamSourceState.UNAVAILABLE
    }

    val newUnknown = when {
      unknownActive -> StreamSourceState.IDENTITY_UNKNOWN
      unknownCurrent && lastUnknownArrivalNs > 0L -> StreamSourceState.STREAM_STALE
      else -> StreamSourceState.UNAVAILABLE
    }

    if (prevLeft == StreamSourceState.STREAM_ACTIVE && newLeft == StreamSourceState.STREAM_STALE) {
      connectionManager.pipelineMetrics.staleEvents.incrementAndGet()
    }
    if (prevRight == StreamSourceState.STREAM_ACTIVE && newRight == StreamSourceState.STREAM_STALE) {
      connectionManager.pipelineMetrics.staleEvents.incrementAndGet()
    }

    _leftStatus.value = newLeft
    _rightStatus.value = newRight
    _unknownStatus.value = newUnknown
  }

  private fun publishStatsAndLatestUi(nowNs: Long) {
    val activeDevs = connectionManager.connectedMotionDevices()
    val timeoutNs = _freshnessTimeoutMs.value * 1_000_000L
    val leftStatus = _leftStatus.value
    val rightStatus = _rightStatus.value
    val up = if (connectionManager.pipelineMetrics.startMonotonicNs > 0L) {
      (nowNs - connectionManager.pipelineMetrics.startMonotonicNs) / 1_000_000L
    } else 0L

    _leftFused.value = latestLeftForUi
    _rightFused.value = latestRightForUi
    _unknownFused.value = latestUnknownForUi
    _latestRawAccel.value = latestRawAccelForUi
    _latestRawGyro.value = latestRawGyroForUi

    _leftStats.value = leftTracker.snapshotHealth(
      streamName = "imu_left_fused",
      requestedHz = connectionManager.requestedStreamHz.toDouble(),
      isAvailable = activeDevs.any { it.side == EarbudSide.LEFT && it.isDevmotion6 },
      isActive = leftStatus in liveFusedStates,
      uptimeMs = up
    )
    _rightStats.value = rightTracker.snapshotHealth(
      streamName = "imu_right_fused",
      requestedHz = connectionManager.requestedStreamHz.toDouble(),
      isAvailable = activeDevs.any { it.side == EarbudSide.RIGHT && it.isDevmotion6 },
      isActive = rightStatus in liveFusedStates,
      uptimeMs = up
    )
    _unknownStats.value = unknownTracker.snapshotHealth(
      streamName = "imu_unknown_fused",
      requestedHz = connectionManager.requestedStreamHz.toDouble(),
      isAvailable = unknownHistoricalCount.get() > 0L,
      isActive = _unknownStatus.value == StreamSourceState.IDENTITY_UNKNOWN,
      uptimeMs = up
    )
    _rawAccelStats.value = rawAccelTracker.snapshotHealth(
      streamName = "imu_raw_accel",
      requestedHz = connectionManager.requestedStreamHz.toDouble(),
      isAvailable = activeDevs.any { it.isRawAccel },
      isActive = rawAccelHistoricalCount.get() > 0L &&
        (_rawAccelStats.value.lastSampleArrivalNs.let { it > 0L && (nowNs - it) <= timeoutNs }),
      uptimeMs = up
    )
    _rawGyroStats.value = rawGyroTracker.snapshotHealth(
      streamName = "imu_raw_gyro",
      requestedHz = connectionManager.requestedStreamHz.toDouble(),
      isAvailable = activeDevs.any { it.isRawGyro },
      isActive = rawGyroHistoricalCount.get() > 0L &&
        (_rawGyroStats.value.lastSampleArrivalNs.let { it > 0L && (nowNs - it) <= timeoutNs }),
      uptimeMs = up
    )
  }

  private fun isFusedSampleUnchanged(prev: AirPodsFusedSample, curr: AirPodsFusedSample): Boolean {
    return prev.qw == curr.qw &&
      prev.qx == curr.qx &&
      prev.qy == curr.qy &&
      prev.qz == curr.qz &&
      prev.gyroXDps == curr.gyroXDps &&
      prev.gyroYDps == curr.gyroYDps &&
      prev.gyroZDps == curr.gyroZDps &&
      prev.userAccelXG == curr.userAccelXG &&
      prev.userAccelYG == curr.userAccelYG &&
      prev.userAccelZG == curr.userAccelZG &&
      prev.gravityXG == curr.gravityXG &&
      prev.gravityYG == curr.gravityYG &&
      prev.gravityZG == curr.gravityZG &&
      prev.sampleCounter == curr.sampleCounter
  }

  fun currentDualMode(): DualAcquisitionMode {
    val l = _leftStatus.value
    val r = _rightStatus.value
    val u = _unknownStatus.value
    val hasLeft = l in liveFusedStates
    val hasRight = r in liveFusedStates
    val hasUnknown = u == StreamSourceState.IDENTITY_UNKNOWN
    return when {
      l == StreamSourceState.DUAL_VERIFIED && r == StreamSourceState.DUAL_VERIFIED -> DualAcquisitionMode.PHONE_PLUS_DUAL
      hasLeft && hasRight -> DualAcquisitionMode.PHONE_PLUS_DUAL_CANDIDATE
      hasLeft -> DualAcquisitionMode.PHONE_PLUS_LEFT
      hasRight -> DualAcquisitionMode.PHONE_PLUS_RIGHT
      hasUnknown -> DualAcquisitionMode.PHONE_PLUS_UNKNOWN
      else -> DualAcquisitionMode.PHONE_ONLY
    }
  }
}
