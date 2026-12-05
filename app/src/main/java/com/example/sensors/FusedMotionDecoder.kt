package com.example.sensors

import com.example.protocol.EarbudIdentitySource
import com.example.protocol.EarbudSide
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Pure Kotlin, UI-independent decoder for MousePods 58-byte devmotion6 fused motion block.
 *
 * Verified layout from exported 79-byte AACP / 59-byte RemoteHID captures:
 *  Optional 1-byte report-type prefix before the 58-byte block (offset=1)
 *  [0]     = 0x01 block marker (strictly required)
 *  [1:9]   = u64 LE nanosecond embedded sensor timestamp
 *  [20:26] = 3 x int16 LE attitude quaternion vector (qx, qy, qz) in Q15 (/ 32768.0)
 *            w = sqrt(max(0, 1 - (qx^2 + qy^2 + qz^2)))
 *  [26:32] = 3 x int16 LE gyroscope (deg/s via ~0.122 deg/s per LSB)
 *  [38:44] = 3 x int16 LE user acceleration (g via ~1000 LSB per g)
 *  [44:50] = 3 x int16 LE gravity vector (g via ~1000 LSB per g)
 *  [50:54] = float32 LE motion energy (explicitly experimental)
 *  [54:58] = raw counter bytes (offset 54..55 u16 LE shows predominant +2 increments in captures;
 *            all 4 bytes 54..57 are retained unmutated for offline verification)
 */
object FusedMotionDecoder {
  const val DECODER_VERSION = "mousepods-devmotion6-v2.3"
  const val EXPECTED_BLOCK_SIZE = 58
  const val GYRO_SCALE_DPS_PER_LSB = 0.122f
  const val ACCEL_SCALE_LSB_PER_G = 1000.0f
  const val QUAT_Q15_DIVISOR = 32768.0f

  const val FLAG_VALID = 0x01
  const val FLAG_NON_STANDARD_LENGTH = 0x02
  const val FLAG_QUAT_CLAMPED = 0x04
  const val FLAG_ZERO_SENSOR_TIMESTAMP = 0x08
  const val FLAG_EXPERIMENTAL_ENERGY_NAN = 0x10

  fun decode(
    payload: ByteArray,
    sessionId: String,
    sensorId: String,
    earbudSide: EarbudSide,
    identitySource: EarbudIdentitySource = EarbudIdentitySource.UNRESOLVED,
    connectionSegmentId: Int = 1,
    segmentId: Int,
    sampleIndex: Long,
    subPacketTimestampRaw: Long?,
    hostMonotonicNs: Long,
    hostUtcMs: Long,
    rawPacketIndex: Long,
    subPacketIndex: Int = 0,
    generationCounter: Int = 0,
    wireDeviceId: Int = 7,
    rawSideBit: Int = 0,
    headerSideFlag: Int = 0
  ): AirPodsFusedSample? {
    // Strict format check: must have at least a complete 58-byte block starting with 0x01
    // (or 59 bytes with 1-byte report-type prefix and 0x01 at index 1).
    val offset = when {
      payload.size == EXPECTED_BLOCK_SIZE && payload[0] == 0x01.toByte() -> 0
      payload.size == EXPECTED_BLOCK_SIZE + 1 && payload[1] == 0x01.toByte() -> 1
      payload.size == EXPECTED_BLOCK_SIZE + 1 && payload[0] == 0x01.toByte() -> 0
      payload.size > EXPECTED_BLOCK_SIZE + 1 && payload[1] == 0x01.toByte() && payload[0] != 0x01.toByte() -> 1
      payload.size > EXPECTED_BLOCK_SIZE && payload[0] == 0x01.toByte() -> 0
      else -> return null
    }
    if (offset + EXPECTED_BLOCK_SIZE > payload.size) return null
    if (payload[offset] != 0x01.toByte()) return null

    val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
    var qualityFlags = FLAG_VALID
    if (payload.size - offset != EXPECTED_BLOCK_SIZE) {
      qualityFlags = qualityFlags or FLAG_NON_STANDARD_LENGTH
    }

    val embeddedTimestampNs = buf.getLong(offset + 1)
    if (embeddedTimestampNs <= 0L) {
      qualityFlags = qualityFlags or FLAG_ZERO_SENSOR_TIMESTAMP
    }
    val sensorTsRaw = subPacketTimestampRaw ?: embeddedTimestampNs

    // Bytes [20:26]: Q15 quaternion vector part (qx, qy, qz)
    var qx = buf.getShort(offset + 20) / QUAT_Q15_DIVISOR
    var qy = buf.getShort(offset + 22) / QUAT_Q15_DIVISOR
    var qz = buf.getShort(offset + 24) / QUAT_Q15_DIVISOR
    val vecNormSq = qx * qx + qy * qy + qz * qz
    val qw = if (vecNormSq <= 1.0f) {
      sqrt(1.0f - vecNormSq)
    } else {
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

    // Bytes [50:54]: float32 LE motion energy (explicitly unverified/experimental field)
    val rawEnergy = buf.getFloat(offset + 50)
    val experimentalEnergy = rawEnergy.takeIf { it.isFinite() }
    if (experimentalEnergy == null) {
      qualityFlags = qualityFlags or FLAG_EXPERIMENTAL_ENERGY_NAN
    }

    // Bytes [54:58]: preserve original 4 counter bytes; expose u16 LE [54..55] AND u32 LE [54..57]
    val counterBytes = payload.copyOfRange(offset + 54, offset + 58)
    val counterU16 = buf.getShort(offset + 54).toLong() and 0xFFFFL
    val counterU32 = buf.getInt(offset + 54).toLong() and 0xFFFFFFFFL

    return AirPodsFusedSample(
      sessionId = sessionId,
      sensorId = sensorId,
      earbudSide = earbudSide,
      identitySource = identitySource,
      connectionSegmentId = connectionSegmentId,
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
      sampleCounter = counterU16,
      sampleCounterU32 = counterU32,
      counterBytes54to57 = counterBytes,
      motionState = null,
      experimentalMotionEnergy = experimentalEnergy,
      qualityFlags = qualityFlags,
      rawPacketIndex = rawPacketIndex,
      subPacketIndex = subPacketIndex,
      generationCounter = generationCounter,
      wireDeviceId = wireDeviceId,
      rawSideBit = rawSideBit,
      headerSideFlag = headerSideFlag,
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
