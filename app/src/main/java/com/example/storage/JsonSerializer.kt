package com.example.storage

import com.example.calibration.CalibrationProfile
import com.example.recording.SessionEvent
import com.example.recording.SessionMetadata
import com.example.sensors.AcquisitionProfile
import com.example.sensors.DualAcquisitionMode
import com.example.sensors.OperatingMode
import com.example.sensors.PipelineMetricsSnapshot
import com.example.sensors.SamplingConfig
import com.example.sensors.SensorInventoryEntry
import com.example.sensors.StreamHealthStats
import com.example.synchronization.SyncEstimate

/**
 * Pure-Kotlin RFC-8259 JSON serializer/parser with zero reliance on Android framework org.json stubs,
 * enabling deterministic offline JVM unit testing alongside Android runtime execution.
 */
object JsonSerializer {

  fun escape(s: String): String {
    val sb = StringBuilder(s.length + 4)
    sb.append('"')
    for (ch in s) {
      when (ch) {
        '"' -> sb.append("\\\"")
        '\\' -> sb.append("\\\\")
        '\b' -> sb.append("\\b")
        '\u000C' -> sb.append("\\f")
        '\n' -> sb.append("\\n")
        '\r' -> sb.append("\\r")
        '\t' -> sb.append("\\t")
        else -> if (ch.code < 0x20) {
          sb.append("\\u%04x".format(ch.code))
        } else {
          sb.append(ch)
        }
      }
    }
    sb.append('"')
    return sb.toString()
  }

  private fun numOrNull(v: Float): String = if (v.isNaN() || v.isInfinite()) "null" else v.toString()
  private fun numOrNull(v: Double): String = if (v.isNaN() || v.isInfinite()) "null" else v.toString()

