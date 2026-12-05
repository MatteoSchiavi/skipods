package com.example.recording

import com.example.bluetooth.PacketDirection
import com.example.bluetooth.TimestampedPacket
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AirPodsRawSample
import com.example.sensors.AndroidSensorSample
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Versioned binary writers and readers for continuous low-overhead acquisition.
 * Format magic headers:
 *  - AXAS v1: android_sensor_events.bin
 *  - AXPK v1: raw_packets.bin
 *  - AXAP v1: airpods_samples.bin
 *  - AXCB v1: calibration_samples.bin
 */
object BinaryFormats {
  const val MAGIC_ANDROID_SENSOR = 0x41584153 // "AXAS"
  const val MAGIC_RAW_PACKET = 0x4158504B     // "AXPK"
  const val MAGIC_AIRPODS_SAMPLE = 0x41584150 // "AXAP"
  const val MAGIC_CALIBRATION = 0x41584342    // "AXCB"
  const val VERSION_1 = 1
}

class AndroidSensorBinaryWriter(file: File) : AutoCloseable {
  private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(file), 64 * 1024))

  init {
    out.writeInt(BinaryFormats.MAGIC_ANDROID_SENSOR)
    out.writeInt(BinaryFormats.VERSION_1)
  }

  fun write(sample: AndroidSensorSample) {
    out.writeInt(sample.sensorType)
    out.writeInt(sample.accuracy)
    out.writeLong(sample.eventTimestampNs)
    out.writeLong(sample.arrivalElapsedNs)
    out.writeInt(sample.values.size)
    for (v in sample.values) {
      out.writeFloat(v)
    }
  }

  fun flush() = out.flush()
  override fun close() {
    out.flush()
    out.close()
  }

  companion object {
    fun readAll(file: File, onSample: (AndroidSensorSample) -> Unit) {
      if (!file.exists() || file.length() < 8L) return
      DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { inp ->
        val magic = inp.readInt()
        val ver = inp.readInt()
        if (magic != BinaryFormats.MAGIC_ANDROID_SENSOR || ver != BinaryFormats.VERSION_1) return
        while (true) {
          try {
            val type = inp.readInt()
            val accuracy = inp.readInt()
            val eventTs = inp.readLong()
            val arrivalTs = inp.readLong()
            val count = inp.readInt()
            if (count < 0 || count > 64) break
            val vals = FloatArray(count)
            for (i in 0 until count) vals[i] = inp.readFloat()
            onSample(AndroidSensorSample(type, accuracy, eventTs, arrivalTs, vals))
          } catch (_: EOFException) {
            break
          }
        }
      }
    }
  }
}

/**
 * Raw Bluetooth packet capture per Section 18.2 (little-endian record header + payload):
 * File header: magic "AXPK" (4B) + version u16 LE (2B) + reserved u16 LE (2B)
 * Per record:
 *  - recordLength (u32 LE)
 *  - monotonicNs (u64 LE)
 *  - direction (u8: 0=RX, 1=TX)
 *  - segmentId (u32 LE)
 *  - transportIdLen (u8) + transportId UTF-8
 *  - packetIndex (u64 LE)
 *  - payloadLength (u32 LE)
 *  - payload bytes
 */
class RawPacketBinaryWriter(file: File) : AutoCloseable {
  private val out = BufferedOutputStream(FileOutputStream(file), 32 * 1024)

  init {
    val hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
    hdr.putInt(BinaryFormats.MAGIC_RAW_PACKET)
    hdr.putShort(BinaryFormats.VERSION_1.toShort())
    hdr.putShort(0)
    out.write(hdr.array())
  }

  fun write(packet: TimestampedPacket) {
    val tidBytes = packet.transportId.toByteArray(Charsets.UTF_8).take(255).toByteArray()
    val recordLen = 8 + 1 + 4 + 1 + tidBytes.size + 8 + 4 + packet.payload.size
    val buf = ByteBuffer.allocate(4 + recordLen).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(recordLen)
    buf.putLong(packet.monotonicNs)
    buf.put(if (packet.direction == PacketDirection.RX) 0 else 1)
    buf.putInt(packet.segmentId)
    buf.put(tidBytes.size.toByte())
    buf.put(tidBytes)
    buf.putLong(packet.packetIndex)
    buf.putInt(packet.payload.size)
    buf.put(packet.payload)
    out.write(buf.array())
  }

  fun flush() = out.flush()
  override fun close() {
    out.flush()
    out.close()
  }
}

