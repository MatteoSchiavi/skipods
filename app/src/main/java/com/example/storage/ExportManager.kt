package com.example.storage

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.protocol.EarbudSide
import com.example.recording.AirPodsSampleBinaryWriter
import com.example.recording.AndroidSensorBinaryWriter
import com.example.sensors.AndroidSensorDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Performs post-recording CSV conversion, SHA-256 manifest generation, and ZIP packaging.
 * Never invoked during active recording so CPU/IO overhead stays minimal while skiing.
 */
class ExportManager(
  private val filesDir: File,
  private val packageName: String = "com.aistudio.apexski.kxzqmv",
  private val context: Context? = null
) {

  constructor(context: Context) : this(context.filesDir, context.packageName, context)

  suspend fun exportSessionToCsvAndZip(sessionDir: File, includeCsv: Boolean = true): Result<File> = withContext(Dispatchers.IO) {
    runCatching {
      check(sessionDir.isDirectory) { "Sessione non disponibile" }
      check(!File(sessionDir, "active_session.lock").exists()) { "La sessione è ancora in scrittura" }

      // 1. Convert android_sensor_events.bin -> individual phone_*.csv files (only when samples exist)
      val androidBin = File(sessionDir, "android_sensor_events.bin")
      if (includeCsv && androidBin.exists() && androidBin.length() > 8L) {
        convertAndroidSensorsToCsv(sessionDir, androidBin)
      }

      // 2. Convert airpods_samples.bin -> imu_left_fused.csv, imu_right_fused.csv, imu_left_raw.csv, imu_right_raw.csv (only if data exists)
      val airPodsBin = File(sessionDir, "airpods_samples.bin")
      if (includeCsv && airPodsBin.exists() && airPodsBin.length() > 8L) {
        convertAirPodsToCsv(sessionDir, airPodsBin)
      }

      // 3. Ensure README.txt exists
      writeReadme(sessionDir)

      // 4. Generate SHA-256 manifest.json for every file in the session directory
      val exported = sessionFiles(sessionDir).filter { file ->
        includeCsv || !(file.name.startsWith("phone_") || file.name.startsWith("imu_")) || file.extension != "csv"
      }
      val manifest = buildManifest(sessionDir.name, exported)
      if (includeCsv) File(sessionDir, "manifest.json").writeSessionText(manifest)

      // 5. Package into ZIP archive under files/exports/
      val exportsDir = File(filesDir, "exports").apply { mkdirs() }
      val suffix = if (includeCsv) "" else "-binary"
      val zipFile = File(exportsDir, "${sessionDir.name}$suffix.zip")
      zipFile.replaceAtomically { temporary ->
        ZipOutputStream(BufferedOutputStream(FileOutputStream(temporary), 64 * 1024)).use { zos ->
          for (file in exported) {
            zos.putNextEntry(ZipEntry("${sessionDir.name}/${file.name}"))
            file.inputStream().use { it.copyTo(zos, 64 * 1024) }
            zos.closeEntry()
          }
          zos.putNextEntry(ZipEntry("${sessionDir.name}/manifest.json"))
          zos.write(manifest.toByteArray(Charsets.UTF_8))
          zos.closeEntry()
        }
      }
      zipFile
    }
  }

  private fun convertAndroidSensorsToCsv(sessionDir: File, binFile: File) {
    val writers = mutableMapOf<Int, BufferedWriter>()
    val sampleCounters = mutableMapOf<Int, Long>()
    try {
      AndroidSensorBinaryWriter.readAll(binFile) { sample ->
        val fileName = AndroidSensorDescriptor.csvFileNameForType(sample.sensorType) ?: return@readAll
        val writer = writers.getOrPut(sample.sensorType) {
          val w = BufferedWriter(FileWriter(File(sessionDir, fileName), false), 32 * 1024)
          w.write(androidHeaderForType(sample.sensorType, sample.values.size))
          w.newLine()
          w
        }
        val idx = (sampleCounters[sample.sensorType] ?: 0L) + 1L
        sampleCounters[sample.sensorType] = idx
        val sb = StringBuilder(128)
        sb.append(idx).append(',')
          .append(sample.eventTimestampNs).append(',')
          .append(sample.arrivalElapsedNs).append(',')
          .append(sample.accuracy)
        for (v in sample.values) {
          sb.append(',').append(v)
        }
        writer.write(sb.toString())
        writer.newLine()
      }
    } finally {
      closeCsvWriters(writers.values)
    }
  }

  private fun androidHeaderForType(type: Int, valueCount: Int): String {
    val valueCols = when (type) {
      Sensor.TYPE_PRESSURE -> listOf("pressure_hpa")
      Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> listOf("x_uncal_mps2", "y_uncal_mps2", "z_uncal_mps2", "bias_x", "bias_y", "bias_z")
      Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> listOf("x_uncal_rads", "y_uncal_rads", "z_uncal_rads", "drift_x", "drift_y", "drift_z")
      Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> listOf("x_uncal_ut", "y_uncal_ut", "z_uncal_ut", "bias_x", "bias_y", "bias_z")
      Sensor.TYPE_ROTATION_VECTOR -> listOf("qx", "qy", "qz", "qw", "estimated_heading_accuracy_rad")
      Sensor.TYPE_GAME_ROTATION_VECTOR -> listOf("qx", "qy", "qz", "qw")
      else -> listOf("x", "y", "z")
    }
    val actualCols = if (valueCols.size >= valueCount) {
      valueCols.take(valueCount)
    } else {
      valueCols + (valueCols.size until valueCount).map { "v$it" }
    }
    return (listOf("sample_index", "sensor_event_timestamp_ns", "host_arrival_elapsed_ns", "accuracy") + actualCols)
      .joinToString(",")
  }

  private fun convertAirPodsToCsv(sessionDir: File, binFile: File) {
    val writers = mutableMapOf<String, BufferedWriter>()
    try {
      AirPodsSampleBinaryWriter.readAll(
        file = binFile,
        onFused = { s ->
          val fileName = when (s.earbudSide) {
            EarbudSide.LEFT -> "imu_left_fused.csv"
            EarbudSide.RIGHT -> "imu_right_fused.csv"
            EarbudSide.UNKNOWN -> "imu_unknown_fused.csv"
          }
          val w = writers.getOrPut(fileName) {
            BufferedWriter(FileWriter(File(sessionDir, fileName), false), 32 * 1024).apply {
              write(
                "session_id,sensor_id,earbud_side,identity_source,connection_segment_id,sensor_segment_id," +
                  "sample_index,sensor_timestamp_raw,sensor_timestamp_ns,host_monotonic_ns,host_utc_ms," +
                  "q_w,q_x,q_y,q_z,gyro_x_dps,gyro_y_dps,gyro_z_dps," +
                  "user_accel_x_g,user_accel_y_g,user_accel_z_g,gravity_x_g,gravity_y_g,gravity_z_g," +
                  "sample_counter_u16,sample_counter_u32,counter_bytes_54_57_hex,motion_state," +
                  "experimental_motion_energy,quality_flags,raw_packet_index,sub_packet_index," +
                  "generation_counter,wire_device_id,raw_side_bit,header_side_flag"
              )
              newLine()
            }
          }
          val cHex = s.counterBytes54to57.joinToString("") { "%02x".format(it) }
          w.write(
            listOf(
              s.sessionId, s.sensorId, s.earbudSide.label, s.identitySource.name,
              s.connectionSegmentId, s.segmentId, s.sampleIndex,
              s.sensorTimestampRaw?.toString() ?: "",
              s.sensorTimestampNs?.toString() ?: "",
              s.hostMonotonicNs, s.hostUtcMs,
              s.qw, s.qx, s.qy, s.qz,
              s.gyroXDps, s.gyroYDps, s.gyroZDps,
              s.userAccelXG, s.userAccelYG, s.userAccelZG,
              s.gravityXG, s.gravityYG, s.gravityZG,
              s.sampleCounter?.toString() ?: "",
              s.sampleCounterU32?.toString() ?: "",
              cHex,
              s.motionState?.toString() ?: "",
              s.experimentalMotionEnergy?.toString() ?: "",
              s.qualityFlags, s.rawPacketIndex, s.subPacketIndex,
              s.generationCounter, s.wireDeviceId, s.rawSideBit, s.headerSideFlag
            ).joinToString(",")
          )
          w.newLine()
        },
        onRaw = { r ->
          val fileName = when (r.earbudSide) {
            EarbudSide.LEFT -> "imu_left_raw.csv"
            EarbudSide.RIGHT -> "imu_right_raw.csv"
            EarbudSide.UNKNOWN -> "imu_unknown_raw.csv"
          }
          val w = writers.getOrPut(fileName) {
            BufferedWriter(FileWriter(File(sessionDir, fileName), false), 32 * 1024).apply {
              write(
                "session_id,sensor_id,stream_kind,earbud_side,identity_source,connection_segment_id,sensor_segment_id," +
                  "sample_index,sensor_timestamp_raw,host_monotonic_ns,host_utc_ms," +
                  "raw_x,raw_y,raw_z,additional_raw_ints,physical_x,physical_y,physical_z," +
                  "units,units_verified,layout_source,status_flags,raw_packet_index," +
                  "sub_packet_index,generation_counter,wire_device_id"
              )
              newLine()
            }
          }
          val px = if (r.unitsVerifiedFromDescriptor && !r.physicalX.isNaN()) r.physicalX.toString() else ""
          val py = if (r.unitsVerifiedFromDescriptor && !r.physicalY.isNaN()) r.physicalY.toString() else ""
          val pz = if (r.unitsVerifiedFromDescriptor && !r.physicalZ.isNaN()) r.physicalZ.toString() else ""
          val extraStr = r.additionalRawInts.joinToString(";")
          w.write(
            listOf(
              r.sessionId, r.sensorId, r.streamKind, r.earbudSide.label, r.identitySource.name,
              r.connectionSegmentId, r.segmentId, r.sampleIndex,
              r.sensorTimestampRaw?.toString() ?: "",
              r.hostMonotonicNs, r.hostUtcMs,
              r.rawX, r.rawY, r.rawZ, extraStr,
              px, py, pz,
              r.units, r.unitsVerifiedFromDescriptor, r.layoutSource,
              r.statusFlags?.toString() ?: "", r.rawPacketIndex,
              r.subPacketIndex, r.generationCounter, r.wireDeviceId
            ).joinToString(",")
          )
          w.newLine()
        }
      )
    } finally {
      closeCsvWriters(writers.values)
    }
  }

  private fun closeCsvWriters(writers: Collection<BufferedWriter>) {
    var failure: Exception? = null
    for (writer in writers) {
      try {
        writer.close()
      } catch (error: Exception) {
        if (failure == null) failure = error else failure.addSuppressed(error)
      }
    }
    failure?.let { throw it }
  }

  private fun sessionFiles(dir: File): List<File> = dir.listFiles()?.sortedBy { it.name }.orEmpty()
    .filter { it.isFile && !it.name.startsWith('.') && it.name != "manifest.json" && it.name != "active_session.lock" }

  fun writeManifest(sessionDir: File): File = File(sessionDir, "manifest.json").apply {
    writeSessionText(buildManifest(sessionDir.name, sessionFiles(sessionDir)))
  }

  private fun buildManifest(sessionId: String, files: List<File>): String = buildString {
      appendLine("{")
      appendLine("""  "schema_version": "apex_ski_manifest_v1",""")
      appendLine("""  "session_id": ${JsonSerializer.escape(sessionId)},""")
      appendLine("""  "file_count": ${files.size},""")
      appendLine("""  "files": [""")
      files.forEachIndexed { idx, f ->
        append("    {\"file_name\": ${JsonSerializer.escape(f.name)}, \"size_bytes\": ${f.length()}, \"sha256\": ${JsonSerializer.escape(sha256Hex(f))}}")
        if (idx < files.lastIndex) append(",")
        appendLine()
      }
      appendLine("  ]")
      append("}")
  }

  private fun writeReadme(sessionDir: File) {
    val readme = File(sessionDir, "README.txt")
    readme.writeSessionText(
      """
      APEX SKI — Scientific IMU Dataset (Addendum v2.1)
      Session Directory: ${sessionDir.name}

      1. Scope: Acquisition-only scientific dataset. No interpolation, resampling,
         altitude conversion, or real-time analytics were applied to raw data.
      2. Clocks:
         - Primary monotonic host clock: SystemClock.elapsedRealtimeNanos()
         - Android SensorEvent.timestamp is preserved unmodified alongside callback arrival time.
         - In AirPods raw CSV rows with layout AIRPODS3_HID_VENDOR_CLOCK_US, sensor_timestamp_raw is in microseconds.
         - clock_anchors.csv maps host monotonic time to UTC for alignment with Garmin Fenix 7 Pro FIT files (~1s resolution).
      3. Coordinates:
         - Torso/Boot calibration profiles use right-handed convention: X=forward, Y=left, Z=upward.
         - Raw CSV files preserve original sensor coordinate frames; calibration transforms are stored separately in calibration_*.json.
      4. Integrity:
         - Verify SHA-256 checksums in manifest.json before Python post-processing.
      5. Diagnostic builds:
         - diagnostics.ndjson contains the app telemetry captured during this session.
         - In Ski Endurance, read the binary streams for individual packets and samples.
           The journal includes control commands, anomalies and periodic telemetry.
         - diagnostics_status.json reports whether the journal was sealed and any diagnostic drops.
      """.trimIndent()
    )
  }

  private fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(32 * 1024)
    BufferedInputStream(FileInputStream(file), 32 * 1024).use { fis ->
      while (true) {
        val r = fis.read(buf)
        if (r <= 0) break
        md.update(buf, 0, r)
      }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  fun shareZipIntent(zipFile: File): Intent {
    val ctx = requireNotNull(context) { "Android Context required to share via FileProvider" }
    val uri: Uri = FileProvider.getUriForFile(
      ctx,
      "$packageName.fileprovider",
      zipFile
    )
    return Intent(Intent.ACTION_SEND).apply {
      type = "application/zip"
      putExtra(Intent.EXTRA_STREAM, uri)
      putExtra(Intent.EXTRA_SUBJECT, "Apex Ski Dataset: ${zipFile.nameWithoutExtension}")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  }
}
