package com.example.sensors

import com.example.protocol.AapProtocolConstants
import com.example.protocol.EarbudSide
import com.example.protocol.RemoteHidDecoder
import com.example.protocol.RemoteHidKind
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Offline replay source built from MousePods capture wire structure for unit/replay verification.
 * Strictly isolated from live Hardware mode so simulated/replayed packets are never shown as live hardware.
 */
object MousePodsCaptureFixtures {

  fun buildSampleDeviceConnectFrame(
    deviceId: Int = 7,
    locationId: Int = 2, // 2 = Left, 1 = Right
    serviceName: String = "devmotion6",
    generation: Int = 1,
    useAccessoryServiceKey: Boolean = true,
    serialDataBase64: String? = null,
    reportDescriptorBase64: String = "BQEJAqEBCQ=="
  ): ByteArray {
    val serviceTag = if (useAccessoryServiceKey) {
      "<key>AccessoryService</key><string>$serviceName</string>"
    } else {
      "<key>Product</key><string>$serviceName</string>"
    }
    val serialTag = if (serialDataBase64 != null) {
      "<data>$serialDataBase64</data>"
    } else {
      "<string>TEST-AP3-SERIAL-$locationId</string>"
    }
    val plist = """
      <?xml version="1.0" encoding="UTF-8"?>
      <plist version="1.0">
      <dict>
        <key>LocationID</key><integer>$locationId</integer>
        <key>VendorID</key><integer>1452</integer>
        <key>ProductID</key><integer>8211</integer>
        <key>MaxReportSize</key><integer>64</integer>
        $serviceTag
        <key>SerialNumber</key>$serialTag
        <key>ReportDescriptor</key><data>$reportDescriptorBase64</data>
      </dict>
      </plist>
    """.trimIndent().toByteArray(Charsets.UTF_8)

    val subLen = 4 + plist.size
    val body = ByteArray(4 + subLen)
    body[0] = 0x00
    body[1] = (generation and 0xFF).toByte()
    body[2] = 0x00
    body[3] = 0x00
    val subHeader = (deviceId and 0x7F) or ((subLen and 0x3FF) shl 7) or ((RemoteHidKind.HOST_OR_DEVICE_CONNECT.code and 0x07) shl 17)
    ByteBuffer.wrap(body, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(subHeader)
    System.arraycopy(plist, 0, body, 8, plist.size)
    return com.example.protocol.RemoteHidEncoder.encodeAacpFrame(
      AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR,
      body
    )
  }

  fun buildDevmotion6InputReportFrame(
    deviceId: Int = 7,
    sideBit: Int = 0,
    generation: Int = 2,
    sensorTimestampNs: Long = 1_000_000_000L,
    qxQ15: Short = 0,
    qyQ15: Short = 0,
    qzQ15: Short = 0,
    gyroXDpsRaw: Short = 100, // 12.2 deg/s
    gyroYDpsRaw: Short = -50,
    gyroZDpsRaw: Short = 25,
    userAxMg: Short = 150,
    userAyMg: Short = -80,
    userAzMg: Short = 40,
    gravXMg: Short = 0,
    gravYMg: Short = 0,
    gravZMg: Short = -1000,
    motionEnergy: Float = 0.42f,
    sampleCounter: Long = (generation * 4L) and 0xFFFFL
  ): ByteArray {
    val block = ByteArray(58)
    val b = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
    block[0] = 0x01
    b.putLong(1, sensorTimestampNs)
    b.putShort(20, qxQ15)
    b.putShort(22, qyQ15)
    b.putShort(24, qzQ15)
    b.putShort(26, gyroXDpsRaw)
    b.putShort(28, gyroYDpsRaw)
    b.putShort(30, gyroZDpsRaw)
    b.putShort(38, userAxMg)
    b.putShort(40, userAyMg)
    b.putShort(42, userAzMg)
    b.putShort(44, gravXMg)
    b.putShort(46, gravYMg)
    b.putShort(48, gravZMg)
    b.putFloat(50, motionEnergy)
    b.putInt(54, sampleCounter.toInt())

    val subLen = 4 + 9 + block.size // 4B header + 1B reportType + 8B timestamp + 58B block
    val body = ByteArray(4 + subLen)
    body[0] = 0x00
    body[1] = (generation and 0xFF).toByte()
    body[2] = 0x00
    body[3] = ((sideBit and 0x01) * 2).toByte()

    val subHeader = (deviceId and 0x7F) or
      ((subLen and 0x3FF) shl 7) or
      ((RemoteHidKind.INPUT_REPORT.code and 0x07) shl 17) or
      (1 shl 20) // hasTimestamp flag
    val out = ByteBuffer.wrap(body, 4, subLen).order(ByteOrder.LITTLE_ENDIAN)
    out.putInt(subHeader)
    out.put(0x00) // report type byte at +4
    out.putLong(sensorTimestampNs) // u64 timestamp at +5..+13
    out.put(block)

    return com.example.protocol.RemoteHidEncoder.encodeAacpFrame(
      AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR,
      body
    )
  }
}
