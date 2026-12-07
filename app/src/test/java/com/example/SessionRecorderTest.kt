package com.example

import android.app.Application
import android.hardware.Sensor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.example.bluetooth.AirPodsConnectionManager
import com.example.calibration.CalibrationEngine
import com.example.diagnostics.UsbDiagnostics
import com.example.protocol.AapProtocolConstants
import com.example.protocol.RemoteHidEncoder
import com.example.recording.SessionMarkerType
import com.example.recording.SessionRecorder
import com.example.sensors.AndroidSensorSample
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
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
