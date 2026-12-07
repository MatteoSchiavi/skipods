package com.example.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

sealed class RemoteHidDecodeResult {
  data class Success(
    val descriptor: Int,
    val transportVersion: Int,
    val generationCounter: Int,
    val headerSideFlag: Int,
    val subPackets: List<RemoteHidSubPacket>
  ) : RemoteHidDecodeResult()

  data class Malformed(val reason: String, val rawLength: Int) : RemoteHidDecodeResult()
}

data class DeviceConnectInfo(
  val deviceId: Int,
  val rawDeviceId: Int,
  val rawSideBit: Int,
  val side: EarbudSide,
  val locationId: Int?,
  val serviceName: String,
  val accessoryService: String?,
  val product: String?,
  val vendorId: Int?,
  val productId: Int?,
  val maxReportSize: Int?,
  val serialHash: String?,
  val headerSideFlag: Int,
  val reportDescriptorBytes: ByteArray,
  val parsedDescriptor: ParsedHidDescriptor?,
  val descriptorFormat: String,
  val rawPayloadPreview: String
)

/**
 * Stateless, offline-testable decoder for Apple RemoteHID over AACP packets.
 * Preserves wire deviceId, raw bit 6 side flag, complete header side flags,
 * sub-packet indices, and original TimestampedPacket.packetIndex references.
 */
object RemoteHidDecoder {

  fun isRemoteHidAacpFrame(packet: ByteArray): Boolean {
    if (packet.size < 12) return false
    return packet[0] == 0x04.toByte() &&
      packet[1] == 0x00.toByte() &&
      packet[2] == 0x04.toByte() &&
      packet[3] == 0x00.toByte() &&
      packet[4] == 0x17.toByte() &&
      packet[5] == 0x00.toByte()
  }

