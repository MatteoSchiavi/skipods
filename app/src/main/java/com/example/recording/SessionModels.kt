package com.example.recording

import com.example.sensors.AcquisitionProfile
import com.example.sensors.DualAcquisitionMode
import com.example.sensors.OperatingMode
import com.example.sensors.SamplingConfig

enum class SessionMarkerType(val isManual: Boolean, val label: String) {
  SESSION_START(false, "Session Start"),
  SESSION_END(false, "Session End"),
  RUN_START(true, "Run Start"),
  RUN_END(true, "Run End"),
  CALIBRATION_START(true, "Calibration Start"),
  CALIBRATION_END(true, "Calibration End"),
  GARMIN_SYNC(true, "Garmin Sync"),
  GOPRO_SYNC(true, "GoPro Sync"),
  CARVING_TEST(true, "Carving Test"),
  SHORT_TURN_TEST(true, "Short Turn Test"),
  LONG_TURN_TEST(true, "Long Turn Test"),
  CUSTOM_MARKER(true, "Custom Marker"),
  REMOUNT(true, "Supporto riposizionato"),

  // Internal resilience / integrity events
  SOURCE_CONNECTED(false, "Source Connected"),
  SOURCE_DISCONNECTED(false, "Source Disconnected"),
  PRIMARY_CHANGED(false, "Primary Earbud Changed"),
  STREAM_GAP(false, "Stream Gap Detected"),
  QUEUE_OVERFLOW(false, "Queue Overflow"),
  HEALTH_WARNING(false, "Avviso acquisizione"),
  CLOCK_JUMP(false, "System Clock Jump"),
  LUNCH_PAUSE(false, "Pausa pranzo"),
  LUNCH_RESUME(false, "Ripresa dalla pausa")
}

data class SessionEvent(
  val utcMs: Long,
  val monotonicNs: Long,
  val type: SessionMarkerType,
  val segmentId: Int,
  val notes: String = ""
)

data class SessionMetadata(
  val sessionId: String,
  val sessionName: String,
  val startUtcMs: Long,
  val startMonotonicNs: Long,
  val endUtcMs: Long? = null,
  val endMonotonicNs: Long? = null,
  val phoneModel: String,
  val androidRelease: String,
  val androidBuild: String,
  val appVersion: String,
  val schemaVersion: String = "apex_ski_v2.3",
  val acquisitionProfile: AcquisitionProfile = AcquisitionProfile.SCIENTIFIC_FULL,
  val operatingMode: OperatingMode = OperatingMode.DEEP_DIAGNOSTICS,
  val samplingConfig: SamplingConfig = SamplingConfig(),
  val dualMode: DualAcquisitionMode = DualAcquisitionMode.PHONE_ONLY,
  // Optional equipment / condition metadata (never required to start)
  val skiModel: String = "",
  val skiLengthCm: String = "",
  val skiSidecutRadiusM: String = "",
  val bootModel: String = "",
  val mountingConfiguration: String = "",
  val snowCondition: String = "",
  val weatherCondition: String = "",
  val skiResort: String = "",
  val trainingExercise: String = "",
  val userNotes: String = "",
  // Optional post-recording Garmin Fenix 7 Pro FIT activity reference
  val garminActivityReference: String = "",
  val goproClipReference: String = "",
  val recoveredFromUncleanExit: Boolean = false
)

data class BatteryHealthSample(
  val utcMs: Long,
  val monotonicNs: Long,
  val phoneBatteryPercent: Int,
  val phoneBatteryTempC: Float?,
  val phoneChargingState: String,
  val airPodLeftBatteryPercent: Int?,
  val airPodRightBatteryPercent: Int?,
  val availableStorageBytes: Long,
  val queueUtilizationPercent: Float,
  val bluetoothStatus: String,
  val streamAvailability: String
)

data class SessionSummary(
  val sessionId: String,
  val sessionName: String,
  val startUtcMs: Long,
  val durationMs: Long,
  val phoneSampleCount: Long,
  val airPodSampleCount: Long,
  val rawPacketCount: Long,
  val markerCount: Int,
  val completenessPercent: Float,
  val sizeBytes: Long,
  val hasZipExport: Boolean,
  val zipFileName: String?,
  val garminActivityReference: String,
  val recoveredFromCrash: Boolean
)
