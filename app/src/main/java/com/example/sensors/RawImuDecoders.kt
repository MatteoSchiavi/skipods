package com.example.sensors

import com.example.protocol.EarbudIdentitySource
import com.example.protocol.EarbudSide
import com.example.protocol.HidInputReportLayout
import com.example.protocol.HidReportDescriptorParser
import com.example.protocol.ParsedHidDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Descriptor-driven decoders for raw HID accelerometer and gyroscope streams announced via
 * RemoteHID DeviceConnect. Derives bit layout and units strictly from the parsed HID ReportDescriptor
 * when present; otherwise preserves raw integers and full report bytes with units marked
 * RAW_INT_UNVERIFIED (never substitutes unverified Q16/int16 fallback as physical units).
 */
object DescriptorDrivenRawDecoder {
  internal const val AIRPODS3_CLOCK_MICROS = "AIRPODS3_HID_VENDOR_CLOCK_US"

  fun decode(
    streamKind: String, // "accel" or "gyro"
    payload: ByteArray,
    parsedDescriptor: ParsedHidDescriptor?,
    reportIdHint: Int?,
    sessionId: String,
    sensorId: String,
    earbudSide: EarbudSide,
    identitySource: EarbudIdentitySource,
    connectionSegmentId: Int,
    segmentId: Int,
    sampleIndex: Long,
    sensorTimestampRaw: Long?,
    hostMonotonicNs: Long,
    hostUtcMs: Long,
    statusFlags: Int?,
    rawPacketIndex: Long,
    subPacketIndex: Int,
    generationCounter: Int,
    wireDeviceId: Int
  ): AirPodsRawSample? {
    if (payload.size < 6) return null

    // The captured 29-byte RemoteHID motion report carries the type and HID ID as separate bytes.
    val observedTypeAndId = payload.size == 29 && payload[0] == 0.toByte() && payload[1] == 1.toByte()
    val hidPayload = if (observedTypeAndId) payload.copyOfRange(1, payload.size) else payload
    val hidId = if (observedTypeAndId) 1 else reportIdHint
    val layout = resolveLayout(parsedDescriptor, hidId, hidPayload)
    if (layout != null && layout.fields.size >= 3) {
      val dataStart = if (layout.hasReportIdPrefix) 1 else 0
      val prefixMatches = !layout.hasReportIdPrefix || (hidPayload[0].toInt() and 0xFF) == layout.reportId
      if (prefixMatches && dataStart + layout.totalBytes <= hidPayload.size) {
        val dataSlice = if (dataStart == 0) hidPayload else hidPayload.copyOfRange(dataStart, hidPayload.size)
        val vals = layout.fields.map { f ->
          HidReportDescriptorParser.readSignedIntBits(dataSlice, f.bitOffset, f.bitSize, f.isSigned)?.toInt()
        }
        // Vendor fields can be wider than the axes. Their presence does not invalidate X/Y/Z.
        val axisIndices = findAxisIndices(layout, streamKind)
        if (axisIndices.all { vals[it] != null }) {
          val f0 = layout.fields[axisIndices[0]]
          val f1 = layout.fields[axisIndices[1]]
          val f2 = layout.fields[axisIndices[2]]
          val rx = requireNotNull(vals[axisIndices[0]])
          val ry = requireNotNull(vals[axisIndices[1]])
          val rz = requireNotNull(vals[axisIndices[2]])
          val extras = vals.filterIndexed { idx, _ -> idx !in axisIndices }.filterNotNull().toIntArray()

          val s0 = f0.verifiedScale
          val s1 = f1.verifiedScale
          val s2 = f2.verifiedScale
          val verified = s0 != null && s1 != null && s2 != null
          val physX = if (s0 != null && s1 != null && s2 != null) (rx * s0).toFloat() else Float.NaN
          val physY = if (s0 != null && s1 != null && s2 != null) (ry * s1).toFloat() else Float.NaN
          val physZ = if (s0 != null && s1 != null && s2 != null) (rz * s2).toFloat() else Float.NaN
          val unitStr = if (verified) (f0.verifiedUnitLabel ?: "RAW_INT_UNVERIFIED") else "RAW_INT_UNVERIFIED"
          val deviceClock = if (observedTypeAndId && sensorTimestampRaw == null) {
            readAirPods3DeviceClock(dataSlice, layout, axisIndices, streamKind)
          } else null
          val layoutSrc = when {
            deviceClock != null -> AIRPODS3_CLOCK_MICROS
            verified -> "HID_DESCRIPTOR_VERIFIED"
            else -> "HID_DESCRIPTOR_RAW_NO_UNITS"
          }

          return AirPodsRawSample(
            sessionId = sessionId,
            sensorId = sensorId,
            streamKind = streamKind,
            earbudSide = earbudSide,
            identitySource = identitySource,
            connectionSegmentId = connectionSegmentId,
            segmentId = segmentId,
            sampleIndex = sampleIndex,
            sensorTimestampRaw = sensorTimestampRaw ?: deviceClock,
            hostMonotonicNs = hostMonotonicNs,
            hostUtcMs = hostUtcMs,
            rawX = rx,
            rawY = ry,
            rawZ = rz,
            additionalRawInts = extras,
            physicalX = physX,
            physicalY = physY,
            physicalZ = physZ,
            units = unitStr,
            unitsVerifiedFromDescriptor = verified,
            layoutSource = layoutSrc,
            statusFlags = statusFlags,
            rawPacketIndex = rawPacketIndex,
            subPacketIndex = subPacketIndex,
            generationCounter = generationCounter,
            wireDeviceId = wireDeviceId,
            originalReport = payload.copyOf()
          )
        }
      }
    }

    // Descriptor absent or vendor-opaque: extract raw integer words transparently WITHOUT fabricating physical units
    val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
    val firstByteId = payload[0].toInt() and 0xFF
    val (rx, ry, rz, layoutLabel) = when {
      payload.size >= 12 -> {
        val hasHintPrefix = payload.size >= 13 && reportIdHint != null && firstByteId == reportIdHint
        val offset = when {
          observedTypeAndId -> 2
          hasHintPrefix || payload.size == 13 -> 1
          else -> 0
        }
        val x = buf.getInt(offset)
        val y = buf.getInt(offset + 4)
        val z = buf.getInt(offset + 8)
        val label = if (observedTypeAndId) "UNVERIFIED_INT32_AFTER_TYPE_AND_ID" else "UNVERIFIED_INT32_WORDS"
        QuadStr(x, y, z, label)
      }
      payload.size >= 6 -> {
        val hasHintPrefix = payload.size >= 7 && reportIdHint != null && firstByteId == reportIdHint
        val offset = if (hasHintPrefix || payload.size == 7) 1 else 0
        val x = buf.getShort(offset).toInt()
        val y = buf.getShort(offset + 2).toInt()
        val z = buf.getShort(offset + 4).toInt()
        QuadStr(x, y, z, "UNVERIFIED_INT16_WORDS")
      }
      else -> return null
    }

    return AirPodsRawSample(
      sessionId = sessionId,
      sensorId = sensorId,
      streamKind = streamKind,
      earbudSide = earbudSide,
      identitySource = identitySource,
      connectionSegmentId = connectionSegmentId,
      segmentId = segmentId,
      sampleIndex = sampleIndex,
      sensorTimestampRaw = sensorTimestampRaw,
      hostMonotonicNs = hostMonotonicNs,
      hostUtcMs = hostUtcMs,
      rawX = rx,
      rawY = ry,
      rawZ = rz,
      additionalRawInts = IntArray(0),
      physicalX = Float.NaN,
      physicalY = Float.NaN,
      physicalZ = Float.NaN,
      units = "RAW_INT_UNVERIFIED",
      unitsVerifiedFromDescriptor = false,
      layoutSource = layoutLabel,
      statusFlags = statusFlags,
      rawPacketIndex = rawPacketIndex,
      subPacketIndex = subPacketIndex,
      generationCounter = generationCounter,
      wireDeviceId = wireDeviceId,
      originalReport = payload.copyOf()
    )
  }