  fun decodeAacpFrame(
    packet: ByteArray,
    rawPacketIndex: Long = 0L
  ): RemoteHidDecodeResult {
    if (packet.size < 12) {
      return RemoteHidDecodeResult.Malformed("Packet shorter than 12-byte AACP header", packet.size)
    }
    if (!isRemoteHidAacpFrame(packet)) {
      return RemoteHidDecodeResult.Malformed("Not an AACP RTBuddy (0x17 0x00) frame", packet.size)
    }

    val headerBuf = ByteBuffer.wrap(packet, 6, 6).order(ByteOrder.LITTLE_ENDIAN)
    val descriptor = headerBuf.int
    val bodyLength = headerBuf.short.toInt() and 0xFFFF
    val actualBodyAvailable = packet.size - 12
    if (bodyLength > actualBodyAvailable) {
      return RemoteHidDecodeResult.Malformed(
        "Truncated AACP body: expected=$bodyLength, actual=$actualBodyAvailable",
        packet.size
      )
    }
    if (bodyLength < 4) {
      return RemoteHidDecodeResult.Malformed("AACP body shorter than 4-byte RemoteHID header", packet.size)
    }

    val bodyOffset = 12
    val transportVersion = packet[bodyOffset].toInt() and 0xFF
    val generationCounter = packet[bodyOffset + 1].toInt() and 0xFF
    val headerSideFlag = packet[bodyOffset + 3].toInt() and 0xFF
    val sideFromHeader = EarbudSide.fromRemoteHidSideFlag(headerSideFlag)

    val subPackets = mutableListOf<RemoteHidSubPacket>()
    var cursor = bodyOffset + 4
    val bodyEnd = bodyOffset + bodyLength
    var subPacketIndex = 0

    while (cursor < bodyEnd) {
      if (cursor + 4 > bodyEnd) {
        return RemoteHidDecodeResult.Malformed(
          "Truncated sub-packet header at offset $cursor (bodyEnd=$bodyEnd)",
          packet.size
        )
      }
      val subHeader = ByteBuffer.wrap(packet, cursor, 4).order(ByteOrder.LITTLE_ENDIAN).int
      val deviceId = subHeader and 0x7F
      val rawSideBit = (deviceId ushr 6) and 0x01
      val rawDeviceId = deviceId and 0x3F
      val subLen = (subHeader ushr 7) and 0x3FF
      val kindCode = (subHeader ushr 17) and 0x07
      val hasTimestamp = ((subHeader ushr 20) and 0x01) == 1
      val isResponse = ((subHeader ushr 21) and 0x01) == 1
      val hasStatus = ((subHeader ushr 22) and 0x01) == 1

      if (subLen < 4) {
        return RemoteHidDecodeResult.Malformed("Invalid sub-packet length $subLen (< 4)", packet.size)
      }
      if (cursor + subLen > bodyEnd) {
        return RemoteHidDecodeResult.Malformed(
          "Sub-packet overrun at offset $cursor: subLen=$subLen, remaining=${bodyEnd - cursor}",
          packet.size
        )
      }

      var dataStart = cursor + 4
      var statusByte: Int? = null
      var reportId: Int? = null
      var timestampRaw: Long? = null

      if (hasStatus) {
        if (dataStart + 1 > cursor + subLen) {
          return RemoteHidDecodeResult.Malformed("Truncated status byte in sub-packet", packet.size)
        }
        statusByte = packet[dataStart].toInt() and 0xFF
        dataStart += 1
      }

      val kind = RemoteHidKind.fromCode(kindCode)
      if (hasTimestamp) {
        if (dataStart + 9 <= cursor + subLen) {
          // Offset +4 (after optional status): reportType/id byte, +5..+13: u64 LE timestamp
          reportId = packet[dataStart].toInt() and 0xFF
          val tsBuf = ByteBuffer.wrap(packet, dataStart + 1, 8).order(ByteOrder.LITTLE_ENDIAN)
          timestampRaw = tsBuf.long
          dataStart += 9
        } else if (dataStart + 8 <= cursor + subLen) {
          val tsBuf = ByteBuffer.wrap(packet, dataStart, 8).order(ByteOrder.LITTLE_ENDIAN)
          timestampRaw = tsBuf.long
          dataStart += 8
        } else {
          return RemoteHidDecodeResult.Malformed("Truncated timestamp in sub-packet", packet.size)
        }
      }

      val payloadEnd = cursor + subLen
      val payload = if (dataStart <= payloadEnd) {
        packet.copyOfRange(dataStart, payloadEnd)
      } else {
        ByteArray(0)
      }

      if (reportId == null && (kind == RemoteHidKind.SET_REPORT || kind == RemoteHidKind.GET_REPORT) && payload.size >= 2) {
        reportId = payload[1].toInt() and 0xFF
      }

      // IMPORTANT: Hardware captures prove bit 6 = 0 is used by BOTH LEFT and RIGHT AirPods 3 earbuds.
      // Never interpret bit 6 clear as physical RIGHT identity.
      val sideFromBit = EarbudSide.UNKNOWN

      subPackets += RemoteHidSubPacket(
        deviceId = deviceId,
        rawDeviceId = rawDeviceId,
        rawSideBit = rawSideBit,
        sideFromDeviceIdBit = sideFromBit,
        sideFromHeaderFlag = sideFromHeader,
        headerSideFlag = headerSideFlag,
        totalLength = subLen,
        kind = kind,
        hasTimestamp = hasTimestamp,
        isResponse = isResponse,
        hasStatus = hasStatus,
        statusByte = statusByte,
        reportId = reportId,
        deviceTimestampRaw = timestampRaw,
        payload = payload,
        generationCounter = generationCounter,
        transportVersion = transportVersion,
        rawPacketIndex = rawPacketIndex,
        subPacketIndex = subPacketIndex
      )
      subPacketIndex++
      cursor += subLen
    }

    return RemoteHidDecodeResult.Success(
      descriptor = descriptor,
      transportVersion = transportVersion,
      generationCounter = generationCounter,
      headerSideFlag = headerSideFlag,
      subPackets = subPackets
    )
  }

