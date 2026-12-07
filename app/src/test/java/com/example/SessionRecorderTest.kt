package com.example

import android.Manifest
import android.app.Application
import android.hardware.Sensor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.example.bluetooth.AirPodsConnectionManager
import com.example.bluetooth.BluetoothTransport
import com.example.bluetooth.ImuStreamStatus
import com.example.bluetooth.PacketDirection
import com.example.bluetooth.PairedDeviceInfo
import com.example.bluetooth.TimestampedPacket
import com.example.bluetooth.TransportBlocker
import com.example.bluetooth.TransportConnectionState
import com.example.bluetooth.TransportDiagnostics
import com.example.calibration.CalibrationEngine
import com.example.diagnostics.UsbDiagnostics
import com.example.protocol.AapProtocolConstants
import com.example.protocol.EarbudSide
import com.example.protocol.RemoteHidEncoder
import com.example.recording.AirPodsSampleBinaryWriter
import com.example.recording.SessionMarkerType
import com.example.recording.SessionRecorder
import com.example.sensors.AndroidSensorSample
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AirPodsRawSample
import com.example.sensors.AndroidSensorSource
import com.example.sensors.DualSensorCoordinator
import com.example.sensors.DualAcquisitionMode
import com.example.sensors.MousePodsCaptureFixtures
import com.example.sensors.OperatingMode
import com.example.sensors.SamplingConfig
import com.example.storage.ExportManager
import com.example.storage.JsonSerializer
import com.example.storage.SessionRepository
import com.example.synchronization.ClockAnchorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SessionRecorderTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun `diagnostic session seals its advanced journal and includes it in the offline export`() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    UsbDiagnostics.start(folder.root, scope)
    try {
      val context = ApplicationProvider.getApplicationContext<Application>()
      val connection = AirPodsConnectionManager(context)
      val phone = AndroidSensorSource(context)
      val export = ExportManager(folder.root)
      val repository = SessionRepository(folder.root, export)
      val recorder = SessionRecorder(
        context, DualSensorCoordinator(connection, phone), connection, CalibrationEngine(),
        ClockAnchorManager(), repository, export
      )

      UsbDiagnostics.record("outside_before")
      val id = recorder.startSession("Offline diagnostics", SamplingConfig(airPodsIncludeRaw = true)).getOrThrow()
      assertFalse(recorder.setOperatingMode(OperatingMode.DEEP_DIAGNOSTICS))
      assertFalse(connection.logPacketDetails)
      UsbDiagnostics.record("test_telemetry") { mapOf("side" to "LEFT") }
      recorder.stopSession().getOrThrow()
      assertTrue(recorder.setOperatingMode(OperatingMode.DEEP_DIAGNOSTICS))
      assertTrue(connection.logPacketDetails)
      UsbDiagnostics.record("outside_after")

      val dir = File(repository.sessionsRoot, id)
      val metadata = checkNotNull(JsonSerializer.sessionMetadataFromJson(File(dir, "metadata.json").readText()))
      assertEquals(OperatingMode.SKI_ENDURANCE, metadata.operatingMode)
      assertTrue(metadata.samplingConfig.airPodsIncludeRaw)
      val journal = File(dir, UsbDiagnostics.SESSION_FILE).readLines().map { checkNotNull(JsonSerializer.parseObject(it)) }
      val kinds = journal.map { it["type"] }
      assertEquals("session_diagnostics_started", kinds.first())
      assertEquals("session_diagnostics_ended", kinds.last())
      assertTrue("session_source_snapshot" in kinds)
      assertEquals(2, kinds.count { it == "session_marker" })
      assertTrue("test_telemetry" in kinds)
      assertFalse("outside_before" in kinds || "outside_after" in kinds)
      val status = checkNotNull(JsonSerializer.parseObject(File(dir, UsbDiagnostics.SESSION_STATUS_FILE).readText()))
      assertEquals("complete", status["status"])
      assertEquals(journal.size.toLong(), (status["events"] as Number).toLong())
      val zip = repository.exportSession(id, includeCsv = false).getOrThrow()
      ZipFile(zip).use {
        assertTrue(it.getEntry("$id/${UsbDiagnostics.SESSION_FILE}") != null)
        assertTrue(it.getEntry("$id/${UsbDiagnostics.SESSION_STATUS_FILE}") != null)
      }
    } finally {
      scope.coroutineContext[Job]?.cancelAndJoin()
    }
  }

  @Test
  fun `recorded handoff preserves both sides without classifying them as simultaneous`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val connection = AirPodsConnectionManager(context)
    val phone = AndroidSensorSource(context)
    val export = ExportManager(folder.root)
    val repository = SessionRepository(folder.root, export)
    val coordinator = DualSensorCoordinator(connection, phone)
    val recorder = SessionRecorder(
      context, coordinator, connection, CalibrationEngine(), ClockAnchorManager(), repository, export
    )
    val id = recorder.startSession("Handoff", SamplingConfig()).getOrThrow()
    val now = SystemClock.elapsedRealtimeNanos()
    for (location in 1..2) {
      connection.deviceRegistry.invalidateActiveForPrimarySwitch()
      val descriptor = MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(deviceId = 7, locationId = location)
      connection.aapSession.handleIncomingPacket(descriptor, now + location * 10_000_000L, location.toLong())
      val frame = MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(deviceId = 7)
      connection.aapSession.handleIncomingPacket(frame, now + location * 20_000_000L, location + 2L)
        .forEach(coordinator::processDispatchedReport)
    }
    assertTrue(recorder.state.value.expectedAirPodSides.isEmpty())
    recorder.stopSession().getOrThrow()
    val file = File(repository.sessionsRoot, "$id/metadata.json")
    val metadata = checkNotNull(JsonSerializer.sessionMetadataFromJson(file.readText()))
    assertEquals(DualAcquisitionMode.PHONE_PLUS_ALTERNATING, metadata.dualMode)
  }

  @Test
  fun `two bonded pairs keep distinct active streams and packet provenance in one dataset`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val transports = ConcurrentHashMap<Int, RecorderTestTransport>()
    val connection = AirPodsConnectionManager(context, transportFactory = { link, indices, _ ->
      RecorderTestTransport(link, indices).also { transports[link] = it }
    })
    val phone = AndroidSensorSource(context)
    val export = ExportManager(folder.root)
    val repository = SessionRepository(folder.root, export)
    val clock = AtomicLong(SystemClock.elapsedRealtimeNanos() + 1_000_000_000L)
    val coordinator = DualSensorCoordinator(connection, phone, monoClockNs = clock::get)
    val recorder = SessionRecorder(
      context, coordinator, connection, CalibrationEngine(), ClockAnchorManager(), repository, export
    )
    val left = PairedDeviceInfo("AirPods Left", "12:34:56:78:AA:01", "12:34:XX:XX:AA:01", 12, 3, emptyList(), true, "test")
    val right = left.copy(name = "AirPods Right", address = "12:34:56:78:AA:02", maskedAddress = "12:34:XX:XX:AA:02")
    connection.selectDevice(left)
    connection.connectAndRunM0Diagnostic()
    assertFalse(connection.connectSecondPair(left))
    assertTrue(connection.connectSecondPair(right))
    withTimeout(3_000) {
      while (transports.size != 2 || transports.values.any { it.connectionSegment == 0 }) delay(10)
    }

    val id = recorder.startSession("Two independent pairs", SamplingConfig(airPodsIncludeRaw = true)).getOrThrow()
    val leftLink = checkNotNull(transports[0])
    val rightLink = checkNotNull(transports[1])
    leftLink.receive(MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(locationId = 2), clock.addAndGet(5_000_000L))
    rightLink.receive(rawConnect(4, "accel", 0x53), clock.addAndGet(5_000_000L))
    rightLink.receive(rawConnect(5, "gyro", 0x57), clock.addAndGet(5_000_000L))
    for (sample in 1..4) {
      leftLink.receive(
        MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(sensorTimestampNs = sample * 10_000_000L),
        clock.addAndGet(5_000_000L)
      )
      rightLink.receive(rawInput(4, sample * 10_000L), clock.addAndGet(1_000_000L))
      rightLink.receive(rawInput(5, sample * 10_000L), clock.addAndGet(1_000_000L))
    }
    assertTrue(coordinator.verifiedDualEpochs() != null)
    assertEquals(setOf(EarbudSide.LEFT, EarbudSide.RIGHT),
      recorder.state.value.expectedAirPodSides)
    rightLink.receive(MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(locationId = 1), clock.addAndGet(5_000_000L))
    rightLink.receive(MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(), clock.addAndGet(5_000_000L))
    recorder.stopSession().getOrThrow()

    val dir = File(repository.sessionsRoot, id)
    val metadata = checkNotNull(JsonSerializer.sessionMetadataFromJson(File(dir, "metadata.json").readText()))
    assertEquals(DualAcquisitionMode.PHONE_PLUS_DUAL, metadata.dualMode)
    val manifest = File(dir, "manifest.json").readText()
    assertTrue(manifest.contains("raw_packets.bin") && manifest.contains("reassembled_frames.bin"))
    val fused = mutableListOf<AirPodsFusedSample>()
    val raw = mutableListOf<AirPodsRawSample>()
    AirPodsSampleBinaryWriter.readAll(File(dir, "airpods_samples.bin"), { fused.add(it) }, { raw.add(it) })
    assertEquals(5, fused.size)
    assertEquals(8, raw.size)
    assertEquals(4, fused.count { it.earbudSide == EarbudSide.LEFT && it.connectionSegmentId == leftLink.connectionSegment })
    assertEquals(1, fused.count { it.earbudSide == EarbudSide.RIGHT && it.connectionSegmentId == rightLink.connectionSegment })
    assertEquals(setOf(7), fused.map { it.wireDeviceId }.toSet())
    assertTrue(raw.all { it.earbudSide == EarbudSide.RIGHT && it.connectionSegmentId == rightLink.connectionSegment })
    assertEquals(13, (fused.map { it.rawPacketIndex } + raw.map { it.rawPacketIndex }).distinct().size)
    assertEquals(8, raw.count { it.sensorTimestampNs != null })
  }

  @Test
  fun `radio loss waits for the adapter and confirms recovery with fresh motion`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Application>()
    shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
    val link = RecorderTestTransport(0, AtomicLong())
    val connection = AirPodsConnectionManager(context, transportFactory = { _, _, _ -> link })
    DualSensorCoordinator(connection, AndroidSensorSource(context))
    val device = PairedDeviceInfo("AirPods", "12:34:56:78:AA:01", "12:34:XX:XX:AA:01", 12, 3, emptyList(), true, "test")
    connection.selectDevice(device)
    connection.connectAndRunM0Diagnostic()
    try {
      awaitConnectionTest { connection.imuStreamStatus.value == ImuStreamStatus.WAITING_FOR_SERVICE }
      val originalSegment = link.connectionSegment
      link.isAdapterEnabled = false
      link.diagnostics.value = link.diagnostics.value.copy(
        state = TransportConnectionState.ERROR, blocker = TransportBlocker.IO_ERROR
      )
      awaitConnectionTest { link.diagnostics.value.blocker == TransportBlocker.BLUETOOTH_DISABLED }
      delay(2_200)
      assertEquals(2, link.connectionAttempts.get())

      link.isAdapterEnabled = true
      connection.onBluetoothAdapterPoweredOn()
      awaitConnectionTest {
        link.connectionSegment != originalSegment &&
          connection.imuStreamStatus.value == ImuStreamStatus.WAITING_FOR_SERVICE
      }
      assertEquals(3, link.connectionAttempts.get())
      link.receive(MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(locationId = 1), SystemClock.elapsedRealtimeNanos())
      link.receive(MousePodsCaptureFixtures.buildDevmotion6InputReportFrame(), SystemClock.elapsedRealtimeNanos())
      awaitConnectionTest { connection.imuStreamStatus.value == ImuStreamStatus.LIVE }
    } finally {
      connection.disconnect()
    }
  }

  @Test
  fun `manual disconnect cancels a connection waiting for Bluetooth`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Application>()
    shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
    val link = RecorderTestTransport(0, AtomicLong()).apply { isAdapterEnabled = false }
    val connection = AirPodsConnectionManager(context, transportFactory = { _, _, _ -> link })
    connection.selectDevice(PairedDeviceInfo(
      "AirPods", "12:34:56:78:AA:01", "12:34:XX:XX:AA:01", 12, 3, emptyList(), true, "test"
    ))
    connection.connectAndRunM0Diagnostic()
    awaitConnectionTest { link.diagnostics.value.blocker == TransportBlocker.BLUETOOTH_DISABLED }
    connection.disconnect()
    awaitConnectionTest { link.diagnostics.value.state == TransportConnectionState.DISCONNECTED }
    link.isAdapterEnabled = true
    connection.onBluetoothAdapterPoweredOn()
    delay(2_200)
    assertEquals(1, link.connectionAttempts.get())
  }

  private suspend fun awaitConnectionTest(condition: () -> Boolean) = withTimeout(6_000) {
    while (!condition()) delay(10)
  }

  @Test
  fun `each session writes its own samples and automatic boundaries`() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val connection = AirPodsConnectionManager(context)
    val phone = AndroidSensorSource(context)
    val export = ExportManager(folder.root)
    val repository = SessionRepository(folder.root, export)
    val recorder = SessionRecorder(
      context, DualSensorCoordinator(connection, phone), connection, CalibrationEngine(),
      ClockAnchorManager(utcClockMs = { 1_700_000_000_000L + SystemClock.elapsedRealtime() }), repository, export
    )
    val config = SamplingConfig()
    val malformed = RemoteHidEncoder.encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, ByteArray(8))
    connection.aapSession.handleIncomingPacket(malformed, 1, 1)
    val first = recorder.startSession("First", config.copy(airPodsTargetHz = 50)).getOrThrow()
    assertEquals(50, connection.requestedStreamHz)
    connection.aapSession.handleIncomingPacket(malformed, 2, 2)
    connection.aapSession.reset()
    connection.aapSession.handleIncomingPacket(malformed, 3, 3)
    val oldSink = checkNotNull(phone.onSampleForRecorder)
    val now = SystemClock.elapsedRealtimeNanos()
    val sample = AndroidSensorSample(Sensor.TYPE_ACCELEROMETER, 3, now, now, floatArrayOf(0f, 0f, 9.81f))
    oldSink(sample, 1L)
    recorder.addMarker(SessionMarkerType.SESSION_START)
    recorder.addMarker(SessionMarkerType.SESSION_END)
    recorder.addMarker(SessionMarkerType.RUN_START)
    recorder.setLunchPaused(true).getOrThrow()
    assertTrue(recorder.state.value.isPaused)
    oldSink(sample, 2L)
    recorder.setLunchPaused(false).getOrThrow()
    assertFalse(recorder.state.value.isPaused)
    assertTrue(recorder.startSession("Overlapping", config).isFailure)
    assertEquals(first, recorder.stopSession().getOrThrow())
    assertEquals(null, recorder.stopSession().getOrThrow())

    val second = recorder.startSession("Second", config).getOrThrow()
    assertEquals(100, connection.requestedStreamHz)
    oldSink(sample, 2L)
    assertEquals(second, recorder.stopSession().getOrThrow())
    assertFalse(recorder.state.value.isRecording)

    val firstDir = File(repository.sessionsRoot, first)
    val secondDir = File(repository.sessionsRoot, second)
    assertEvents(firstDir, listOf("SESSION_START", "RUN_START", "LUNCH_PAUSE", "LUNCH_RESUME", "SESSION_END"))
    assertTrue(File(firstDir, "writer_checkpoint.json").isFile)
    assertEvents(secondDir, listOf("SESSION_START", "SESSION_END"))
    assertWrittenCount(firstDir, 1L)
    assertWrittenCount(secondDir, 0L)
    assertDecoderErrors(firstDir, 2L)
    assertDecoderErrors(secondDir, 0L)
  }

  private fun assertEvents(dir: File, types: List<String>) {
    val events = File(dir, "events.jsonl").readLines().map { checkNotNull(JsonSerializer.parseObject(it)) }
    assertEquals(types, events.map { it["type"] })
    val metadata = checkNotNull(JsonSerializer.sessionMetadataFromJson(File(dir, "metadata.json").readText()))
    assertEquals(metadata.startMonotonicNs, (events.first()["monotonic_ns"] as Number).toLong())
    assertEquals(metadata.endMonotonicNs, (events.last()["monotonic_ns"] as Number).toLong())
    assertEquals(false, events.first()["is_manual"])
    assertEquals(false, events.last()["is_manual"])
  }

  private fun assertWrittenCount(dir: File, expected: Long) {
    val report = checkNotNull(JsonSerializer.parseObject(File(dir, "quality_report.json").readText()))
    val metrics = report["pipeline_9_stage_metrics"] as Map<*, *>
    assertEquals(expected, (metrics["stage_7_samples_accepted_by_recorder_queue"] as Number).toLong())
    assertEquals(expected, (metrics["stage_8_samples_written_to_storage"] as Number).toLong())
    val streams = report["streams"] as List<*>
    assertEquals(expected, streams.sumOf { ((it as Map<*, *>)["sample_count"] as Number).toLong() })
  }

  private fun assertDecoderErrors(dir: File, expected: Long) {
    val report = checkNotNull(JsonSerializer.parseObject(File(dir, "quality_report.json").readText()))
    assertEquals(expected, (report["decoder_errors"] as Number).toLong())
  }
}