class AirPodsSampleBinaryWriter(file: File) : AutoCloseable {
  private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(file), 32 * 1024))

  init {
    out.writeInt(BinaryFormats.MAGIC_AIRPODS_SAMPLE)
    out.writeInt(BinaryFormats.VERSION_1)
  }

  fun writeFused(s: AirPodsFusedSample) {
    out.writeByte(1) // 1 = fused
    out.writeUTF(s.sessionId)
    out.writeUTF(s.sensorId)
    out.writeUTF(s.earbudSide.label)
    out.writeInt(s.segmentId)
    out.writeLong(s.sampleIndex)
    out.writeLong(s.sensorTimestampRaw ?: -1L)
    out.writeLong(s.sensorTimestampNs ?: -1L)
    out.writeLong(s.hostMonotonicNs)
    out.writeLong(s.hostUtcMs)
    out.writeFloat(s.qw); out.writeFloat(s.qx); out.writeFloat(s.qy); out.writeFloat(s.qz)
    out.writeFloat(s.gyroXDps); out.writeFloat(s.gyroYDps); out.writeFloat(s.gyroZDps)
    out.writeFloat(s.userAccelXG); out.writeFloat(s.userAccelYG); out.writeFloat(s.userAccelZG)
    out.writeFloat(s.gravityXG); out.writeFloat(s.gravityYG); out.writeFloat(s.gravityZG)
    out.writeLong(s.sampleCounter ?: -1L)
    out.writeInt(s.motionState ?: -1)
    out.writeFloat(s.motionEnergy ?: Float.NaN)
    out.writeInt(s.qualityFlags)
    out.writeLong(s.rawPacketIndex)
  }

  fun writeRaw(s: AirPodsRawSample) {
    out.writeByte(2) // 2 = raw accel/gyro
    out.writeUTF(s.sessionId)
    out.writeUTF(s.sensorId)
    out.writeUTF(s.streamKind)
    out.writeUTF(s.earbudSide.label)
    out.writeInt(s.segmentId)
    out.writeLong(s.sampleIndex)
    out.writeLong(s.sensorTimestampRaw ?: -1L)
    out.writeLong(s.hostMonotonicNs)
    out.writeLong(s.hostUtcMs)
    out.writeInt(s.rawX); out.writeInt(s.rawY); out.writeInt(s.rawZ)
    out.writeFloat(s.physicalX); out.writeFloat(s.physicalY); out.writeFloat(s.physicalZ)
    out.writeUTF(s.units)
    out.writeInt(s.statusFlags ?: -1)
    out.writeLong(s.rawPacketIndex)
  }

  fun flush() = out.flush()
  override fun close() {
    out.flush()
    out.close()
  }

  companion object {
    fun readAll(
      file: File,
      onFused: (AirPodsFusedSample) -> Unit,
      onRaw: (AirPodsRawSample) -> Unit
    ) {
      if (!file.exists() || file.length() < 8L) return
      DataInputStream(BufferedInputStream(FileInputStream(file), 32 * 1024)).use { inp ->
        val magic = inp.readInt()
        val ver = inp.readInt()
        if (magic != BinaryFormats.MAGIC_AIRPODS_SAMPLE || ver != BinaryFormats.VERSION_1) return
        while (true) {
          try {
            val kind = inp.readByte().toInt()
            if (kind == 1) {
              val sid = inp.readUTF()
              val sensorId = inp.readUTF()
              val sideLabel = inp.readUTF()
              val side = com.example.protocol.EarbudSide.entries.firstOrNull { it.label == sideLabel }
                ?: com.example.protocol.EarbudSide.UNKNOWN
              val seg = inp.readInt()
              val idx = inp.readLong()
              val tsRaw = inp.readLong().takeIf { it >= 0L }
              val tsNs = inp.readLong().takeIf { it >= 0L }
              val mono = inp.readLong()
              val utc = inp.readLong()
              val qw = inp.readFloat(); val qx = inp.readFloat(); val qy = inp.readFloat(); val qz = inp.readFloat()
              val gx = inp.readFloat(); val gy = inp.readFloat(); val gz = inp.readFloat()
              val ax = inp.readFloat(); val ay = inp.readFloat(); val az = inp.readFloat()
              val grx = inp.readFloat(); val gry = inp.readFloat(); val grz = inp.readFloat()
              val sc = inp.readLong().takeIf { it >= 0L }
              val ms = inp.readInt().takeIf { it >= 0 }
              val me = inp.readFloat().takeIf { !it.isNaN() }
              val qf = inp.readInt()
              val pktIdx = inp.readLong()
              onFused(
                AirPodsFusedSample(
                  sid, sensorId, side, seg, idx, tsRaw, tsNs, mono, utc,
                  qw, qx, qy, qz, gx, gy, gz, ax, ay, az, grx, gry, grz,
                  sc, ms, me, qf, pktIdx, "mousepods-devmotion6-v2.0", true, ByteArray(0)
                )
              )
            } else if (kind == 2) {
              val sid = inp.readUTF()
              val sensorId = inp.readUTF()
              val streamKind = inp.readUTF()
              val sideLabel = inp.readUTF()
              val side = com.example.protocol.EarbudSide.entries.firstOrNull { it.label == sideLabel }
                ?: com.example.protocol.EarbudSide.UNKNOWN
              val seg = inp.readInt()
              val idx = inp.readLong()
              val tsRaw = inp.readLong().takeIf { it >= 0L }
              val mono = inp.readLong()
              val utc = inp.readLong()
              val rx = inp.readInt(); val ry = inp.readInt(); val rz = inp.readInt()
              val px = inp.readFloat(); val py = inp.readFloat(); val pz = inp.readFloat()
              val units = inp.readUTF()
              val sf = inp.readInt().takeIf { it >= 0 }
              val pktIdx = inp.readLong()
              onRaw(
                AirPodsRawSample(
                  sid, sensorId, streamKind, side, seg, idx, tsRaw, mono, utc,
                  rx, ry, rz, px, py, pz, units, sf, pktIdx, ByteArray(0)
                )
              )
            } else break
          } catch (_: EOFException) {
            break
          }
        }
      }
    }
  }
}

class CalibrationBinaryWriter(file: File) : AutoCloseable {
  private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(file), 16 * 1024))

  init {
    out.writeInt(BinaryFormats.MAGIC_CALIBRATION)
    out.writeInt(BinaryFormats.VERSION_1)
  }

  fun writeAll(samples: List<AndroidSensorSample>) {
    for (s in samples) {
      out.writeInt(s.sensorType)
      out.writeInt(s.accuracy)
      out.writeLong(s.eventTimestampNs)
      out.writeLong(s.arrivalElapsedNs)
      out.writeInt(s.values.size)
      for (v in s.values) out.writeFloat(v)
    }
    out.flush()
  }

  override fun close() {
    out.flush()
    out.close()
  }
}
