package com.example

import android.hardware.Sensor
import com.example.bluetooth.PacketDirection
import com.example.bluetooth.TimestampedPacket
import com.example.protocol.EarbudSide
import com.example.recording.AirPodsSampleBinaryWriter
import com.example.recording.AndroidSensorBinaryWriter
import com.example.recording.RawPacketBinaryWriter
import com.example.recording.SessionMetadata
import com.example.sensors.AirPodsFusedSample
import com.example.sensors.AndroidSensorSample
import com.example.storage.ExportManager
import com.example.storage.JsonSerializer
import com.example.storage.SessionRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class ExampleRobolectricTest {

  @Test
  fun `export manager converts binary logs to CSV, SHA-256 manifest, and ZIP`() = runBlocking {
    val tempRoot = Files.createTempDirectory("apex_ski_export_test").toFile()
    try {
      val exportManager = ExportManager(tempRoot)
      val sessionDir = File(tempRoot, "sessions/test_session_export").apply { mkdirs() }

      val meta = SessionMetadata(
        sessionId = "test_session_export",
        sessionName = "Unit Export Test",
        startUtcMs = 1_700_000_000_000L,
        startMonotonicNs = 10_000_000L,
        endUtcMs = 1_700_000_010_000L,
        endMonotonicNs = 10_010_000_000L,
        phoneModel = "Pixel 8",
        androidRelease = "17",
        androidBuild = "TEST",
        appVersion = "2.1.0"
      )
      File(sessionDir, "metadata.json").writeText(JsonSerializer.sessionMetadataToJson(meta))

      // Write uncalibrated 6-component accel + 1-component barometer without truncation
      AndroidSensorBinaryWriter(File(sessionDir, "android_sensor_events.bin")).use { w ->
        w.write(
          AndroidSensorSample(
            sensorType = Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
            accuracy = 3,
            eventTimestampNs = 100_000_000L,
            arrivalElapsedNs = 100_500_000L,
            values = floatArrayOf(0.1f, 0.2f, 9.81f, 0.01f, -0.02f, 0.03f)
          )
        )
        w.write(
          AndroidSensorSample(
            sensorType = Sensor.TYPE_PRESSURE,
            accuracy = 3,
            eventTimestampNs = 200_000_000L,
            arrivalElapsedNs = 200_400_000L,
            values = floatArrayOf(892.34f)
          )
        )
      }

      AirPodsSampleBinaryWriter(File(sessionDir, "airpods_samples.bin")).use { aw ->
        aw.writeFused(
          AirPodsFusedSample(
            sessionId = "test_session_export",
            sensorId = "ap3_left",
            earbudSide = EarbudSide.LEFT,
            segmentId = 1,
            sampleIndex = 1L,
            sensorTimestampRaw = 1000L,
            sensorTimestampNs = 1_000_000L,
            hostMonotonicNs = 100_000_000L,
            hostUtcMs = 1_700_000_000_000L,
            qw = 1f, qx = 0f, qy = 0f, qz = 0f,
            gyroXDps = 12.2f, gyroYDps = 0f, gyroZDps = 0f,
            userAccelXG = 0.1f, userAccelYG = 0f, userAccelZG = 0f,
            gravityXG = 0f, gravityYG = 0f, gravityZG = -1.0f,
            sampleCounter = 4L, motionState = null, experimentalMotionEnergy = 0.75f,
            qualityFlags = 1, rawPacketIndex = 1L,
            decoderVersion = "v2.3", isValid = true, originalReport = ByteArray(0)
          )
        )
        aw.writeFused(
          AirPodsFusedSample(
            sessionId = "test_session_export",
            sensorId = "ap3_unknown_seg2",
            earbudSide = EarbudSide.UNKNOWN,
            segmentId = 2,
            sampleIndex = 1L,
            sensorTimestampRaw = 0L,
            sensorTimestampNs = 0L,
            hostMonotonicNs = 110_000_000L,
            hostUtcMs = 1_700_000_000_010L,
            qw = 1f, qx = 0f, qy = 0f, qz = 0f,
            gyroXDps = 5.0f, gyroYDps = 0f, gyroZDps = 0f,
            userAccelXG = 0f, userAccelYG = 0f, userAccelZG = 0f,
            gravityXG = 0f, gravityYG = 0f, gravityZG = -1.0f,
            sampleCounter = 6L, motionState = null, experimentalMotionEnergy = null,
            qualityFlags = 1, rawPacketIndex = 2L,
            decoderVersion = "v2.3", isValid = true, originalReport = ByteArray(0)
          )
        )
      }

      RawPacketBinaryWriter(File(sessionDir, "raw_packets.bin")).use { pw ->
        pw.write(
          TimestampedPacket(
            packetIndex = 1,
            monotonicNs = 100_000_000L,
            direction = PacketDirection.TX,
            segmentId = 1,
            transportId = "test",
            payload = byteArrayOf(0x04, 0x00, 0x04, 0x00)
          )
        )
      }

      val zipRes = exportManager.exportSessionToCsvAndZip(sessionDir)
      assertTrue(zipRes.isSuccess)
      val zipFile = zipRes.getOrThrow()
      assertTrue(zipFile.exists())

      // Verify CSV preserved all 6 uncalibrated components & raw hPa
      val uncalCsv = File(sessionDir, "phone_accelerometer_uncalibrated.csv").readLines()
      assertEquals(2, uncalCsv.size)
      assertTrue(uncalCsv[0].contains("bias_z"))
      assertEquals(10, uncalCsv[1].split(",").size)

      val baroCsv = File(sessionDir, "phone_barometer.csv").readLines()
      assertEquals(2, baroCsv.size)
      assertTrue(baroCsv[1].contains("892.34"))

      // Left and Unknown CSVs should exist; Right must NOT exist (never route UNKNOWN to RIGHT)
      assertTrue(File(sessionDir, "imu_left_fused.csv").exists())
      assertTrue(File(sessionDir, "imu_unknown_fused.csv").exists())
      assertFalse(File(sessionDir, "imu_right_fused.csv").exists())

      // Verify manifest.json and ZIP entries
      val manifest = JsonSerializer.parseObject(File(sessionDir, "manifest.json").readText())!!
      assertTrue(((manifest["file_count"] as Number).toInt()) >= 6)
      ZipFile(zipFile).use { zf ->
        assertTrue(zf.getEntry("test_session_export/phone_barometer.csv") != null)
        assertTrue(zf.getEntry("test_session_export/imu_left_fused.csv") != null)
        assertTrue(zf.getEntry("test_session_export/manifest.json") != null)
      }
      val binary = exportManager.exportSessionToCsvAndZip(sessionDir, includeCsv = false).getOrThrow()
      ZipFile(binary).use { zf ->
        assertTrue(zf.getEntry("test_session_export/android_sensor_events.bin") != null)
        assertEquals(null, zf.getEntry("test_session_export/phone_barometer.csv"))
        val entry = zf.getEntry("test_session_export/manifest.json")
        val binaryManifest = zf.getInputStream(entry).bufferedReader().use { JsonSerializer.parseObject(it.readText())!! }
        assertEquals(zf.size() - 1, (binaryManifest["file_count"] as Number).toInt())
      }
      File(sessionDir, "active_session.lock").writeText("active")
      assertTrue(exportManager.exportSessionToCsvAndZip(sessionDir).isFailure)
      ZipFile(zipFile).use { assertTrue(it.getEntry("test_session_export/manifest.json") != null) }
    } finally {
      tempRoot.deleteRecursively()
    }
  }

  @Test
  fun `session repository recovers interrupted session and attaches Garmin FIT reference`() = runBlocking {
    val tempRoot = Files.createTempDirectory("apex_ski_recovery_test").toFile()
    try {
      val exportManager = ExportManager(tempRoot)
      val repo = SessionRepository(tempRoot, exportManager)
      val dir = File(repo.sessionsRoot, "crashed_session_01").apply { mkdirs() }
      val meta = SessionMetadata(
        sessionId = "crashed_session_01",
        sessionName = "Crash Test",
        startUtcMs = 1_700_000_000_000L,
        startMonotonicNs = 5_000_000L,
        phoneModel = "Pixel 8",
        androidRelease = "17",
        androidBuild = "TEST",
        appVersion = "2.1.0"
      )
      File(dir, "metadata.json").writeText(JsonSerializer.sessionMetadataToJson(meta))
      File(dir, "active_session.lock").writeText("1700000000000\n5000000\n")
      File(dir, "writer_checkpoint.json").writeText("{\"monotonic_ns\":1005000000,\"utc_ms\":1700000001000}")
      val capture = File(dir, "android_sensor_events.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }

      repo.scanAndRecoverInterruptedSessions()

      assertFalse(File(dir, "active_session.lock").exists())
      assertTrue(repo.recoveredSessionIds.value.contains("crashed_session_01"))
      val summary = repo.sessions.value.first { it.sessionId == "crashed_session_01" }
      assertTrue(summary.recoveredFromCrash)
      assertEquals(1000L, summary.durationMs)
      assertTrue(capture.readBytes().contentEquals(byteArrayOf(1, 2, 3)))

      repo.attachGarminReference("crashed_session_01", "garmin_12345.fit", "GX010012.MP4")
      val updated = repo.sessions.value.first { it.sessionId == "crashed_session_01" }
      assertEquals("garmin_12345.fit", updated.garminActivityReference)
    } finally {
      tempRoot.deleteRecursively()
    }
  }
}
