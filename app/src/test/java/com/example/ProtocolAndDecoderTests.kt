package com.example

import com.example.bluetooth.ImuRecovery
import com.example.bluetooth.ImuStreamStatus
import com.example.calibration.CalibrationEngine
import com.example.calibration.CalibrationQuality
import com.example.calibration.CalibrationTarget
import com.example.protocol.AacpFrameReassembler
import com.example.protocol.AapProtocolConstants
import com.example.protocol.AapSession
import com.example.protocol.EarbudIdentityResolver
import com.example.protocol.EarbudIdentitySource
import com.example.protocol.EarbudSide
import com.example.protocol.HidReportDescriptorParser
import com.example.protocol.RemoteHidDecodeResult
import com.example.protocol.RemoteHidDecoder
import com.example.protocol.RemoteHidDeviceRegistry
import com.example.protocol.RemoteHidEncoder
import com.example.protocol.RemoteHidKind
import com.example.sensors.AccelerometerDecoder
import com.example.sensors.AcquisitionPipelineMetrics
import com.example.sensors.DeviceCounterTracker
import com.example.sensors.FusedMotionDecoder
import com.example.sensors.FusedSampleContinuity
import com.example.sensors.MousePodsCaptureFixtures
import com.example.sensors.StreamSourceState
import com.example.synchronization.ClockAnchorManager
import com.example.synchronization.ClockAnchorReason
import com.example.synchronization.ClockDriftEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.abs

class ProtocolAndDecoderTests {

  @Test
  fun `reannounced motion service publishes the active endpoint used by stop and rate changes`() {
    val registry = RemoteHidDeviceRegistry()
    val session = AapSession(registry) {}
    val right = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 1)
    session.handleIncomingPacket(right, 1_000_000, 1)
    val original = registry.findDevmotion6Devices().single()

    session.handleIncomingPacket(right, 2_000_000, 2)

