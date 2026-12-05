package com.example.sensors

import com.example.protocol.EarbudSide
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decoders for raw HID accelerometer (Device ID 4) and gyroscope (Device ID 5) streams
 * announced via RemoteHID DeviceConnect. Preserves raw integer values and original report bytes.
 */
object AccelerometerDecoder {
  // Standard Apple HID accelerometer 3D reports 3x int32 LE (Q16 or milli-g depending on descriptor)
  // Using conservative 1/65536.0 g/LSB when 12+ bytes (int32), or 1/1000.0 g/LSB when 6 bytes (int16)
  fun decode(
    payload: ByteArray,
    sessionId: String,
    sensorId: String,
    earbudSide: EarbudSide,
    segmentId: Int,
    sampleIndex: Long,
    sensorTimestampRaw: Long?,
    hostMonotonicNs: Long,
    hostUtcMs: Long,
    statusFlags: Int?,
    rawPacketIndex: Long
  ): AirPodsRawSample? {
    val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
    val (rx, ry, rz, scale) = when {
      payload.size >= 12 -> {
        val offset = if (payload.size == 13) 1 else 0
        val x = buf.getInt(offset)
        val y = buf.getInt(offset + 4)
        val z = buf.getInt(offset + 8)
        Quad(x, y, z, 1.0f / 65536.0f)
      }
      payload.size >= 6 -> {
        val offset = if (payload.size == 7) 1 else 0
        val x = buf.getShort(offset).toInt()
        val y = buf.getShort(offset + 2).toInt()
        val z = buf.getShort(offset + 4).toInt()
        Quad(x, y, z, 1.0f / 1000.0f)
      }
      else -> return null
    }
    return AirPodsRawSample(
      sessionId = sessionId,
      sensorId = sensorId,
      streamKind = "accel",
      earbudSide = earbudSide,
      segmentId = segmentId,
      sampleIndex = sampleIndex,
      sensorTimestampRaw = sensorTimestampRaw,
      hostMonotonicNs = hostMonotonicNs,
      hostUtcMs = hostUtcMs,
      rawX = rx,
      rawY = ry,
      rawZ = rz,
      physicalX = rx * scale,
      physicalY = ry * scale,
      physicalZ = rz * scale,
      units = "g",
      statusFlags = statusFlags,
      rawPacketIndex = rawPacketIndex,
      originalReport = payload.copyOf()
    )
  }

  private data class Quad(val x: Int, val y: Int, val z: Int, val scale: Float)
}

object GyroscopeDecoder {
  fun decode(
    payload: ByteArray,
    sessionId: String,
    sensorId: String,
    earbudSide: EarbudSide,
    segmentId: Int,
    sampleIndex: Long,
    sensorTimestampRaw: Long?,
    hostMonotonicNs: Long,
    hostUtcMs: Long,
    statusFlags: Int?,
    rawPacketIndex: Long
  ): AirPodsRawSample? {
    val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
    val (rx, ry, rz, scale) = when {
      payload.size >= 12 -> {
        val offset = if (payload.size == 13) 1 else 0
        val x = buf.getInt(offset)
        val y = buf.getInt(offset + 4)
        val z = buf.getInt(offset + 8)
        Quad(x, y, z, 1.0f / 65536.0f)
      }
      payload.size >= 6 -> {
        val offset = if (payload.size == 7) 1 else 0
        val x = buf.getShort(offset).toInt()
        val y = buf.getShort(offset + 2).toInt()
        val z = buf.getShort(offset + 4).toInt()
        Quad(x, y, z, FusedMotionDecoder.GYRO_SCALE_DPS_PER_LSB)
      }
      else -> return null
    }
    return AirPodsRawSample(
      sessionId = sessionId,
      sensorId = sensorId,
      streamKind = "gyro",
      earbudSide = earbudSide,
      segmentId = segmentId,
      sampleIndex = sampleIndex,
      sensorTimestampRaw = sensorTimestampRaw,
      hostMonotonicNs = hostMonotonicNs,
      hostUtcMs = hostUtcMs,
      rawX = rx,
      rawY = ry,
      rawZ = rz,
      physicalX = rx * scale,
      physicalY = ry * scale,
      physicalZ = rz * scale,
      units = "deg/s",
      statusFlags = statusFlags,
      rawPacketIndex = rawPacketIndex,
      originalReport = payload.copyOf()
    )
  }

  private data class Quad(val x: Int, val y: Int, val z: Int, val scale: Float)
}