  /**
   * Parses a DeviceConnect XML plist or binary bplist00 blob to extract AccessoryService,
   * Product, LocationID, VendorID, ProductID, MaxReportSize, SerialNumber, and HID ReportDescriptor.
   * Side identity comes strictly from verified LocationID (1=RIGHT, 2=LEFT); otherwise UNKNOWN.
   */
  fun parseDeviceConnect(subPacket: RemoteHidSubPacket): DeviceConnectInfo? {
    if (subPacket.kind != RemoteHidKind.HOST_OR_DEVICE_CONNECT || subPacket.payload.isEmpty()) return null

    return when (val parsed = ApplePlistParser.parseDictionary(subPacket.payload)) {
      is ApplePlistParser.ParseResult.Parsed -> {
        val dict = parsed.values
        val locationId = (dict["LocationID"] as? Number)?.toInt()
        val vendorId = (dict["VendorID"] as? Number)?.toInt()
        val productId = (dict["ProductID"] as? Number)?.toInt()
        val maxReportSize = (dict["MaxReportSize"] as? Number)?.toInt()
        val accessoryService = dict["AccessoryService"]?.toString()?.takeIf { it.isNotBlank() }
        val product = dict["Product"]?.toString()?.takeIf { it.isNotBlank() }
        val transport = dict["Transport"]?.toString()?.takeIf { it.isNotBlank() }
        val serial = when (val value = dict["SerialNumber"]) {
          is ByteArray -> value.takeIf { bytes -> bytes.any { it != 0.toByte() } }
          is String -> value.takeIf { it.isNotBlank() }?.toByteArray(Charsets.UTF_8)
          else -> null
        }
        val descriptorBytes = (dict["ReportDescriptor"] as? ByteArray) ?: ByteArray(0)
        val parsedHid = if (descriptorBytes.isNotEmpty()) {
          HidReportDescriptorParser.parse(descriptorBytes)
        } else null

        val serviceName = accessoryService ?: product ?: transport ?: "remote_hid_${subPacket.rawDeviceId}"
        val resolvedSide = EarbudSide.fromLocationId(locationId)
        val preview = if (parsed.format == "XML_PLIST") {
          subPacket.payload.toString(Charsets.UTF_8).replace(Regex("\\s+"), " ").take(240)
        } else {
          "bplist00 keys=${dict.keys.joinToString(",")}".take(240)
        }

        DeviceConnectInfo(
          deviceId = subPacket.deviceId,
          rawDeviceId = subPacket.rawDeviceId,
          rawSideBit = subPacket.rawSideBit,
          side = resolvedSide,
          locationId = locationId,
          serviceName = serviceName,
          accessoryService = accessoryService,
          product = product,
          vendorId = vendorId,
          productId = productId,
          maxReportSize = maxReportSize,
          serialHash = serial?.let { sha256Short(it) },
          headerSideFlag = subPacket.headerSideFlag,
          reportDescriptorBytes = descriptorBytes,
          parsedDescriptor = parsedHid,
          descriptorFormat = parsed.format,
          rawPayloadPreview = preview
        )
      }

      is ApplePlistParser.ParseResult.Unrecognized -> {
        val rawHex = subPacket.payload.take(64).joinToString(" ") { "%02X".format(it) }
        DeviceConnectInfo(
          deviceId = subPacket.deviceId,
          rawDeviceId = subPacket.rawDeviceId,
          rawSideBit = subPacket.rawSideBit,
          side = EarbudSide.UNKNOWN,
          locationId = null,
          serviceName = "unrecognized_${subPacket.rawDeviceId}",
          accessoryService = null,
          product = null,
          vendorId = null,
          productId = null,
          maxReportSize = null,
          serialHash = null,
          headerSideFlag = subPacket.headerSideFlag,
          reportDescriptorBytes = subPacket.payload.copyOf(),
          parsedDescriptor = null,
          descriptorFormat = "${parsed.format}: ${parsed.reason}",
          rawPayloadPreview = rawHex
        )
      }
    }
  }

  private fun sha256Short(input: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input)
    return digest.take(6).joinToString("") { "%02x".format(it) }
  }
}