private fun rawConnect(id: Int, name: String, axis: Int): ByteArray {
  val descriptor = listOf(
    0x05, 0x20, 0x85, 0x01, 0x17, 0, 0, 0, 0x80, 0x27, 0xFF, 0xFF, 0xFF, 0x7F,
    0x75, 0x20, 0x95, 0x01, 0x0A, axis, 0x04, 0x81, 0x02, 0x0A, axis + 1, 0x04, 0x81, 0x02,
    0x0A, axis + 2, 0x04, 0x81, 0x02, 0x75, 0x38, 0x81, 0x01,
    0x06, 0x15, 0xFF, 0x09, 0x02, 0x75, 0x40, 0x81, 0x02
  ).map(Int::toByte).toByteArray()
  return MousePodsCaptureFixtures.buildSampleDeviceConnectFrame(
    deviceId = id, locationId = 1, serviceName = name,
    reportDescriptorBase64 = Base64.getEncoder().encodeToString(descriptor)
  )
}

private fun rawInput(id: Int, sensorUs: Long): ByteArray {
  val body = ByteBuffer.allocate(4 + 4 + 29).order(ByteOrder.LITTLE_ENDIAN)
  body.putInt(0)
  body.putInt(id or (33 shl 7) or (2 shl 17))
  body.put(0).put(1)
  body.putLong(8 + 21, sensorUs)
  return RemoteHidEncoder.encodeAacpFrame(AapProtocolConstants.RTBUDDY_DESCRIPTOR_SENSOR, body.array())
}

