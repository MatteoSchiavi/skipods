package com.example.synchronization

import kotlin.math.sqrt

data class SyncEstimate(
  val sourceId: String,
  val segmentId: Int,
  val connectionSegmentId: Int = 1,
  val sampleCount: Long,
  val zeroOrInvalidTimestampCount: Long = 0L,
  val slopeA: Double,
  val offsetBNs: Double,
  val driftPpm: Double,
  val residualJitterMs: Double,
  val rolloverOrResetCount: Long,
  val isEstimated: Boolean,
  val observationSpanMs: Double = 0.0
)

/**
 * Fits the observed host receive time. The offset includes transport latency.
 * Estimates an affine mapping t_host_ns = a * t_sensor_ns + b per physical sensor,
 * connection segment, and sensor segment.
 *
 * - Rejects zero / negative timestamps from polluting the linear regression while tracking them
 *   explicitly via [zeroOrInvalidTimestampCount].
 * - Handles clock rollover or sensor resets cleanly on backward timestamp jumps.
 */
class ClockDriftEstimator(
  private val sourceId: String,
  private val segmentId: Int,
  private val connectionSegmentId: Int = 1
) {
  private var n = 0L
  private var zeroOrInvalidCount = 0L
  private var t0Sensor: Long = 0L
  private var t0Host: Long = 0L
  private var lastSensorTs: Long = Long.MIN_VALUE

  private var meanX = 0.0
  private var meanY = 0.0
  private var centeredXX = 0.0
  private var centeredXY = 0.0
  private var centeredYY = 0.0
  private var resetCount = 0L

  @Synchronized
  fun addObservation(sensorTsNs: Long, hostMonotonicNs: Long) {
    if (sensorTsNs <= 0L || hostMonotonicNs <= 0L) {
      zeroOrInvalidCount++
      return
    }

    if (lastSensorTs != Long.MIN_VALUE && sensorTsNs < lastSensorTs) {
      // Clock rollover or sensor reset detected -> restart regression window cleanly
      resetCount++
      n = 0L
      meanX = 0.0
      meanY = 0.0
      centeredXX = 0.0
      centeredXY = 0.0
      centeredYY = 0.0
    }
    if (sensorTsNs == lastSensorTs) return
    lastSensorTs = sensorTsNs

    if (n == 0L) {
      t0Sensor = sensorTsNs
      t0Host = hostMonotonicNs
    }

    val x = (sensorTsNs - t0Sensor).toDouble() / 1_000_000_000.0 // seconds
    val y = (hostMonotonicNs - t0Host).toDouble() / 1_000_000_000.0 // seconds

    n++
    val dx = x - meanX
    val dy = y - meanY
    meanX += dx / n
    meanY += dy / n
    centeredXX += dx * (x - meanX)
    centeredXY += dx * (y - meanY)
    centeredYY += dy * (y - meanY)
  }

  @Synchronized
  fun currentEstimate(): SyncEstimate {
    if (n < 2L) {
      return SyncEstimate(
        sourceId = sourceId,
        segmentId = segmentId,
        connectionSegmentId = connectionSegmentId,
        sampleCount = n,
        zeroOrInvalidTimestampCount = zeroOrInvalidCount,
        slopeA = 1.0,
        offsetBNs = (t0Host - t0Sensor).toDouble(),
        driftPpm = 0.0,
        residualJitterMs = 0.0,
        rolloverOrResetCount = resetCount,
        isEstimated = false
      )
    }
    val usable = centeredXX > 0.0
    val a = if (usable) centeredXY / centeredXX else 1.0
    val bNs = (t0Host - a * t0Sensor) + (meanY - a * meanX) * 1_000_000_000.0
    val driftPpm = (a - 1.0) * 1_000_000.0
    val residualSecondsSquared = (centeredYY - 2 * a * centeredXY + a * a * centeredXX).coerceAtLeast(0.0)
    val rmsJitterMs = if (usable) sqrt(residualSecondsSquared / n) * 1000.0 else 0.0

    return SyncEstimate(
      sourceId = sourceId,
      segmentId = segmentId,
      connectionSegmentId = connectionSegmentId,
      sampleCount = n,
      zeroOrInvalidTimestampCount = zeroOrInvalidCount,
      slopeA = a,
      offsetBNs = bNs,
      driftPpm = driftPpm,
      residualJitterMs = rmsJitterMs,
      rolloverOrResetCount = resetCount,
      isEstimated = n >= 10L && usable,
      observationSpanMs = (lastSensorTs - t0Sensor) / 1_000_000.0
    )
  }
}