  fun sessionMetadataToJson(m: SessionMetadata): String = buildString {
    appendLine("{")
    appendLine("""  "schema_version": ${escape(m.schemaVersion)},""")
    appendLine("""  "app_version": ${escape(m.appVersion)},""")
    appendLine("""  "session_id": ${escape(m.sessionId)},""")
    appendLine("""  "session_name": ${escape(m.sessionName)},""")
    appendLine("""  "start_utc_ms": ${m.startUtcMs},""")
    appendLine("""  "start_monotonic_ns": ${m.startMonotonicNs},""")
    appendLine("""  "end_utc_ms": ${m.endUtcMs ?: "null"},""")
    appendLine("""  "end_monotonic_ns": ${m.endMonotonicNs ?: "null"},""")
    appendLine("""  "phone_model": ${escape(m.phoneModel)},""")
    appendLine("""  "android_release": ${escape(m.androidRelease)},""")
    appendLine("""  "android_build": ${escape(m.androidBuild)},""")
    appendLine("""  "acquisition_profile": ${escape(m.acquisitionProfile.name)},""")
    appendLine("""  "operating_mode": ${escape(m.operatingMode.name)},""")
    appendLine("""  "dual_mode": ${escape(m.dualMode.name)},""")
    appendLine("""  "sampling_config": {""")
    appendLine("""    "accelerometer_hz": ${m.samplingConfig.accelerometerHz},""")
    appendLine("""    "gyroscope_hz": ${m.samplingConfig.gyroscopeHz},""")
    appendLine("""    "accelerometer_uncalibrated_hz": ${m.samplingConfig.accelerometerUncalibratedHz},""")
    appendLine("""    "gyroscope_uncalibrated_hz": ${m.samplingConfig.gyroscopeUncalibratedHz},""")
    appendLine("""    "game_rotation_vector_hz": ${m.samplingConfig.gameRotationVectorHz},""")
    appendLine("""    "rotation_vector_hz": ${m.samplingConfig.rotationVectorHz},""")
    appendLine("""    "magnetic_field_hz": ${m.samplingConfig.magneticFieldHz},""")
    appendLine("""    "magnetic_field_uncalibrated_hz": ${m.samplingConfig.magneticFieldUncalibratedHz},""")
    appendLine("""    "gravity_hz": ${m.samplingConfig.gravityHz},""")
    appendLine("""    "linear_acceleration_hz": ${m.samplingConfig.linearAccelerationHz},""")
    appendLine("""    "pressure_hz": ${m.samplingConfig.pressureHz},""")
    appendLine("""    "max_batch_latency_ms": ${m.samplingConfig.maxBatchLatencyMs},""")
    appendLine("""    "airpods_target_hz": ${m.samplingConfig.airPodsTargetHz}""")
    appendLine("""  },""")
    appendLine("""  "equipment": {""")
    appendLine("""    "ski_model": ${escape(m.skiModel)},""")
    appendLine("""    "ski_length_cm": ${escape(m.skiLengthCm)},""")
    appendLine("""    "ski_sidecut_radius_m": ${escape(m.skiSidecutRadiusM)},""")
    appendLine("""    "boot_model": ${escape(m.bootModel)},""")
    appendLine("""    "mounting_configuration": ${escape(m.mountingConfiguration)}""")
    appendLine("""  },""")
    appendLine("""  "environment": {""")
    appendLine("""    "snow_condition": ${escape(m.snowCondition)},""")
    appendLine("""    "weather_condition": ${escape(m.weatherCondition)},""")
    appendLine("""    "ski_resort": ${escape(m.skiResort)},""")
    appendLine("""    "training_exercise": ${escape(m.trainingExercise)}""")
    appendLine("""  },""")
    appendLine("""  "user_notes": ${escape(m.userNotes)},""")
    appendLine("""  "garmin_activity_reference": ${escape(m.garminActivityReference)},""")
    appendLine("""  "gopro_clip_reference": ${escape(m.goproClipReference)},""")
    appendLine("""  "recovered_from_unclean_exit": ${m.recoveredFromUncleanExit},""")
    appendLine("""  "gnss_mode": "DISABLED_BY_SPEC_V2_1_USE_GARMIN_FIT_OFFLINE"""")
    append("}")
  }

  @Suppress("UNCHECKED_CAST")
  fun sessionMetadataFromJson(raw: String): SessionMetadata? = runCatching {
    val map = SimpleJsonParser(raw).parseValue() as? Map<String, Any?> ?: return null
    val sc = map["sampling_config"] as? Map<String, Any?> ?: emptyMap()
    val eq = map["equipment"] as? Map<String, Any?> ?: emptyMap()
    val env = map["environment"] as? Map<String, Any?> ?: emptyMap()

    val profile = runCatching {
      AcquisitionProfile.valueOf((map["acquisition_profile"] as? String) ?: "SCIENTIFIC_FULL")
    }.getOrDefault(AcquisitionProfile.SCIENTIFIC_FULL)
    val dualMode = runCatching {
      DualAcquisitionMode.valueOf((map["dual_mode"] as? String) ?: "PHONE_ONLY")
    }.getOrDefault(DualAcquisitionMode.PHONE_ONLY)

    val opMode = runCatching {
      OperatingMode.valueOf((map["operating_mode"] as? String) ?: "DEEP_DIAGNOSTICS")
    }.getOrDefault(OperatingMode.DEEP_DIAGNOSTICS)

    val sampling = SamplingConfig(
      profile = profile,
      accelerometerHz = (sc["accelerometer_hz"] as? Number)?.toInt() ?: 100,
      gyroscopeHz = (sc["gyroscope_hz"] as? Number)?.toInt() ?: 100,
      accelerometerUncalibratedHz = (sc["accelerometer_uncalibrated_hz"] as? Number)?.toInt() ?: 100,
      gyroscopeUncalibratedHz = (sc["gyroscope_uncalibrated_hz"] as? Number)?.toInt() ?: 100,
      gameRotationVectorHz = (sc["game_rotation_vector_hz"] as? Number)?.toInt() ?: 100,
      rotationVectorHz = (sc["rotation_vector_hz"] as? Number)?.toInt() ?: 50,
      magneticFieldHz = (sc["magnetic_field_hz"] as? Number)?.toInt() ?: 25,
      magneticFieldUncalibratedHz = (sc["magnetic_field_uncalibrated_hz"] as? Number)?.toInt() ?: 25,
      gravityHz = (sc["gravity_hz"] as? Number)?.toInt() ?: 50,
      linearAccelerationHz = (sc["linear_acceleration_hz"] as? Number)?.toInt() ?: 50,
      pressureHz = (sc["pressure_hz"] as? Number)?.toInt() ?: 5,
      maxBatchLatencyMs = (sc["max_batch_latency_ms"] as? Number)?.toInt() ?: 100,
      airPodsTargetHz = (sc["airpods_target_hz"] as? Number)?.toInt() ?: 100
    )

    val sessionId = map["session_id"] as? String ?: return null
    SessionMetadata(
      sessionId = sessionId,
      sessionName = (map["session_name"] as? String) ?: sessionId,
      startUtcMs = (map["start_utc_ms"] as? Number)?.toLong() ?: 0L,
      startMonotonicNs = (map["start_monotonic_ns"] as? Number)?.toLong() ?: 0L,
      endUtcMs = (map["end_utc_ms"] as? Number)?.toLong(),
      endMonotonicNs = (map["end_monotonic_ns"] as? Number)?.toLong(),
      phoneModel = (map["phone_model"] as? String) ?: "Unknown",
      androidRelease = (map["android_release"] as? String) ?: "Unknown",
      androidBuild = (map["android_build"] as? String) ?: "Unknown",
      appVersion = (map["app_version"] as? String) ?: "2.1.0",
      schemaVersion = (map["schema_version"] as? String) ?: "apex_ski_v2.3",
      acquisitionProfile = profile,
      operatingMode = opMode,
      samplingConfig = sampling,
      dualMode = dualMode,
      skiModel = (eq["ski_model"] as? String) ?: "",
      skiLengthCm = (eq["ski_length_cm"] as? String) ?: "",
      skiSidecutRadiusM = (eq["ski_sidecut_radius_m"] as? String) ?: "",
      bootModel = (eq["boot_model"] as? String) ?: "",
      mountingConfiguration = (eq["mounting_configuration"] as? String) ?: "",
      snowCondition = (env["snow_condition"] as? String) ?: "",
      weatherCondition = (env["weather_condition"] as? String) ?: "",
      skiResort = (env["ski_resort"] as? String) ?: "",
      trainingExercise = (env["training_exercise"] as? String) ?: "",
      userNotes = (map["user_notes"] as? String) ?: "",
      garminActivityReference = (map["garmin_activity_reference"] as? String) ?: "",
      goproClipReference = (map["gopro_clip_reference"] as? String) ?: "",
      recoveredFromUncleanExit = (map["recovered_from_unclean_exit"] as? Boolean) ?: false
    )
  }.getOrNull()

  fun parseObject(raw: String): Map<String, Any?>? = runCatching {
    @Suppress("UNCHECKED_CAST")
    SimpleJsonParser(raw).parseValue() as? Map<String, Any?>
  }.getOrNull()

  fun sensorInventoryToJson(entries: List<SensorInventoryEntry>): String = buildString {
    appendLine("""{"sensors": [""")
    entries.forEachIndexed { idx, e ->
      appendLine("  {")
      appendLine("""    "sensor_type": ${e.sensorType},""")
      appendLine("""    "string_type": ${escape(e.stringType)},""")
      appendLine("""    "name": ${escape(e.name)},""")
      appendLine("""    "vendor": ${escape(e.vendor)},""")
      appendLine("""    "version": ${e.version},""")
      appendLine("""    "resolution": ${numOrNull(e.resolution)},""")
      appendLine("""    "maximum_range": ${numOrNull(e.maximumRange)},""")
      appendLine("""    "min_delay_us": ${if (e.minDelayUs < 0) "null" else e.minDelayUs},""")
      appendLine("""    "max_delay_us": ${if (e.maxDelayUs < 0) "null" else e.maxDelayUs},""")
      appendLine("""    "fifo_max_event_count": ${e.fifoMaxEventCount},""")
      appendLine("""    "fifo_reserved_event_count": ${e.fifoReservedEventCount},""")
      appendLine("""    "power_ma": ${numOrNull(e.powerMa)},""")
      appendLine("""    "wake_up_capability": ${e.isWakeUpSensor},""")
      appendLine("""    "requested_sampling_hz": ${e.requestedHz},""")
      appendLine("""    "actual_sampling_hz": ${numOrNull(e.actualHz)},""")
      appendLine("""    "accuracy_status": ${e.lastAccuracyStatus ?: "null"},""")
      appendLine("""    "units": ${escape(e.units)},""")
      appendLine("""    "coordinate_convention": ${escape(e.coordinateConvention)},""")
      appendLine("""    "available": ${e.available}""")
      append("  }")
      if (idx < entries.lastIndex) append(",")
      appendLine()
    }
    append("]}")
  }

  fun calibrationProfileToJson(p: CalibrationProfile): String = buildString {
    appendLine("{")
    appendLine("""  "target": ${escape(p.target.name)},""")
    appendLine("""  "coordinate_convention": ${escape(p.coordinateConvention)},""")
    appendLine("""  "mounting_location": ${escape(p.mountingLocation)},""")
    appendLine("""  "phone_orientation": ${escape(p.phoneOrientation)},""")
    appendLine("""  "sensor_to_body_rotation_matrix_row_major": [${p.rotationMatrixRowMajor.joinToString(", ")}],""")
    appendLine("""  "quaternion_wxyz": [${p.quaternionWxyz.joinToString(", ")}],""")
    appendLine("""  "gyroscope_bias": [${p.gyroBias.joinToString(", ")}],""")
    appendLine("""  "gravity_baseline": [${p.gravityBaseline.joinToString(", ")}],""")
    appendLine("""  "stationary_std_dev": ${numOrNull(p.stationaryStdDev)},""")
    appendLine("""  "calibration_quality": ${escape(p.calibrationQuality.name)},""")
    appendLine("""  "calibration_timestamp_utc_ms": ${p.calibrationTimestampUtcMs},""")
    appendLine("""  "calibration_monotonic_ns": ${p.calibrationMonotonicNs},""")
    appendLine("""  "mounting_notes": ${escape(p.mountingNotes)}""")
    append("}")
  }

  fun eventToJsonLine(e: SessionEvent): String {
    return """{"utc_ms":${e.utcMs},"monotonic_ns":${e.monotonicNs},"type":${escape(e.type.name)},"is_manual":${e.type.isManual},"segment_id":${e.segmentId},"notes":${escape(e.notes)}}"""
  }

  fun qualityReportToJson(
    sessionId: String,
    durationMs: Long,
    queueOverflows: Long,
    decoderErrors: Long,
    streamStats: List<StreamHealthStats>,
    syncEstimates: List<SyncEstimate>,
    missingStreamsDocumented: List<String>,
    operatingMode: OperatingMode = OperatingMode.DEEP_DIAGNOSTICS,
    pipelineMetrics: PipelineMetricsSnapshot? = null
  ): String = buildString {
    appendLine("{")
    appendLine("""  "session_id": ${escape(sessionId)},""")
    appendLine("""  "operating_mode": ${escape(operatingMode.name)},""")
    appendLine("""  "duration_ms": $durationMs,""")
    appendLine("""  "queue_overflows": $queueOverflows,""")
    appendLine("""  "decoder_errors": $decoderErrors,""")
    if (pipelineMetrics != null) {
      appendLine("""  "pipeline_9_stage_metrics": {""")
      appendLine("""    "stage_1_raw_socket_reads": ${pipelineMetrics.stage1RawSocketReads},""")
      appendLine("""    "stage_2_raw_bytes_received": ${pipelineMetrics.stage2RawBytesReceived},""")
      appendLine("""    "stage_3_reassembled_aacp_frames": ${pipelineMetrics.stage3ReassembledAacpFrames},""")
      appendLine("""    "stage_4_remote_hid_input_reports": ${pipelineMetrics.stage4RemoteHidInputReports},""")
      appendLine("""    "stage_5_valid_decoded_samples": ${pipelineMetrics.stage5ValidDecodedSamples},""")
      appendLine("""    "stage_6_samples_dispatched": ${pipelineMetrics.stage6SamplesDispatched},""")
      appendLine("""    "stage_7_samples_accepted_by_recorder_queue": ${pipelineMetrics.stage7SamplesAcceptedByRecorderQueue},""")
      appendLine("""    "stage_8_samples_written_to_storage": ${pipelineMetrics.stage8SamplesWrittenToStorage},""")
      appendLine("""    "stage_9_samples_delivered_to_ui": ${pipelineMetrics.stage9SamplesDeliveredToUi},""")
      appendLine("""    "recorder_queue_overflows": ${pipelineMetrics.recorderQueueOverflows},""")
      appendLine("""    "ui_telemetry_drops": ${pipelineMetrics.uiTelemetryDrops},""")
      appendLine("""    "parser_errors": ${pipelineMetrics.parserErrors},""")
      appendLine("""    "duplicate_reports": ${pipelineMetrics.duplicateReports},""")
      appendLine("""    "stale_events": ${pipelineMetrics.staleEvents},""")
      appendLine("""    "reconnect_count": ${pipelineMetrics.reconnectCount},""")
      appendLine("""    "storage_bytes_written": ${pipelineMetrics.storageBytesWritten},""")
      appendLine("""    "recording_throughput_samples_per_sec": ${numOrNull(pipelineMetrics.recordingThroughputSamplesPerSec)},""")
      appendLine("""    "recording_throughput_bytes_per_sec": ${numOrNull(pipelineMetrics.recordingThroughputBytesPerSec)},""")
      appendLine("""    "host_arrival_interval_ms": {"actual_hz": ${numOrNull(pipelineMetrics.hostArrivalIntervals.actualHz)}, "mean": ${numOrNull(pipelineMetrics.hostArrivalIntervals.meanMs)}, "median": ${numOrNull(pipelineMetrics.hostArrivalIntervals.medianMs)}, "p95": ${numOrNull(pipelineMetrics.hostArrivalIntervals.p95Ms)}, "p99": ${numOrNull(pipelineMetrics.hostArrivalIntervals.p99Ms)}, "max": ${numOrNull(pipelineMetrics.hostArrivalIntervals.maxMs)}},""")
      appendLine("""    "device_timestamp_interval_ms": {"actual_hz": ${numOrNull(pipelineMetrics.deviceTimestampIntervals.actualHz)}, "mean": ${numOrNull(pipelineMetrics.deviceTimestampIntervals.meanMs)}, "median": ${numOrNull(pipelineMetrics.deviceTimestampIntervals.medianMs)}, "p95": ${numOrNull(pipelineMetrics.deviceTimestampIntervals.p95Ms)}, "p99": ${numOrNull(pipelineMetrics.deviceTimestampIntervals.p99Ms)}, "max": ${numOrNull(pipelineMetrics.deviceTimestampIntervals.maxMs)}},""")
      val ca = pipelineMetrics.counterAnalysis
      val histStr = ca.stepHistogram.entries.sortedBy { it.key }.joinToString(", ") { "\"${it.key}\": ${it.value}" }
      appendLine("""    "empirical_counter_analysis": {"total_transitions": ${ca.totalTransitions}, "nominal_step_observed": ${ca.nominalStepObserved ?: "null"}, "discontinuity_count": ${ca.discontinuityCount}, "estimated_missing_samples": ${ca.estimatedMissingCounterSamples}, "wrap_count": ${ca.wrapCount}, "duplicate_counter_count": ${ca.duplicateCounterCount}, "step_histogram": {$histStr}},""")
      val ovList = pipelineMetrics.overflowBySource.values.toList()
      append("""    "overflow_by_source": [""")
      ovList.forEachIndexed { i, ov ->
        if (i > 0) append(", ")
        append("""{"source": ${escape(ov.source)}, "overflow_count": ${ov.overflowCount}, "first_raw_packet_index": ${ov.firstMissedRawPacketIndex ?: "null"}, "last_raw_packet_index": ${ov.lastMissedRawPacketIndex ?: "null"}, "first_sample_index": ${ov.firstMissedSampleIndex ?: "null"}, "last_sample_index": ${ov.lastMissedSampleIndex ?: "null"}}""")
      }
      appendLine("]")
      appendLine("""  },""")
    }
    appendLine("""  "streams": [""")
    streamStats.forEachIndexed { idx, s ->
      appendLine("    {")
      appendLine("""      "stream_name": ${escape(s.streamName)},""")
      appendLine("""      "available": ${s.isAvailable},""")
      appendLine("""      "active": ${s.isActive},""")
      appendLine("""      "requested_hz": ${numOrNull(s.requestedHz)},""")
      appendLine("""      "actual_hz": ${numOrNull(s.actualHz)},""")
      appendLine("""      "sample_count": ${s.sampleCount},""")
      appendLine("""      "mean_interval_ms": ${numOrNull(s.meanIntervalMs)},""")
      appendLine("""      "median_interval_ms": ${numOrNull(s.medianIntervalMs)},""")
      appendLine("""      "p95_jitter_ms": ${numOrNull(s.p95JitterMs)},""")
      appendLine("""      "p99_jitter_ms": ${numOrNull(s.p99JitterMs)},""")
      appendLine("""      "max_interval_ms": ${numOrNull(s.maxIntervalMs)},""")
      appendLine("""      "missing_estimate": ${s.missingEstimate},""")
      appendLine("""      "duplicate_count": ${s.duplicateCount},""")
      appendLine("""      "data_gap_count": ${s.dataGapCount},""")
      appendLine("""      "longest_gap_ms": ${numOrNull(s.longestGapMs)},""")
      appendLine("""      "packet_errors": ${s.packetErrors}""")
      append("    }")
      if (idx < streamStats.lastIndex) append(",")
      appendLine()
    }
    appendLine("  ],")
    appendLine("""  "clock_sync_estimates": [""")
    syncEstimates.forEachIndexed { idx, est ->
      appendLine("    {")
      appendLine("""      "source_id": ${escape(est.sourceId)},""")
      appendLine("""      "connection_segment_id": ${est.connectionSegmentId},""")
      appendLine("""      "segment_id": ${est.segmentId},""")
      appendLine("""      "sample_count": ${est.sampleCount},""")
      appendLine("""      "zero_or_invalid_timestamp_count": ${est.zeroOrInvalidTimestampCount},""")
      appendLine("""      "slope_a": ${numOrNull(est.slopeA)},""")
      appendLine("""      "offset_b_ns": ${numOrNull(est.offsetBNs)},""")
      appendLine("""      "drift_ppm": ${numOrNull(est.driftPpm)},""")
      appendLine("""      "residual_jitter_ms": ${numOrNull(est.residualJitterMs)},""")
      appendLine("""      "rollover_or_reset_count": ${est.rolloverOrResetCount},""")
      appendLine("""      "is_estimated": ${est.isEstimated}""")
      append("    }")
      if (idx < syncEstimates.lastIndex) append(",")
      appendLine()
    }
    appendLine("  ],")
    appendLine("""  "missing_or_unavailable_streams": [${missingStreamsDocumented.joinToString(", ") { escape(it) }}]""")
    append("}")
  }
}

private class SimpleJsonParser(private val src: String) {
  private var pos = 0

