package com.example.sensors

import com.example.protocol.EarbudSide
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Pure Kotlin, UI-independent decoder for MousePods 58-byte devmotion6 fused motion block.
 *
 * Verified layout (MousePods docs/DISCOVERIES.md & REMOTEHID-PROTOCOL.md):
 *  [0]     = 0x01 report/block prefix
 *  [1:9]   = u64 LE nanosecond sensor timestamp (when embedded in 58-byte block)
 *  [20:26] = 3 x int16 LE attitude quaternion vector (qx, qy, qz) in Q15 (/ 32768.0)
 *            w = sqrt(max(0, 1 - (qx^2 + qy^2 + qz^2)))
 *  [26:32] = 3 x int16 LE rotation rate (gyroscope), ~0.122 deg/s per LSB
 *  [38:44] = 3 x int16 LE user acceleration (gravity removed), ~1000 LSB per g
 *  [44:50] = 3 x int16 LE gravity vector, ~1000 LSB per g
 *  [50:54] = float32 LE motion energy
 *  [54:58] = u32 LE sample counter (increments by 4 per block, wraps at 65536)
 */
object FusedMotionDecoder {
  const val DECODER_VERSION = "mousepods-devmotion6-v2.0"
  const val EXPECTED_BLOCK_SIZE = 58
  const val GYRO_SCALE_DPS_PER_LSB = 0.122f
  const val ACCEL_SCALE_LSB_PER_G = 1000.0f
  const val QUAT_Q15_DIVISOR = 32768.0f

  const val FLAG_VALID = 0x01
  const val FLAG_NON_STANDARD_LENGTH = 0x02
  const val FLAG_QUAT_CLAMPED = 0x04
  const val FLAG_NON_STANDARD_PREFIX = 0x08

  fun decode(
    payload: ByteArray,
    sessionId: String,
    sensorId: String,
    earbudSide: EarbudSide,
    segmentId: Int,
    sampleIndex: Long,
    subPacketTimestampRaw: Long?,
    hostMonotonicNs: Long,
    hostUtcMs: Long,
    rawPacketIndex: Long
  ): AirPodsFusedSample? {
    // Some frames include a 1-byte HID report ID prefix (59 bytes = reportId + 58-byte block)
    val offset = when {
      payload.size == EXPECTED_BLOCK_SIZE -> 0
      payload.size == EXPECTED_BLOCK_SIZE + 1 -> {
        if (payload[0] == 0x01.toByte() && payload[1] != 0x01.toByte()) 0 else 1
      }
      payload.size > EXPECTED_BLOCK_SIZE + 1 -> {
        if (payload[1] == 0x01.toByte() && payload[0] != 0x01.toByte()) 1 else 0
      }
      payload.size >= 50 -> 0
      else -> return null
    }

    val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
    var qualityFlags = FLAG_VALID
    if (payload.size - offset != EXPECTED_BLOCK_SIZE) {
      qualityFlags = qualityFlags or FLAG_NON_STANDARD_LENGTH
    }
    if (payload[offset] != 0x01.toByte()) {
      qualityFlags = qualityFlags or FLAG_NON_STANDARD_PREFIX
    }

    val embeddedTimestampNs = if (offset + 9 <= payload.size) {
      buf.getLong(offset + 1)
    } else null

    val sensorTsRaw = subPacketTimestampRaw ?: embeddedTimestampNs

    // Bytes [20:26]: Q15 quaternion vector part (qx, qy, qz)
    var qx = buf.getShort(offset + 20) / QUAT_Q15_DIVISOR
    var qy = buf.getShort(offset + 22) / QUAT_Q15_DIVISOR
    var qz = buf.getShort(offset + 24) / QUAT_Q15_DIVISOR
    val vecNormSq = qx * qx + qy * qy + qz * qz
    val qw = if (vecNormSq <= 1.0f) {
      sqrt(1.0f - vecNormSq)
    } else {
      // Renormalize only if raw Q15 integer rounding slightly exceeded 1.0
      val inv = 1.0f / sqrt(vecNormSq)
      qx *= inv
      qy *= inv
      qz *= inv
      qualityFlags = qualityFlags or FLAG_QUAT_CLAMPED
      0.0f
    }

    // Bytes [26:32]: Gyroscope ~0.122 deg/s per LSB
    val gx = buf.getShort(offset + 26) * GYRO_SCALE_DPS_PER_LSB
    val gy = buf.getShort(offset + 28) * GYRO_SCALE_DPS_PER_LSB
    val gz = buf.getShort(offset + 30) * GYRO_SCALE_DPS_PER_LSB

    // Bytes [38:44]: User acceleration ~1000 LSB per g
    val ax = buf.getShort(offset + 38) / ACCEL_SCALE_LSB_PER_G
    val ay = buf.getShort(offset + 40) / ACCEL_SCALE_LSB_PER_G
    val az = buf.getShort(offset + 42) / ACCEL_SCALE_LSB_PER_G

    // Bytes [44:50]: Gravity vector ~1000 LSB per g
    val gravX = buf.getShort(offset + 44) / ACCEL_SCALE_LSB_PER_G
    val gravY = buf.getShort(offset + 46) / ACCEL_SCALE_LSB_PER_G
    val gravZ = buf.getShort(offset + 48) / ACCEL_SCALE_LSB_PER_G

    // Bytes [50:54]: float32 LE motion energy
    val motionEnergy = if (offset + 54 <= payload.size) {
      buf.getFloat(offset + 50).takeIf { it.isFinite() }
    } else null

    // Bytes [54:58]: u32 LE sample counter (increments by 4 per block, wraps at 65536)
    val sampleCounter = if (offset + 58 <= payload.size) {
      buf.getInt(offset + 54).toLong() and 0xFFFFFFFFL
    } else null

    return AirPodsFusedSample(
      sessionId = sessionId,
      sensorId = sensorId,
      earbudSide = earbudSide,
      segmentId = segmentId,
      sampleIndex = sampleIndex,
      sensorTimestampRaw = sensorTsRaw,
      sensorTimestampNs = embeddedTimestampNs,
      hostMonotonicNs = hostMonotonicNs,
      hostUtcMs = hostUtcMs,
      qw = qw,
      qx = qx,
      qy = qy,
      qz = qz,
      gyroXDps = gx,
      gyroYDps = gy,
      gyroZDps = gz,
      userAccelXG = ax,
      userAccelYG = ay,
      userAccelZG = az,
      gravityXG = gravX,
      gravityYG = gravY,
      gravityZG = gravZ,
      sampleCounter = sampleCounter,
      motionState = null,
      motionEnergy = motionEnergy,
      qualityFlags = qualityFlags,
      rawPacketIndex = rawPacketIndex,
      decoderVersion = DECODER_VERSION,
      isValid = true,
      originalReport = payload.copyOf()
    )
  }

  /**
   * Ensures quaternion sign continuity for visualization without mutating stored raw values.
   */
  fun ensureQuaternionContinuity(
    previous: FloatArray?,
    current: FloatArray
  ): FloatArray {
    if (previous == null || previous.size < 4 || current.size < 4) return current
    val dot = previous[0] * current[0] +
      previous[1] * current[1] +
      previous[2] * current[2] +
      previous[3] * current[3]
    return if (dot < 0f) {
      floatArrayOf(-current[0], -current[1], -current[2], -current[3])
    } else {
      current
    }
  }
}