  private fun resolveLayout(
    parsed: ParsedHidDescriptor?,
    reportIdHint: Int?,
    payload: ByteArray
  ): HidInputReportLayout? {
    if (parsed == null) return null
    if (payload.isNotEmpty()) {
      val firstByteId = payload[0].toInt() and 0xFF
      parsed.reportsById[firstByteId]?.let { candidate ->
        if (candidate.hasReportIdPrefix) return candidate
      }
    }
    if (reportIdHint != null) {
      parsed.reportsById[reportIdHint]?.takeIf { !it.hasReportIdPrefix }?.let { return it }
    }
    return parsed.defaultInputLayout
  }

  private fun readAirPods3DeviceClock(
    payload: ByteArray, layout: HidInputReportLayout, axes: IntArray, streamKind: String
  ): Long? {
    val firstAxis = if (streamKind == "accel") 0x0453 else 0x0457
    if (axes.withIndex().any { (index, field) ->
        val axis = layout.fields[field]
        axis.usagePage != 0x20 || axis.usage != firstAxis + index || axis.bitSize != 32
      }) return null
    // The verified 29-byte AirPods report ends with a vendor HID clock in microseconds.
    val clock = layout.fields.firstOrNull {
      it.usagePage == 0xFF15 && it.usage == 2 && it.bitOffset == 152 && it.bitSize == 64
    } ?: return null
    val offset = clock.bitOffset / 8
    if (offset + Long.SIZE_BYTES > payload.size) return null
    return ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).getLong(offset)
      .takeIf { it in 1..Long.MAX_VALUE / 1_000 }
  }

  private fun findAxisIndices(layout: HidInputReportLayout, streamKind: String): IntArray {
    val fields = layout.fields
    val firstAxis = if (streamKind == "accel") 0x0453 else 0x0457
    val namedAxes = IntArray(3) { axis ->
      fields.indexOfFirst {
        (it.usagePage == 0x01 && it.usage == 0x30 + axis) ||
          (it.usagePage == 0x20 && it.usage == firstAxis + axis)
      }
    }
    return if (namedAxes.all { it >= 0 }) namedAxes else intArrayOf(0, 1, 2)
  }

  private data class QuadStr(val x: Int, val y: Int, val z: Int, val label: String)
}

