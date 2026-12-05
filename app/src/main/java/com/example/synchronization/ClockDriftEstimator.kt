package com.example.synchronization

import kotlin.math.abs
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
  val isEstimated: Boolean
)

/**
 * Estimates affine clock mapping t_host_ns = a * t_sensor_ns + b per physical sensor,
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

  private var sumX = 0.0
  private var sumY = 0.0
  private var sumXX = 0.0
  private var sumXY = 0.0
  private var sumResidualSq = 0.0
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
      sumX = 0.0
      sumY = 0.0
      sumXX = 0.0
      sumXY = 0.0
      sumResidualSq = 0.0
    }
    lastSensorTs = sensorTsNs

    if (n == 0L) {
      t0Sensor = sensorTsNs
      t0Host = hostMonotonicNs
    }

    val x = (sensorTsNs - t0Sensor).toDouble() / 1_000_000_000.0 // seconds
    val y = (hostMonotonicNs - t0Host).toDouble() / 1_000_000_000.0 // seconds

    n++
    sumX += x
    sumY += y
    sumXX += x * x
    sumXY += x * y

    if (n >= 5L) {
      val est = currentEstimate()
      val predictedHostNs = est.slopeA * sensorTsNs + est.offsetBNs
      val errMs = (hostMonotonicNs - predictedHostNs) / 1_000_000.0
      sumResidualSq += errMs * errMs
    }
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
    val denom = n * sumXX - sumX * sumX
    val a = if (abs(denom) > 1e-9) (n * sumXY - sumX * sumY) / denom else 1.0
    val meanX = sumX / n
    val meanY = sumY / n
    val bSeconds = (meanY - a * meanX)
    val bNs = (t0Host - a * t0Sensor) + bSeconds * 1_000_000_000.0
    val driftPpm = (a - 1.0) * 1_000_000.0
    val rmsJitterMs = if (n > 5L) sqrt(sumResidualSq / (n - 4L)) else 0.0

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
      isEstimated = n >= 10L
    )
  }
}