    val announced = registry.resolveActiveDevice(7)
    assertNotSame(original, announced)
    assertSame(announced, registry.findDevmotion6Devices().single())
  }

  @Test
  fun `binary AirPod serial stays stable across services and new sensor segments`() {
    val registry = RemoteHidDeviceRegistry()
    val session = AapSession(registry) {}
    fun serialData(side: String): String = Base64.getEncoder().encodeToString("TEST-SERIAL-$side".toByteArray())
    val rightData = serialData("RIGHT")
    val fused = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(locationId = 1, serialDataBase64 = rightData)
    val accel = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(
      deviceId = 4, locationId = 1, serviceName = "accel", serialDataBase64 = rightData
    )
    session.handleIncomingPacket(fused, 1_000_000, 1)
    session.handleIncomingPacket(accel, 2_000_000, 2)
    val rightHash = checkNotNull(registry.resolveActiveDevice(7)?.serialHash)
    assertEquals(rightHash, registry.resolveActiveDevice(4)?.serialHash)

    registry.invalidateActiveForPrimarySwitch()
    session.handleIncomingPacket(fused, 3_000_000, 3)
    assertEquals(rightHash, registry.resolveActiveDevice(7)?.serialHash)

    registry.invalidateActiveForPrimarySwitch()
    val left = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(
      locationId = 2, serialDataBase64 = serialData("LEFT")
    )
    session.handleIncomingPacket(left, 4_000_000, 4)
    val leftHash = checkNotNull(registry.resolveActiveDevice(7)?.serialHash)
    assertTrue(rightHash != leftHash)
  }

  @Test
  fun `confirm connect asks for discovery only when the exact route is unannounced`() {
    val session = AapSession(RemoteHidDeviceRegistry()) {}
    val requested = mutableListOf<Int>()
    session.onUnannouncedDeviceConfirm = { requested.add(it) }
    val right = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 1)
    session.handleIncomingPacket(right, 1_000_000, 1)

    fun confirm(route: Int): ByteArray = RemoteHidEncoder.encodeAacpFrame(
      AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR,
      byteArrayOf(0, 1, 0, (route * 2).toByte(), 7, 2, 10, 0)
    )

    session.handleIncomingPacket(confirm(0), 2_000_000, 2)
    session.handleIncomingPacket(confirm(1), 3_000_000, 3)
    assertEquals(listOf(1), requested)
  }

  @Test
  fun `two physical sides can share the wire ID on separate routes without overwriting`() {
    val registry = RemoteHidDeviceRegistry()
    val session = AapSession(registry) {}
    val right = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 1)
    val left = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 2)
    session.handleIncomingPacket(right, 1_000_000, 1)
    session.handleIncomingPacket(left.copyOf().apply { this[15] = 2 }, 2_000_000, 2)
    val r = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7, sideBit = 0)
    val l = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7, sideBit = 1)
    assertEquals(EarbudSide.RIGHT, session.handleIncomingPacket(r, 3_000_000, 3).single().resolvedSide)
    assertEquals(EarbudSide.LEFT, session.handleIncomingPacket(l, 4_000_000, 4).single().resolvedSide)
    assertEquals(2, registry.findDevmotion6Devices().size)
    registry.unregisterDevice(7, 2)
    assertEquals(EarbudSide.RIGHT, registry.resolveActiveDevice(7, 0)?.side)
    assertNull(registry.resolveActiveDevice(7, 2))
  }

  @Test
  fun `same wire ID and route claimed by both ears cannot establish a second data stream`() {
    val registry = RemoteHidDeviceRegistry()
    val session = AapSession(registry) {}
    for (location in 1..2) {
      val descriptor = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = location)
      session.handleIncomingPacket(descriptor, location * 1_000_000L, location.toLong())
    }
    val frame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7)
    val sample = session.handleIncomingPacket(frame, 3_000_000, 3).single()
    assertEquals(EarbudSide.UNKNOWN, sample.resolvedSide)
    assertEquals(EarbudIdentitySource.AMBIGUOUS_SHARED_ROUTE, sample.identitySource)
    assertTrue(registry.findDevmotion6Devices().isEmpty())
    registry.startNewSegment()
    val left = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 2)
    session.handleIncomingPacket(left, 4_000_000, 4)
    assertEquals(EarbudSide.LEFT, session.handleIncomingPacket(frame, 5_000_000, 5).single().resolvedSide)
  }

  @Test
  fun `IMU recovery waits for services and samples and retries once per outage`() {
    val recovery = ImuRecovery()
    val second = 1_000_000_000L
    recovery.arm(1, second)
    assertEquals(ImuStreamStatus.WAITING_FOR_SERVICE, recovery.status(second, false))
    assertFalse(recovery.startRecovery(6 * second))
    assertTrue(recovery.startRecovery(7 * second))
    assertEquals(ImuStreamStatus.RECOVERING, recovery.status(8 * second, false))
    assertFalse(recovery.startRecovery(13 * second))
    assertEquals(ImuStreamStatus.UNAVAILABLE, recovery.status(13 * second, false))
    assertTrue(recovery.startRecovery(14 * second, manual = true))
    recovery.observe(1, 15 * second)
    assertEquals(ImuStreamStatus.LIVE, recovery.status(16 * second, true))
    assertFalse(recovery.startRecovery(16 * second, manual = true))
    assertEquals(ImuStreamStatus.STALE, recovery.status(18 * second, true))
    recovery.arm(2, 19 * second)
    assertEquals(ImuStreamStatus.WAITING_FOR_SAMPLES, recovery.status(19 * second, true))
    assertTrue(recovery.startRecovery(25 * second))
  }

  @Test
  fun `initial primary notification retains matching descriptors but a real switch retires them`() {
    val registry = RemoteHidDeviceRegistry()
    val session = AapSession(registry) {}
    val left = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 2, serviceName = "devmotion6")
    session.handleIncomingPacket(left, 1_000_000, 1)
    val original = checkNotNull(registry.resolveActiveDevice(7))
    val primaryLeft = AapProtocolConstants.OPCODE_PRIMARY_EARBUD_PREFIX + byteArrayOf(1, 0)
    session.handleIncomingPacket(primaryLeft, 2_000_000, 2)
    assertEquals(original, registry.resolveActiveDevice(7))
    assertEquals(original.segmentId, registry.currentSensorSegmentId())
    val primaryRight = AapProtocolConstants.OPCODE_PRIMARY_EARBUD_PREFIX + byteArrayOf(2, 0)
    session.handleIncomingPacket(primaryRight, 3_000_000, 3)
    assertNull(registry.resolveActiveDevice(7))
    assertEquals(original.segmentId + 1, registry.currentSensorSegmentId())
  }

  @Test
  fun `captured RTBuddy control frame is not counted as a malformed sensor report`() {
    val session = AapSession(RemoteHidDeviceRegistry()) {}
    val control = "040004001700000400002400060000044150000000200000414F50000020000042544D00002000004453503100200000"
      .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    assertTrue(session.handleIncomingPacket(control, 1_000_000, 1).isEmpty())
    assertEquals(0L, session.totalDecoderErrors)
    val malformed = control.copyOf().apply { this[7] = 8 }
    session.handleIncomingPacket(malformed, 2_000_000, 2)
    session.reset()
    session.handleIncomingPacket(malformed, 3_000_000, 3)
    session.publishDiagnosticsSnapshot()
    assertEquals(1L, session.decoderErrors.value)
    assertEquals(2L, session.totalDecoderErrors)
  }

  @Test
  fun `counting missing fused slots requires agreement and supports wraps and pauses`() {
    val continuity = FusedSampleContinuity(100.0)
    continuity.observe(10_000_000, 65_532)
    continuity.observe(20_000_000, 65_534)
    continuity.observe(50_000_000, 4)
    continuity.observe(70_000_000, 6)
    continuity.breakContinuity()
    continuity.observe(120_000_000, 16)
    assertEquals(1L, continuity.gapCount)
    assertEquals(2L, continuity.missingSlots)
    val slower = FusedSampleContinuity(50.0)
    slower.observe(20_000_000, 4)
    slower.observe(40_000_000, 8)
    slower.observe(80_000_000, 16)
    assertEquals(1L, slower.missingSlots)
  }

  @Test
  fun `encodeHostConnect matches exact MousePods byte layout`() {
    val frame = RemoteHidEncoder.encodeHostConnect(generationCounter = 0x05, sideBit = 0)
    assertEquals(20, frame.size)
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
    val interval = ByteBuffer.wrap(sub.payload, 2, 4).order(ByteOrder.LITTLE_ENDIAN).int
    assertEquals(10_000, interval)
  }

  @Test
  fun `decodeAacpFrame never classifies clear bit6 as RIGHT and preserves rawSideBit`() {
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
    assertEquals(0, res.subPackets[0].rawSideBit)
    // Critical v2.3 fix: clear bit 6 MUST remain UNKNOWN (never defaulted to RIGHT)
    assertEquals(EarbudSide.UNKNOWN, res.subPackets[0].sideFromDeviceIdBit)
    assertEquals(RemoteHidKind.DEVICE_CONFIRM_CONNECT, res.subPackets[0].kind)

    assertEquals(5, res.subPackets[1].rawDeviceId)
    assertEquals(1, res.subPackets[1].rawSideBit)
    assertEquals(EarbudSide.UNKNOWN, res.subPackets[1].sideFromDeviceIdBit)
    assertEquals(RemoteHidKind.DEVICE_DISCONNECT, res.subPackets[1].kind)
  }

  @Test
  fun `AacpFrameReassembler reconstructs split 48B plus remainder frame with subLen 160`() {
    // Reproduces hardware bug: subLen=160 frame arriving in 48B first read + remaining bytes second read
    val payload156 = ByteArray(156) { (it and 0xFF).toByte() }
    val subHeader = (7 and 0x7F) or (160 shl 7) or (RemoteHidKind.HOST_OR_DEVICE_CONNECT.code shl 17)
    val subBuf = ByteBuffer.allocate(160).order(ByteOrder.LITTLE_ENDIAN).putInt(subHeader).put(payload156).array()
    val body = byteArrayOf(0x00, 0x02, 0x00, 0x00) + subBuf
    val fullFrame = RemoteHidEncoder.encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, body)
    assertEquals(176, fullFrame.size) // 12B AACP header + 164B body

    val chunk1 = fullFrame.copyOfRange(0, 48)
    val chunk2 = fullFrame.copyOfRange(48, fullFrame.size)

    val reassembler = AacpFrameReassembler()
    val r1 = reassembler.ingestChunk(chunk1, 1000L, packetIndex = 10L)
    assertEquals(0, r1.frames.size)
    assertTrue(r1.anomalies.isEmpty())

    val r2 = reassembler.ingestChunk(chunk2, 2000L, packetIndex = 11L)
    assertEquals(1, r2.frames.size)
    assertTrue(r2.frames[0].wasFragmented)
    assertEquals(10L, r2.frames[0].firstPacketIndex)
    assertEquals(11L, r2.frames[0].lastPacketIndex)
    assertEquals(176, r2.frames[0].bytes.size)

    val decoded = RemoteHidDecoder.decodeAacpFrame(r2.frames[0].bytes, rawPacketIndex = 11L)
    assertTrue(decoded is RemoteHidDecodeResult.Success)
    assertEquals(160, (decoded as RemoteHidDecodeResult.Success).subPackets[0].totalLength)
  }

  @Test
  fun `AacpFrameReassembler splits concatenated frames and resyncs corrupt prefix`() {
    val f1 = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7, sampleCounter = 10L)
    val f2 = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7, sampleCounter = 12L)
    val garbage = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
    val combined = garbage + f1 + f2

    val reassembler = AacpFrameReassembler()
    val out = reassembler.ingestChunk(combined, 5_000L, packetIndex = 3L)
    assertEquals(1, out.anomalies.size)
    assertEquals(2, out.frames.size)
    assertTrue(out.frames[0].wasCoalesced)
    assertTrue(out.frames[1].wasCoalesced)
  }

  @Test
  fun `primary switch invalidates obsolete DeviceConnect and assigns pre-announcement bit6=0 to UNKNOWN`() {
    val registry = RemoteHidDeviceRegistry()
    val session = AapSession(registry) {}

    // 1. Right primary active with wireDeviceId=7, LocationID=1 (RIGHT)
    val rightDc = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 1, serviceName = "devmotion6")
    session.handleIncomingChunk(rightDc, 1_000_000L, rawPacketIndex = 1L)
    val rReport1 = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7, sampleCounter = 10L)
    val d1 = session.handleIncomingChunk(rReport1, 2_000_000L, rawPacketIndex = 2L)
    assertEquals(1, d1.size)
    assertEquals(EarbudSide.RIGHT, d1[0].resolvedSide)
    assertEquals(EarbudIdentitySource.DEVICE_CONNECT_LOCATION_ID, d1[0].identitySource)

    // 2. Primary switches to LEFT (04 00 04 00 08 00 01 00) -> invalidates active RIGHT mapping immediately!
    val primaryLeft = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x08, 0x00, 0x01, 0x00)
    session.handleIncomingChunk(primaryLeft, 3_000_000L, rawPacketIndex = 3L)
    assertEquals(EarbudSide.LEFT, session.primarySide.value)
    assertTrue(registry.activeDevices.value.isEmpty())
    assertTrue(registry.historicalCatalog.value.size == 1)

    // 3. Ambiguous InputReport on wireId=7 (bit6=0!) arrives BEFORE new DeviceConnect -> MUST be UNKNOWN, NOT RIGHT!
    val preDcReport = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7, sampleCounter = 12L)
    val dPre = session.handleIncomingChunk(preDcReport, 4_000_000L, rawPacketIndex = 4L)
    assertEquals(1, dPre.size)
    assertEquals(EarbudSide.UNKNOWN, dPre[0].resolvedSide)
    assertEquals(EarbudIdentitySource.AMBIGUOUS_PRE_DEVICE_CONNECT, dPre[0].identitySource)

    // 4. Fresh DeviceConnect on wireId=7 with LocationID=2 (LEFT)
    val leftDc = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = 2, serviceName = "devmotion6")
    session.handleIncomingChunk(leftDc, 5_000_000L, rawPacketIndex = 5L)
    val lReport = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7, sampleCounter = 14L)
    val dLeft = session.handleIncomingChunk(lReport, 6_000_000L, rawPacketIndex = 6L)
    assertEquals(1, dLeft.size)
    assertEquals(EarbudSide.LEFT, dLeft[0].resolvedSide)
    assertEquals(EarbudIdentitySource.DEVICE_CONNECT_LOCATION_ID, dLeft[0].identitySource)
  }

  @Test
  fun `DeviceConnect headerSideFlag and missing LocationID never resolve to guessed RIGHT`() {
    val registry = RemoteHidDeviceRegistry()
    assertEquals(EarbudSide.UNKNOWN, EarbudSide.fromLocationId(null))
    assertEquals(EarbudSide.UNKNOWN, EarbudSide.fromRemoteHidSideFlag(0))
    assertEquals(EarbudSide.UNKNOWN, EarbudSide.fromRemoteHidSideFlag(2))
    assertEquals(EarbudSide.RIGHT, EarbudSide.fromLocationId(1))
    assertEquals(EarbudSide.LEFT, EarbudSide.fromLocationId(2))
    assertNull(registry.resolveActiveDevice(7))
  }

  @Test
  fun `strict FusedMotionDecoder enforces 58B+ and 0x01 marker and retains counterBytes54to57`() {
    val reportFrame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(
      deviceId = 7,
      gyroXDpsRaw = 100, // 12.2 dps
      userAxMg = 250,   // 0.25 g
      gravZMg = -1000,  // -1.0 g
      motionEnergy = 1.625f,
      sampleCounter = 4096L
    )
    val rRes = RemoteHidDecoder.decodeAacpFrame(reportFrame, rawPacketIndex = 9L) as RemoteHidDecodeResult.Success
    val sub = rRes.subPackets[0]
    val sample = FusedMotionDecoder.decode(
      payload = sub.payload,
      sessionId = "test",
      sensorId = "ap3_left",
      earbudSide = EarbudSide.LEFT,
      segmentId = 1,
      sampleIndex = 1,
      subPacketTimestampRaw = sub.deviceTimestampRaw,
      hostMonotonicNs = 5_000_000_000L,
      hostUtcMs = 1_700_000_000_000L,
      rawPacketIndex = sub.rawPacketIndex
    )
    assertNotNull(sample)
    assertEquals(1.0f, sample!!.qw, 1e-4f)
    assertEquals(12.2f, sample.gyroXDps, 0.01f)
    assertEquals(0.25f, sample.userAccelXG, 0.001f)
    assertEquals(-1.0f, sample.gravityZG, 0.001f)
    assertEquals(1.625f, sample.experimentalMotionEnergy!!, 1e-4f)
    assertEquals(4096L, sample.sampleCounter)
    assertEquals(4, sample.counterBytes54to57.size)

    // Short 52-byte payload must be rejected cleanly
    assertNull(
      FusedMotionDecoder.decode(
        payload = sub.payload.copyOf(52),
        sessionId = "test",
        sensorId = "ap3",
        earbudSide = EarbudSide.LEFT,
        segmentId = 1,
        sampleIndex = 2,
        subPacketTimestampRaw = null,
        hostMonotonicNs = 1L,
        hostUtcMs = 1L,
        rawPacketIndex = 1L
      )
    )

    // Wrong marker byte must be rejected cleanly
    val badMarker = sub.payload.copyOf()
    badMarker[0] = 0x05
    assertNull(
      FusedMotionDecoder.decode(
        payload = badMarker,
        sessionId = "test",
        sensorId = "ap3",
        earbudSide = EarbudSide.LEFT,
        segmentId = 1,
        sampleIndex = 3,
        subPacketTimestampRaw = null,
        hostMonotonicNs = 1L,
        hostUtcMs = 1L,
        rawPacketIndex = 1L
      )
    )
  }

  @Test
  fun `DeviceCounterTracker detects empirical +2 step without assuming +4`() {
    val tracker = DeviceCounterTracker()
    assertFalse(tracker.record(100, segmentId = 1))
    assertFalse(tracker.record(102, segmentId = 1))
    assertFalse(tracker.record(104, segmentId = 1))
    assertFalse(tracker.record(106, segmentId = 1))
    // Step +6 describes the counter, independently of report loss.
    assertFalse(tracker.record(112, segmentId = 1))
    // Duplicate counter
    assertTrue(tracker.record(112, segmentId = 1))

    val snap = tracker.snapshot()
    assertEquals(2, snap.nominalStepObserved)
    assertEquals(1L, snap.discontinuityCount)
    assertEquals(1L, snap.stepHistogram[6])
    assertEquals(1L, snap.duplicateCounterCount)
  }

  @Test
  fun `HidReportDescriptorParser extracts verified units when physical range present and marks raw unverified otherwise`() {
    // Vendor usage page 0xFF00 -> unverified scaling, raw ints still extracted cleanly
    val rawOnlyPayload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
      .put(0x01)
      .putShort(1234)
      .putShort(-567)
      .putShort(890)
      .put(0x00)
      .array()

    val rawUnverified = AccelerometerDecoder.decode(
      payload = rawOnlyPayload,
      parsedDescriptor = null,
      reportIdHint = 1,
      sessionId = "s",
      sensorId = "ap3_raw",
      earbudSide = EarbudSide.LEFT,
      segmentId = 1,
      sampleIndex = 1L,
      sensorTimestampRaw = null,
      hostMonotonicNs = 100L,
      hostUtcMs = 100L,
      statusFlags = null,
      rawPacketIndex = 1L
    )
    assertNotNull(rawUnverified)
    assertEquals(1234, rawUnverified!!.rawX)
    assertEquals(-567, rawUnverified.rawY)
    assertEquals(890, rawUnverified.rawZ)
    assertFalse(rawUnverified.unitsVerifiedFromDescriptor)
    assertEquals("RAW_INT_UNVERIFIED", rawUnverified.units)
    assertTrue(rawUnverified.physicalX.isNaN())

    // Minimal valid HID descriptor with Logical -1000..1000, Physical -10..10, Unit G-like (0xE1 = SI linear m/s^2, exp -2)
    val hidDesc = byteArrayOf(
      0x05, 0x01,             // Usage Page (Generic Desktop - non-vendor)
      0x85.toByte(), 0x01,    // Report ID (1)
      0x16, 0x18, 0xFC.toByte(), // Logical Min (-1000)
      0x26, 0xE8.toByte(), 0x03, // Logical Max (1000)
      0x35, 0xF6.toByte(),    // Physical Min (-10)
      0x45, 0x0A,             // Physical Max (10)
      0x55, 0xFE.toByte(),    // Unit Exponent (-2)
      0x65, 0x11,             // Unit (cm / SI linear)
      0x75, 0x10,             // Report Size (16 bits)
      0x95.toByte(), 0x03,    // Report Count (3 axes)
      0x81.toByte(), 0x02     // Input (Data,Var,Abs)
    )
    val parsed = HidReportDescriptorParser.parse(hidDesc)
    assertNotNull(parsed.defaultInputLayout)
    assertTrue(parsed.defaultInputLayout!!.hasVerifiedUnits)
    val verifiedPayload = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
      .put(0x01).putShort(500).putShort(-1000).putShort(0).array()
    val rawVerified = AccelerometerDecoder.decode(
      payload = verifiedPayload,
      parsedDescriptor = parsed,
      reportIdHint = 1,
      sessionId = "s",
      sensorId = "ap3_raw",
      earbudSide = EarbudSide.LEFT,
      segmentId = 1,
      sampleIndex = 2L,
      sensorTimestampRaw = null,
      hostMonotonicNs = 200L,
      hostUtcMs = 200L,
      statusFlags = null,
      rawPacketIndex = 2L
    )
    assertNotNull(rawVerified)
    assertTrue(rawVerified!!.unitsVerifiedFromDescriptor)
    assertEquals(500, rawVerified.rawX)
  }

  @Test
  fun `AcquisitionPipelineMetrics tracks overflow packet and sample index ranges per source`() {
    val m = AcquisitionPipelineMetrics()
    m.recordRecorderOverflow("airpods_fused_LEFT", rawPacketIndex = 50L, sampleIndex = 120L)
    m.recordRecorderOverflow("airpods_fused_LEFT", rawPacketIndex = 52L, sampleIndex = 123L)
    val snap = m.snapshot(1_000_000_000L)
    assertEquals(2L, snap.recorderQueueOverflows)
    val ov = snap.overflowBySource["airpods_fused_LEFT"]
    assertNotNull(ov)
    assertEquals(50L, ov!!.firstMissedRawPacketIndex)
    assertEquals(52L, ov.lastMissedRawPacketIndex)
    assertEquals(120L, ov.firstMissedSampleIndex)
    assertEquals(123L, ov.lastMissedSampleIndex)
  }

  @Test
  fun `clock anchor and drift estimator track linear mapping handle rollover and reject zero timestamps`() {
    var mono = 1_000_000_000L
    var utc = 1_700_000_000_000L
    val cam = ClockAnchorManager({ mono.also { mono += 200_000L } }, { utc })
    val (a1, j1) = cam.recordAnchor(1, ClockAnchorReason.SESSION_START)
    assertEquals(null, j1)
    assertTrue(a1.estimatedUncertaintyNs >= 500_000L)

    utc += 50L
    val (_, j2) = cam.recordAnchor(1, ClockAnchorReason.CLOCK_CHANGE)
    assertNotNull(j2)

    val est = ClockDriftEstimator("ap3_left", 1, connectionSegmentId = 1)
    // Zero timestamp must be counted as invalid without poisoning the fit
    est.addObservation(0L, 1_000_000_000L)
    assertEquals(1L, est.currentEstimate().zeroOrInvalidTimestampCount)

    for (i in 1..20) {
      val sNs = i * 10_000_000L
      val hNs = 1_000_000_000L + (sNs * 1.0001).toLong() // +100 ppm drift
      est.addObservation(sNs, hNs)
    }
    val snap = est.currentEstimate()
    assertTrue(snap.isEstimated)
    assertEquals(100.0, snap.driftPpm, 1.0)
    assertEquals(1L, snap.zeroOrInvalidTimestampCount)

    // Rollover reset
    est.addObservation(1_000_000L, 2_000_000_000L)
    assertEquals(1L, est.currentEstimate().rolloverOrResetCount)
  }

  @Test
  fun `calibration engine computes orthonormal right-handed rotation matrix and gyro bias`() {
    val engine = CalibrationEngine()
    val accel = List(40) { floatArrayOf(0f, 0f, 9.81f) }
    val gyro = List(40) { floatArrayOf(0.01f, -0.02f, 0.005f) }
    val pitchGyro = List(20) { floatArrayOf(0f, 0.8f, 0f) }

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
    assertTrue(abs(profile.rotationMatrixRowMajor[8] - 1.0f) < 0.01f)
  }

  @Test
  fun `StreamSourceState enum defines all 9 independent health states`() {
    assertEquals(9, StreamSourceState.entries.size)
  }

  @Test
  fun `raw axes start after captured RemoteHID type and report ID`() {
    val packet = "0001fd2fffff32c3feff394a00004b0b000000d11a5f12f5cd00000000"
      .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val result = AccelerometerDecoder.decode(
      payload = packet, reportIdHint = 1, sessionId = "test", sensorId = "right-accel",
      earbudSide = EarbudSide.RIGHT, segmentId = 1, sampleIndex = 1, sensorTimestampRaw = null,
      hostMonotonicNs = 1, hostUtcMs = 1, statusFlags = null, rawPacketIndex = 1
    )!!
    assertEquals(listOf(-53251, -81102, 19001), listOf(result.rawX, result.rawY, result.rawZ))
    assertFalse(result.unitsVerifiedFromDescriptor)
    assertTrue(packet.contentEquals(result.originalReport))
  }

  @Test
  fun `AirPods raw packet keeps the descriptor identified microsecond clock`() {
    fun bytes(hex: String): ByteArray = hex.filterNot(Char::isWhitespace)
      .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val descriptor = HidReportDescriptorParser.parse(bytes(
      "05 20 09 73 a1 01 85 01 27 ff ff ff 7f 17 00 00 00 80 55 0b " +
        "0a 53 04 75 20 95 01 81 02 0a 54 04 81 02 0a 55 04 81 02 55 0e 0a 34 04 81 02 " +
        "06 0c ff 09 09 24 14 45 02 75 02 81 02 55 00 45 01 09 0a 75 01 81 02 75 05 81 01 " +
        "09 0b 44 75 10 81 02 06 00 ff 09 23 a1 00 06 15 ff 09 02 75 40 81 02 c0 c0"
    ))
    val result = checkNotNull(AccelerometerDecoder.decode(
      payload = bytes("0001fd2fffff32c3feff394a00004b0b000000d11a5f12f5cd00000000"),
      parsedDescriptor = descriptor, reportIdHint = 1, sessionId = "test", sensorId = "right",
      earbudSide = EarbudSide.RIGHT, segmentId = 1, sampleIndex = 1, sensorTimestampRaw = null,
      hostMonotonicNs = 1, hostUtcMs = 1, statusFlags = null, rawPacketIndex = 1
    ))
    assertEquals(listOf(-53251, -81102, 19001), listOf(result.rawX, result.rawY, result.rawZ))
    assertEquals(0xCDF5125FL, result.sensorTimestampRaw)
    assertEquals(0xCDF5125FL * 1_000L, result.sensorTimestampNs)
    assertFalse(result.unitsVerifiedFromDescriptor)
  }

  @Test
  fun `stationarity requires fresh device timestamps throughout the window`() {
    val window = com.example.recording.StationaryWindow()
    fun observe(host: Long, sensor: Long) = window.observe(host, sensor,
      0f, 0f, 1f, true, 0f, 0f, 0f, true)
    for (i in 1L..500) assertEquals(null, observe(i * 10_000_000, 1))
    var candidates = 0
    for (i in 1L..510) if (observe(6_000_000_000 + i * 10_000_000, i * 10_000_000) != null) candidates++
    assertEquals(1, candidates)
  }
}