object AccelerometerDecoder {
  fun decode(
    payload: ByteArray,
    parsedDescriptor: ParsedHidDescriptor? = null,
    reportIdHint: Int? = null,
    sessionId: String,
    sensorId: String,
    earbudSide: EarbudSide,
    identitySource: EarbudIdentitySource = EarbudIdentitySource.UNRESOLVED,
    connectionSegmentId: Int = 1,
    segmentId: Int,
    sampleIndex: Long,
    sensorTimestampRaw: Long?,
    hostMonotonicNs: Long,
    hostUtcMs: Long,
    statusFlags: Int?,
    rawPacketIndex: Long,
    subPacketIndex: Int = 0,
    generationCounter: Int = 0,
    wireDeviceId: Int = 4
  ): AirPodsRawSample? = DescriptorDrivenRawDecoder.decode(
    streamKind = "accel",
    payload = payload,
    parsedDescriptor = parsedDescriptor,
    reportIdHint = reportIdHint,
    sessionId = sessionId,
    sensorId = sensorId,
    earbudSide = earbudSide,
    identitySource = identitySource,
    connectionSegmentId = connectionSegmentId,
    segmentId = segmentId,
    sampleIndex = sampleIndex,
    sensorTimestampRaw = sensorTimestampRaw,
    hostMonotonicNs = hostMonotonicNs,
    hostUtcMs = hostUtcMs,
    statusFlags = statusFlags,
    rawPacketIndex = rawPacketIndex,
    subPacketIndex = subPacketIndex,
    generationCounter = generationCounter,
    wireDeviceId = wireDeviceId
  )
}

object GyroscopeDecoder {
  fun decode(
    payload: ByteArray,
    parsedDescriptor: ParsedHidDescriptor? = null,
    reportIdHint: Int? = null,
    sessionId: String,
    sensorId: String,
    earbudSide: EarbudSide,
    identitySource: EarbudIdentitySource = EarbudIdentitySource.UNRESOLVED,
    connectionSegmentId: Int = 1,
    segmentId: Int,
    sampleIndex: Long,
    sensorTimestampRaw: Long?,
    hostMonotonicNs: Long,
    hostUtcMs: Long,
    statusFlags: Int?,
    rawPacketIndex: Long,
    subPacketIndex: Int = 0,
    generationCounter: Int = 0,
    wireDeviceId: Int = 5
  ): AirPodsRawSample? = DescriptorDrivenRawDecoder.decode(
    streamKind = "gyro",
    payload = payload,
    parsedDescriptor = parsedDescriptor,
    reportIdHint = reportIdHint,
    sessionId = sessionId,
    sensorId = sensorId,
    earbudSide = earbudSide,
    identitySource = identitySource,
    connectionSegmentId = connectionSegmentId,
    segmentId = segmentId,
    sampleIndex = sampleIndex,
    sensorTimestampRaw = sensorTimestampRaw,
    hostMonotonicNs = hostMonotonicNs,
    hostUtcMs = hostUtcMs,
    statusFlags = statusFlags,
    rawPacketIndex = rawPacketIndex,
    subPacketIndex = subPacketIndex,
    generationCounter = generationCounter,
    wireDeviceId = wireDeviceId
  )
}
