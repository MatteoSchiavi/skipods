package com.example.sensors

import android.os.SystemClock
import com.example.bluetooth.AirPodsConnectionManager
import com.example.bluetooth.TransportConnectionState
import com.example.protocol.EarbudIdentityResolver
import com.example.protocol.EarbudSide
import com.example.protocol.RemoteHidKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates independent Left/Right AirPods RemoteHID streams alongside AndroidSensorSource.
 * Supports partial acquisition resilience (0, 1, or 2 earbuds) and never presents primary-earbud
 * switching as simultaneous dual-earbud acquisition.
 */
class DualSensorCoordinator(
  private val connectionManager: AirPodsConnectionManager,
  val androidSensorSource: AndroidSensorSource
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  private val _leftFused = MutableStateFlow<AirPodsFusedSample?>(null)
  val leftFused: StateFlow<AirPodsFusedSample?> = _leftFused.asStateFlow()

  private val _rightFused = MutableStateFlow<AirPodsFusedSample?>(null)
  val rightFused: StateFlow<AirPodsFusedSample?> = _rightFused.asStateFlow()

  private val _leftStatus = MutableStateFlow(EarbudConnectionStatus.DISCONNECTED)
  val leftStatus: StateFlow<EarbudConnectionStatus> = _leftStatus.asStateFlow()

  private val _rightStatus = MutableStateFlow(EarbudConnectionStatus.DISCONNECTED)
  val rightStatus: StateFlow<EarbudConnectionStatus> = _rightStatus.asStateFlow()

  private val _leftStats = MutableStateFlow(StreamHealthStats("imu_left_fused"))
  val leftStats: StateFlow<StreamHealthStats> = _leftStats.asStateFlow()

  private val _rightStats = MutableStateFlow(StreamHealthStats("imu_right_fused"))
  val rightStats: StateFlow<StreamHealthStats> = _rightStats.asStateFlow()

  private val _fusedSamples = MutableSharedFlow<AirPodsFusedSample>(extraBufferCapacity = 512)
  val fusedSamples: SharedFlow<AirPodsFusedSample> = _fusedSamples.asSharedFlow()

  private val _rawSamples = MutableSharedFlow<AirPodsRawSample>(extraBufferCapacity = 512)
  val rawSamples: SharedFlow<AirPodsRawSample> = _rawSamples.asSharedFlow()

  private val leftSampleCounter = AtomicLong(0)
  private val rightSampleCounter = AtomicLong(0)
  private val leftTracker = RateTracker("imu_left_fused", 100.0)
  private val rightTracker = RateTracker("imu_right_fused", 100.0)

  @Volatile
  var activeSessionId: String = "unassigned"

  init {
    scope.launch {
      connectionManager.subPackets.collect { (sub, arrivalNs) ->
        if (sub.kind != RemoteHidKind.INPUT_REPORT) return@collect
        val dev = connectionManager.deviceRegistry.resolveDevice(sub.deviceId, sub.sideFromDeviceIdBit)
        val effectiveSide = EarbudIdentityResolver.resolveEffectiveSide(
          device = dev,
          subPacket = sub,
          aapPrimarySide = connectionManager.aapSession.primarySide.value
        )
        val utcMs = System.currentTimeMillis()
        val sensorId = dev?.serialHash ?: "ap3_${effectiveSide.label}_${sub.rawDeviceId}"
        val segId = dev?.segmentId ?: connectionManager.deviceRegistry.currentSegmentId()

        when {
          dev != null && !dev.isDevmotion6 && !dev.isRawAccel && !dev.isRawGyro -> {
            connectionManager.aapSession.recordInputReportOutcome(
              com.example.protocol.InputReportOutcome.REJECTED,
              "Non-IMU service '${dev.accessoryService ?: dev.serviceName}' (devId=${sub.deviceId}, len=${sub.payload.size})"
            )
          }

          dev == null || dev.isDevmotion6 -> {
            val idx = if (effectiveSide == EarbudSide.LEFT) {
              leftSampleCounter.incrementAndGet()
            } else {
              rightSampleCounter.incrementAndGet()
            }
            val decoded = FusedMotionDecoder.decode(
              payload = sub.payload,
              sessionId = activeSessionId,
              sensorId = sensorId,
              earbudSide = effectiveSide,
              segmentId = segId,
              sampleIndex = idx,
              subPacketTimestampRaw = sub.deviceTimestampRaw,
              hostMonotonicNs = arrivalNs,
              hostUtcMs = utcMs,
              rawPacketIndex = sub.generationCounter.toLong()
            )
            if (decoded == null) {
              connectionManager.aapSession.recordInputReportOutcome(
                com.example.protocol.InputReportOutcome.REJECTED,
                "FusedMotionDecoder returned null (devId=${sub.deviceId}, payloadLen=${sub.payload.size})"
              )
            } else {
              val prev = if (effectiveSide == EarbudSide.LEFT) _leftFused.value else _rightFused.value
              val unchanged = prev != null && isFusedSampleUnchanged(prev, decoded)
              connectionManager.aapSession.recordInputReportOutcome(
                if (unchanged) com.example.protocol.InputReportOutcome.UNCHANGED
                else com.example.protocol.InputReportOutcome.PROPAGATED
              )
              _fusedSamples.tryEmit(decoded)
              if (effectiveSide == EarbudSide.LEFT) {
                _leftFused.value = decoded
                leftTracker.record(arrivalNs)
                _leftStats.value = leftTracker.snapshot(isAvailable = true, isActive = true, uptimeMs = 0L)
              } else {
                _rightFused.value = decoded
                rightTracker.record(arrivalNs)
                _rightStats.value = rightTracker.snapshot(isAvailable = true, isActive = true, uptimeMs = 0L)
              }
              updateStatuses()
            }
          }

          dev.isRawAccel -> {
            val idx = if (effectiveSide == EarbudSide.LEFT) leftSampleCounter.incrementAndGet() else rightSampleCounter.incrementAndGet()
            val raw = AccelerometerDecoder.decode(
              payload = sub.payload,
              sessionId = activeSessionId,
              sensorId = sensorId,
              earbudSide = effectiveSide,
              segmentId = segId,
              sampleIndex = idx,
              sensorTimestampRaw = sub.deviceTimestampRaw,
              hostMonotonicNs = arrivalNs,
              hostUtcMs = utcMs,
              statusFlags = sub.statusByte,
              rawPacketIndex = sub.generationCounter.toLong()
            )
            if (raw != null) {
              connectionManager.aapSession.recordInputReportOutcome(com.example.protocol.InputReportOutcome.PROPAGATED)
              _rawSamples.tryEmit(raw)
            } else {
              connectionManager.aapSession.recordInputReportOutcome(
                com.example.protocol.InputReportOutcome.REJECTED,
                "AccelerometerDecoder returned null (payloadLen=${sub.payload.size})"
              )
            }
          }

          dev.isRawGyro -> {
            val idx = if (effectiveSide == EarbudSide.LEFT) leftSampleCounter.incrementAndGet() else rightSampleCounter.incrementAndGet()
            val raw = GyroscopeDecoder.decode(
              payload = sub.payload,
              sessionId = activeSessionId,
              sensorId = sensorId,
              earbudSide = effectiveSide,
              segmentId = segId,
              sampleIndex = idx,
              sensorTimestampRaw = sub.deviceTimestampRaw,
              hostMonotonicNs = arrivalNs,
              hostUtcMs = utcMs,
              statusFlags = sub.statusByte,
              rawPacketIndex = sub.generationCounter.toLong()
            )
            if (raw != null) {
              connectionManager.aapSession.recordInputReportOutcome(com.example.protocol.InputReportOutcome.PROPAGATED)
              _rawSamples.tryEmit(raw)
            } else {
              connectionManager.aapSession.recordInputReportOutcome(
                com.example.protocol.InputReportOutcome.REJECTED,
                "GyroscopeDecoder returned null (payloadLen=${sub.payload.size})"
              )
            }
          }
        }
      }
    }

    scope.launch {
      connectionManager.transportDiagnostics.collect {
        updateStatuses()
      }
    }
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
    val hasLeft = _leftStatus.value == EarbudConnectionStatus.SINGLE_STREAM_ACTIVE ||
      _leftStatus.value == EarbudConnectionStatus.DUAL_STREAM_VERIFIED
    val hasRight = _rightStatus.value == EarbudConnectionStatus.SINGLE_STREAM_ACTIVE ||
      _rightStatus.value == EarbudConnectionStatus.DUAL_STREAM_VERIFIED
    return when {
      hasLeft && hasRight -> DualAcquisitionMode.PHONE_PLUS_DUAL
      hasLeft -> DualAcquisitionMode.PHONE_PLUS_LEFT
      hasRight -> DualAcquisitionMode.PHONE_PLUS_RIGHT
      else -> DualAcquisitionMode.PHONE_ONLY
    }
  }

  private fun updateStatuses() {
    val diag = connectionManager.transportDiagnostics.value
    if (diag.state != TransportConnectionState.CONNECTED) {
      _leftStatus.value = EarbudConnectionStatus.DISCONNECTED
      _rightStatus.value = EarbudConnectionStatus.DISCONNECTED
      return
    }
    val hasLeftSamples = leftSampleCounter.get() > 0
    val hasRightSamples = rightSampleCounter.get() > 0
    when {
      hasLeftSamples && hasRightSamples -> {
        _leftStatus.value = EarbudConnectionStatus.DUAL_STREAM_VERIFIED
        _rightStatus.value = EarbudConnectionStatus.DUAL_STREAM_VERIFIED
      }
      hasLeftSamples -> {
        _leftStatus.value = EarbudConnectionStatus.SINGLE_STREAM_ACTIVE
        _rightStatus.value = EarbudConnectionStatus.STREAM_UNAVAILABLE
      }
      hasRightSamples -> {
        _leftStatus.value = EarbudConnectionStatus.STREAM_UNAVAILABLE
        _rightStatus.value = EarbudConnectionStatus.SINGLE_STREAM_ACTIVE
      }
      else -> {
        _leftStatus.value = EarbudConnectionStatus.CONNECTED_WITHOUT_IMU
        _rightStatus.value = EarbudConnectionStatus.CONNECTED_WITHOUT_IMU
      }
    }
  }
}