private class RecorderTestTransport(
  link: Int,
  private val indices: AtomicLong
) : BluetoothTransport {
  override val transportId = "test_bluetooth_$link"
  override val diagnostics = MutableStateFlow(TransportDiagnostics())
  @Volatile override var isAdapterEnabled = true
  val connectionAttempts = AtomicInteger()
  override val incomingPackets = emptyFlow<TimestampedPacket>()
  override val outgoingPackets = emptyFlow<TimestampedPacket>()
  override var onPacketCallback: ((TimestampedPacket) -> Unit)? = null
  @Volatile var connectionSegment = 0
    private set

  override suspend fun connect(deviceAddress: String, segmentId: Int): Result<Unit> {
    connectionAttempts.incrementAndGet()
    if (!isAdapterEnabled) {
      diagnostics.value = diagnostics.value.copy(
        state = TransportConnectionState.BLOCKED, blocker = TransportBlocker.BLUETOOTH_DISABLED
      )
      return Result.failure(IllegalStateException("Bluetooth adapter disabled"))
    }
    diagnostics.value = diagnostics.value.copy(
      state = TransportConnectionState.CONNECTED, blocker = TransportBlocker.NONE
    )
    connectionSegment = segmentId
    return Result.success(Unit)
  }

  override suspend fun send(payload: ByteArray, segmentId: Int): Result<Unit> = Result.success(Unit)

  override suspend fun disconnect() {
    diagnostics.value = diagnostics.value.copy(
      state = TransportConnectionState.DISCONNECTED, blocker = TransportBlocker.NONE
    )
  }

  fun receive(frame: ByteArray, nowNs: Long) {
    onPacketCallback?.invoke(
      TimestampedPacket(indices.incrementAndGet(), nowNs, PacketDirection.RX, connectionSegment, transportId, frame)
    )
  }
}
