package com.example.recording

import kotlin.math.sqrt

/** Observations only. These windows are candidates for an offline bias estimate. */
internal class StationaryWindow {
  private var startNs = 0L
  private var lastAccelNs = 0L
  private var lastGyroNs = 0L
  private var lastSensorNs = 0L
  private var accelCount = 0
  private var gyroCount = 0
  private var ax0 = 0f
  private var ay0 = 0f
  private var az0 = 0f

  data class Candidate(val startNs: Long, val endNs: Long, val accelCount: Int, val gyroCount: Int)

  fun observe(
    hostNs: Long, sensorNs: Long?,
    ax: Float, ay: Float, az: Float, accelEvidence: Boolean,
    gx: Float, gy: Float, gz: Float, gyroEvidence: Boolean
  ): Candidate? {
    if (sensorNs != null) {
      if (sensorNs <= 0L || sensorNs == lastSensorNs) return null
      if (lastSensorNs != 0L && (sensorNs < lastSensorNs || sensorNs - lastSensorNs > MAX_GAP_NS)) reset()
      lastSensorNs = sensorNs
    }
    if (hostNs <= 0L ||
      (lastAccelNs != 0L && hostNs - lastAccelNs > MAX_GAP_NS) ||
      (lastGyroNs != 0L && hostNs - lastGyroNs > MAX_GAP_NS)) reset()
    if (startNs == 0L) startNs = hostNs

    val accelNorm = magnitude(ax, ay, az)
    if (accelEvidence && (accelNorm !in 0.88f..1.12f ||
        (accelCount > 0 && magnitude(ax - ax0, ay - ay0, az - az0) > 0.06f))) {
      reset()
      return null
    }
    if (gyroEvidence && magnitude(gx, gy, gz) !in 0f..4f) {
      reset()
      return null
    }
    if (accelEvidence) {
      if (accelCount == 0) { ax0 = ax; ay0 = ay; az0 = az }
      accelCount++
      lastAccelNs = hostNs
    }
    if (gyroEvidence) {
      gyroCount++
      lastGyroNs = hostNs
    }
    if (accelCount < 100 || gyroCount < 100 || hostNs - startNs < 5_000_000_000L) return null
    return Candidate(startNs, hostNs, accelCount, gyroCount).also { reset() }
  }

  private fun reset() {
    startNs = 0L
    lastAccelNs = 0L
    lastGyroNs = 0L
    lastSensorNs = 0L
    accelCount = 0
    gyroCount = 0
  }

  private fun magnitude(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)

  private companion object {
    const val MAX_GAP_NS = 180_000_000L
  }
}
