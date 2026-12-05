package com.example

import com.example.calibration.CalibrationEngine
import com.example.calibration.CalibrationQuality
import com.example.calibration.CalibrationTarget
import com.example.protocol.AapProtocolConstants
import com.example.protocol.EarbudSide
import com.example.protocol.RemoteHidDecodeResult
import com.example.protocol.RemoteHidDecoder
import com.example.protocol.RemoteHidEncoder
import com.example.protocol.RemoteHidKind
import com.example.sensors.FusedMotionDecoder
import com.example.sensors.MousePodsCaptureFixtures
import com.example.synchronization.ClockAnchorManager
import com.example.synchronization.ClockAnchorReason
import com.example.synchronization.ClockDriftEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class ProtocolAndDecoderTests {

  @Test
  fun `encodeHostConnect matches exact MousePods byte layout`() {
    val frame = RemoteHidEncoder.encodeHostConnect(generationCounter = 0x05, sideBit = 0)
    assertEquals(20, frame.size)
    // Header: 04 00 04 00 17 00 00 08 00 00 08 00 | 00 05 00 00 | 00 02 00 00
    assertEquals(0x04.toByte(), frame[0])
    assertEquals(0x17.toByte(), frame[4])
    assertEquals(0x05.toByte(), frame[13])
    assertEquals(0x00.toByte(), frame[16])
    assertEquals(0x02.toByte(), frame[17])
  }

  @Test
  fun `encodeSetReportInterval encodes 100Hz 10000us for deviceId 7`() {
    val frame = RemoteHidEncoder.encodeSetReportInterval(
      deviceId = 7,
      generationCounter = 2,
      intervalUs = 10_000
    )
    val decoded = RemoteHidDecoder.decodeAacpFrame(frame)
    assertTrue(decoded is RemoteHidDecodeResult.Success)
    val ok = decoded as RemoteHidDecodeResult.Success
    assertEquals(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, ok.descriptor)
    assertEquals(1, ok.subPackets.size)
    val sub = ok.subPackets[0]
    assertEquals(7, sub.deviceId)
    assertEquals(RemoteHidKind.SET_REPORT, sub.kind)
    // Payload: reportType(2), reportId(1), intervalUs(10000 LE)
    val interval = ByteBuffer.wrap(sub.payload, 2, 4).order(ByteOrder.LITTLE_ENDIAN).int
    assertEquals(10_000, interval)
  }

  @Test
  fun `decodeAacpFrame handles multiple back-to-back subpackets`() {
    val sub1 = ByteArray(4)
    val h1 = (4 and 0x7F) or (4 shl 7) or (RemoteHidKind.DEVICE_CONFIRM_CONNECT.code shl 17)
    ByteBuffer.wrap(sub1).order(ByteOrder.LITTLE_ENDIAN).putInt(h1)

    val sub2 = ByteArray(4)
    val h2 = ((5 or 0x40) and 0x7F) or (4 shl 7) or (RemoteHidKind.DEVICE_DISCONNECT.code shl 17)
    ByteBuffer.wrap(sub2).order(ByteOrder.LITTLE_ENDIAN).putInt(h2)

    val body = byteArrayOf(0x00, 0x09, 0x00, 0x02) + sub1 + sub2
    val frame = RemoteHidEncoder.encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, body)
    val res = RemoteHidDecoder.decodeAacpFrame(frame) as RemoteHidDecodeResult.Success

    assertEquals(2, res.subPackets.size)
    assertEquals(4, res.subPackets[0].rawDeviceId)
    assertEquals(EarbudSide.RIGHT, res.subPackets[0].sideFromDeviceIdBit)
    assertEquals(RemoteHidKind.DEVICE_CONFIRM_CONNECT, res.subPackets[0].kind)

    assertEquals(5, res.subPackets[1].rawDeviceId)
    assertEquals(EarbudSide.LEFT, res.subPackets[1].sideFromDeviceIdBit)
    assertEquals(RemoteHidKind.DEVICE_DISCONNECT, res.subPackets[1].kind)
  }

  @Test
  fun `decodeAacpFrame rejects truncated packets cleanly`() {
    val frame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame()
    val truncated = frame.copyOf(frame.size - 10)
    val res = RemoteHidDecoder.decodeAacpFrame(truncated)
    assertTrue(res is RemoteHidDecodeResult.Malformed)
  }

  @Test
  fun `replay fixture DeviceConnect and devmotion6 58-byte block decode accurately`() {
    val dcFrame = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 2)
    val dcRes = RemoteHidDecoder.decodeAacpFrame(dcFrame) as RemoteHidDecodeResult.Success
    val dcInfo = RemoteHidDecoder.parseDeviceConnect(dcRes.subPackets[0])
    assertNotNull(dcInfo)
    assertEquals(EarbudSide.LEFT, dcInfo!!.side)
    assertEquals("devmotion6", dcInfo.serviceName)

    val reportFrame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(
      deviceId = 7,
      gyroXDpsRaw = 100, // 12.2 dps
      userAxMg = 250,   // 0.25 g
      gravZMg = -1000   // -1.0 g
    )
    val rRes = RemoteHidDecoder.decodeAacpFrame(reportFrame) as RemoteHidDecodeResult.Success
    val sample = FusedMotionDecoder.decode(
      payload = rRes.subPackets[0].payload,
      sessionId = "test",
      sensorId = "ap3_left",
      earbudSide = EarbudSide.LEFT,
      segmentId = 1,
      sampleIndex = 1,
      subPacketTimestampRaw = rRes.subPackets[0].deviceTimestampRaw,
      hostMonotonicNs = 5_000_000_000L,
      hostUtcMs = 1_700_000_000_000L,
      rawPacketIndex = 2
    )
    assertNotNull(sample)
    assertEquals(1.0f, sample!!.qw, 1e-4f)
    assertEquals(12.2f, sample.gyroXDps, 0.01f)
    assertEquals(0.25f, sample.userAccelXG, 0.001f)
    assertEquals(-1.0f, sample.gravityZG, 0.001f)
  }

  @Test
  fun `quaternion sign continuity flips antipodal quaternion without altering unit norm`() {
    val prev = floatArrayOf(0.9f, 0.1f, 0.0f, 0.0f)
    val curr = floatArrayOf(-0.9f, -0.1f, 0.0f, 0.0f)
    val cont = FusedMotionDecoder.ensureQuaternionContinuity(prev, curr)
    assertTrue(cont[0] > 0f)
    assertEquals(0.9f, cont[0], 1e-5f)
  }

  @Test
  fun `clock anchor and drift estimator track linear mapping and handle rollover`() {
    var mono = 1_000_000_000L
    var utc = 1_700_000_000_000L
    val cam = ClockAnchorManager({ mono.also { mono += 200_000L } }, { utc })
    val (a1, j1) = cam.recordAnchor(1, ClockAnchorReason.SESSION_START)
    assertEquals(null, j1)
    assertTrue(a1.estimatedUncertaintyNs >= 500_000L)

    // Jump UTC by +50 ms
    utc += 50L
    val (_, j2) = cam.recordAnchor(1, ClockAnchorReason.CLOCK_CHANGE)
    assertNotNull(j2)

    val est = ClockDriftEstimator("ap3_left", 1)
    for (i in 0 until 20) {
      val sNs = i * 10_000_000L
      val hNs = 1_000_000_000L + (sNs * 1.0001).toLong() // +100 ppm drift
      est.addObservation(sNs, hNs)
    }
    val snap = est.currentEstimate()
    assertTrue(snap.isEstimated)
    assertEquals(100.0, snap.driftPpm, 1.0)

    // Trigger rollover reset
    est.addObservation(1_000_000L, 2_000_000_000L)
    assertEquals(1L, est.currentEstimate().rolloverOrResetCount)
  }

  @Test
  fun `calibration engine computes orthonormal right-handed rotation matrix and gyro bias`() {
    val engine = CalibrationEngine()
    val accel = List(40) { floatArrayOf(0f, 0f, 9.81f) }
    val gyro = List(40) { floatArrayOf(0.01f, -0.02f, 0.005f) }
    val pitchGyro = List(20) { floatArrayOf(0f, 0.8f, 0f) } // pitch around Y-left

    val profile = engine.computeProfile(
      target = CalibrationTarget.TORSO,
      mountingLocation = "Chest",
      phoneOrientation = "Upright",
      mountingNotes = "Test",
      utcMs = 1_700_000_000_000L,
      monotonicNs = 1_000_000L,
      externalAccel = accel,
      externalGyro = gyro,
      externalPitchGyro = pitchGyro
    )
    assertEquals(CalibrationQuality.GOOD, profile.calibrationQuality)
    assertEquals(0.01f, profile.gyroBias[0], 1e-4f)
    assertEquals(-0.02f, profile.gyroBias[1], 1e-4f)
    // Z row should point along +Z [0, 0, 1]
    assertTrue(abs(profile.rotationMatrixRowMajor[8] - 1.0f) < 0.01f)
  }

  @Test
  fun `byte-exact MousePods AACP initialization and SetReport packets match specification`() {
    assertEquals(0x1001, AapProtocolConstants.L2CAP_PSM_AACP)
    assertEquals("74ec2172-0bad-4d01-8f77-997b2be0722a", AapProtocolConstants.APPLE_AAP_SERVICE_UUID)
    assertEquals("00000400010002000000000000000000", AapProtocolConstants.OPCODE_HANDSHAKE.toHexStr())
    assertEquals("040004004d00d700000000000000", AapProtocolConstants.PACKET_SET_FEATURES.toHexStr())
    assertEquals("040004000f00ffffffff", AapProtocolConstants.PACKET_ENABLE_NOTIFICATIONS.toHexStr())

    val hostConnect = RemoteHidEncoder.encodeHostConnect(generationCounter = 5, sideBit = 0)
    assertEquals("0400040017000008000008000005000000020000", hostConnect.toHexStr())

    val setReport = RemoteHidEncoder.encodeSetReportInterval(
      deviceId = 7,
      generationCounter = 6,
      intervalUs = 10_000,
      reportId = 1,
      reportType = 2,
      sideBit = 0
    )
    assertEquals("040004001700000800000e000006000007050600020110270000", setReport.toHexStr())
  }

  @Test
  fun `devmotion6 block decodes offset 50 float32 motionEnergy and offset 54 u32 sampleCounter`() {
    val reportFrame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(
      deviceId = 7,
      motionEnergy = 1.625f,
      sampleCounter = 4096L
    )
    val res = RemoteHidDecoder.decodeAacpFrame(reportFrame) as RemoteHidDecodeResult.Success
    val sample = FusedMotionDecoder.decode(
      payload = res.subPackets[0].payload,
      sessionId = "s1",
      sensorId = "ap3_right",
      earbudSide = EarbudSide.RIGHT,
      segmentId = 1,
      sampleIndex = 1L,
      subPacketTimestampRaw = res.subPackets[0].deviceTimestampRaw,
      hostMonotonicNs = 1_000_000L,
      hostUtcMs = 1_700_000_000_000L,
      rawPacketIndex = 1L
    )
    assertNotNull(sample)
    assertEquals(1.625f, sample!!.motionEnergy!!, 1e-4f)
    assertEquals(4096L, sample.sampleCounter)
  }

  @Test
  fun `ApplePlistParser parses bplist00 DeviceConnect with AccessoryService and LocationID`() {
    val bplist = buildMinimalBplist(
      service = "devmotion6",
      locationId = 1,
      maxReportSize = 64
    )
    val subLen = 4 + bplist.size
    val body = ByteArray(4 + subLen)
    body[1] = 0x02
    val subHeader = (7 and 0x7F) or ((subLen and 0x3FF) shl 7) or (RemoteHidKind.HOST_OR_DEVICE_CONNECT.code shl 17)
    ByteBuffer.wrap(body, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(subHeader)
    System.arraycopy(bplist, 0, body, 8, bplist.size)
    val frame = RemoteHidEncoder.encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, body)

    val decoded = RemoteHidDecoder.decodeAacpFrame(frame) as RemoteHidDecodeResult.Success
    val info = RemoteHidDecoder.parseDeviceConnect(decoded.subPackets[0])
    assertNotNull(info)
    assertEquals("BPLIST00", info!!.descriptorFormat)
    assertEquals("devmotion6", info.accessoryService)
    assertEquals(1, info.locationId)
    assertEquals(EarbudSide.RIGHT, info.side)
    assertEquals(64, info.maxReportSize)
  }

  @Test
  fun `AapSession auto-triggers activation on devmotion6 DeviceConnect and primary switch and tracks InputReports`() {
    val registry = com.example.protocol.RemoteHidDeviceRegistry()
    val logs = mutableListOf<String>()
    val session = com.example.protocol.AapSession(registry) { logs += it }
    val activations = mutableListOf<Pair<Int, String>>()
    session.onActivationRequested = { dev, reason -> activations += dev.deviceId to reason }

    val dcFrame = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(
      deviceId = 7,
      locationId = 2,
      serviceName = "devmotion6"
    )
    session.handleIncomingPacket(dcFrame, 1_000_000L)
    assertEquals(1, activations.size)
    assertEquals(7, activations[0].first)

    // Primary earbud change should trigger re-activation
    val primaryRight = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x08, 0x00, 0x02, 0x00)
    session.handleIncomingPacket(primaryRight, 2_000_000L)
    assertEquals(2, activations.size)

    // Simulate GetReport response carrying interval 10000us (0x2710)
    val getRespSub = ByteArray(10)
    val gh = (7 and 0x7F) or (10 shl 7) or (RemoteHidKind.GET_REPORT.code shl 17) or (1 shl 21)
    val gBuf = ByteBuffer.wrap(getRespSub).order(ByteOrder.LITTLE_ENDIAN)
    gBuf.putInt(gh)
    gBuf.put(0x02)
    gBuf.put(0x01)
    gBuf.putInt(10_000)
    val getRespFrame = RemoteHidEncoder.encodeAacpFrame(
      AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR,
      byteArrayOf(0x00, 0x03, 0x00, 0x00) + getRespSub
    )
    session.handleIncomingPacket(getRespFrame, 3_000_000L)
    assertEquals(10_000, session.diagnosticsSnapshot.value.lastGetReportVerifiedIntervalUs)

    // InputReport captured in firstTenRawInputReports
    val reportFrame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7)
    session.handleIncomingPacket(reportFrame, 4_000_000L)
    assertEquals(1L, session.diagnosticsSnapshot.value.totalInputReportsReceived)
    assertEquals(1, session.diagnosticsSnapshot.value.firstTenRawInputReports.size)
  }

  private fun ByteArray.toHexStr(): String = joinToString("") { "%02x".format(it) }

  private fun buildMinimalBplist(service: String, locationId: Int, maxReportSize: Int): ByteArray {
    val objects = mutableListOf<ByteArray>()
    // Obj 0: root dict with 3 entries -> key refs [1, 2, 3], val refs [4, 5, 6]
    objects += byteArrayOf(0xD3.toByte(), 1, 2, 3, 4, 5, 6)
    objects += asciiObj("AccessoryService")
    objects += asciiObj("LocationID")
    objects += asciiObj("MaxReportSize")
    objects += asciiObj(service)
    objects += byteArrayOf(0x10, locationId.toByte())
    objects += byteArrayOf(0x10, maxReportSize.toByte())

    val out = java.io.ByteArrayOutputStream()
    out.write("bplist00".toByteArray(Charsets.US_ASCII))
    val offsets = IntArray(objects.size)
    for (i in objects.indices) {
      offsets[i] = out.size()
      out.write(objects[i])
    }
    val offsetTablePos = out.size()
    for (off in offsets) {
      out.write((off ushr 8) and 0xFF)
      out.write(off and 0xFF)
    }
    val trailer = ByteArray(32)
    trailer[6] = 2 // offsetIntSize
    trailer[7] = 1 // objectRefSize
    val tb = ByteBuffer.wrap(trailer).order(ByteOrder.BIG_ENDIAN)
    tb.putLong(8, objects.size.toLong())
    tb.putLong(16, 0L)
    tb.putLong(24, offsetTablePos.toLong())
    out.write(trailer)
    return out.toByteArray()
  }

  private fun asciiObj(s: String): ByteArray {
    val bytes = s.toByteArray(Charsets.US_ASCII)
    return if (bytes.size < 15) {
      byteArrayOf((0x50 or bytes.size).toByte()) + bytes
    } else {
      byteArrayOf(0x5F.toByte(), 0x10, bytes.size.toByte()) + bytes
    }
  }
}