  fun parseValue(): Any? {
    skipWs()
    if (pos >= src.length) error("Unexpected EOF")
    return when (val c = src[pos]) {
      '{' -> parseObj()
      '[' -> parseArr()
      '"' -> parseStr()
      't', 'f' -> parseBool()
      'n' -> { pos += 4; null }
      '-', in '0'..'9' -> parseNum()
      else -> error("Unexpected char '$c' at $pos")
    }
  }

  private fun parseObj(): Map<String, Any?> {
    pos++ // {
    val map = linkedMapOf<String, Any?>()
    skipWs()
    if (pos < src.length && src[pos] == '}') { pos++; return map }
    while (pos < src.length) {
      skipWs()
      val k = parseStr()
      skipWs()
      if (src[pos] == ':') pos++
      val v = parseValue()
      map[k] = v
      skipWs()
      if (pos < src.length && src[pos] == ',') { pos++; continue }
      if (pos < src.length && src[pos] == '}') { pos++; break }
    }
    return map
  }

  private fun parseArr(): List<Any?> {
    pos++ // [
    val list = mutableListOf<Any?>()
    skipWs()
    if (pos < src.length && src[pos] == ']') { pos++; return list }
    while (pos < src.length) {
      list.add(parseValue())
      skipWs()
      if (pos < src.length && src[pos] == ',') { pos++; continue }
      if (pos < src.length && src[pos] == ']') { pos++; break }
    }
    return list
  }

