package com.example.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Encodes Apple Accessory Protocol (AAP) and RemoteHID (RTBuddy 0x00000800) control frames.
 * All multi-byte fields use little-endian byte order per MousePods specification.
 */
object RemoteHidEncoder {

  fun encodeAacpFrame(descriptor: Int, body: ByteArray): ByteArray {
    val frame = ByteArray(12 + body.size)
    val buf = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
    buf.put(AapProtocolConstants.AAP_HEADER)
    buf.putShort(0x0017.toShort())
    buf.putInt(descriptor)
    buf.putShort(body.size.toShort())
    buf.put(body)
    return frame
  }

  fun encodeHostConnect(generationCounter: Int, sideBit: Int = 0): ByteArray {
    // 04 00 04 00 17 00 00 08 00 00 08 00 | 00 gg 00 00 | 00 02 00 00
    val body = ByteArray(8)
    body[0] = 0x00 // transport version 0
    body[1] = (generationCounter and 0xFF).toByte()
    body[2] = 0x00
    body[3] = ((sideBit and 0x01) * 2).toByte()
    // Sub-packet header: deviceId=0, length=4 (bits 7..16 => 4 << 7 = 0x200), kind=0
    val header = (4 shl 7)
    ByteBuffer.wrap(body, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(header)
    return encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, body)
  }

  /**
   * Builds a RemoteHID SetReport feature frame to set the sensor sampling interval in microseconds.
   * For example: 100 Hz = 10_000 us, 50 Hz = 20_000 us, 25 Hz = 40_000 us, 200 Hz = 5_000 us, 0 us = stop.
   */
  fun encodeSetReportInterval(
    deviceId: Int,
    generationCounter: Int,
    intervalUs: Int,
    reportId: Int = 1,
    reportType: Int = 2, // Feature report
    sideBit: Int = 0
  ): ByteArray {
    // Report payload: [reportType (1B)? in subpacket, or reportType byte + reportId + u32 intervalUs]
    // MousePods example: 04 00 04 00 17 00 00 08 00 00 0e 00 | 00 gg 00 00 | 07 05 06 00 | 02 | 01 10 27 00 00
    // Subpacket header: deviceId | (totalLen << 7) | (kind=3 << 17)
    // Wait: 0x00060507 LE = (7 & 0x7F) | (10 << 7) | (3 << 17) = 7 | 0x500 | 0x60000 = 0x00060507 -> bytes 07 05 06 00!
    // Total sub-packet length = 4 (header) + 1 (reportType) + 1 (reportId) + 4 (intervalUs) = 10 bytes!
    val subPacketLen = 10
    val body = ByteArray(4 + subPacketLen)
    body[0] = 0x00
    body[1] = (generationCounter and 0xFF).toByte()
    body[2] = 0x00
    body[3] = ((sideBit and 0x01) * 2).toByte()

    val header = (deviceId and 0x7F) or
      ((subPacketLen and 0x3FF) shl 7) or
      ((RemoteHidKind.SET_REPORT.code and 0x07) shl 17)
    val buf = ByteBuffer.wrap(body, 4, subPacketLen).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(header)
    buf.put((reportType and 0xFF).toByte())
    buf.put((reportId and 0xFF).toByte())
    buf.putInt(intervalUs)
    return encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, body)
  }

  fun encodeGetReport(
    deviceId: Int,
    generationCounter: Int,
    reportId: Int,
    reportType: Int = 2,
    sideBit: Int = 0
  ): ByteArray {
    val subPacketLen = 6
    val body = ByteArray(4 + subPacketLen)
    body[0] = 0x00
    body[1] = (generationCounter and 0xFF).toByte()
    body[2] = 0x00
    body[3] = ((sideBit and 0x01) * 2).toByte()

    val header = (deviceId and 0x7F) or
      ((subPacketLen and 0x3FF) shl 7) or
      ((RemoteHidKind.GET_REPORT.code and 0x07) shl 17)
    val buf = ByteBuffer.wrap(body, 4, subPacketLen).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(header)
    buf.put((reportType and 0xFF).toByte())
    buf.put((reportId and 0xFF).toByte())
    return encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, body)
  }
}