  private fun parseStr(): String {
    pos++ // "
    val sb = StringBuilder()
    while (pos < src.length) {
      val c = src[pos++]
      if (c == '"') return sb.toString()
      if (c == '\\') {
        val esc = src[pos++]
        when (esc) {
          '"', '\\', '/' -> sb.append(esc)
          'b' -> sb.append('\b')
          'f' -> sb.append('\u000C')
          'n' -> sb.append('\n')
          'r' -> sb.append('\r')
          't' -> sb.append('\t')
          'u' -> {
            val hex = src.substring(pos, pos + 4)
            sb.append(hex.toInt(16).toChar())
            pos += 4
          }
          else -> sb.append(esc)
        }
      } else {
        sb.append(c)
      }
    }
    return sb.toString()
  }

  private fun parseBool(): Boolean {
    return if (src.startsWith("true", pos)) { pos += 4; true } else { pos += 5; false }
  }

  private fun parseNum(): Number {
    val start = pos
    while (pos < src.length && src[pos] in "0123456789+-.eE") pos++
    val token = src.substring(start, pos)
    return if (token.contains('.') || token.contains('e') || token.contains('E')) {
      token.toDouble()
    } else {
      token.toLong()
    }
  }

  private fun skipWs() {
    while (pos < src.length && src[pos].isWhitespace()) pos++
  }
}
